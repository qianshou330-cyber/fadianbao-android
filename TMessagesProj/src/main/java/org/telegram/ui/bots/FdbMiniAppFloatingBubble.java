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
import android.widget.TextView;

import androidx.annotation.NonNull;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.UserObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BottomSheetTabs;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.CubicBezierInterpolator;
import org.telegram.ui.Components.LayoutHelper;

import java.util.ArrayList;

/**
 * FDB Round 9/13: WeChat/Douyin-style sleek draggable edge-snapping Floating Pill
 * for live minimized Mini Apps. Keeps the minimized WebView alive in LaunchActivity's
 * offscreen keep-alive host, dynamically adapts to Light/Dark theme, and restores
 * fullscreen immediately on tap without reloading.
 */
public class FdbMiniAppFloatingBubble extends FrameLayout implements NotificationCenter.NotificationCenterDelegate {

    public interface Callback {
        void onRestoreTab(BottomSheetTabs.WebTabData tab);
        void onCloseTab(BottomSheetTabs.WebTabData tab);
    }

    private final BackupImageView avatarView;
    private final AvatarDrawable avatarDrawable = new AvatarDrawable();
    private final TextView titleView;
    private final View closeButton;
    private final GradientDrawable pillBg;
    private final GradientDrawable dotBg;
    private final Paint closeBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint closeCrossPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private BottomSheetTabs.WebTabData activeTab;
    private int miniAppCount = 0;
    private Callback callback;

    private final int touchSlop;
    private float downRawX;
    private float downRawY;
    private float startTransX;
    private float startTransY;
    private boolean dragging;
    private boolean downInClose;

    private boolean positioned = false;
    private boolean snappedRight = true;
    private float yFraction = 0.68f;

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
        super.onDetachedFromWindow();
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (id == NotificationCenter.didSetNewTheme) {
            updateColors();
        }
    }

    public void setCallback(Callback callback) {
        this.callback = callback;
    }

    public void updateTabs(ArrayList<BottomSheetTabs.WebTabData> allTabs) {
        BottomSheetTabs.WebTabData found = null;
        int count = 0;
        if (allTabs != null) {
            for (int i = 0; i < allTabs.size(); i++) {
                BottomSheetTabs.WebTabData tab = allTabs.get(i);
                if (isMiniAppTab(tab)) {
                    if (found == null) {
                        found = tab;
                    }
                    count++;
                }
            }
        }
        activeTab = found;
        miniAppCount = count;

        if (activeTab == null) {
            if (getVisibility() != GONE) {
                animate().cancel();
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
            setVisibility(VISIBLE);
            setAlpha(0f);
            setScaleX(0.85f);
            setScaleY(0.85f);
            post(() -> {
                applySnappedPosition(false);
                animate().alpha(1f).scaleX(1f).scaleY(1f)
                        .setDuration(220)
                        .setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT)
                        .start();
            });
        } else {
            post(() -> applySnappedPosition(false));
        }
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

    private int[] getCutoutSafeInsets() {
        int[] insets = new int[4]; // left, top, right, bottom
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            try {
                android.view.WindowInsets wi = getRootWindowInsets();
                if (wi != null) {
                    android.view.DisplayCutout cutout = wi.getDisplayCutout();
                    if (cutout != null) {
                        insets[0] = cutout.getSafeInsetLeft();
                        insets[1] = cutout.getSafeInsetTop();
                        insets[2] = cutout.getSafeInsetRight();
                        insets[3] = cutout.getSafeInsetBottom();
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return insets;
    }

    @Override
    public android.view.WindowInsets onApplyWindowInsets(android.view.WindowInsets insets) {
        android.view.WindowInsets res = super.onApplyWindowInsets(insets);
        if (getVisibility() == VISIBLE && !dragging) {
            post(() -> applySnappedPosition(false));
        }
        return res;
    }

    @Override
    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        super.onLayout(changed, left, top, right, bottom);
        if (getVisibility() == VISIBLE && !dragging) {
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
        int[] cutout = getCutoutSafeInsets();
        float marginLeft = Math.max(dp(10), cutout[0] + dp(8));
        float marginRight = Math.max(dp(10), cutout[2] + dp(8));
        float minY = Math.max(AndroidUtilities.statusBarHeight, cutout[1]) + dp(58);
        float maxY = Math.max(minY, ph - Math.max(AndroidUtilities.navigationBarHeight, cutout[3]) - h - dp(72));
        float targetX = snappedRight ? Math.max(marginLeft, pw - w - marginRight) : marginLeft;
        float targetY;
        boolean parentResized = (pw != lastParentWidth || ph != lastParentHeight);
        if (!positioned || parentResized) {
            targetY = minY + (maxY - minY) * yFraction;
            positioned = true;
            lastParentWidth = pw;
            lastParentHeight = ph;
        } else {
            targetY = Math.max(minY, Math.min(maxY, getTranslationY()));
            if (maxY > minY) {
                yFraction = Math.max(0f, Math.min(1f, (targetY - minY) / (maxY - minY)));
            }
        }
        if (animated) {
            animate()
                    .translationX(targetX)
                    .translationY(targetY)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(240)
                    .setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT)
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
                animate().cancel();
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
                    int[] cutout = getCutoutSafeInsets();
                    float minX = Math.max(dp(4), cutout[0] + dp(4));
                    float maxX = Math.max(minX, pw - w - Math.max(dp(4), cutout[2] + dp(4)));
                    float minY = Math.max(AndroidUtilities.statusBarHeight, cutout[1]) + dp(54);
                    float maxY = Math.max(minY, ph - Math.max(AndroidUtilities.navigationBarHeight, cutout[3]) - h - dp(68));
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
                        float maxY = Math.max(minY, ph - Math.max(AndroidUtilities.navigationBarHeight, cutout[3]) - h - dp(72));
                        if (maxY > minY) {
                            yFraction = Math.max(0f, Math.min(1f, (getTranslationY() - minY) / (maxY - minY)));
                        }
                        lastParentWidth = pw;
                        lastParentHeight = ph;
                    }
                    applySnappedPosition(true);
                } else {
                    animate().scaleX(1f).scaleY(1f).setDuration(120).start();
                    BottomSheetTabs.WebTabData tab = activeTab;
                    if (callback != null && tab != null) {
                        if (downInClose) {
                            callback.onCloseTab(tab);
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
