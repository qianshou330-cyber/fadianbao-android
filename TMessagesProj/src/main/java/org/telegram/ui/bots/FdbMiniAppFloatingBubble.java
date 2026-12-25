package org.telegram.ui.bots;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.NonNull;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.UserObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.BottomSheetTabs;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.CubicBezierInterpolator;
import org.telegram.ui.Components.LayoutHelper;

import java.util.ArrayList;

/**
 * FDB Round 9/13/22: WeChat/Douyin-style sleek draggable edge-snapping Floating Pill
 * for live minimized Mini Apps. Keeps minimized WebViews alive in LaunchActivity's
 * offscreen keep-alive host, dynamically adapts to Light/Dark theme, restores
 * immediately on tap for single Mini App, and opens a multi-app switcher when multiple
 * Mini Apps are running.
 */
public class FdbMiniAppFloatingBubble extends FrameLayout implements NotificationCenter.NotificationCenterDelegate {

    public interface Callback {
        void onRestoreTab(BottomSheetTabs.WebTabData tab);
        void onCloseTab(BottomSheetTabs.WebTabData tab);
        default void onCloseAllTabs(ArrayList<BottomSheetTabs.WebTabData> tabs) {}
    }

    private final BackupImageView avatarView;
    private final AvatarDrawable avatarDrawable = new AvatarDrawable();
    private final TextView titleView;
    private final View closeButton;
    private final GradientDrawable pillBg;
    private final GradientDrawable dotBg;
    private final Paint closeBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint closeCrossPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final ArrayList<BottomSheetTabs.WebTabData> miniAppTabs = new ArrayList<>();
    private BottomSheetTabs.WebTabData activeTab;
    private int miniAppCount = 0;
    private Callback callback;
    private BottomSheet switcherSheet;
    private Runnable pendingShowRunnable;

    private final int touchSlop;
    private float downRawX;
    private float downRawY;
    private float startTransX;
    private float startTransY;
    private boolean dragging;
    private boolean downInClose;

    private static final int BOTTOM_DOCK_PADDING_DP = 68;
    private boolean positioned = false;
    private boolean snappedRight = true;
    private float yFraction = 1.0f;

    public FdbMiniAppFloatingBubble(@NonNull Context context) {
        super(context);
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();

        setVisibility(GONE);
        setClickable(true);
        setFocusable(false);
        setClipChildren(false);
        setClipToPadding(false);

        pillBg = new GradientDrawable();
        pillBg.setShape(GradientDrawable.RECTANGLE);
        pillBg.setCornerRadius(dp(22));
        setBackground(pillBg);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            setElevation(dp(8));
        }

        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(8), dp(6), dp(8), dp(6));
        addView(row, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, 44, Gravity.CENTER_VERTICAL));

        // Left: Mini App circular avatar + green live indicator dot
        FrameLayout avatarWrap = new FrameLayout(context);
        avatarView = new BackupImageView(context);
        avatarView.setRoundRadius(dp(14));
        avatarWrap.addView(avatarView, LayoutHelper.createFrame(28, 28, Gravity.CENTER));

        View liveDot = new View(context);
        dotBg = new GradientDrawable();
        dotBg.setShape(GradientDrawable.OVAL);
        dotBg.setColor(0xFF22C55E);
        liveDot.setBackground(dotBg);
        avatarWrap.addView(liveDot, LayoutHelper.createFrame(9, 9, Gravity.BOTTOM | Gravity.RIGHT));
        row.addView(avatarWrap, LayoutHelper.createLinear(28, 28, Gravity.CENTER_VERTICAL));

        // Middle: short Mini App name
        titleView = new TextView(context);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        titleView.setSingleLine(true);
        titleView.setMaxLines(1);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        titleView.setMaxWidth(dp(96));
        row.addView(titleView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL, 7, 0, 7, 0));

        // Right: tiny translucent × close button
        closeCrossPaint.setStyle(Paint.Style.STROKE);
        closeCrossPaint.setStrokeCap(Paint.Cap.ROUND);
        closeCrossPaint.setStrokeWidth(dp(1.6f));
        closeButton = new View(context) {
            @Override
            protected void onDraw(@NonNull Canvas canvas) {
                float cx = getWidth() / 2f;
                float cy = getHeight() / 2f;
                float radius = Math.min(cx, cy);
                canvas.drawCircle(cx, cy, radius, closeBgPaint);
                float r = dp(3.6f);
                canvas.drawLine(cx - r, cy - r, cx + r, cy + r, closeCrossPaint);
                canvas.drawLine(cx - r, cy + r, cx + r, cy - r, closeCrossPaint);
            }
        };
        row.addView(closeButton, LayoutHelper.createLinear(22, 22, Gravity.CENTER_VERTICAL));

        updateColors();
    }

    public void updateColors() {
        final boolean dark = Theme.isCurrentThemeDark();
        if (dark) {
            pillBg.setColor(0xE8181C24);
            pillBg.setStroke(Math.max(1, dp(0.75f)), 0x3DFFFFFF);
            dotBg.setStroke(dp(1.5f), 0xFF181C24);
            titleView.setTextColor(Color.WHITE);
            closeBgPaint.setColor(0x28FFFFFF);
            closeCrossPaint.setColor(0xE6FFFFFF);
        } else {
            pillBg.setColor(0xF5FFFFFF);
            pillBg.setStroke(Math.max(1, dp(0.75f)), 0x240F172A);
            dotBg.setStroke(dp(1.5f), 0xFFFFFFFF);
            titleView.setTextColor(0xFF111827);
            closeBgPaint.setColor(0x160F172A);
            closeCrossPaint.setColor(0xCC111827);
        }
        invalidate();
        closeButton.invalidate();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        NotificationCenter.getGlobalInstance().addObserver(this, NotificationCenter.didSetNewTheme);
        updateColors();
    }

    @Override
    protected void onDetachedFromWindow() {
        NotificationCenter.getGlobalInstance().removeObserver(this, NotificationCenter.didSetNewTheme);
        if (pendingShowRunnable != null) {
            removeCallbacks(pendingShowRunnable);
            pendingShowRunnable = null;
        }
        dismissSwitcherSheet();
        super.onDetachedFromWindow();
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (id == NotificationCenter.didSetNewTheme) {
            updateColors();
            if (switcherSheet != null && switcherSheet.isShowing()) {
                dismissSwitcherSheet();
                if (miniAppTabs.size() > 1
                        && !org.telegram.messenger.SharedConfig.appLocked
                        && !org.telegram.messenger.SharedConfig.isWaitingForPasscodeEnter
                        && !AndroidUtilities.needShowPasscode()) {
                    showMultiAppSwitcher();
                }
            }
        }
    }

    public void setCallback(Callback callback) {
        this.callback = callback;
    }

    public void dismissSwitcherSheet() {
        if (switcherSheet != null) {
            try {
                if (switcherSheet.isShowing()) {
                    switcherSheet.dismiss();
                }
            } catch (Throwable ignored) {
            }
            switcherSheet = null;
        }
    }

    public void updateTabs(ArrayList<BottomSheetTabs.WebTabData> allTabs) {
        miniAppTabs.clear();
        if (allTabs != null) {
            for (int i = 0; i < allTabs.size(); i++) {
                BottomSheetTabs.WebTabData tab = allTabs.get(i);
                if (isMiniAppTab(tab)) {
                    miniAppTabs.add(tab);
                }
            }
        }
        activeTab = miniAppTabs.isEmpty() ? null : miniAppTabs.get(0);
        miniAppCount = miniAppTabs.size();

        if (pendingShowRunnable != null) {
            removeCallbacks(pendingShowRunnable);
            pendingShowRunnable = null;
        }

        if (miniAppCount <= 1) {
            dismissSwitcherSheet();
        }

        if (activeTab == null) {
            if (getVisibility() != GONE) {
                animate().cancel();
                setAlpha(1f);
                setScaleX(1f);
                setScaleY(1f);
                setVisibility(GONE);
            }
            return;
        }

        String shortTitle = resolveShortTitle(activeTab);
        if (miniAppCount > 1) {
            titleView.setText(shortTitle + " +" + (miniAppCount - 1));
        } else {
            titleView.setText(shortTitle);
        }

        TLRPC.User botUser = null;
        if (activeTab.props != null) {
            botUser = MessagesController.getInstance(activeTab.props.currentAccount).getUser(activeTab.props.botId);
        }
        if (botUser != null) {
            avatarDrawable.setInfo(activeTab.props.currentAccount, botUser);
            avatarView.setForUserOrChat(botUser, avatarDrawable);
        } else {
            avatarDrawable.setInfo(activeTab.getBotId(), shortTitle, null);
            avatarView.setImage((ImageLocation) null, null, avatarDrawable, null);
        }

        boolean wasGone = getVisibility() != VISIBLE;
        if (wasGone) {
            animate().cancel();
            setVisibility(VISIBLE);
            setAlpha(0f);
            setScaleX(0.85f);
            setScaleY(0.85f);
            pendingShowRunnable = () -> {
                pendingShowRunnable = null;
                if (activeTab == null || getVisibility() != VISIBLE) {
                    return;
                }
                applySnappedPosition(false);
                animate().alpha(1f).scaleX(1f).scaleY(1f)
                        .setDuration(220)
                        .setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT)
                        .start();
            };
            post(pendingShowRunnable);
        } else {
            if (getAlpha() < 0.99f || getScaleX() < 0.99f) {
                animate().alpha(1f).scaleX(1f).scaleY(1f)
                        .setDuration(140)
                        .setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT)
                        .start();
            }
            post(() -> {
                if (activeTab != null && getVisibility() == VISIBLE && !dragging) {
                    applySnappedPosition(false);
                }
            });
        }
    }

    private void showMultiAppSwitcher() {
        if (miniAppTabs.size() <= 1 || callback == null || getContext() == null) {
            return;
        }
        if (org.telegram.messenger.SharedConfig.appLocked
                || org.telegram.messenger.SharedConfig.isWaitingForPasscodeEnter
                || AndroidUtilities.needShowPasscode()) {
            dismissSwitcherSheet();
            return;
        }
        dismissSwitcherSheet();
        final Context context = getContext();
        final boolean dark = Theme.isCurrentThemeDark();
        final int surfaceBg = dark ? 0xFF1C212B : 0xFFFFFFFF;
        final int cardBg = dark ? 0xFF262D3B : 0xFFF3F5F9;
        final int titleColor = dark ? 0xFFF8FAFC : 0xFF0F172A;
        final int subColor = dark ? 0xFF94A3B8 : 0xFF64748B;
        final int handleColor = dark ? 0x40FFFFFF : 0x260F172A;
        final int itemCloseBg = dark ? 0x24FFFFFF : 0x140F172A;
        final int itemCloseStroke = dark ? 0xE6FFFFFF : 0xB80F172A;

        final ArrayList<BottomSheetTabs.WebTabData> snapshot = new ArrayList<>(miniAppTabs);

        final int navBarBottom = Math.max(AndroidUtilities.navigationBarHeight, getSystemBarsSafeInsets()[3]);
        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(10), dp(16), dp(18) + navBarBottom);
        GradientDrawable rootBg = new GradientDrawable();
        rootBg.setColor(surfaceBg);
        rootBg.setCornerRadii(new float[] { dp(18), dp(18), dp(18), dp(18), 0, 0, 0, 0 });
        root.setBackground(rootBg);

        View handle = new View(context);
        GradientDrawable handleBg = new GradientDrawable();
        handleBg.setColor(handleColor);
        handleBg.setCornerRadius(dp(2));
        handle.setBackground(handleBg);
        root.addView(handle, LayoutHelper.createLinear(36, 4, Gravity.CENTER_HORIZONTAL, 0, 0, 0, 12));

        LinearLayout header = new LinearLayout(context);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView headerTitle = new TextView(context);
        headerTitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        headerTitle.setTypeface(Typeface.DEFAULT_BOLD);
        headerTitle.setTextColor(titleColor);
        headerTitle.setText("正在运行的小程序 (" + snapshot.size() + ")");
        header.addView(headerTitle, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL));

        TextView closeAllBtn = new TextView(context);
        closeAllBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f);
        closeAllBtn.setTypeface(Typeface.DEFAULT_BOLD);
        closeAllBtn.setTextColor(0xFFEF4444);
        closeAllBtn.setText("全部关闭");
        closeAllBtn.setPadding(dp(10), dp(5), dp(10), dp(5));
        GradientDrawable closeAllBg = new GradientDrawable();
        closeAllBg.setColor(dark ? 0x29EF4444 : 0x18EF4444);
        closeAllBg.setCornerRadius(dp(12));
        closeAllBtn.setBackground(closeAllBg);
        header.addView(closeAllBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL));
        root.addView(header, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 12));

        ScrollView scrollView = new ScrollView(context);
        scrollView.setVerticalScrollBarEnabled(false);
        LinearLayout itemsContainer = new LinearLayout(context);
        itemsContainer.setOrientation(LinearLayout.VERTICAL);
        scrollView.addView(itemsContainer, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        root.addView(scrollView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        final BottomSheet sheet = new BottomSheet.Builder(context)
                .setCustomView(root)
                .setApplyTopPadding(false)
                .setApplyBottomPadding(false)
                .create();
        sheet.fixNavigationBar(surfaceBg);
        AndroidUtilities.setLightNavigationBar(sheet, !dark);
        sheet.setOnDismissListener(d -> {
            if (switcherSheet == sheet) {
                switcherSheet = null;
            }
        });

        closeAllBtn.setOnClickListener(v -> {
            ArrayList<BottomSheetTabs.WebTabData> toClose = new ArrayList<>(snapshot);
            dismissSwitcherSheet();
            if (callback != null) {
                callback.onCloseAllTabs(toClose);
            }
        });

        for (int i = 0; i < snapshot.size(); i++) {
            final BottomSheetTabs.WebTabData item = snapshot.get(i);
            final String itemTitle = resolveShortTitle(item);

            LinearLayout itemRow = new LinearLayout(context);
            itemRow.setOrientation(LinearLayout.HORIZONTAL);
            itemRow.setGravity(Gravity.CENTER_VERTICAL);
            itemRow.setPadding(dp(12), dp(10), dp(10), dp(10));
            GradientDrawable rowBg = new GradientDrawable();
            rowBg.setColor(cardBg);
            rowBg.setCornerRadius(dp(14));
            itemRow.setBackground(rowBg);

            FrameLayout itemAvatarWrap = new FrameLayout(context);
            BackupImageView itemAvatar = new BackupImageView(context);
            itemAvatar.setRoundRadius(dp(18));
            AvatarDrawable itemAvatarDrawable = new AvatarDrawable();
            TLRPC.User botUser = item.props != null
                    ? MessagesController.getInstance(item.props.currentAccount).getUser(item.props.botId)
                    : null;
            if (botUser != null) {
                itemAvatarDrawable.setInfo(item.props.currentAccount, botUser);
                itemAvatar.setForUserOrChat(botUser, itemAvatarDrawable);
            } else {
                itemAvatarDrawable.setInfo(item.getBotId(), itemTitle, null);
                itemAvatar.setImage((ImageLocation) null, null, itemAvatarDrawable, null);
            }
            itemAvatarWrap.addView(itemAvatar, LayoutHelper.createFrame(36, 36, Gravity.CENTER));

            View itemDot = new View(context);
            GradientDrawable itemDotBg = new GradientDrawable();
            itemDotBg.setShape(GradientDrawable.OVAL);
            itemDotBg.setColor(0xFF22C55E);
            itemDotBg.setStroke(dp(1.5f), cardBg);
            itemDot.setBackground(itemDotBg);
            itemAvatarWrap.addView(itemDot, LayoutHelper.createFrame(10, 10, Gravity.BOTTOM | Gravity.RIGHT));
            itemRow.addView(itemAvatarWrap, LayoutHelper.createLinear(36, 36, Gravity.CENTER_VERTICAL));

            LinearLayout textCol = new LinearLayout(context);
            textCol.setOrientation(LinearLayout.VERTICAL);
            TextView nameView = new TextView(context);
            nameView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
            nameView.setTypeface(Typeface.DEFAULT_BOLD);
            nameView.setTextColor(titleColor);
            nameView.setSingleLine(true);
            nameView.setEllipsize(TextUtils.TruncateAt.END);
            nameView.setText(itemTitle);
            textCol.addView(nameView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            TextView subView = new TextView(context);
            subView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f);
            subView.setTextColor(subColor);
            subView.setSingleLine(true);
            subView.setText("后台运行中 · 点击恢复");
            textCol.addView(subView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));
            itemRow.addView(textCol, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL, 12, 0, 10, 0));

            final Paint itemCloseBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            itemCloseBgPaint.setColor(itemCloseBg);
            final Paint itemCloseCrossPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            itemCloseCrossPaint.setColor(itemCloseStroke);
            itemCloseCrossPaint.setStyle(Paint.Style.STROKE);
            itemCloseCrossPaint.setStrokeCap(Paint.Cap.ROUND);
            itemCloseCrossPaint.setStrokeWidth(dp(1.7f));
            View itemCloseBtn = new View(context) {
                @Override
                protected void onDraw(@NonNull Canvas canvas) {
                    float cx = getWidth() / 2f;
                    float cy = getHeight() / 2f;
                    canvas.drawCircle(cx, cy, Math.min(cx, cy) - dp(2), itemCloseBgPaint);
                    float r = dp(4.2f);
                    canvas.drawLine(cx - r, cy - r, cx + r, cy + r, itemCloseCrossPaint);
                    canvas.drawLine(cx - r, cy + r, cx + r, cy - r, itemCloseCrossPaint);
                }
            };
            itemCloseBtn.setOnClickListener(v -> {
                snapshot.remove(item);
                itemsContainer.removeView(itemRow);
                headerTitle.setText("正在运行的小程序 (" + snapshot.size() + ")");
                if (callback != null) {
                    callback.onCloseTab(item);
                }
                if (snapshot.isEmpty()) {
                    dismissSwitcherSheet();
                }
            });
            itemRow.addView(itemCloseBtn, LayoutHelper.createLinear(32, 32, Gravity.CENTER_VERTICAL));

            itemRow.setOnClickListener(v -> {
                dismissSwitcherSheet();
                if (callback != null) {
                    callback.onRestoreTab(item);
                }
            });

            itemsContainer.addView(itemRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, i == snapshot.size() - 1 ? 0 : 8));
        }

        switcherSheet = sheet;
        sheet.show();
    }

    public static boolean isMiniAppTab(BottomSheetTabs.WebTabData tab) {
        return tab != null && tab.props != null && tab.articleViewer == null && !tab.isWeb;
    }

    private static String resolveShortTitle(BottomSheetTabs.WebTabData tab) {
        String title = tab.getTitle();
        if (TextUtils.isEmpty(title) && tab.props != null && !TextUtils.isEmpty(tab.props.buttonText)) {
            title = tab.props.buttonText;
        }
        if (TextUtils.isEmpty(title) && tab.props != null) {
            TLRPC.User user = MessagesController.getInstance(tab.props.currentAccount).getUser(tab.props.botId);
            if (user != null) {
                title = UserObject.getUserName(user);
            }
        }
        if (TextUtils.isEmpty(title)) {
            title = "小程序";
        }
        return title.trim();
    }

    private int lastParentWidth = -1;
    private int lastParentHeight = -1;
    private boolean snapping = false;

    private int[] getSystemBarsSafeInsets() {
        int[] insets = new int[4];
        try {
            android.view.WindowInsets wi = getRootWindowInsets();
            if (wi != null) {
                androidx.core.view.WindowInsetsCompat compat = androidx.core.view.WindowInsetsCompat.toWindowInsetsCompat(wi);
                androidx.core.graphics.Insets sys = compat.getInsets(
                        androidx.core.view.WindowInsetsCompat.Type.systemBars()
                        | androidx.core.view.WindowInsetsCompat.Type.displayCutout());
                insets[0] = sys.left;
                insets[1] = sys.top;
                insets[2] = sys.right;
                insets[3] = sys.bottom;
            }
        } catch (Throwable ignored) {
        }
        return insets;
    }

    private int[] getCutoutSafeInsets() {
        int[] insets = new int[5]; // left, top, right, bottom, imeBottom
        try {
            android.view.WindowInsets wi = getRootWindowInsets();
            if (wi != null) {
                androidx.core.view.WindowInsetsCompat compat = androidx.core.view.WindowInsetsCompat.toWindowInsetsCompat(wi);
                androidx.core.graphics.Insets sys = compat.getInsets(
                        androidx.core.view.WindowInsetsCompat.Type.systemBars()
                        | androidx.core.view.WindowInsetsCompat.Type.displayCutout());
                androidx.core.graphics.Insets ime = compat.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime());
                insets[0] = Math.max(sys.left, ime.left);
                insets[1] = Math.max(sys.top, ime.top);
                insets[2] = Math.max(sys.right, ime.right);
                insets[3] = Math.max(sys.bottom, ime.bottom);
                insets[4] = ime.bottom;
            }
        } catch (Throwable ignored) {
        }
        return insets;
    }

    @Override
    public android.view.WindowInsets onApplyWindowInsets(android.view.WindowInsets insets) {
        android.view.WindowInsets res = super.onApplyWindowInsets(insets);
        if (getVisibility() == VISIBLE && !dragging && !snapping) {
            post(() -> {
                if (!dragging && !snapping) {
                    applySnappedPosition(false);
                }
            });
        }
        return res;
    }

    @Override
    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        super.onLayout(changed, left, top, right, bottom);
        if (getVisibility() == VISIBLE && !dragging && !snapping) {
            applySnappedPosition(false);
        }
    }

    private void applySnappedPosition(boolean animated) {
        if (!(getParent() instanceof ViewGroup)) {
            return;
        }
        ViewGroup parent = (ViewGroup) getParent();
        int pw = parent.getWidth();
        int ph = parent.getHeight();
        int w = getWidth() > 0 ? getWidth() : getMeasuredWidth();
        int h = getHeight() > 0 ? getHeight() : getMeasuredHeight();
        if (pw <= 0 || ph <= 0 || w <= 0 || h <= 0) {
            return;
        }
        int[] safe = getCutoutSafeInsets();
        float marginLeft = Math.max(dp(10), safe[0] + dp(8));
        float marginRight = Math.max(dp(10), safe[2] + dp(8));
        float minY = Math.max(AndroidUtilities.statusBarHeight, safe[1]) + dp(58);
        boolean imeVisible = safe[4] > Math.max(AndroidUtilities.navigationBarHeight, dp(80));
        float bottomPadding = imeVisible ? dp(14) : dp(BOTTOM_DOCK_PADDING_DP);
        float maxY = Math.max(minY, ph - Math.max(AndroidUtilities.navigationBarHeight, safe[3]) - h - bottomPadding);
        float targetX = snappedRight ? Math.max(marginLeft, pw - w - marginRight) : marginLeft;
        float targetY;
        boolean parentResized = (pw != lastParentWidth || ph != lastParentHeight);
        if (!positioned || parentResized) {
            targetY = Math.max(minY, Math.min(maxY, minY + (maxY - minY) * yFraction));
            positioned = true;
            lastParentWidth = pw;
            lastParentHeight = ph;
        } else {
            targetY = Math.max(minY, Math.min(maxY, getTranslationY()));
            if (!imeVisible && maxY > minY) {
                yFraction = Math.max(0f, Math.min(1f, (targetY - minY) / (maxY - minY)));
            }
        }
        if (animated) {
            snapping = true;
            animate()
                    .translationX(targetX)
                    .translationY(targetY)
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(240)
                    .setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT)
                    .withEndAction(() -> snapping = false)
                    .start();
        } else {
            setTranslationX(targetX);
            setTranslationY(targetY);
        }
    }

    @Override
    public boolean onInterceptTouchEvent(MotionEvent ev) {
        return true;
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (activeTab == null || getVisibility() != VISIBLE) {
            return false;
        }
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                if (pendingShowRunnable != null) {
                    removeCallbacks(pendingShowRunnable);
                    pendingShowRunnable = null;
                    applySnappedPosition(false);
                }
                animate().cancel();
                snapping = false;
                setAlpha(1f);
                downRawX = event.getRawX();
                downRawY = event.getRawY();
                startTransX = getTranslationX();
                startTransY = getTranslationY();
                dragging = false;
                // Generous close hit area on rightmost 36dp of the pill
                downInClose = event.getX() >= getWidth() - dp(36);
                animate().scaleX(0.95f).scaleY(0.95f).setDuration(90).start();
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                float dx = event.getRawX() - downRawX;
                float dy = event.getRawY() - downRawY;
                if (!dragging && (dx * dx + dy * dy) > (touchSlop * touchSlop)) {
                    dragging = true;
                    downInClose = false;
                }
                if (dragging && getParent() instanceof ViewGroup) {
                    ViewGroup parent = (ViewGroup) getParent();
                    int pw = parent.getWidth();
                    int ph = parent.getHeight();
                    int w = getWidth();
                    int h = getHeight();
                    int[] safe = getCutoutSafeInsets();
                    float minX = Math.max(dp(4), safe[0] + dp(4));
                    float maxX = Math.max(minX, pw - w - Math.max(dp(4), safe[2] + dp(4)));
                    float minY = Math.max(AndroidUtilities.statusBarHeight, safe[1]) + dp(54);
                    boolean imeVisible = safe[4] > Math.max(AndroidUtilities.navigationBarHeight, dp(80));
                    float bottomPad = imeVisible ? dp(12) : dp(BOTTOM_DOCK_PADDING_DP);
                    float maxY = Math.max(minY, ph - Math.max(AndroidUtilities.navigationBarHeight, safe[3]) - h - bottomPad);
                    float nx = Math.max(minX, Math.min(maxX, startTransX + dx));
                    float ny = Math.max(minY, Math.min(maxY, startTransY + dy));
                    setTranslationX(nx);
                    setTranslationY(ny);
                }
                return true;
            }
            case MotionEvent.ACTION_UP: {
                if (dragging) {
                    dragging = false;
                    if (getParent() instanceof ViewGroup) {
                        ViewGroup parent = (ViewGroup) getParent();
                        int pw = parent.getWidth();
                        int ph = parent.getHeight();
                        int w = getWidth();
                        int h = getHeight();
                        int[] cutout = getCutoutSafeInsets();
                        float centerX = getTranslationX() + w / 2f;
                        snappedRight = centerX >= pw / 2f;
                        float minY = Math.max(AndroidUtilities.statusBarHeight, cutout[1]) + dp(58);
                        float maxY = Math.max(minY, ph - Math.max(AndroidUtilities.navigationBarHeight, cutout[3]) - h - dp(BOTTOM_DOCK_PADDING_DP));
                        if (maxY > minY) {
                            yFraction = Math.max(0f, Math.min(1f, (getTranslationY() - minY) / (maxY - minY)));
                        }
                        lastParentWidth = pw;
                        lastParentHeight = ph;
                    }
                    applySnappedPosition(true);
                } else {
                    animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(120).start();
                    BottomSheetTabs.WebTabData tab = activeTab;
                    if (callback != null && tab != null) {
                        if (downInClose) {
                            callback.onCloseTab(tab);
                        } else if (miniAppTabs.size() > 1) {
                            showMultiAppSwitcher();
                        } else {
                            callback.onRestoreTab(tab);
                        }
                    }
                }
                return true;
            }
            case MotionEvent.ACTION_CANCEL: {
                dragging = false;
                applySnappedPosition(true);
                return true;
            }
        }
        return super.onTouchEvent(event);
    }
}
