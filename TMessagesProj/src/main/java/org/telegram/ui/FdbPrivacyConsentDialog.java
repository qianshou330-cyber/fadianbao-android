package org.telegram.ui;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextPaint;
import android.text.method.LinkMovementMethod;
import android.text.style.ClickableSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.NonNull;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.ui.ActionBar.Theme;

/**
 * FaDianBao v4.0.12: First cold-launch commercial compliance privacy consent dialog.
 * Shown before any non-essential background service or SDK initialization until the user
 * explicitly taps "同意并继续".
 */
public final class FdbPrivacyConsentDialog {

    private static final String PREF_NAME = "fdb_privacy_consent";
    private static final String KEY_CONSENTED = "privacy_consented_v1";
    public static final String TERMS_URL = "https://aiwl2027.com/terms";
    public static final String PRIVACY_URL = "https://aiwl2027.com/privacy";

    private static volatile Boolean cachedConsented = null;
    private static Dialog activeDialog = null;

    private FdbPrivacyConsentDialog() {
    }

    public static boolean hasConsented() {
        Boolean cached = cachedConsented;
        if (cached != null) {
            return cached;
        }
        try {
            Context ctx = ApplicationLoader.applicationContext;
            if (ctx == null) {
                return false;
            }
            SharedPreferences prefs = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
            boolean consented = prefs.getBoolean(KEY_CONSENTED, false);
            cachedConsented = consented;
            return consented;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static void markConsented() {
        cachedConsented = true;
        try {
            Context ctx = ApplicationLoader.applicationContext;
            if (ctx != null) {
                ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                        .edit()
                        .putBoolean(KEY_CONSENTED, true)
                        .putLong("privacy_consented_at", System.currentTimeMillis())
                        .commit();
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    public static boolean showIfNeeded(Activity activity, Runnable onAgreed) {
        if (hasConsented()) {
            if (onAgreed != null) {
                onAgreed.run();
            }
            return false;
        }
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return false;
        }
        if (activeDialog != null && activeDialog.isShowing()) {
            return true;
        }

        final boolean dark = (activity.getResources().getConfiguration().uiMode
                & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                == android.content.res.Configuration.UI_MODE_NIGHT_YES;
        final int cardBg = dark ? 0xFF1C212C : 0xFFFFFFFF;
        final int titleColor = dark ? 0xFFF9FAFB : 0xFF111827;
        final int bodyColor = dark ? 0xFFD1D5DB : 0xFF374151;
        final int linkColor = dark ? 0xFF60A5FA : 0xFF2563EB;
        final int primaryBtnBg = dark ? 0xFF2563EB : 0xFF111827;
        final int secondaryTextColor = dark ? 0xFF9CA3AF : 0xFF6B7280;

        Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCancelable(false);
        dialog.setCanceledOnTouchOutside(false);

        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable cardDrawable = new GradientDrawable();
        cardDrawable.setColor(cardBg);
        cardDrawable.setCornerRadius(AndroidUtilities.dp(20));
        card.setBackground(cardDrawable);
        int padH = AndroidUtilities.dp(22);
        int padV = AndroidUtilities.dp(22);
        card.setPadding(padH, padV, padH, AndroidUtilities.dp(16));

        TextView titleView = new TextView(activity);
        titleView.setText("用户协议与隐私政策");
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 19);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        titleView.setTextColor(titleColor);
        titleView.setGravity(Gravity.CENTER);
        card.addView(titleView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        final int maxScrollHeight = Math.max(AndroidUtilities.dp(120), (int) (activity.getResources().getDisplayMetrics().heightPixels * 0.48f));
        ScrollView scrollView = new ScrollView(activity) {
            @Override
            protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                int hSize = MeasureSpec.getSize(heightMeasureSpec);
                int hMode = MeasureSpec.getMode(heightMeasureSpec);
                int capped = hMode == MeasureSpec.UNSPECIFIED ? maxScrollHeight : Math.min(hSize, maxScrollHeight);
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(capped, MeasureSpec.AT_MOST));
            }
        };
        scrollView.setVerticalScrollBarEnabled(true);
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1.0f);
        scrollLp.topMargin = AndroidUtilities.dp(14);
        scrollLp.bottomMargin = AndroidUtilities.dp(18);

        TextView bodyView = new TextView(activity);
        bodyView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        bodyView.setLineSpacing(AndroidUtilities.dp(4), 1.0f);
        bodyView.setTextColor(bodyColor);
        bodyView.setHighlightColor(Color.TRANSPARENT);
        bodyView.setMovementMethod(LinkMovementMethod.getInstance());

        String prefix = "欢迎使用发电报（FaDianBao）！我们非常重视您的个人信息与隐私保护。在您开始使用前，请仔细阅读并充分理解";
        String termsLabel = "《服务条款》";
        String mid = "和";
        String privacyLabel = "《隐私政策》";
        String suffix = "。\n\n"
                + "1. 为提供安全加密即时通讯服务，我们仅在获得您的同意后初始化网络连接与消息推送服务。\n"
                + "2. 相机、麦克风、相册及通知等系统权限仅在您主动使用对应功能时逐项申请，绝不静默采集通讯录、通话记录、短信或设备 IMEI。\n"
                + "3. 您可随时在系统设置中管理或撤回已授予的权限。";

        SpannableStringBuilder ssb = new SpannableStringBuilder();
        ssb.append(prefix);
        int termsStart = ssb.length();
        ssb.append(termsLabel);
        int termsEnd = ssb.length();
        ssb.append(mid);
        int privacyStart = ssb.length();
        ssb.append(privacyLabel);
        int privacyEnd = ssb.length();
        ssb.append(suffix);

        ssb.setSpan(new ClickableSpan() {
            @Override
            public void onClick(@NonNull View widget) {
                openExternalLegalUrl(activity, TERMS_URL);
            }

            @Override
            public void updateDrawState(@NonNull TextPaint ds) {
                ds.setColor(linkColor);
                ds.setUnderlineText(false);
            }
        }, termsStart, termsEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);

        ssb.setSpan(new ClickableSpan() {
            @Override
            public void onClick(@NonNull View widget) {
                openExternalLegalUrl(activity, PRIVACY_URL);
            }

            @Override
            public void updateDrawState(@NonNull TextPaint ds) {
                ds.setColor(linkColor);
                ds.setUnderlineText(false);
            }
        }, privacyStart, privacyEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);

        bodyView.setText(ssb);
        scrollView.addView(bodyView, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        card.addView(scrollView, scrollLp);

        TextView agreeBtn = new TextView(activity);
        agreeBtn.setText("同意并继续");
        agreeBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        agreeBtn.setTypeface(Typeface.DEFAULT_BOLD);
        agreeBtn.setTextColor(Color.WHITE);
        agreeBtn.setGravity(Gravity.CENTER);
        GradientDrawable btnDrawable = new GradientDrawable();
        btnDrawable.setColor(primaryBtnBg);
        btnDrawable.setCornerRadius(AndroidUtilities.dp(12));
        agreeBtn.setBackground(btnDrawable);
        agreeBtn.setOnClickListener(v -> {
            markConsented();
            activeDialog = null;
            try {
                dialog.dismiss();
            } catch (Throwable ignored) {
            }
            ApplicationLoader.onPrivacyConsentGranted();
            if (onAgreed != null) {
                onAgreed.run();
            }
        });
        card.addView(agreeBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                AndroidUtilities.dp(46)));

        TextView declineBtn = new TextView(activity);
        declineBtn.setText("暂不同意并退出");
        declineBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        declineBtn.setTextColor(secondaryTextColor);
        declineBtn.setGravity(Gravity.CENTER);
        declineBtn.setPadding(0, AndroidUtilities.dp(12), 0, AndroidUtilities.dp(6));
        declineBtn.setOnClickListener(v -> {
            activeDialog = null;
            try {
                dialog.dismiss();
            } catch (Throwable ignored) {
            }
            try {
                activity.finishAffinity();
            } catch (Throwable ignored) {
                activity.finish();
            }
        });
        LinearLayout.LayoutParams declineLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        declineLp.topMargin = AndroidUtilities.dp(4);
        card.addView(declineBtn, declineLp);

        dialog.setContentView(card);
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            int screenW = activity.getResources().getDisplayMetrics().widthPixels;
            int targetW = Math.min(screenW - AndroidUtilities.dp(48), AndroidUtilities.dp(360));
            window.setLayout(targetW, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        dialog.setOnDismissListener(d -> {
            if (activeDialog == dialog) {
                activeDialog = null;
            }
        });

        activeDialog = dialog;
        try {
            dialog.show();
            return true;
        } catch (Throwable e) {
            FileLog.e(e);
            activeDialog = null;
            return false;
        }
    }

    public static void dismissIfShowing() {
        Dialog dlg = activeDialog;
        activeDialog = null;
        if (dlg != null) {
            try {
                if (dlg.isShowing()) {
                    dlg.dismiss();
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static void openExternalLegalUrl(Activity activity, String url) {
        if (activity == null) {
            return;
        }
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(intent);
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }
}
