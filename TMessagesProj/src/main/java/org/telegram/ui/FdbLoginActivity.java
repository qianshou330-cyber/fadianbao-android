package org.telegram.ui;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.AnimatorSet;
import android.animation.ObjectAnimator;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.SystemClock;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.method.PasswordTransformationMethod;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputConnectionWrapper;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.AuthTokensHelper;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.ContactsController;
import org.telegram.messenger.DownloadController;
import org.telegram.messenger.FdbBuildConfig;
import org.telegram.messenger.FdbConfig;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.SRPHelper;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_account;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.CubicBezierInterpolator;
import org.telegram.ui.Components.RLottieDrawable;
import org.telegram.ui.Components.RLottieImageView;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Locale;

/**
 * FaDianBao (发电报) minimalist two-step animated +86 mobile login (auto-login / auto-register)
 * with smooth official-grade slide transitions, 6-box auto-submit OTP verification,
 * optional invite code input, and a secondary account/password toggle for admin/legacy accounts.
 */
public class FdbLoginActivity extends BaseFragment implements NotificationCenter.NotificationCenterDelegate {

    private static final int PAGE_PHONE = 0;
    private static final int PAGE_OTP = 1;
    private static final int PAGE_PASSWORD = 2;
    private static final int PAGE_2FA = 3;

    private static final long AUTH_TIMEOUT_MS = 15000L;
    private static final long SMS_TIMEOUT_MS = 15000L;
    private static final long SLIDE_DURATION_MS = 320L;
    private static final int DEFAULT_SMS_COOLDOWN_SEC = 60;
    private static final int OTP_LENGTH = 6;
    private static final int OPS_TAP_REQUIRED = 7;
    private static final long OPS_TAP_WINDOW_MS = 3000L;

    private static final int ERR_CTX_SMS = 0;
    private static final int ERR_CTX_OTP = 1;
    private static final int ERR_CTX_PASSWORD = 2;
    private static final int ERR_CTX_2FA = 3;

    private boolean newAccount = false;
    private int currentPage = PAGE_PHONE;

    private boolean smsSending = false;
    private int smsRequestId = 0;
    private Runnable smsTimeoutRunnable = null;
    private int smsCooldownSec = 0;
    private Runnable smsCountdownRunnable = null;

    private boolean otpSubmitting = false;
    private boolean passwordSubmitting = false;
    private boolean twoFaSubmitting = false;
    private int authRequestId = 0;
    private Runnable authTimeoutRunnable = null;
    private int twoFaOriginPage = PAGE_PASSWORD;
    private int twoFaRequestId = 0;
    private int twoFaGeneration = 0;
    private Runnable twoFaTimeoutRunnable = null;
    private TL_account.Password currentTwoFaPassword = null;
    private boolean twoFaPasswordVisible = false;
    private int appConfigRequestId = 0;

    private String pendingPhone = "";
    private String pendingInvite = "";
    private String pendingPhoneCodeHash = "";
    private boolean otpSentViaApp = false;
    private boolean canFallbackSms = false;

    private boolean phoneFormatting = false;
    private boolean otpUpdatingText = false;
    private boolean otpHasError = false;
    private Runnable otpClearAfterErrorRunnable = null;

    private final long[] opsTapTimestamps = new long[OPS_TAP_REQUIRED];
    private int opsTapCursor = 0;

    private FrameLayout pagesContainer;
    private ScrollView phonePage;
    private ScrollView otpPage;
    private ScrollView passwordPage;
    private ScrollView twoFaPage;
    private AnimatorSet pageTransitionAnimator;

    // Palette
    private boolean darkTheme;
    private int colorBg;
    private int colorText;
    private int colorSubText;
    private int colorMutedText;
    private int colorInputBg;
    private int colorBorderIdle;
    private int colorBorderFocus;
    private int colorBorderError;
    private int colorDivider;
    private int colorPrimaryBtn;

    private boolean preLoginConfigRequested = false;
    private boolean otpErrorIsStatus = false;
    private final ArrayList<TextView> themedPrimaryTexts = new ArrayList<>();
    private final ArrayList<TextView> themedSubTexts = new ArrayList<>();
    private final ArrayList<TextView> themedMutedTexts = new ArrayList<>();
    private final ArrayList<ImageView> themedBackArrows = new ArrayList<>();
    private final ArrayList<View> themedDividers = new ArrayList<>();

    // Step 1: Phone entry
    private RLottieImageView phoneLogoView;
    private RLottieDrawable phoneLogoDrawable;
    private TextView phoneSubtitleView;
    private LinearLayout phoneInputBox;
    private EditText phoneField;
    private EditText inviteField;
    private TextView phoneErrorView;
    private TextView nextStepBtn;
    private TextView switchToPasswordBtn;
    private TextView phoneVersionFooter;

    // Step 2: 6-Box OTP verification
    private RLottieImageView otpLottieView;
    private RLottieDrawable otpLottieDrawable;
    private boolean otpLottieIsLaptop = false;
    private TextView otpSubtitleView;
    private LinearLayout otpBoxesRow;
    private final OtpDigitEditText[] otpBoxes = new OtpDigitEditText[OTP_LENGTH];
    private TextView otpErrorView;
    private LinearLayout otpInviteContainer;
    private EditText otpInviteField;
    private TextView otpInviteSubmitBtn;
    private String lastOtpCodeForInviteRetry = "";
    private TextView resendOtpBtn;
    private TextView fallbackSmsBtn;
    private TextView otpSwitchToPasswordBtn;

    // Secondary: Account & Password login
    private LinearLayout passwordBackBar;
    private RLottieImageView passwordLogoView;
    private RLottieDrawable passwordLogoDrawable;
    private EditText usernameField;
    private EditText passwordField;
    private TextView passwordErrorView;
    private TextView passwordSubmitBtn;
    private TextView backToPhoneLink;
    private TextView passwordVersionFooter;

    // Step 3: Two-Step Verification (2FA Cloud Password SRP)
    private RLottieImageView twoFaLogoView;
    private RLottieDrawable twoFaLogoDrawable;
    private TextView twoFaHintView;
    private LinearLayout twoFaInputBox;
    private EditText twoFaPasswordField;
    private ImageView twoFaEyeBtn;
    private TextView twoFaErrorView;
    private FrameLayout twoFaSubmitContainer;
    private TextView twoFaSubmitBtnText;
    private ProgressBar twoFaSubmitProgress;
    private TextView twoFaVersionFooter;

    private final Runnable fdbListener = () -> {
        refreshVersionFooters();
        refreshInviteHint();
        refreshLoginPolicyUi();
    };

    public FdbLoginActivity() {
        super();
    }

    public FdbLoginActivity(int account) {
        super();
        currentAccount = account;
        newAccount = true;
    }

    @Override
    public boolean onFragmentCreate() {
        FdbConfig.addListener(fdbListener);
        NotificationCenter.getGlobalInstance().addObserver(this, NotificationCenter.didReceiveSmsCode);
        NotificationCenter.getGlobalInstance().addObserver(this, NotificationCenter.didSetNewTheme);
        if (FdbPrivacyConsentDialog.hasConsented()) {
            fetchPreLoginAppConfig();
        }
        return super.onFragmentCreate();
    }

    public void onPrivacyConsentGranted() {
        if (!isFinished) {
            updateActivePageAnimation(true);
            if (!preLoginConfigRequested && FdbPrivacyConsentDialog.hasConsented()) {
                fetchPreLoginAppConfig();
            }
        }
    }

    @Override
    public void onResume() {
        super.onResume();
        refreshThemeIfNeeded();
        syncSystemBars();
        if (!preLoginConfigRequested && FdbPrivacyConsentDialog.hasConsented()) {
            fetchPreLoginAppConfig();
        }
        updateActivePageAnimation(true);
    }

    @Override
    public void onBecomeFullyVisible() {
        super.onBecomeFullyVisible();
        syncSystemBars();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (Theme.selectedAutoNightType == Theme.AUTO_NIGHT_TYPE_SYSTEM) {
            Theme.checkAutoNightThemeConditions(true, newConfig);
        }
        refreshThemeIfNeeded();
        syncSystemBars();
    }

    @Override
    public boolean isLightStatusBar() {
        return !Theme.isCurrentThemeDark();
    }

    @Override
    public int getNavigationBarColor() {
        return Theme.getColor(Theme.key_windowBackgroundWhite);
    }

    private void syncSystemBars() {
        android.app.Activity activity = getParentActivity();
        if (activity == null) {
            return;
        }
        int navColor = colorBg != 0 ? colorBg : Theme.getColor(Theme.key_windowBackgroundWhite);
        boolean isLight = !Theme.isCurrentThemeDark();
        if (activity instanceof LaunchActivity) {
            ((LaunchActivity) activity).setNavigationBarColor(navColor);
        }
        android.view.Window window = activity.getWindow();
        if (window != null) {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.LOLLIPOP) {
                window.setNavigationBarColor(navColor);
            }
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                View decor = window.getDecorView();
                if (decor != null) {
                    int flags = decor.getSystemUiVisibility();
                    if (isLight) {
                        flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                    } else {
                        flags &= ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                    }
                    decor.setSystemUiVisibility(flags);
                }
            }
        }
        AndroidUtilities.setLightStatusBar(activity, isLight);
        AndroidUtilities.setLightNavigationBar(activity, isLight);
    }

    @Override
    public void onPause() {
        super.onPause();
        updateActivePageAnimation(false);
    }

    private void updateActivePageAnimation(boolean active) {
        boolean shouldPlay = active && FdbPrivacyConsentDialog.hasConsented();
        if (phoneLogoView != null) {
            if (shouldPlay && currentPage == PAGE_PHONE) {
                phoneLogoView.playAnimation();
            } else {
                phoneLogoView.stopAnimation();
            }
        }
        if (otpLottieView != null) {
            if (shouldPlay && currentPage == PAGE_OTP) {
                otpLottieView.playAnimation();
            } else {
                otpLottieView.stopAnimation();
            }
        }
        if (passwordLogoView != null) {
            if (shouldPlay && currentPage == PAGE_PASSWORD) {
                passwordLogoView.playAnimation();
            } else {
                passwordLogoView.stopAnimation();
            }
        }
        if (twoFaLogoView != null) {
            if (shouldPlay && currentPage == PAGE_2FA) {
                twoFaLogoView.playAnimation();
            } else {
                twoFaLogoView.stopAnimation();
            }
        }
    }

    @Override
    public void onFragmentDestroy() {
        cancelAppConfigRequest();
        cancelAuthRequest();
        cancelTwoFaRequest();
        currentTwoFaPassword = null;
        cancelSmsRequest();
        stopSmsCountdown();
        cancelOtpErrorClear();
        if (pageTransitionAnimator != null) {
            pageTransitionAnimator.cancel();
            pageTransitionAnimator = null;
        }
        if (phoneLogoView != null) {
            phoneLogoView.stopAnimation();
            phoneLogoView.clearAnimationDrawable();
            phoneLogoView = null;
        }
        if (phoneLogoDrawable != null) {
            phoneLogoDrawable.recycle(true);
            phoneLogoDrawable = null;
        }
        if (otpLottieView != null) {
            otpLottieView.stopAnimation();
            otpLottieView.clearAnimationDrawable();
            otpLottieView = null;
        }
        if (otpLottieDrawable != null) {
            otpLottieDrawable.recycle(true);
            otpLottieDrawable = null;
        }
        if (passwordLogoView != null) {
            passwordLogoView.stopAnimation();
            passwordLogoView.clearAnimationDrawable();
            passwordLogoView = null;
        }
        if (passwordLogoDrawable != null) {
            passwordLogoDrawable.recycle(true);
            passwordLogoDrawable = null;
        }
        if (twoFaLogoView != null) {
            twoFaLogoView.stopAnimation();
            twoFaLogoView.clearAnimationDrawable();
            twoFaLogoView = null;
        }
        if (twoFaLogoDrawable != null) {
            twoFaLogoDrawable.recycle(true);
            twoFaLogoDrawable = null;
        }
        themedPrimaryTexts.clear();
        themedSubTexts.clear();
        themedMutedTexts.clear();
        themedBackArrows.clear();
        themedDividers.clear();
        NotificationCenter.getGlobalInstance().removeObserver(this, NotificationCenter.didReceiveSmsCode);
        NotificationCenter.getGlobalInstance().removeObserver(this, NotificationCenter.didSetNewTheme);
        FdbConfig.removeListener(fdbListener);
        super.onFragmentDestroy();
    }

    @Override
    public boolean onBackPressed(boolean invoked) {
        if (currentPage == PAGE_2FA) {
            if (invoked) {
                navigateBackFromTwoFa();
            }
            return false;
        }
        if (currentPage == PAGE_OTP) {
            if (invoked) {
                navigateBackFromOtp();
            }
            return false;
        }
        if (currentPage == PAGE_PASSWORD) {
            if (org.telegram.messenger.FdbConfig.getInstance(currentAccount).isSmsRegisterEnabled()) {
                if (invoked) {
                    cancelAuthRequest();
                    cancelTwoFaRequest();
                    setPasswordBusy(false);
                    navigateToPage(PAGE_PHONE, false);
                }
                return false;
            }
        }
        return super.onBackPressed(invoked);
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (id == NotificationCenter.didSetNewTheme) {
            AndroidUtilities.runOnUIThread(() -> {
                if (!isFinished) {
                    applyThemeColors();
                }
            });
            return;
        }
        if (id == NotificationCenter.didReceiveSmsCode && currentPage == PAGE_OTP && args != null && args.length > 0 && args[0] instanceof String) {
            String raw = ((String) args[0]).replaceAll("[^0-9]", "");
            if (raw.length() == OTP_LENGTH && !otpSubmitting) {
                AndroidUtilities.runOnUIThread(() -> {
                    if (!isFinished && currentPage == PAGE_OTP && !otpSubmitting) {
                        fillOtpDigits(raw, 0);
                    }
                });
            }
        }
    }

    private void cancelAppConfigRequest() {
        if (appConfigRequestId != 0) {
            try {
                ConnectionsManager.getInstance(currentAccount).cancelRequest(appConfigRequestId, true);
            } catch (Throwable ignored) {
            }
            appConfigRequestId = 0;
        }
    }

    private void fetchPreLoginAppConfig() {
        preLoginConfigRequested = true;
        cancelAppConfigRequest();
        FdbConfig.applySavedServerToNative();
        FdbConfig.fetchPublicConfigAsync();
        TLRPC.TL_help_getAppConfig req = new TLRPC.TL_help_getAppConfig();
        req.hash = 0;
        final int[] reqIdHolder = new int[1];
        reqIdHolder[0] = ConnectionsManager.getInstance(currentAccount).sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (isFinished || appConfigRequestId == 0 || appConfigRequestId != reqIdHolder[0]) {
                return;
            }
            appConfigRequestId = 0;
            if (response instanceof TLRPC.TL_help_appConfig) {
                TLRPC.TL_help_appConfig cfgRes = (TLRPC.TL_help_appConfig) response;
                if (cfgRes.config instanceof TLRPC.TL_jsonObject) {
                    FdbConfig.getInstance(currentAccount).applyAppConfig((TLRPC.TL_jsonObject) cfgRes.config);
                }
            }
        }), ConnectionsManager.RequestFlagWithoutLogin | ConnectionsManager.RequestFlagFailOnServerErrors);
        appConfigRequestId = reqIdHolder[0];
    }

    private void onVersionFooterTapped() {
        long now = SystemClock.elapsedRealtime();
        opsTapTimestamps[opsTapCursor] = now;
        opsTapCursor = (opsTapCursor + 1) % OPS_TAP_REQUIRED;
        int recentCount = 0;
        for (long ts : opsTapTimestamps) {
            if (ts > 0L && (now - ts) <= OPS_TAP_WINDOW_MS) {
                recentCount++;
            }
        }
        if (recentCount >= OPS_TAP_REQUIRED) {
            Arrays.fill(opsTapTimestamps, 0L);
            opsTapCursor = 0;
            FdbConfig.showServerConfigDialog(getParentActivity(), this::onServerSwitched);
        }
    }

    private void onServerSwitched() {
        cancelAuthRequest();
        cancelTwoFaRequest();
        currentTwoFaPassword = null;
        cancelSmsRequest();
        stopSmsCountdown();
        cancelOtpErrorClear();
        setPhoneBusy(false);
        setOtpSubmitting(false);
        setPasswordBusy(false);
        setTwoFaBusy(false);
        showPhoneError(null);
        showOtpError(null);
        showPasswordError(null);
        showTwoFaError(null);
        refreshVersionFooters();
        refreshInviteHint();
        if (currentPage == PAGE_OTP || currentPage == PAGE_2FA) {
            int fallback = FdbConfig.getInstance(currentAccount).isSmsRegisterEnabled() ? PAGE_PHONE : PAGE_PASSWORD;
            navigateToPage(fallback, false);
        }
        fetchPreLoginAppConfig();
    }

    private void cancelAuthRequest() {
        if (authTimeoutRunnable != null) {
            AndroidUtilities.cancelRunOnUIThread(authTimeoutRunnable);
            authTimeoutRunnable = null;
        }
        if (authRequestId != 0) {
            try {
                ConnectionsManager.getInstance(currentAccount).cancelRequest(authRequestId, true);
            } catch (Throwable ignored) {
            }
            authRequestId = 0;
        }
        otpSubmitting = false;
        passwordSubmitting = false;
    }

    private void cancelTwoFaTimeout() {
        if (twoFaTimeoutRunnable != null) {
            AndroidUtilities.cancelRunOnUIThread(twoFaTimeoutRunnable);
            twoFaTimeoutRunnable = null;
        }
    }

    private void cancelTwoFaRequest() {
        twoFaGeneration++;
        cancelTwoFaTimeout();
        if (twoFaRequestId != 0) {
            try {
                ConnectionsManager.getInstance(currentAccount).cancelRequest(twoFaRequestId, true);
            } catch (Throwable ignored) {
            }
            twoFaRequestId = 0;
        }
        twoFaSubmitting = false;
    }

    private void cancelSmsRequest() {
        if (smsTimeoutRunnable != null) {
            AndroidUtilities.cancelRunOnUIThread(smsTimeoutRunnable);
            smsTimeoutRunnable = null;
        }
        if (smsRequestId != 0) {
            try {
                ConnectionsManager.getInstance(currentAccount).cancelRequest(smsRequestId, true);
            } catch (Throwable ignored) {
            }
            smsRequestId = 0;
        }
        smsSending = false;
    }

    private void stopSmsCountdown() {
        if (smsCountdownRunnable != null) {
            AndroidUtilities.cancelRunOnUIThread(smsCountdownRunnable);
            smsCountdownRunnable = null;
        }
        smsCooldownSec = 0;
    }

    private void cancelOtpErrorClear() {
        if (otpClearAfterErrorRunnable != null) {
            AndroidUtilities.cancelRunOnUIThread(otpClearAfterErrorRunnable);
            otpClearAfterErrorRunnable = null;
        }
    }

    @Override
    public View createView(Context context) {
        actionBar.setAddToContainer(false);
        themedPrimaryTexts.clear();
        themedSubTexts.clear();
        themedMutedTexts.clear();
        themedBackArrows.clear();
        themedDividers.clear();
        initPalette();

        pagesContainer = new FrameLayout(context);
        pagesContainer.setBackgroundColor(colorBg);

        phonePage = buildPhonePage(context);
        otpPage = buildOtpPage(context);
        passwordPage = buildPasswordPage(context);
        twoFaPage = buildTwoFaPage(context);

        FrameLayout.LayoutParams fullLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        );
        pagesContainer.addView(phonePage, fullLp);
        pagesContainer.addView(otpPage, new FrameLayout.LayoutParams(fullLp));
        pagesContainer.addView(passwordPage, new FrameLayout.LayoutParams(fullLp));
        pagesContainer.addView(twoFaPage, new FrameLayout.LayoutParams(fullLp));

        phonePage.setVisibility(View.VISIBLE);
        otpPage.setVisibility(View.GONE);
        passwordPage.setVisibility(View.GONE);
        twoFaPage.setVisibility(View.GONE);
        currentPage = PAGE_PHONE;

        refreshVersionFooters();
        refreshInviteHint();
        refreshLoginPolicyUi();
        updateResendView();
        syncSystemBars();

        fragmentView = pagesContainer;
        return fragmentView;
    }

    private void initPalette() {
        darkTheme = Theme.isCurrentThemeDark();
        colorBg = Theme.getColor(Theme.key_windowBackgroundWhite);
        colorText = darkTheme ? 0xFFF9FAFB : 0xFF111827;
        colorSubText = darkTheme ? 0xFF9CA3AF : 0xFF6B7280;
        colorMutedText = darkTheme ? 0xFF6B7280 : 0xFF9CA3AF;
        colorInputBg = darkTheme ? 0xFF161A23 : 0xFFF9FAFB;
        colorBorderIdle = darkTheme ? 0xFF2B3242 : 0xFFE5E7EB;
        colorBorderFocus = darkTheme ? 0xFF3B82F6 : 0xFF111827;
        colorBorderError = 0xFFEF4444;
        colorDivider = darkTheme ? 0xFF2F3748 : 0xFFD1D5DB;
        colorPrimaryBtn = darkTheme ? 0xFF2563EB : 0xFF111827;
    }

    private void refreshThemeIfNeeded() {
        if (pagesContainer == null) {
            return;
        }
        boolean nowDark = Theme.isCurrentThemeDark();
        int nowBg = Theme.getColor(Theme.key_windowBackgroundWhite);
        if (nowDark != darkTheme || nowBg != colorBg) {
            applyThemeColors();
        }
    }

    private void applyThemeColors() {
        initPalette();
        if (pagesContainer != null) {
            pagesContainer.setBackgroundColor(colorBg);
        }
        if (phonePage != null) {
            phonePage.setBackgroundColor(colorBg);
        }
        if (otpPage != null) {
            otpPage.setBackgroundColor(colorBg);
        }
        if (passwordPage != null) {
            passwordPage.setBackgroundColor(colorBg);
        }
        if (twoFaPage != null) {
            twoFaPage.setBackgroundColor(colorBg);
        }
        for (int i = 0; i < themedPrimaryTexts.size(); i++) {
            TextView tv = themedPrimaryTexts.get(i);
            if (tv != null) {
                tv.setTextColor(colorText);
            }
        }
        for (int i = 0; i < themedSubTexts.size(); i++) {
            TextView tv = themedSubTexts.get(i);
            if (tv != null) {
                tv.setTextColor(colorSubText);
            }
        }
        for (int i = 0; i < themedMutedTexts.size(); i++) {
            TextView tv = themedMutedTexts.get(i);
            if (tv != null) {
                tv.setTextColor(colorMutedText);
            }
        }
        PorterDuffColorFilter arrowFilter = new PorterDuffColorFilter(colorText, PorterDuff.Mode.SRC_IN);
        for (int i = 0; i < themedBackArrows.size(); i++) {
            ImageView arrow = themedBackArrows.get(i);
            if (arrow != null) {
                arrow.setColorFilter(arrowFilter);
            }
        }
        for (int i = 0; i < themedDividers.size(); i++) {
            View div = themedDividers.get(i);
            if (div != null) {
                div.setBackgroundColor(colorDivider);
            }
        }
        if (phoneField != null) {
            phoneField.setTextColor(colorText);
            phoneField.setHintTextColor(colorMutedText);
        }
        if (phoneInputBox != null) {
            boolean phoneFocused = phoneField != null && phoneField.isFocused();
            boolean phoneErr = phoneErrorView != null && phoneErrorView.getVisibility() == View.VISIBLE;
            phoneInputBox.setBackground(makeInputBgDrawable(phoneFocused, phoneErr));
        }
        if (inviteField != null) {
            inviteField.setTextColor(colorText);
            inviteField.setHintTextColor(colorMutedText);
            inviteField.setBackground(makeInputBgDrawable(inviteField.isFocused(), false));
        }
        if (otpInviteField != null) {
            otpInviteField.setTextColor(colorText);
            otpInviteField.setHintTextColor(colorMutedText);
            otpInviteField.setBackground(makeInputBgDrawable(otpInviteField.isFocused(), false));
        }
        if (usernameField != null) {
            usernameField.setTextColor(colorText);
            usernameField.setHintTextColor(colorMutedText);
            usernameField.setBackground(makeInputBgDrawable(usernameField.isFocused(), false));
        }
        if (passwordField != null) {
            passwordField.setTextColor(colorText);
            passwordField.setHintTextColor(colorMutedText);
            passwordField.setBackground(makeInputBgDrawable(passwordField.isFocused(), false));
        }
        if (twoFaPasswordField != null) {
            twoFaPasswordField.setTextColor(colorText);
            twoFaPasswordField.setHintTextColor(colorMutedText);
        }
        if (twoFaInputBox != null) {
            boolean twoFaFocused = twoFaPasswordField != null && twoFaPasswordField.isFocused();
            boolean twoFaErr = twoFaErrorView != null && twoFaErrorView.getVisibility() == View.VISIBLE;
            twoFaInputBox.setBackground(makeInputBgDrawable(twoFaFocused, twoFaErr));
        }
        if (twoFaEyeBtn != null) {
            twoFaEyeBtn.setColorFilter(new PorterDuffColorFilter(twoFaPasswordVisible ? colorBorderFocus : colorSubText, PorterDuff.Mode.SRC_IN));
        }
        for (int i = 0; i < OTP_LENGTH; i++) {
            if (otpBoxes[i] != null) {
                otpBoxes[i].setTextColor(colorText);
            }
        }
        updateOtpBoxStyles();
        if (nextStepBtn != null) {
            nextStepBtn.setBackground(makePrimaryButtonBg());
        }
        if (otpInviteSubmitBtn != null) {
            otpInviteSubmitBtn.setBackground(makePrimaryButtonBg());
        }
        if (passwordSubmitBtn != null) {
            passwordSubmitBtn.setBackground(makePrimaryButtonBg());
        }
        if (twoFaSubmitContainer != null) {
            twoFaSubmitContainer.setBackground(makePrimaryButtonBg());
        }
        if (phoneErrorView != null) {
            phoneErrorView.setTextColor(colorBorderError);
        }
        if (passwordErrorView != null) {
            passwordErrorView.setTextColor(colorBorderError);
        }
        if (twoFaErrorView != null) {
            twoFaErrorView.setTextColor(colorBorderError);
        }
        if (otpErrorView != null) {
            otpErrorView.setTextColor(otpErrorIsStatus ? colorSubText : colorBorderError);
        }
        updateResendView();
        syncSystemBars();
    }

    private int getSafeTopPadding(int extraDp) {
        int statusBar = AndroidUtilities.statusBarHeight > 0 ? AndroidUtilities.statusBarHeight : AndroidUtilities.dp(24);
        return statusBar + AndroidUtilities.dp(extraDp);
    }

    private GradientDrawable makeInputBgDrawable(boolean focused, boolean error) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(colorInputBg);
        gd.setCornerRadius(AndroidUtilities.dp(14));
        int strokeColor = error ? colorBorderError : (focused ? colorBorderFocus : colorBorderIdle);
        int strokeWidth = AndroidUtilities.dp(focused || error ? 1.5f : 1.1f);
        gd.setStroke(strokeWidth, strokeColor);
        return gd;
    }

    private GradientDrawable makeOtpBoxDrawable(boolean focused, boolean filled, boolean error) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(focused ? colorBg : colorInputBg);
        gd.setCornerRadius(AndroidUtilities.dp(12));
        int strokeColor;
        float strokeDp;
        if (error) {
            strokeColor = colorBorderError;
            strokeDp = 1.6f;
        } else if (focused) {
            strokeColor = colorBorderFocus;
            strokeDp = 1.8f;
        } else if (filled) {
            strokeColor = darkTheme ? 0xFF4B5563 : 0xFF9CA3AF;
            strokeDp = 1.3f;
        } else {
            strokeColor = colorBorderIdle;
            strokeDp = 1.1f;
        }
        gd.setStroke(AndroidUtilities.dp(strokeDp), strokeColor);
        return gd;
    }

    private GradientDrawable makePrimaryButtonBg() {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(colorPrimaryBtn);
        gd.setCornerRadius(AndroidUtilities.dp(14));
        return gd;
    }

    private LinearLayout makeBackBar(Context context, String label, View.OnClickListener onClick) {
        LinearLayout bar = new LinearLayout(context);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);

        LinearLayout touchRow = new LinearLayout(context);
        touchRow.setOrientation(LinearLayout.HORIZONTAL);
        touchRow.setGravity(Gravity.CENTER_VERTICAL);
        touchRow.setContentDescription("返回");
        touchRow.setMinimumWidth(AndroidUtilities.dp(48));
        touchRow.setMinimumHeight(AndroidUtilities.dp(48));
        touchRow.setPadding(AndroidUtilities.dp(4), AndroidUtilities.dp(10), AndroidUtilities.dp(16), AndroidUtilities.dp(10));
        touchRow.setOnClickListener(onClick);

        ImageView arrow = new ImageView(context);
        arrow.setImageResource(R.drawable.ic_ab_back);
        arrow.setColorFilter(new PorterDuffColorFilter(colorText, PorterDuff.Mode.SRC_IN));
        arrow.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        themedBackArrows.add(arrow);
        touchRow.addView(arrow, new LinearLayout.LayoutParams(AndroidUtilities.dp(24), AndroidUtilities.dp(24)));

        if (!TextUtils.isEmpty(label)) {
            TextView tv = new TextView(context);
            tv.setText(label);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
            tv.setTextColor(colorText);
            themedPrimaryTexts.add(tv);
            LinearLayout.LayoutParams tvLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            tvLp.leftMargin = AndroidUtilities.dp(4);
            touchRow.addView(tv, tvLp);
        }

        bar.addView(touchRow, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, AndroidUtilities.dp(48)));
        return bar;
    }

    private TextView makeVersionFooter(Context context) {
        TextView tv = new TextView(context);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        tv.setTextColor(colorMutedText);
        themedMutedTexts.add(tv);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(AndroidUtilities.dp(12), AndroidUtilities.dp(16), AndroidUtilities.dp(12), AndroidUtilities.dp(8));
        tv.setOnClickListener(v -> onVersionFooterTapped());
        return tv;
    }

    // ── Animated Login Logo Helper (Cloud .tgs Hot-Swap + Built-in Lottie + Static Fallback) ──

    private RLottieDrawable createLoginLogoDrawable(int sizePx) {
        File cachedCloudLogo = FdbConfig.getCachedLoginLogoFile();
        if (cachedCloudLogo != null) {
            boolean corrupted = false;
            try {
                RLottieDrawable cloudDrawable = new RLottieDrawable(
                        cachedCloudLogo,
                        null,
                        sizePx,
                        sizePx,
                        null,
                        false,
                        null,
                        0,
                        false
                );
                if (cloudDrawable.getFramesCount() > 0) {
                    cloudDrawable.setAutoRepeat(1);
                    cloudDrawable.setAllowDecodeSingleFrame(true);
                    return cloudDrawable;
                }
                cloudDrawable.recycle(true);
                corrupted = true;
            } catch (Throwable e) {
                FileLog.e(e);
                corrupted = true;
            }
            if (corrupted) {
                FdbConfig.invalidateCachedLoginLogoFile();
            }
        }
        try {
            RLottieDrawable builtIn = new RLottieDrawable(
                    R.raw.fdb_logo_anim,
                    sizePx,
                    sizePx,
                    true,
                    null
            );
            if (builtIn.getFramesCount() > 0) {
                builtIn.setAutoRepeat(1);
                builtIn.setAllowDecodeSingleFrame(true);
                return builtIn;
            }
            builtIn.recycle(true);
        } catch (Throwable e) {
            FileLog.e(e);
        }
        return null;
    }

    private void bindLoginLogo(RLottieImageView view, RLottieDrawable drawable, boolean autoPlay) {
        view.setScaleType(ImageView.ScaleType.FIT_CENTER);
        view.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        if (drawable != null) {
            view.setAutoRepeat(true);
            view.setAnimation(drawable);
            if (autoPlay) {
                view.playAnimation();
            }
        } else {
            view.setImageResource(R.drawable.fdb_logo);
        }
    }

    private void updateOtpLottieAnimation(boolean viaApp) {
        if (otpLottieView == null) {
            return;
        }
        if (otpLottieDrawable != null && otpLottieIsLaptop == viaApp) {
            return;
        }
        otpLottieView.stopAnimation();
        otpLottieView.clearAnimationDrawable();
        if (otpLottieDrawable != null) {
            otpLottieDrawable.recycle(true);
            otpLottieDrawable = null;
        }
        otpLottieIsLaptop = viaApp;
        int sizePx = AndroidUtilities.dp(92);
        try {
            if (viaApp) {
                RLottieDrawable laptop = new RLottieDrawable(R.raw.code_laptop, sizePx, sizePx, true, null);
                if (laptop.getFramesCount() > 0) {
                    laptop.setAutoRepeat(1);
                    laptop.setAllowDecodeSingleFrame(true);
                    otpLottieDrawable = laptop;
                } else {
                    laptop.recycle(true);
                }
            }
            if (otpLottieDrawable == null) {
                otpLottieDrawable = createLoginLogoDrawable(sizePx);
            }
        } catch (Throwable e) {
            FileLog.e(e);
            otpLottieDrawable = null;
        }
        bindLoginLogo(otpLottieView, otpLottieDrawable, currentPage == PAGE_OTP);
    }

    // ── Page 0: Minimalist +86 Phone Entry ───────────────────────────────────

    private ScrollView buildPhonePage(Context context) {
        ScrollView scroll = new ScrollView(context);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setBackgroundColor(colorBg);

        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        int sidePad = AndroidUtilities.dp(28);
        root.setPadding(sidePad, getSafeTopPadding(newAccount ? 8 : 48), sidePad, AndroidUtilities.dp(20));
        scroll.addView(root, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        if (newAccount) {
            LinearLayout topBar = makeBackBar(context, "取消", v -> {
                cancelAuthRequest();
                cancelTwoFaRequest();
                cancelSmsRequest();
                stopSmsCountdown();
                AndroidUtilities.hideKeyboard(fragmentView);
                finishFragment();
            });
            LinearLayout.LayoutParams topLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            topLp.bottomMargin = AndroidUtilities.dp(16);
            root.addView(topBar, topLp);
        }

        // Centered animated 3D black paper plane logo (Style 3: Soar Flyby + cloud hot-swap)
        int phoneLogoSize = AndroidUtilities.dp(84);
        phoneLogoView = new RLottieImageView(context);
        phoneLogoDrawable = createLoginLogoDrawable(phoneLogoSize);
        bindLoginLogo(phoneLogoView, phoneLogoDrawable, FdbPrivacyConsentDialog.hasConsented());
        LinearLayout.LayoutParams logoLp = new LinearLayout.LayoutParams(phoneLogoSize, phoneLogoSize);
        root.addView(phoneLogoView, logoLp);

        TextView title = new TextView(context);
        title.setText(newAccount ? "添加发电报账号" : "发电报");
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 26);
        title.setTextColor(colorText);
        themedPrimaryTexts.add(title);
        title.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        titleLp.topMargin = AndroidUtilities.dp(16);
        root.addView(title, titleLp);

        phoneSubtitleView = new TextView(context);
        phoneSubtitleView.setText("安全加密即时通讯");
        phoneSubtitleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        phoneSubtitleView.setTextColor(colorSubText);
        themedSubTexts.add(phoneSubtitleView);
        phoneSubtitleView.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = AndroidUtilities.dp(6);
        subLp.bottomMargin = AndroidUtilities.dp(34);
        root.addView(phoneSubtitleView, subLp);

        // Clean +86 fixed prefix + phone input row
        phoneInputBox = new LinearLayout(context);
        phoneInputBox.setOrientation(LinearLayout.HORIZONTAL);
        phoneInputBox.setGravity(Gravity.CENTER_VERTICAL);
        phoneInputBox.setBackground(makeInputBgDrawable(false, false));
        phoneInputBox.setPadding(AndroidUtilities.dp(16), 0, AndroidUtilities.dp(14), 0);

        TextView prefixView = new TextView(context);
        prefixView.setText("+86");
        prefixView.setTypeface(Typeface.DEFAULT_BOLD);
        prefixView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16.5f);
        prefixView.setTextColor(colorText);
        themedPrimaryTexts.add(prefixView);
        phoneInputBox.addView(prefixView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        View divider = new View(context);
        divider.setBackgroundColor(colorDivider);
        themedDividers.add(divider);
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(AndroidUtilities.dp(1), AndroidUtilities.dp(20));
        divLp.leftMargin = AndroidUtilities.dp(12);
        divLp.rightMargin = AndroidUtilities.dp(12);
        phoneInputBox.addView(divider, divLp);

        phoneField = new EditText(context);
        phoneField.setHint("请输入手机号");
        phoneField.setInputType(InputType.TYPE_CLASS_PHONE);
        phoneField.setSingleLine(true);
        phoneField.setBackground(null);
        phoneField.setTextColor(colorText);
        phoneField.setHintTextColor(colorMutedText);
        phoneField.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16.5f);
        phoneField.setFilters(new InputFilter[]{new InputFilter.LengthFilter(20)});
        phoneField.setImeOptions(EditorInfo.IME_ACTION_NEXT);
        phoneField.setPadding(0, AndroidUtilities.dp(12), 0, AndroidUtilities.dp(12));
        phoneField.setOnFocusChangeListener((v, hasFocus) -> phoneInputBox.setBackground(makeInputBgDrawable(hasFocus, false)));
        phoneField.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {}

            @Override
            public void afterTextChanged(Editable s) {
                if (phoneFormatting) return;
                String raw = s.toString();
                String sanitized = sanitizePhoneInput(raw);
                if (!raw.equals(sanitized)) {
                    phoneFormatting = true;
                    s.replace(0, s.length(), sanitized);
                    phoneFormatting = false;
                }
                showPhoneError(null);
            }
        });
        phoneInputBox.addView(phoneField, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        LinearLayout.LayoutParams phoneBoxLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, AndroidUtilities.dp(54));
        root.addView(phoneInputBox, phoneBoxLp);

        // Minimalist optional invite code input
        inviteField = new EditText(context);
        inviteField.setHint("邀请码（选填）");
        inviteField.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        inviteField.setSingleLine(true);
        inviteField.setTextColor(colorText);
        inviteField.setHintTextColor(colorMutedText);
        inviteField.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f);
        inviteField.setFilters(new InputFilter[]{new InputFilter.LengthFilter(16)});
        inviteField.setImeOptions(EditorInfo.IME_ACTION_DONE);
        inviteField.setPadding(AndroidUtilities.dp(16), AndroidUtilities.dp(12), AndroidUtilities.dp(16), AndroidUtilities.dp(12));
        inviteField.setBackground(makeInputBgDrawable(false, false));
        inviteField.setOnFocusChangeListener((v, hasFocus) -> inviteField.setBackground(makeInputBgDrawable(hasFocus, false)));
        inviteField.setOnEditorActionListener((v, actionId, event) -> {
            boolean isEnter = event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER && event.getAction() == KeyEvent.ACTION_DOWN;
            if (actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_NEXT || isEnter) {
                onPhoneNextPressed();
                return true;
            }
            return false;
        });
        LinearLayout.LayoutParams invLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, AndroidUtilities.dp(52));
        invLp.topMargin = AndroidUtilities.dp(12);
        root.addView(inviteField, invLp);

        phoneErrorView = new TextView(context);
        phoneErrorView.setTextColor(colorBorderError);
        phoneErrorView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        phoneErrorView.setGravity(Gravity.START);
        phoneErrorView.setVisibility(View.GONE);
        LinearLayout.LayoutParams pErrLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pErrLp.topMargin = AndroidUtilities.dp(10);
        root.addView(phoneErrorView, pErrLp);

        // Prominent obsidian-black Next button
        nextStepBtn = new TextView(context);
        nextStepBtn.setText("下一步");
        nextStepBtn.setGravity(Gravity.CENTER);
        nextStepBtn.setTextColor(Color.WHITE);
        nextStepBtn.setTypeface(Typeface.DEFAULT_BOLD);
        nextStepBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        nextStepBtn.setBackground(makePrimaryButtonBg());
        nextStepBtn.setOnClickListener(v -> onPhoneNextPressed());
        LinearLayout.LayoutParams nextLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, AndroidUtilities.dp(52));
        nextLp.topMargin = AndroidUtilities.dp(20);
        root.addView(nextStepBtn, nextLp);

        // Subtle quiet gray link to account/password login
        switchToPasswordBtn = new TextView(context);
        switchToPasswordBtn.setText("使用账号密码登录");
        switchToPasswordBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        switchToPasswordBtn.setTextColor(colorSubText);
        themedSubTexts.add(switchToPasswordBtn);
        switchToPasswordBtn.setGravity(Gravity.CENTER);
        switchToPasswordBtn.setPadding(AndroidUtilities.dp(16), AndroidUtilities.dp(14), AndroidUtilities.dp(16), AndroidUtilities.dp(14));
        switchToPasswordBtn.setOnClickListener(v -> {
            cancelSmsRequest();
            setPhoneBusy(false);
            showPhoneError(null);
            showPasswordError(null);
            navigateToPage(PAGE_PASSWORD, true);
        });
        LinearLayout.LayoutParams swLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        swLp.topMargin = AndroidUtilities.dp(14);
        root.addView(switchToPasswordBtn, swLp);

        // Flexible spacer pushes quiet version footer to bottom
        View spacer = new View(context);
        root.addView(spacer, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        phoneVersionFooter = makeVersionFooter(context);
        root.addView(phoneVersionFooter, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        return scroll;
    }

    // ── Page 1: Step 2 Animated 6-Box OTP Verification ───────────────────────

    private ScrollView buildOtpPage(Context context) {
        ScrollView scroll = new ScrollView(context);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setBackgroundColor(colorBg);

        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        int sidePad = AndroidUtilities.dp(24);
        root.setPadding(sidePad, getSafeTopPadding(8), sidePad, AndroidUtilities.dp(24));
        scroll.addView(root, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Clean top-left back button
        LinearLayout topBar = makeBackBar(context, null, v -> navigateBackFromOtp());
        root.addView(topBar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Branded animated Lottie header (R.raw.fdb_logo_anim for SMS, R.raw.code_laptop when sent via app)
        otpLottieView = new RLottieImageView(context);
        otpLottieView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        otpLottieView.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        updateOtpLottieAnimation(false);
        LinearLayout.LayoutParams animLp = new LinearLayout.LayoutParams(AndroidUtilities.dp(92), AndroidUtilities.dp(92));
        animLp.topMargin = AndroidUtilities.dp(20);
        root.addView(otpLottieView, animLp);

        TextView otpTitle = new TextView(context);
        otpTitle.setText("输入验证码");
        otpTitle.setTypeface(Typeface.DEFAULT_BOLD);
        otpTitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 24);
        otpTitle.setTextColor(colorText);
        themedPrimaryTexts.add(otpTitle);
        otpTitle.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        titleLp.topMargin = AndroidUtilities.dp(16);
        root.addView(otpTitle, titleLp);

        otpSubtitleView = new TextView(context);
        otpSubtitleView.setText("验证码已发送至 +86 138 **** 8000");
        otpSubtitleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        otpSubtitleView.setTextColor(colorSubText);
        themedSubTexts.add(otpSubtitleView);
        otpSubtitleView.setGravity(Gravity.CENTER);
        otpSubtitleView.setLineSpacing(AndroidUtilities.dp(3), 1.0f);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = AndroidUtilities.dp(8);
        subLp.bottomMargin = AndroidUtilities.dp(32);
        root.addView(otpSubtitleView, subLp);

        // 6 individual rounded OTP digit boxes (equal-weight responsive width prevents clipping on 320dp/360dp screens)
        otpBoxesRow = new LinearLayout(context);
        otpBoxesRow.setOrientation(LinearLayout.HORIZONTAL);
        otpBoxesRow.setGravity(Gravity.CENTER);
        otpBoxesRow.setWeightSum(OTP_LENGTH);

        int boxHeight = AndroidUtilities.dp(52);
        int boxGap = AndroidUtilities.dp(6);
        for (int i = 0; i < OTP_LENGTH; i++) {
            final int idx = i;
            OtpDigitEditText box = new OtpDigitEditText(context);
            box.setGravity(Gravity.CENTER);
            box.setSingleLine(true);
            box.setMaxLines(1);
            box.setInputType(InputType.TYPE_CLASS_NUMBER);
            box.setTypeface(Typeface.DEFAULT_BOLD);
            box.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 22);
            box.setTextColor(colorText);
            box.setPadding(0, 0, 0, 0);
            box.setCursorVisible(true);
            box.setContentDescription("验证码第" + (i + 1) + "位");
            box.setImeOptions((i == OTP_LENGTH - 1 ? EditorInfo.IME_ACTION_DONE : EditorInfo.IME_ACTION_NEXT) | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
            box.setBackground(makeOtpBoxDrawable(false, false, false));

            box.setOnEmptyBackspace(() -> handleOtpEmptyBackspace(idx));
            box.setOnKeyListener((v, keyCode, event) -> {
                if (keyCode == KeyEvent.KEYCODE_DEL && event.getAction() == KeyEvent.ACTION_DOWN) {
                    if (box.length() == 0 && idx > 0) {
                        handleOtpEmptyBackspace(idx);
                        return true;
                    }
                }
                return false;
            });
            box.setOnFocusChangeListener((v, hasFocus) -> {
                if (hasFocus && box.length() > 0) {
                    box.setSelection(box.length());
                }
                updateOtpBoxStyles();
            });
            box.addTextChangedListener(new TextWatcher() {
                @Override
                public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

                @Override
                public void onTextChanged(CharSequence s, int start, int before, int count) {}

                @Override
                public void afterTextChanged(Editable s) {
                    if (otpUpdatingText) return;
                    cancelOtpErrorClear();
                    if (otpHasError) {
                        otpHasError = false;
                        showOtpError(null);
                    }
                    String digits = s.toString().replaceAll("[^0-9]", "");
                    if (digits.isEmpty()) {
                        if (s.length() > 0) {
                            otpUpdatingText = true;
                            s.clear();
                            otpUpdatingText = false;
                        }
                        updateOtpBoxStyles();
                        return;
                    }
                    if (digits.length() >= OTP_LENGTH) {
                        fillOtpDigits(digits.substring(0, OTP_LENGTH), 0);
                        return;
                    }
                    if (digits.length() > 1) {
                        if (idx == OTP_LENGTH - 1) {
                            String lastChar = digits.substring(digits.length() - 1);
                            otpUpdatingText = true;
                            s.replace(0, s.length(), lastChar);
                            otpUpdatingText = false;
                            box.setSelection(1);
                            updateOtpBoxStyles();
                            checkOtpAutoSubmit();
                        } else {
                            fillOtpDigits(digits, idx);
                        }
                        return;
                    }
                    // Single digit entered
                    if (!s.toString().equals(digits)) {
                        otpUpdatingText = true;
                        s.replace(0, s.length(), digits);
                        otpUpdatingText = false;
                    }
                    box.setSelection(1);
                    updateOtpBoxStyles();
                    if (idx < OTP_LENGTH - 1) {
                        otpBoxes[idx + 1].requestFocus();
                    }
                    checkOtpAutoSubmit();
                }
            });
            box.setOnEditorActionListener((v, actionId, event) -> {
                if (actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_ACTION_GO) {
                    checkOtpAutoSubmit();
                    return true;
                }
                return false;
            });

            otpBoxes[i] = box;
            LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(0, boxHeight, 1f);
            if (i < OTP_LENGTH - 1) {
                bLp.rightMargin = boxGap;
            }
            otpBoxesRow.addView(box, bLp);
        }
        root.addView(otpBoxesRow, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        otpErrorView = new TextView(context);
        otpErrorView.setTextColor(colorBorderError);
        otpErrorView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        otpErrorView.setGravity(Gravity.CENTER);
        otpErrorView.setVisibility(View.GONE);
        LinearLayout.LayoutParams oErrLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        oErrLp.topMargin = AndroidUtilities.dp(18);
        root.addView(otpErrorView, oErrLp);

        // Inline invite-code recovery container shown on INVITE_REQUIRED / INVITE_HASH_INVALID without forcing SMS resend wait
        otpInviteContainer = new LinearLayout(context);
        otpInviteContainer.setOrientation(LinearLayout.VERTICAL);
        otpInviteContainer.setVisibility(View.GONE);
        LinearLayout.LayoutParams invContLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        invContLp.topMargin = AndroidUtilities.dp(16);
        root.addView(otpInviteContainer, invContLp);

        otpInviteField = new EditText(context);
        otpInviteField.setHint("请输入管理员提供的邀请码");
        otpInviteField.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        otpInviteField.setSingleLine(true);
        otpInviteField.setTextColor(colorText);
        otpInviteField.setHintTextColor(colorMutedText);
        otpInviteField.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f);
        otpInviteField.setFilters(new InputFilter[]{new InputFilter.LengthFilter(16)});
        otpInviteField.setImeOptions(EditorInfo.IME_ACTION_DONE);
        otpInviteField.setPadding(AndroidUtilities.dp(16), AndroidUtilities.dp(12), AndroidUtilities.dp(16), AndroidUtilities.dp(12));
        otpInviteField.setBackground(makeInputBgDrawable(false, false));
        otpInviteField.setOnFocusChangeListener((v, hasFocus) -> otpInviteField.setBackground(makeInputBgDrawable(hasFocus, false)));
        otpInviteField.setOnEditorActionListener((v, actionId, event) -> {
            boolean isEnter = event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER && event.getAction() == KeyEvent.ACTION_DOWN;
            if (actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_ACTION_GO || isEnter) {
                onOtpInviteSubmitPressed();
                return true;
            }
            return false;
        });
        otpInviteContainer.addView(otpInviteField, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, AndroidUtilities.dp(50)));

        otpInviteSubmitBtn = new TextView(context);
        otpInviteSubmitBtn.setText("确认邀请码并登录");
        otpInviteSubmitBtn.setGravity(Gravity.CENTER);
        otpInviteSubmitBtn.setTextColor(Color.WHITE);
        otpInviteSubmitBtn.setTypeface(Typeface.DEFAULT_BOLD);
        otpInviteSubmitBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f);
        otpInviteSubmitBtn.setBackground(makePrimaryButtonBg());
        otpInviteSubmitBtn.setOnClickListener(v -> onOtpInviteSubmitPressed());
        LinearLayout.LayoutParams invBtnLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, AndroidUtilities.dp(48));
        invBtnLp.topMargin = AndroidUtilities.dp(12);
        otpInviteContainer.addView(otpInviteSubmitBtn, invBtnLp);

        resendOtpBtn = new TextView(context);
        resendOtpBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
        resendOtpBtn.setGravity(Gravity.CENTER);
        resendOtpBtn.setPadding(AndroidUtilities.dp(18), AndroidUtilities.dp(12), AndroidUtilities.dp(18), AndroidUtilities.dp(12));
        resendOtpBtn.setOnClickListener(v -> onResendOtpPressed());
        LinearLayout.LayoutParams resendLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        resendLp.topMargin = AndroidUtilities.dp(24);
        root.addView(resendOtpBtn, resendLp);

        fallbackSmsBtn = new TextView(context);
        fallbackSmsBtn.setText("未收到？改用手机短信接收验证码");
        fallbackSmsBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
        fallbackSmsBtn.setTypeface(Typeface.DEFAULT_BOLD);
        fallbackSmsBtn.setTextColor(colorPrimaryBtn);
        fallbackSmsBtn.setGravity(Gravity.CENTER);
        fallbackSmsBtn.setPadding(AndroidUtilities.dp(18), AndroidUtilities.dp(10), AndroidUtilities.dp(18), AndroidUtilities.dp(10));
        fallbackSmsBtn.setVisibility(View.GONE);
        fallbackSmsBtn.setOnClickListener(v -> onFallbackToSmsPressed());
        LinearLayout.LayoutParams fbLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        fbLp.topMargin = AndroidUtilities.dp(4);
        root.addView(fallbackSmsBtn, fbLp);

        otpSwitchToPasswordBtn = new TextView(context);
        otpSwitchToPasswordBtn.setText("改用密码登录");
        otpSwitchToPasswordBtn.setContentDescription("改用密码登录");
        otpSwitchToPasswordBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f);
        otpSwitchToPasswordBtn.setTextColor(colorSubText);
        themedSubTexts.add(otpSwitchToPasswordBtn);
        otpSwitchToPasswordBtn.setGravity(Gravity.CENTER);
        otpSwitchToPasswordBtn.setPadding(AndroidUtilities.dp(18), AndroidUtilities.dp(12), AndroidUtilities.dp(18), AndroidUtilities.dp(12));
        otpSwitchToPasswordBtn.setOnClickListener(v -> {
            cancelAuthRequest();
            cancelTwoFaRequest();
            cancelOtpErrorClear();
            setOtpSubmitting(false);
            showOtpError(null);
            showPasswordError(null);
            AndroidUtilities.hideKeyboard(fragmentView);
            navigateToPage(PAGE_PASSWORD, true);
        });
        LinearLayout.LayoutParams otpPwLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        otpPwLp.topMargin = AndroidUtilities.dp(8);
        root.addView(otpSwitchToPasswordBtn, otpPwLp);

        return scroll;
    }

    // ── Page 2: Minimal Account & Password Login ─────────────────────────────

    private ScrollView buildPasswordPage(Context context) {
        ScrollView scroll = new ScrollView(context);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setBackgroundColor(colorBg);

        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        int sidePad = AndroidUtilities.dp(28);
        root.setPadding(sidePad, getSafeTopPadding(8), sidePad, AndroidUtilities.dp(20));
        scroll.addView(root, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        passwordBackBar = makeBackBar(context, null, v -> {
            cancelAuthRequest();
            cancelTwoFaRequest();
            setPasswordBusy(false);
            navigateToPage(PAGE_PHONE, false);
        });
        root.addView(passwordBackBar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        int passLogoSize = AndroidUtilities.dp(72);
        passwordLogoView = new RLottieImageView(context);
        passwordLogoDrawable = createLoginLogoDrawable(passLogoSize);
        bindLoginLogo(passwordLogoView, passwordLogoDrawable, false);
        LinearLayout.LayoutParams logoLp = new LinearLayout.LayoutParams(passLogoSize, passLogoSize);
        logoLp.topMargin = AndroidUtilities.dp(18);
        root.addView(passwordLogoView, logoLp);

        TextView title = new TextView(context);
        title.setText("账号密码登录");
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 24);
        title.setTextColor(colorText);
        themedPrimaryTexts.add(title);
        title.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        titleLp.topMargin = AndroidUtilities.dp(14);
        root.addView(title, titleLp);

        TextView subtitle = new TextView(context);
        subtitle.setText("使用已有账号和密码登录");
        subtitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        subtitle.setTextColor(colorSubText);
        themedSubTexts.add(subtitle);
        subtitle.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = AndroidUtilities.dp(6);
        subLp.bottomMargin = AndroidUtilities.dp(30);
        root.addView(subtitle, subLp);

        usernameField = makeMinimalInput(context, "账号 / 用户名 / 手机号", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        usernameField.setImeOptions(EditorInfo.IME_ACTION_NEXT);
        LinearLayout.LayoutParams userLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, AndroidUtilities.dp(52));
        root.addView(usernameField, userLp);

        passwordField = makeMinimalInput(context, "密码", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        passwordField.setImeOptions(EditorInfo.IME_ACTION_DONE);
        passwordField.setOnEditorActionListener((v, actionId, event) -> {
            boolean isEnter = event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER && event.getAction() == KeyEvent.ACTION_DOWN;
            if (actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_SEND || isEnter) {
                onPasswordLoginPressed();
                return true;
            }
            return false;
        });
        LinearLayout.LayoutParams passLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, AndroidUtilities.dp(52));
        passLp.topMargin = AndroidUtilities.dp(12);
        root.addView(passwordField, passLp);

        passwordErrorView = new TextView(context);
        passwordErrorView.setTextColor(colorBorderError);
        passwordErrorView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        passwordErrorView.setVisibility(View.GONE);
        LinearLayout.LayoutParams errLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        errLp.topMargin = AndroidUtilities.dp(10);
        root.addView(passwordErrorView, errLp);

        passwordSubmitBtn = new TextView(context);
        passwordSubmitBtn.setText("登录");
        passwordSubmitBtn.setGravity(Gravity.CENTER);
        passwordSubmitBtn.setTextColor(Color.WHITE);
        passwordSubmitBtn.setTypeface(Typeface.DEFAULT_BOLD);
        passwordSubmitBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        passwordSubmitBtn.setBackground(makePrimaryButtonBg());
        passwordSubmitBtn.setOnClickListener(v -> onPasswordLoginPressed());
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, AndroidUtilities.dp(52));
        btnLp.topMargin = AndroidUtilities.dp(20);
        root.addView(passwordSubmitBtn, btnLp);

        backToPhoneLink = new TextView(context);
        backToPhoneLink.setText("返回手机号验证码登录");
        backToPhoneLink.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        backToPhoneLink.setTextColor(colorSubText);
        themedSubTexts.add(backToPhoneLink);
        backToPhoneLink.setGravity(Gravity.CENTER);
        backToPhoneLink.setPadding(AndroidUtilities.dp(16), AndroidUtilities.dp(14), AndroidUtilities.dp(16), AndroidUtilities.dp(14));
        backToPhoneLink.setOnClickListener(v -> {
            cancelAuthRequest();
            cancelTwoFaRequest();
            setPasswordBusy(false);
            navigateToPage(PAGE_PHONE, false);
        });
        LinearLayout.LayoutParams linkLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        linkLp.topMargin = AndroidUtilities.dp(14);
        root.addView(backToPhoneLink, linkLp);

        View spacer = new View(context);
        root.addView(spacer, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        passwordVersionFooter = makeVersionFooter(context);
        root.addView(passwordVersionFooter, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        return scroll;
    }

    // ── Page 3: Two-Step Verification (2FA Cloud Password SRP) ──────────────

    private ScrollView buildTwoFaPage(Context context) {
        ScrollView scroll = new ScrollView(context);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setBackgroundColor(colorBg);

        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        int sidePad = AndroidUtilities.dp(28);
        root.setPadding(sidePad, getSafeTopPadding(8), sidePad, AndroidUtilities.dp(20));
        scroll.addView(root, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout topBar = makeBackBar(context, null, v -> navigateBackFromTwoFa());
        root.addView(topBar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        int logoSize = AndroidUtilities.dp(80);
        twoFaLogoView = new RLottieImageView(context);
        try {
            RLottieDrawable lockAnim = new RLottieDrawable(R.raw.tsv_setup_intro, logoSize, logoSize, true, null);
            if (lockAnim.getFramesCount() > 0) {
                lockAnim.setAutoRepeat(1);
                lockAnim.setAllowDecodeSingleFrame(true);
                twoFaLogoDrawable = lockAnim;
            } else {
                lockAnim.recycle(true);
            }
        } catch (Throwable e) {
            FileLog.e(e);
            twoFaLogoDrawable = null;
        }
        if (twoFaLogoDrawable == null) {
            twoFaLogoDrawable = createLoginLogoDrawable(logoSize);
        }
        bindLoginLogo(twoFaLogoView, twoFaLogoDrawable, false);
        LinearLayout.LayoutParams logoLp = new LinearLayout.LayoutParams(logoSize, logoSize);
        logoLp.topMargin = AndroidUtilities.dp(18);
        root.addView(twoFaLogoView, logoLp);

        TextView title = new TextView(context);
        title.setText("两步验证");
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 24);
        title.setTextColor(colorText);
        themedPrimaryTexts.add(title);
        title.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        titleLp.topMargin = AndroidUtilities.dp(14);
        root.addView(title, titleLp);

        TextView subtitle = new TextView(context);
        subtitle.setText("当前账号已开启两步验证，请输入云密码以完成登录");
        subtitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        subtitle.setTextColor(colorSubText);
        themedSubTexts.add(subtitle);
        subtitle.setGravity(Gravity.CENTER);
        subtitle.setLineSpacing(AndroidUtilities.dp(3), 1.0f);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = AndroidUtilities.dp(6);
        subLp.bottomMargin = AndroidUtilities.dp(14);
        root.addView(subtitle, subLp);

        twoFaHintView = new TextView(context);
        twoFaHintView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f);
        twoFaHintView.setTextColor(colorSubText);
        themedSubTexts.add(twoFaHintView);
        twoFaHintView.setGravity(Gravity.CENTER);
        twoFaHintView.setVisibility(View.GONE);
        LinearLayout.LayoutParams hintLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hintLp.bottomMargin = AndroidUtilities.dp(18);
        root.addView(twoFaHintView, hintLp);

        twoFaInputBox = new LinearLayout(context);
        twoFaInputBox.setOrientation(LinearLayout.HORIZONTAL);
        twoFaInputBox.setGravity(Gravity.CENTER_VERTICAL);
        twoFaInputBox.setBackground(makeInputBgDrawable(false, false));
        twoFaInputBox.setPadding(AndroidUtilities.dp(16), 0, AndroidUtilities.dp(6), 0);

        twoFaPasswordField = new EditText(context);
        twoFaPasswordField.setHint("请输入两步验证密码");
        twoFaPasswordField.setSingleLine(true);
        twoFaPasswordField.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        twoFaPasswordField.setTransformationMethod(PasswordTransformationMethod.getInstance());
        twoFaPasswordField.setBackground(null);
        twoFaPasswordField.setTextColor(colorText);
        twoFaPasswordField.setHintTextColor(colorMutedText);
        twoFaPasswordField.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f);
        twoFaPasswordField.setImeOptions(EditorInfo.IME_ACTION_DONE);
        twoFaPasswordField.setPadding(0, AndroidUtilities.dp(12), AndroidUtilities.dp(8), AndroidUtilities.dp(12));
        twoFaPasswordField.setOnFocusChangeListener((v, hasFocus) -> {
            boolean hasErr = twoFaErrorView != null && twoFaErrorView.getVisibility() == View.VISIBLE;
            twoFaInputBox.setBackground(makeInputBgDrawable(hasFocus, hasErr));
        });
        twoFaPasswordField.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {}

            @Override
            public void afterTextChanged(Editable s) {
                if (twoFaErrorView != null && twoFaErrorView.getVisibility() == View.VISIBLE) {
                    showTwoFaError(null);
                    twoFaInputBox.setBackground(makeInputBgDrawable(twoFaPasswordField.isFocused(), false));
                }
            }
        });
        twoFaPasswordField.setOnEditorActionListener((v, actionId, event) -> {
            boolean isEnter = event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER && event.getAction() == KeyEvent.ACTION_DOWN;
            if (actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_SEND || isEnter) {
                onTwoFaSubmitPressed();
                return true;
            }
            return false;
        });
        twoFaInputBox.addView(twoFaPasswordField, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        twoFaEyeBtn = new ImageView(context);
        twoFaEyeBtn.setImageResource(R.drawable.msg_stories_views);
        twoFaEyeBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        twoFaEyeBtn.setPadding(AndroidUtilities.dp(8), AndroidUtilities.dp(8), AndroidUtilities.dp(8), AndroidUtilities.dp(8));
        twoFaEyeBtn.setColorFilter(new PorterDuffColorFilter(colorSubText, PorterDuff.Mode.SRC_IN));
        twoFaEyeBtn.setContentDescription("显示密码");
        twoFaEyeBtn.setOnClickListener(v -> toggleTwoFaPasswordVisibility());
        twoFaInputBox.addView(twoFaEyeBtn, new LinearLayout.LayoutParams(AndroidUtilities.dp(40), AndroidUtilities.dp(40)));

        LinearLayout.LayoutParams inputLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, AndroidUtilities.dp(52));
        inputLp.topMargin = AndroidUtilities.dp(12);
        root.addView(twoFaInputBox, inputLp);

        twoFaErrorView = new TextView(context);
        twoFaErrorView.setTextColor(colorBorderError);
        twoFaErrorView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        twoFaErrorView.setVisibility(View.GONE);
        LinearLayout.LayoutParams errLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        errLp.topMargin = AndroidUtilities.dp(10);
        root.addView(twoFaErrorView, errLp);

        twoFaSubmitContainer = new FrameLayout(context);
        twoFaSubmitContainer.setBackground(makePrimaryButtonBg());
        twoFaSubmitContainer.setClickable(true);
        twoFaSubmitContainer.setFocusable(true);
        twoFaSubmitContainer.setOnClickListener(v -> onTwoFaSubmitPressed());

        LinearLayout btnContent = new LinearLayout(context);
        btnContent.setOrientation(LinearLayout.HORIZONTAL);
        btnContent.setGravity(Gravity.CENTER);

        twoFaSubmitProgress = new ProgressBar(context);
        twoFaSubmitProgress.setIndeterminate(true);
        if (twoFaSubmitProgress.getIndeterminateDrawable() != null) {
            twoFaSubmitProgress.getIndeterminateDrawable().setColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN);
        }
        twoFaSubmitProgress.setVisibility(View.GONE);
        LinearLayout.LayoutParams progLp = new LinearLayout.LayoutParams(AndroidUtilities.dp(18), AndroidUtilities.dp(18));
        progLp.rightMargin = AndroidUtilities.dp(8);
        btnContent.addView(twoFaSubmitProgress, progLp);

        twoFaSubmitBtnText = new TextView(context);
        twoFaSubmitBtnText.setText("确认登录");
        twoFaSubmitBtnText.setGravity(Gravity.CENTER);
        twoFaSubmitBtnText.setTextColor(Color.WHITE);
        twoFaSubmitBtnText.setTypeface(Typeface.DEFAULT_BOLD);
        twoFaSubmitBtnText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        btnContent.addView(twoFaSubmitBtnText, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        twoFaSubmitContainer.addView(btnContent, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));

        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, AndroidUtilities.dp(52));
        btnLp.topMargin = AndroidUtilities.dp(20);
        root.addView(twoFaSubmitContainer, btnLp);

        View spacer = new View(context);
        root.addView(spacer, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        twoFaVersionFooter = makeVersionFooter(context);
        root.addView(twoFaVersionFooter, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        return scroll;
    }

    private EditText makeMinimalInput(Context context, String hint, int inputType) {
        EditText et = new EditText(context);
        et.setHint(hint);
        et.setSingleLine(true);
        et.setInputType(inputType);
        if ((inputType & InputType.TYPE_MASK_VARIATION) == InputType.TYPE_TEXT_VARIATION_PASSWORD) {
            et.setTransformationMethod(android.text.method.PasswordTransformationMethod.getInstance());
        }
        et.setTextColor(colorText);
        et.setHintTextColor(colorMutedText);
        et.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15.5f);
        et.setPadding(AndroidUtilities.dp(16), AndroidUtilities.dp(12), AndroidUtilities.dp(16), AndroidUtilities.dp(12));
        et.setBackground(makeInputBgDrawable(false, false));
        et.setOnFocusChangeListener((v, hasFocus) -> et.setBackground(makeInputBgDrawable(hasFocus, false)));
        return et;
    }

    // ── Smooth Official-Grade Slide Transition (320ms EASE_OUT_QUINT) ────────

    private View getPageView(int page) {
        if (page == PAGE_OTP) return otpPage;
        if (page == PAGE_PASSWORD) return passwordPage;
        if (page == PAGE_2FA) return twoFaPage;
        return phonePage;
    }

    private void navigateToPage(int targetPage, boolean forward) {
        if (targetPage == currentPage || pagesContainer == null) {
            return;
        }
        if (pageTransitionAnimator != null) {
            pageTransitionAnimator.cancel();
            pageTransitionAnimator = null;
        }
        final int fromPage = currentPage;
        final View outView = getPageView(fromPage);
        final View inView = getPageView(targetPage);
        currentPage = targetPage;

        // Hide all other unused pages immediately
        for (int p = 0; p <= PAGE_2FA; p++) {
            if (p != fromPage && p != targetPage) {
                View other = getPageView(p);
                if (other != null) {
                    other.setVisibility(View.GONE);
                    other.setTranslationX(0f);
                    other.setAlpha(1f);
                }
            }
        }

        if (fromPage == PAGE_PHONE && phoneLogoView != null) {
            phoneLogoView.stopAnimation();
        } else if (fromPage == PAGE_OTP && otpLottieView != null) {
            otpLottieView.stopAnimation();
        } else if (fromPage == PAGE_PASSWORD && passwordLogoView != null) {
            passwordLogoView.stopAnimation();
        } else if (fromPage == PAGE_2FA && twoFaLogoView != null) {
            twoFaLogoView.stopAnimation();
        }
        if (targetPage == PAGE_PHONE && phoneLogoView != null) {
            phoneLogoView.playAnimation();
        } else if (targetPage == PAGE_OTP && otpLottieView != null) {
            if (otpLottieDrawable != null) {
                otpLottieDrawable.setCurrentFrame(0);
            }
            otpLottieView.playAnimation();
        } else if (targetPage == PAGE_PASSWORD && passwordLogoView != null) {
            passwordLogoView.playAnimation();
        } else if (targetPage == PAGE_2FA && twoFaLogoView != null) {
            if (twoFaLogoDrawable != null) {
                twoFaLogoDrawable.setCurrentFrame(0);
            }
            twoFaLogoView.playAnimation();
        }

        int width = pagesContainer.getWidth();
        if (width <= 0) {
            outView.setVisibility(View.GONE);
            outView.setTranslationX(0f);
            outView.setAlpha(1f);
            inView.setVisibility(View.VISIBLE);
            inView.setTranslationX(0f);
            inView.setAlpha(1f);
            onPageEntered(targetPage);
            return;
        }

        float inStartX = forward ? width * 0.85f : -width * 0.85f;
        float outEndX = forward ? -width * 0.30f : width * 0.30f;

        inView.setVisibility(View.VISIBLE);
        inView.setTranslationX(inStartX);
        inView.setAlpha(0f);

        AnimatorSet set = new AnimatorSet();
        set.setDuration(SLIDE_DURATION_MS);
        set.setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT);
        set.playTogether(
                ObjectAnimator.ofFloat(inView, View.TRANSLATION_X, inStartX, 0f),
                ObjectAnimator.ofFloat(inView, View.ALPHA, 0f, 1f),
                ObjectAnimator.ofFloat(outView, View.TRANSLATION_X, outView.getTranslationX(), outEndX),
                ObjectAnimator.ofFloat(outView, View.ALPHA, outView.getAlpha(), 0f)
        );
        final boolean[] cancelled = new boolean[]{false};
        set.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationCancel(Animator animation) {
                cancelled[0] = true;
            }

            @Override
            public void onAnimationEnd(Animator animation) {
                if (pageTransitionAnimator == set) {
                    pageTransitionAnimator = null;
                }
                if (!cancelled[0]) {
                    outView.setVisibility(View.GONE);
                    outView.setTranslationX(0f);
                    outView.setAlpha(1f);
                    inView.setTranslationX(0f);
                    inView.setAlpha(1f);
                    onPageEntered(targetPage);
                }
            }
        });
        pageTransitionAnimator = set;
        set.start();
    }

    private void onPageEntered(int page) {
        if (isFinished) return;
        if (page == PAGE_OTP) {
            if (otpBoxes[0] != null) {
                otpBoxes[0].requestFocus();
                AndroidUtilities.showKeyboard(otpBoxes[0]);
            }
        } else if (page == PAGE_PHONE) {
            if (phoneField != null) {
                phoneField.requestFocus();
                phoneField.setSelection(phoneField.length());
            }
        } else if (page == PAGE_PASSWORD) {
            if (usernameField != null) {
                usernameField.requestFocus();
            }
        } else if (page == PAGE_2FA) {
            if (twoFaPasswordField != null) {
                twoFaPasswordField.requestFocus();
                AndroidUtilities.showKeyboard(twoFaPasswordField);
            }
        }
    }

    private void navigateBackFromOtp() {
        cancelAuthRequest();
        cancelTwoFaRequest();
        cancelOtpErrorClear();
        otpSentViaApp = false;
        canFallbackSms = false;
        lastOtpCodeForInviteRetry = "";
        showOtpInviteRecovery(false);
        setOtpSubmitting(false);
        showOtpError(null);
        AndroidUtilities.hideKeyboard(fragmentView);
        navigateToPage(PAGE_PHONE, false);
    }

    private void navigateBackFromTwoFa() {
        cancelTwoFaRequest();
        currentTwoFaPassword = null;
        setTwoFaBusy(false);
        showTwoFaError(null);
        if (twoFaPasswordField != null) {
            twoFaPasswordField.setText("");
        }
        resetTwoFaPasswordVisibility();
        if (twoFaInputBox != null) {
            twoFaInputBox.setBackground(makeInputBgDrawable(false, false));
        }
        AndroidUtilities.hideKeyboard(fragmentView);
        int target = twoFaOriginPage;
        if (target == PAGE_OTP && !FdbConfig.getInstance(currentAccount).isSmsRegisterEnabled()) {
            target = PAGE_PASSWORD;
        }
        if (target == PAGE_OTP) {
            clearOtpBoxes(false);
            setOtpSubmitting(false);
            showOtpError(null);
        } else {
            target = PAGE_PASSWORD;
            setPasswordBusy(false);
            showPasswordError(null);
        }
        navigateToPage(target, false);
    }

    // ── OTP 6-Box Helpers ────────────────────────────────────────────────────

    private void handleOtpEmptyBackspace(int idx) {
        if (otpSubmitting || idx <= 0) return;
        cancelOtpErrorClear();
        otpHasError = false;
        showOtpError(null);
        otpUpdatingText = true;
        otpBoxes[idx - 1].setText("");
        otpUpdatingText = false;
        otpBoxes[idx - 1].requestFocus();
        updateOtpBoxStyles();
    }

    private void fillOtpDigits(String digits, int startIdx) {
        if (TextUtils.isEmpty(digits)) return;
        otpUpdatingText = true;
        int lastFilled = startIdx;
        for (int i = 0; i < digits.length() && (startIdx + i) < OTP_LENGTH; i++) {
            int pos = startIdx + i;
            otpBoxes[pos].setText(String.valueOf(digits.charAt(i)));
            otpBoxes[pos].setSelection(1);
            lastFilled = pos;
        }
        otpUpdatingText = false;
        updateOtpBoxStyles();
        int nextFocus = Math.min(OTP_LENGTH - 1, lastFilled + 1);
        otpBoxes[nextFocus].requestFocus();
        if (otpBoxes[nextFocus].length() > 0) {
            otpBoxes[nextFocus].setSelection(otpBoxes[nextFocus].length());
        }
        checkOtpAutoSubmit();
    }

    private void clearOtpBoxes(boolean focusFirst) {
        otpUpdatingText = true;
        for (int i = 0; i < OTP_LENGTH; i++) {
            if (otpBoxes[i] != null) {
                otpBoxes[i].setText("");
            }
        }
        otpUpdatingText = false;
        otpHasError = false;
        updateOtpBoxStyles();
        if (focusFirst && otpBoxes[0] != null) {
            otpBoxes[0].requestFocus();
        }
    }

    private String getOtpCode() {
        StringBuilder sb = new StringBuilder(OTP_LENGTH);
        for (int i = 0; i < OTP_LENGTH; i++) {
            if (otpBoxes[i] != null && otpBoxes[i].getText() != null) {
                sb.append(otpBoxes[i].getText().toString().trim());
            }
        }
        return sb.toString();
    }

    private void updateOtpBoxStyles() {
        for (int i = 0; i < OTP_LENGTH; i++) {
            EditText box = otpBoxes[i];
            if (box != null) {
                box.setBackground(makeOtpBoxDrawable(box.isFocused(), box.length() > 0, otpHasError));
            }
        }
    }

    private void shakeOtpBoxes() {
        if (otpBoxesRow == null) return;
        float d = AndroidUtilities.dp(8);
        ObjectAnimator shake = ObjectAnimator.ofFloat(otpBoxesRow, View.TRANSLATION_X, 0f, -d, d, -d * 0.7f, d * 0.7f, -d * 0.35f, 0f);
        shake.setDuration(360);
        shake.start();
    }

    private void checkOtpAutoSubmit() {
        if (otpSubmitting || currentPage != PAGE_OTP) return;
        String code = getOtpCode();
        if (code.length() == OTP_LENGTH) {
            submitOtpCode(code);
        }
    }

    // ── Phone Normalization & Formatting ─────────────────────────────────────

    private static String sanitizePhoneInput(String raw) {
        if (raw == null) return "";
        String trimmed = raw.trim();
        // Strip leading +86 / 0086 when pasted with country code or whitespace
        String digits = trimmed.replaceAll("[^0-9]", "");
        if (digits.startsWith("0086") && digits.length() >= 15) {
            digits = digits.substring(4);
        } else if (digits.startsWith("86") && digits.length() >= 13) {
            digits = digits.substring(2);
        } else if (trimmed.startsWith("+86") && digits.startsWith("86") && digits.length() > 2) {
            digits = digits.substring(2);
        }
        if (digits.length() > 11 && digits.startsWith("1")) {
            digits = digits.substring(0, 11);
        }
        return digits;
    }

    private static String normalizeChinaMobile(String raw) {
        if (raw == null) return "";
        String cleaned = raw.trim().replaceAll("[\\s\\-()]+", "");
        if (cleaned.startsWith("+86")) {
            cleaned = cleaned.substring(3);
        } else if (cleaned.startsWith("0086")) {
            cleaned = cleaned.substring(4);
        } else if (cleaned.startsWith("86") && cleaned.length() == 13) {
            cleaned = cleaned.substring(2);
        }
        return cleaned.replaceAll("[^0-9]", "");
    }

    private static boolean isValidChinaMobile(String phone) {
        if (phone == null || phone.length() != 11) return false;
        if (phone.charAt(0) != '1') return false;
        char second = phone.charAt(1);
        if (second < '3' || second > '9') return false;
        for (int i = 2; i < 11; i++) {
            char c = phone.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    private static String formatMaskedPhoneSpaced(String phone) {
        if (phone != null && phone.length() == 11) {
            return phone.substring(0, 3) + " **** " + phone.substring(7);
        }
        return phone != null ? phone : "";
    }

    private static int parseFloodWaitSeconds(String code) {
        if (TextUtils.isEmpty(code)) return 0;
        String upper = code.toUpperCase(Locale.US);
        int idx = upper.indexOf("FLOOD_WAIT_");
        if (idx < 0) return 0;
        int start = idx + "FLOOD_WAIT_".length();
        int end = start;
        while (end < upper.length() && Character.isDigit(upper.charAt(end))) {
            end++;
        }
        if (end > start) {
            try {
                return Integer.parseInt(upper.substring(start, end));
            } catch (Throwable ignored) {
            }
        }
        return 0;
    }

    private boolean isInviteRequiredMode(FdbConfig cfg) {
        if (cfg == null) return false;
        String regMode = cfg.getRegistrationMode();
        return "invite".equalsIgnoreCase(regMode)
                || "invite_only".equalsIgnoreCase(regMode)
                || "sms_and_invite".equalsIgnoreCase(regMode);
    }

    // ── UI State Helpers ─────────────────────────────────────────────────────

    private void refreshVersionFooters() {
        String text = "发电报 v" + FdbBuildConfig.APP_VERSION_NAME;
        if (phoneVersionFooter != null) {
            phoneVersionFooter.setText(text);
        }
        if (passwordVersionFooter != null) {
            passwordVersionFooter.setText(text);
        }
        if (twoFaVersionFooter != null) {
            twoFaVersionFooter.setText(text);
        }
    }

    private void refreshInviteHint() {
        if (inviteField == null) return;
        FdbConfig cfg = FdbConfig.getInstance(currentAccount);
        inviteField.setHint(isInviteRequiredMode(cfg) ? "邀请码（新用户必填）" : "邀请码（选填）");
    }

    private void refreshLoginPolicyUi() {
        FdbConfig cfg = FdbConfig.getInstance(currentAccount);
        boolean allowRegister = cfg.allowUserRegister();
        boolean smsEnabled = cfg.isSmsRegisterEnabled();
        if (inviteField != null) {
            inviteField.setVisibility(allowRegister && smsEnabled ? View.VISIBLE : View.GONE);
            if (!allowRegister) {
                inviteField.setText("");
            }
        }
        if (phoneSubtitleView != null) {
            if (!allowRegister) {
                phoneSubtitleView.setText("仅限已有账号登录（暂未开放新用户注册）");
            } else {
                phoneSubtitleView.setText("安全加密即时通讯");
            }
        }
        if (backToPhoneLink != null) {
            backToPhoneLink.setVisibility(smsEnabled ? View.VISIBLE : View.GONE);
        }
        if (passwordBackBar != null) {
            passwordBackBar.setVisibility(smsEnabled ? View.VISIBLE : View.INVISIBLE);
        }
        if (!smsEnabled) {
            if (phoneInputBox != null) phoneInputBox.setVisibility(View.GONE);
            if (nextStepBtn != null) nextStepBtn.setVisibility(View.GONE);
            if (currentPage == PAGE_PHONE) {
                navigateToPage(PAGE_PASSWORD, false);
            }
        } else {
            if (phoneInputBox != null) phoneInputBox.setVisibility(View.VISIBLE);
            if (nextStepBtn != null) nextStepBtn.setVisibility(View.VISIBLE);
        }
        if (!allowRegister && otpInviteContainer != null) {
            otpInviteContainer.setVisibility(View.GONE);
        }
        updateResendView();
    }

    private void showPhoneError(String msg) {
        if (phoneErrorView == null) return;
        if (TextUtils.isEmpty(msg)) {
            phoneErrorView.setVisibility(View.GONE);
            phoneErrorView.setText("");
        } else {
            phoneErrorView.setTextColor(colorBorderError);
            phoneErrorView.setText(msg);
            phoneErrorView.setVisibility(View.VISIBLE);
        }
    }

    private void showOtpError(String msg) {
        if (otpErrorView == null) return;
        otpErrorIsStatus = false;
        if (TextUtils.isEmpty(msg)) {
            otpErrorView.setVisibility(View.GONE);
            otpErrorView.setText("");
        } else {
            otpErrorView.setTextColor(colorBorderError);
            otpErrorView.setText(msg);
            otpErrorView.setVisibility(View.VISIBLE);
        }
    }

    private void showOtpStatus(String msg) {
        if (otpErrorView == null || TextUtils.isEmpty(msg)) return;
        otpErrorIsStatus = true;
        otpErrorView.setTextColor(colorSubText);
        otpErrorView.setText(msg);
        otpErrorView.setVisibility(View.VISIBLE);
    }

    private void showPasswordError(String msg) {
        if (passwordErrorView == null) return;
        if (TextUtils.isEmpty(msg)) {
            passwordErrorView.setVisibility(View.GONE);
            passwordErrorView.setText("");
        } else {
            passwordErrorView.setTextColor(colorBorderError);
            passwordErrorView.setText(msg);
            passwordErrorView.setVisibility(View.VISIBLE);
        }
    }

    private void showTwoFaError(String msg) {
        if (twoFaErrorView == null) return;
        if (TextUtils.isEmpty(msg)) {
            twoFaErrorView.setVisibility(View.GONE);
            twoFaErrorView.setText("");
        } else {
            twoFaErrorView.setTextColor(colorBorderError);
            twoFaErrorView.setText(msg);
            twoFaErrorView.setVisibility(View.VISIBLE);
        }
    }

    private void updateTwoFaHint(String hint) {
        if (twoFaHintView == null) return;
        if (!TextUtils.isEmpty(hint)) {
            twoFaHintView.setText("密码提示：" + hint);
            twoFaHintView.setVisibility(View.VISIBLE);
        } else {
            twoFaHintView.setText("");
            twoFaHintView.setVisibility(View.GONE);
        }
    }

    private void resetTwoFaPasswordVisibility() {
        twoFaPasswordVisible = false;
        if (twoFaPasswordField != null) {
            twoFaPasswordField.setTransformationMethod(PasswordTransformationMethod.getInstance());
        }
        if (twoFaEyeBtn != null) {
            twoFaEyeBtn.setColorFilter(new PorterDuffColorFilter(colorSubText, PorterDuff.Mode.SRC_IN));
            twoFaEyeBtn.setContentDescription("显示密码");
        }
    }

    private void toggleTwoFaPasswordVisibility() {
        if (twoFaPasswordField == null) return;
        int selStart = twoFaPasswordField.getSelectionStart();
        int selEnd = twoFaPasswordField.getSelectionEnd();
        twoFaPasswordVisible = !twoFaPasswordVisible;
        if (twoFaPasswordVisible) {
            twoFaPasswordField.setTransformationMethod(null);
            if (twoFaEyeBtn != null) {
                twoFaEyeBtn.setColorFilter(new PorterDuffColorFilter(colorBorderFocus, PorterDuff.Mode.SRC_IN));
                twoFaEyeBtn.setContentDescription("隐藏密码");
            }
        } else {
            twoFaPasswordField.setTransformationMethod(PasswordTransformationMethod.getInstance());
            if (twoFaEyeBtn != null) {
                twoFaEyeBtn.setColorFilter(new PorterDuffColorFilter(colorSubText, PorterDuff.Mode.SRC_IN));
                twoFaEyeBtn.setContentDescription("显示密码");
            }
        }
        int len = twoFaPasswordField.length();
        if (selStart >= 0 && selEnd >= 0) {
            twoFaPasswordField.setSelection(Math.min(selStart, len), Math.min(selEnd, len));
        } else {
            twoFaPasswordField.setSelection(len);
        }
    }

    private void setPhoneBusy(boolean busy) {
        if (nextStepBtn != null) {
            nextStepBtn.setEnabled(!busy);
            nextStepBtn.setAlpha(busy ? 0.65f : 1f);
            nextStepBtn.setText(busy ? "正在发送验证码..." : "下一步");
        }
        if (phoneField != null) {
            phoneField.setEnabled(!busy);
        }
        if (inviteField != null) {
            inviteField.setEnabled(!busy);
        }
    }

    private void setOtpSubmitting(boolean submitting) {
        otpSubmitting = submitting;
        for (int i = 0; i < OTP_LENGTH; i++) {
            if (otpBoxes[i] != null) {
                otpBoxes[i].setEnabled(!submitting);
            }
        }
        if (otpInviteField != null) {
            otpInviteField.setEnabled(!submitting);
        }
        if (otpInviteSubmitBtn != null) {
            otpInviteSubmitBtn.setEnabled(!submitting);
            otpInviteSubmitBtn.setAlpha(submitting ? 0.65f : 1f);
            otpInviteSubmitBtn.setText(submitting ? "正在验证..." : "确认邀请码并登录");
        }
        updateResendView();
    }

    private void setPasswordBusy(boolean busy) {
        passwordSubmitting = busy;
        if (passwordSubmitBtn != null) {
            passwordSubmitBtn.setEnabled(!busy);
            passwordSubmitBtn.setAlpha(busy ? 0.65f : 1f);
            passwordSubmitBtn.setText(busy ? "正在登录..." : "登录");
        }
    }

    private void setTwoFaBusy(boolean busy) {
        twoFaSubmitting = busy;
        if (twoFaSubmitContainer != null) {
            twoFaSubmitContainer.setEnabled(!busy);
            twoFaSubmitContainer.setAlpha(busy ? 0.65f : 1f);
        }
        if (twoFaSubmitProgress != null) {
            twoFaSubmitProgress.setVisibility(busy ? View.VISIBLE : View.GONE);
        }
        if (twoFaSubmitBtnText != null) {
            twoFaSubmitBtnText.setText(busy ? "正在验证..." : "确认登录");
        }
        if (twoFaPasswordField != null) {
            twoFaPasswordField.setEnabled(!busy);
        }
        if (twoFaEyeBtn != null) {
            twoFaEyeBtn.setEnabled(!busy);
        }
    }

    private void updateResendView() {
        if (resendOtpBtn != null) {
            if (smsSending) {
                resendOtpBtn.setEnabled(false);
                resendOtpBtn.setTextColor(colorMutedText);
                resendOtpBtn.setTypeface(Typeface.DEFAULT);
                resendOtpBtn.setText("正在重新获取...");
            } else if (smsCooldownSec > 0) {
                resendOtpBtn.setEnabled(false);
                resendOtpBtn.setTextColor(colorMutedText);
                resendOtpBtn.setTypeface(Typeface.DEFAULT);
                resendOtpBtn.setText(smsCooldownSec + "秒后重新获取");
            } else {
                resendOtpBtn.setEnabled(!otpSubmitting);
                resendOtpBtn.setTextColor(otpSubmitting ? colorMutedText : colorPrimaryBtn);
                resendOtpBtn.setTypeface(Typeface.DEFAULT_BOLD);
                resendOtpBtn.setText("重新获取验证码");
            }
        }
        if (fallbackSmsBtn != null) {
            boolean smsEnabled = FdbConfig.getInstance(currentAccount).isSmsRegisterEnabled();
            if (smsEnabled && otpSentViaApp && canFallbackSms) {
                fallbackSmsBtn.setVisibility(View.VISIBLE);
                if (smsSending) {
                    fallbackSmsBtn.setEnabled(false);
                    fallbackSmsBtn.setTextColor(colorMutedText);
                    fallbackSmsBtn.setText("正在发送短信验证码...");
                } else {
                    // Immediately clickable even while initial app-code countdown is running
                    fallbackSmsBtn.setEnabled(!otpSubmitting);
                    fallbackSmsBtn.setTextColor(otpSubmitting ? colorMutedText : colorPrimaryBtn);
                    fallbackSmsBtn.setText("未收到？改用手机短信接收验证码");
                }
            } else {
                fallbackSmsBtn.setVisibility(View.GONE);
            }
        }
    }

    private void startSmsCountdown(int seconds) {
        stopSmsCountdown();
        smsCooldownSec = Math.max(1, seconds);
        updateResendView();
        smsCountdownRunnable = new Runnable() {
            @Override
            public void run() {
                if (isFinished || resendOtpBtn == null) {
                    stopSmsCountdown();
                    return;
                }
                if (smsCooldownSec <= 1) {
                    smsCooldownSec = 0;
                    smsCountdownRunnable = null;
                    updateResendView();
                    return;
                }
                smsCooldownSec--;
                updateResendView();
                AndroidUtilities.runOnUIThread(this, 1000L);
            }
        };
        AndroidUtilities.runOnUIThread(smsCountdownRunnable, 1000L);
    }

    // ── Step 1 Action: Send SMS / In-App 777000 Code (sms-auth:<phone>[|<invite>]) ──

    private void onPhoneNextPressed() {
        if (smsSending || otpSubmitting) return;
        FdbConfig cfg = FdbConfig.getInstance(currentAccount);
        if (!cfg.isSmsRegisterEnabled()) {
            showPhoneError("管理员已关闭短信验证码登录，请使用账号密码登录");
            navigateToPage(PAGE_PASSWORD, true);
            return;
        }
        String phone = normalizeChinaMobile(phoneField.getText().toString());
        if (!isValidChinaMobile(phone)) {
            showPhoneError("请输入有效的 11 位中国大陆手机号");
            phoneInputBox.setBackground(makeInputBgDrawable(true, true));
            phoneField.requestFocus();
            return;
        }
        String invite = cfg.allowUserRegister() ? inviteField.getText().toString().replaceAll("\\s+", "") : "";
        sendSmsAuthCode(phone, invite, false);
    }

    private void onResendOtpPressed() {
        if (smsSending || smsCooldownSec > 0 || otpSubmitting) return;
        if (!FdbConfig.getInstance(currentAccount).isSmsRegisterEnabled()) {
            showOtpError("管理员已关闭短信验证码登录");
            return;
        }
        if (!isValidChinaMobile(pendingPhone)) {
            navigateBackFromOtp();
            return;
        }
        sendSmsAuthCode(pendingPhone, pendingInvite, true);
    }

    /**
     * FDB Round 9: immediately switch from 777000 in-app OTP to real SMS via auth.resendCode
     * without waiting for the initial app-code timer.
     */
    private void onFallbackToSmsPressed() {
        if (smsSending || otpSubmitting || !canFallbackSms) return;
        if (!FdbConfig.getInstance(currentAccount).isSmsRegisterEnabled()) {
            showOtpError("管理员已关闭短信验证码");
            return;
        }
        if (!isValidChinaMobile(pendingPhone) || TextUtils.isEmpty(pendingPhoneCodeHash)) {
            navigateBackFromOtp();
            return;
        }
        requestResendViaSms();
    }

    private static boolean isInviteAuthError(String code) {
        if (TextUtils.isEmpty(code)) return false;
        String upper = code.toUpperCase(Locale.US);
        return upper.contains("INVITE_REQUIRED")
                || upper.contains("INVITE_HASH_INVALID")
                || upper.contains("INVITE_CODE_INVALID")
                || upper.contains("INVITE_INVALID");
    }

    private void showOtpInviteRecovery(boolean show) {
        if (otpInviteContainer == null) return;
        otpInviteContainer.setVisibility(show ? View.VISIBLE : View.GONE);
        if (show && otpInviteField != null) {
            if (!TextUtils.isEmpty(pendingInvite) && TextUtils.isEmpty(otpInviteField.getText())) {
                otpInviteField.setText(pendingInvite);
                otpInviteField.setSelection(pendingInvite.length());
            }
            otpInviteField.setBackground(makeInputBgDrawable(true, false));
            otpInviteField.requestFocus();
            AndroidUtilities.showKeyboard(otpInviteField);
        }
    }

    private void onOtpInviteSubmitPressed() {
        if (otpSubmitting || otpInviteField == null) return;
        String newInvite = otpInviteField.getText().toString().replaceAll("\\s+", "");
        if (TextUtils.isEmpty(newInvite)) {
            otpInviteField.setBackground(makeInputBgDrawable(true, true));
            showOtpError("请输入邀请码");
            otpInviteField.requestFocus();
            return;
        }
        pendingInvite = newInvite;
        if (inviteField != null) {
            inviteField.setText(newInvite);
        }
        if (pendingPhoneCodeHash != null && pendingPhoneCodeHash.startsWith("fdb-sms-auth:")) {
            String rest = pendingPhoneCodeHash.substring("fdb-sms-auth:".length());
            int pipeIdx = rest.indexOf('|');
            String basePhone = (pipeIdx >= 0 ? rest.substring(0, pipeIdx) : rest).trim();
            if (TextUtils.isEmpty(basePhone)) {
                basePhone = pendingPhone;
            }
            pendingPhoneCodeHash = "fdb-sms-auth:" + basePhone + "|" + newInvite;
        }
        String code = getOtpCode();
        if (code.length() != OTP_LENGTH && !TextUtils.isEmpty(lastOtpCodeForInviteRetry) && lastOtpCodeForInviteRetry.length() == OTP_LENGTH) {
            code = lastOtpCodeForInviteRetry;
        }
        if (code.length() != OTP_LENGTH) {
            showOtpError("请先输入完整的 6 位验证码");
            for (int i = 0; i < OTP_LENGTH; i++) {
                if (otpBoxes[i] != null && otpBoxes[i].length() == 0) {
                    otpBoxes[i].requestFocus();
                    break;
                }
            }
            return;
        }
        submitOtpCode(code);
    }

    private void applySentCodeResult(TLRPC.auth_SentCode sent, String phone, String invite, boolean isResend, boolean viaSmsFallback) {
        pendingPhone = phone;
        pendingInvite = invite;
        pendingPhoneCodeHash = sent.phone_code_hash != null ? sent.phone_code_hash : "";
        lastOtpCodeForInviteRetry = "";
        showOtpInviteRecovery(false);
        boolean isAppType = sent.type instanceof TLRPC.TL_auth_sentCodeTypeApp;
        boolean isSmsType = sent.type instanceof TLRPC.TL_auth_sentCodeTypeSms;
        otpSentViaApp = isAppType && !isSmsType;
        canFallbackSms = otpSentViaApp && (sent.next_type instanceof TLRPC.TL_auth_codeTypeSms);

        int cooldown = sent.timeout > 0 ? sent.timeout : DEFAULT_SMS_COOLDOWN_SEC;
        startSmsCountdown(cooldown);
        updateOtpLottieAnimation(otpSentViaApp);
        if (otpSubtitleView != null) {
            if (otpSentViaApp) {
                otpSubtitleView.setText("验证码已发送至您已登录设备的「发电报」服务通知，请打开原设备查看");
            } else {
                otpSubtitleView.setText("验证码已发送至 +86 " + formatMaskedPhoneSpaced(phone));
            }
        }
        updateResendView();
        if (viaSmsFallback) {
            clearOtpBoxes(true);
            if (otpSentViaApp) {
                showOtpStatus("已重新发送验证码至原设备，请注意查收");
            } else {
                showOtpStatus("已改用手机短信发送验证码至 +86 " + formatMaskedPhoneSpaced(phone));
            }
        } else if (isResend) {
            clearOtpBoxes(true);
            showOtpStatus(otpSentViaApp ? "已重新发送验证码至原设备，请注意查收" : "已重新发送验证码，请注意查收");
        } else {
            clearOtpBoxes(false);
            showOtpError(null);
            navigateToPage(PAGE_OTP, true);
        }
    }

    private void requestResendViaSms() {
        showOtpError(null);
        cancelSmsRequest();
        smsSending = true;
        updateResendView();
        MessagesController.getInstance(currentAccount).bumpLogoutGenerationAndCancelPending();
        FdbConfig.applySavedServerToNative();

        final int[] reqIdHolder = new int[1];
        smsTimeoutRunnable = () -> {
            if (!smsSending || smsRequestId == 0 || smsRequestId != reqIdHolder[0]) {
                return;
            }
            cancelSmsRequest();
            updateResendView();
            showOtpError("网络连接超时，请检查网络后重试");
        };
        AndroidUtilities.runOnUIThread(smsTimeoutRunnable, SMS_TIMEOUT_MS);

        TLRPC.TL_auth_resendCode req = new TLRPC.TL_auth_resendCode();
        req.phone_number = pendingPhone;
        req.phone_code_hash = pendingPhoneCodeHash;

        reqIdHolder[0] = ConnectionsManager.getInstance(currentAccount).sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (isFinished || smsRequestId == 0 || smsRequestId != reqIdHolder[0]) {
                return;
            }
            if (smsTimeoutRunnable != null) {
                AndroidUtilities.cancelRunOnUIThread(smsTimeoutRunnable);
                smsTimeoutRunnable = null;
            }
            smsRequestId = 0;
            smsSending = false;

            if (error != null) {
                int floodSec = parseFloodWaitSeconds(error.text);
                if (floodSec > 0) {
                    startSmsCountdown(Math.min(floodSec, 300));
                } else {
                    updateResendView();
                }
                showOtpError(mapAuthError(error.text, ERR_CTX_SMS));
            } else if (response instanceof TLRPC.TL_auth_sentCodeSuccess) {
                TLRPC.TL_auth_sentCodeSuccess success = (TLRPC.TL_auth_sentCodeSuccess) response;
                if (success.authorization instanceof TLRPC.TL_auth_authorization) {
                    completeAuth((TLRPC.TL_auth_authorization) success.authorization, false);
                } else {
                    updateResendView();
                    showOtpError("登录响应异常，请稍后重试");
                }
            } else if (response instanceof TLRPC.auth_SentCode) {
                applySentCodeResult((TLRPC.auth_SentCode) response, pendingPhone, pendingInvite, true, true);
            } else {
                updateResendView();
                showOtpError("短信验证码发送失败，请稍后重试");
            }
        }), ConnectionsManager.RequestFlagWithoutLogin | ConnectionsManager.RequestFlagFailOnServerErrors);
        smsRequestId = reqIdHolder[0];
    }

    private void sendSmsAuthCode(final String phone, final String invite, final boolean isResend) {
        showPhoneError(null);
        if (isResend) {
            showOtpError(null);
        }
        cancelSmsRequest();
        smsSending = true;
        if (!isResend) {
            setPhoneBusy(true);
            AndroidUtilities.hideKeyboard(fragmentView);
        }
        updateResendView();
        MessagesController.getInstance(currentAccount).bumpLogoutGenerationAndCancelPending();
        FdbConfig.applySavedServerToNative();

        final int[] reqIdHolder = new int[1];
        smsTimeoutRunnable = () -> {
            if (!smsSending || smsRequestId == 0 || smsRequestId != reqIdHolder[0]) {
                return;
            }
            cancelSmsRequest();
            setPhoneBusy(false);
            updateResendView();
            if (isResend && currentPage == PAGE_OTP) {
                showOtpError("网络连接超时，请检查网络后重试");
            } else {
                showPhoneError("网络连接超时，请检查网络后重试");
            }
        };
        AndroidUtilities.runOnUIThread(smsTimeoutRunnable, SMS_TIMEOUT_MS);

        TLRPC.TL_auth_sendCode req = new TLRPC.TL_auth_sendCode();
        req.phone_number = "sms-auth:" + phone + (TextUtils.isEmpty(invite) ? "" : "|" + invite);
        req.api_id = BuildVars.APP_ID;
        req.api_hash = BuildVars.APP_HASH;
        req.settings = new TLRPC.TL_codeSettings();

        reqIdHolder[0] = ConnectionsManager.getInstance(currentAccount).sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (isFinished || smsRequestId == 0 || smsRequestId != reqIdHolder[0]) {
                return;
            }
            if (smsTimeoutRunnable != null) {
                AndroidUtilities.cancelRunOnUIThread(smsTimeoutRunnable);
                smsTimeoutRunnable = null;
            }
            smsRequestId = 0;
            smsSending = false;
            setPhoneBusy(false);

            if (error != null) {
                int floodSec = parseFloodWaitSeconds(error.text);
                if (floodSec > 0) {
                    startSmsCountdown(Math.min(floodSec, 300));
                } else {
                    updateResendView();
                }
                String msg = mapAuthError(error.text, ERR_CTX_SMS);
                if (isResend && currentPage == PAGE_OTP) {
                    showOtpError(msg);
                    if (isInviteAuthError(error.text)) {
                        showOtpInviteRecovery(true);
                    }
                } else {
                    showPhoneError(msg);
                    if (isInviteAuthError(error.text) && inviteField != null) {
                        inviteField.setBackground(makeInputBgDrawable(true, true));
                        inviteField.requestFocus();
                    }
                }
            } else if (response instanceof TLRPC.TL_auth_sentCodeSuccess) {
                TLRPC.TL_auth_sentCodeSuccess success = (TLRPC.TL_auth_sentCodeSuccess) response;
                if (success.authorization instanceof TLRPC.TL_auth_authorization) {
                    completeAuth((TLRPC.TL_auth_authorization) success.authorization, false);
                } else {
                    showPhoneError("登录响应异常，请稍后重试");
                }
            } else if (response instanceof TLRPC.auth_SentCode) {
                applySentCodeResult((TLRPC.auth_SentCode) response, phone, invite, isResend, false);
            } else {
                updateResendView();
                if (isResend && currentPage == PAGE_OTP) {
                    showOtpError("验证码发送失败，请稍后重试");
                } else {
                    showPhoneError("验证码发送失败，请稍后重试");
                }
            }
        }), ConnectionsManager.RequestFlagWithoutLogin | ConnectionsManager.RequestFlagFailOnServerErrors);
        smsRequestId = reqIdHolder[0];
    }

    // ── Step 2 Action: Auto-Submit 6-Digit OTP (TL_auth_signIn) ──────────────

    private void submitOtpCode(final String code) {
        if (otpSubmitting || code == null || code.length() != OTP_LENGTH) return;
        cancelAuthRequest();
        cancelTwoFaRequest();
        cancelOtpErrorClear();
        setOtpSubmitting(true);
        otpHasError = false;
        updateOtpBoxStyles();
        showOtpStatus("正在验证并登录...");
        MessagesController.getInstance(currentAccount).bumpLogoutGenerationAndCancelPending();
        FdbConfig.applySavedServerToNative();

        final int[] reqIdHolder = new int[1];
        authTimeoutRunnable = () -> {
            if (!otpSubmitting || authRequestId == 0 || authRequestId != reqIdHolder[0]) {
                return;
            }
            cancelAuthRequest();
            setOtpSubmitting(false);
            showOtpError("网络连接超时，请检查网络后重试");
        };
        AndroidUtilities.runOnUIThread(authTimeoutRunnable, AUTH_TIMEOUT_MS);

        TLRPC.TL_auth_signIn req = new TLRPC.TL_auth_signIn();
        req.flags = 1;
        req.phone_number = pendingPhone;
        req.phone_code_hash = pendingPhoneCodeHash;
        req.phone_code = code;

        reqIdHolder[0] = ConnectionsManager.getInstance(currentAccount).sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (isFinished || authRequestId == 0 || authRequestId != reqIdHolder[0]) {
                return;
            }
            if (authTimeoutRunnable != null) {
                AndroidUtilities.cancelRunOnUIThread(authTimeoutRunnable);
                authTimeoutRunnable = null;
            }
            authRequestId = 0;

            if (error != null && isSessionPasswordNeeded(error)) {
                showOtpInviteRecovery(false);
                otpHasError = false;
                updateOtpBoxStyles();
                AndroidUtilities.hideKeyboard(fragmentView);
                beginTwoFaChallenge(PAGE_OTP);
                return;
            }
            setOtpSubmitting(false);

            if (error != null) {
                if (isInviteAuthError(error.text)) {
                    // Keep the already-entered 6-digit OTP & let the user submit/correct invite code inline without SMS resend wait!
                    lastOtpCodeForInviteRetry = code;
                    otpHasError = false;
                    updateOtpBoxStyles();
                    showOtpError(mapAuthError(error.text, ERR_CTX_OTP));
                    showOtpInviteRecovery(true);
                } else {
                    otpHasError = true;
                    updateOtpBoxStyles();
                    shakeOtpBoxes();
                    showOtpError(mapAuthError(error.text, ERR_CTX_OTP));
                    cancelOtpErrorClear();
                    otpClearAfterErrorRunnable = () -> {
                        otpClearAfterErrorRunnable = null;
                        if (!isFinished && currentPage == PAGE_OTP && !otpSubmitting) {
                            clearOtpBoxes(true);
                        }
                    };
                    AndroidUtilities.runOnUIThread(otpClearAfterErrorRunnable, 480L);
                }
            } else if (response instanceof TLRPC.TL_auth_authorization) {
                showOtpInviteRecovery(false);
                AndroidUtilities.hideKeyboard(fragmentView);
                completeAuth((TLRPC.TL_auth_authorization) response, false);
            } else {
                otpHasError = true;
                updateOtpBoxStyles();
                shakeOtpBoxes();
                showOtpError("验证失败，请核对验证码后重试");
            }
        }), ConnectionsManager.RequestFlagWithoutLogin | ConnectionsManager.RequestFlagFailOnServerErrors);
        authRequestId = reqIdHolder[0];
    }

    // ── Secondary Action: Account & Password Login (Admin / Legacy) ──────────

    private void onPasswordLoginPressed() {
        if (passwordSubmitting) return;
        String account = usernameField.getText().toString().trim();
        String password = passwordField.getText().toString();
        if (TextUtils.isEmpty(account)) {
            showPasswordError("请输入账号、用户名或手机号");
            usernameField.requestFocus();
            return;
        }
        if (password.length() < 6) {
            showPasswordError("密码长度不能少于 6 位");
            passwordField.requestFocus();
            return;
        }

        AndroidUtilities.hideKeyboard(fragmentView);
        showPasswordError(null);
        cancelAuthRequest();
        cancelTwoFaRequest();
        setPasswordBusy(true);
        MessagesController.getInstance(currentAccount).bumpLogoutGenerationAndCancelPending();
        FdbConfig.applySavedServerToNative();

        final int[] reqIdHolder = new int[1];
        authTimeoutRunnable = () -> {
            if (!passwordSubmitting || authRequestId == 0 || authRequestId != reqIdHolder[0]) {
                return;
            }
            cancelAuthRequest();
            setPasswordBusy(false);
            showPasswordError("网络连接超时，请检查网络后重试");
        };
        AndroidUtilities.runOnUIThread(authTimeoutRunnable, AUTH_TIMEOUT_MS);

        TLRPC.TL_auth_signIn req = new TLRPC.TL_auth_signIn();
        req.flags = 1;
        req.phone_number = account;
        req.phone_code_hash = "fdb-login";
        req.phone_code = password;

        reqIdHolder[0] = ConnectionsManager.getInstance(currentAccount).sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (isFinished || authRequestId == 0 || authRequestId != reqIdHolder[0]) {
                return;
            }
            if (authTimeoutRunnable != null) {
                AndroidUtilities.cancelRunOnUIThread(authTimeoutRunnable);
                authTimeoutRunnable = null;
            }
            authRequestId = 0;

            if (error != null && isSessionPasswordNeeded(error)) {
                beginTwoFaChallenge(PAGE_PASSWORD);
                return;
            }
            setPasswordBusy(false);

            if (error != null) {
                showPasswordError(mapAuthError(error.text, ERR_CTX_PASSWORD));
            } else if (response instanceof TLRPC.TL_auth_authorization) {
                completeAuth((TLRPC.TL_auth_authorization) response, false);
            } else {
                showPasswordError("登录失败，请检查网络后重试");
            }
        }), ConnectionsManager.RequestFlagWithoutLogin | ConnectionsManager.RequestFlagFailOnServerErrors);
        authRequestId = reqIdHolder[0];
    }

    // ── Step 3 Action: Two-Step Verification (2FA SRP Challenge & Verify) ────

    private static boolean isSessionPasswordNeeded(TLRPC.TL_error error) {
        return error != null && error.text != null && error.text.toUpperCase(Locale.US).contains("SESSION_PASSWORD_NEEDED");
    }

    private void showOriginPageError(int originPage, String msg) {
        if (originPage == PAGE_OTP) {
            setOtpSubmitting(false);
            showOtpError(msg);
        } else {
            setPasswordBusy(false);
            showPasswordError(msg);
        }
    }

    private void beginTwoFaChallenge(final int originPage) {
        cancelTwoFaRequest();
        twoFaOriginPage = originPage;
        currentTwoFaPassword = null;
        if (originPage == PAGE_OTP) {
            setOtpSubmitting(true);
            showOtpStatus("需要两步验证，正在加载验证信息...");
        } else {
            setPasswordBusy(true);
            showPasswordError(null);
        }

        final int gen = ++twoFaGeneration;
        twoFaTimeoutRunnable = () -> {
            if (isFinished || gen != twoFaGeneration) {
                return;
            }
            cancelTwoFaRequest();
            showOriginPageError(originPage, "网络连接超时，请检查网络后重试");
        };
        AndroidUtilities.runOnUIThread(twoFaTimeoutRunnable, AUTH_TIMEOUT_MS);

        TL_account.getPassword req = new TL_account.getPassword();
        final int[] reqIdHolder = new int[1];
        reqIdHolder[0] = ConnectionsManager.getInstance(currentAccount).sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (isFinished || gen != twoFaGeneration || currentPage != originPage || twoFaRequestId == 0 || twoFaRequestId != reqIdHolder[0]) {
                return;
            }
            cancelTwoFaTimeout();
            twoFaRequestId = 0;

            if (error != null) {
                showOriginPageError(originPage, mapAuthError(error.text, ERR_CTX_2FA));
                return;
            }
            if (!(response instanceof TL_account.Password)) {
                showOriginPageError(originPage, "获取两步验证信息失败，请重试");
                return;
            }
            TL_account.Password password = (TL_account.Password) response;
            TwoStepVerificationActivity.initPasswordNewAlgo(password);
            if (!(password.current_algo instanceof TLRPC.TL_passwordKdfAlgoSHA256SHA256PBKDF2HMACSHA512iter100000SHA256ModPow)
                    || password.srp_B == null || password.srp_B.length == 0 || password.srp_id == 0) {
                showOriginPageError(originPage, "当前客户端暂不支持该两步验证方式，请更新后重试");
                return;
            }

            currentTwoFaPassword = password;
            if (originPage == PAGE_OTP) {
                setOtpSubmitting(false);
                showOtpError(null);
            } else {
                setPasswordBusy(false);
                showPasswordError(null);
            }
            if (twoFaPasswordField != null) {
                twoFaPasswordField.setText("");
            }
            resetTwoFaPasswordVisibility();
            setTwoFaBusy(false);
            showTwoFaError(null);
            if (twoFaInputBox != null) {
                twoFaInputBox.setBackground(makeInputBgDrawable(false, false));
            }
            updateTwoFaHint(password.hint);
            navigateToPage(PAGE_2FA, true);
        }), ConnectionsManager.RequestFlagWithoutLogin | ConnectionsManager.RequestFlagFailOnServerErrors);
        twoFaRequestId = reqIdHolder[0];
    }

    private void onTwoFaSubmitPressed() {
        if (twoFaSubmitting || currentPage != PAGE_2FA) {
            return;
        }
        String passwordStr = twoFaPasswordField != null && twoFaPasswordField.getText() != null
                ? twoFaPasswordField.getText().toString()
                : "";
        if (passwordStr.isEmpty()) {
            showTwoFaError("请输入两步验证密码");
            if (twoFaInputBox != null) {
                twoFaInputBox.setBackground(makeInputBgDrawable(true, true));
            }
            if (twoFaPasswordField != null) {
                twoFaPasswordField.requestFocus();
            }
            return;
        }
        AndroidUtilities.hideKeyboard(fragmentView);
        showTwoFaError(null);
        submitTwoFaPassword(passwordStr, false);
    }

    private void submitTwoFaPassword(final String passwordStr, final boolean srpRetried) {
        cancelTwoFaRequest();
        setTwoFaBusy(true);

        if (currentTwoFaPassword == null
                || !(currentTwoFaPassword.current_algo instanceof TLRPC.TL_passwordKdfAlgoSHA256SHA256PBKDF2HMACSHA512iter100000SHA256ModPow)
                || currentTwoFaPassword.srp_B == null
                || currentTwoFaPassword.srp_B.length == 0
                || currentTwoFaPassword.srp_id == 0) {
            if (!srpRetried) {
                refreshTwoFaPasswordAndRetry(passwordStr);
            } else {
                setTwoFaBusy(false);
                showTwoFaError("两步验证会话已失效，请返回重试");
            }
            return;
        }

        final int gen = ++twoFaGeneration;
        twoFaTimeoutRunnable = () -> {
            if (isFinished || !twoFaSubmitting || gen != twoFaGeneration) {
                return;
            }
            cancelTwoFaRequest();
            setTwoFaBusy(false);
            showTwoFaError("网络连接超时，请检查网络后重试");
        };
        AndroidUtilities.runOnUIThread(twoFaTimeoutRunnable, AUTH_TIMEOUT_MS);

        final TL_account.Password pwdSnapshot = currentTwoFaPassword;
        final TLRPC.TL_passwordKdfAlgoSHA256SHA256PBKDF2HMACSHA512iter100000SHA256ModPow algo =
                (TLRPC.TL_passwordKdfAlgoSHA256SHA256PBKDF2HMACSHA512iter100000SHA256ModPow) pwdSnapshot.current_algo;

        Utilities.globalQueue.postRunnable(() -> {
            TLRPC.TL_inputCheckPasswordSRP computedSrp = null;
            try {
                byte[] passwordBytes = AndroidUtilities.getStringBytes(passwordStr);
                byte[] x_bytes = SRPHelper.getX(passwordBytes, algo);
                computedSrp = SRPHelper.startCheck(x_bytes, pwdSnapshot.srp_id, pwdSnapshot.srp_B, algo);
            } catch (Throwable e) {
                FileLog.e(e);
            }
            final TLRPC.TL_inputCheckPasswordSRP srp = computedSrp;
            AndroidUtilities.runOnUIThread(() -> {
                if (isFinished || gen != twoFaGeneration || currentPage != PAGE_2FA) {
                    return;
                }
                if (srp == null) {
                    if (!srpRetried) {
                        refreshTwoFaPasswordAndRetry(passwordStr);
                    } else {
                        cancelTwoFaTimeout();
                        setTwoFaBusy(false);
                        showTwoFaError("两步验证加密校验失败，请重试");
                    }
                    return;
                }

                TLRPC.TL_auth_checkPassword req = new TLRPC.TL_auth_checkPassword();
                req.password = srp;
                final int[] reqIdHolder = new int[1];
                reqIdHolder[0] = ConnectionsManager.getInstance(currentAccount).sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
                    if (isFinished || gen != twoFaGeneration || twoFaRequestId == 0 || twoFaRequestId != reqIdHolder[0]) {
                        return;
                    }
                    cancelTwoFaTimeout();
                    twoFaRequestId = 0;

                    if (error == null && response instanceof TLRPC.TL_auth_authorization) {
                        setTwoFaBusy(false);
                        currentTwoFaPassword = null;
                        if (twoFaPasswordField != null) {
                            twoFaPasswordField.setText("");
                        }
                        resetTwoFaPasswordVisibility();
                        AndroidUtilities.hideKeyboard(fragmentView);
                        completeAuth((TLRPC.TL_auth_authorization) response, false);
                        return;
                    }
                    if (error != null && error.text != null && error.text.toUpperCase(Locale.US).contains("SRP_ID_INVALID") && !srpRetried) {
                        refreshTwoFaPasswordAndRetry(passwordStr);
                        return;
                    }
                    setTwoFaBusy(false);
                    if (error != null) {
                        showTwoFaError(mapAuthError(error.text, ERR_CTX_2FA));
                    } else {
                        showTwoFaError("两步验证失败，请重试");
                    }
                    if (twoFaInputBox != null) {
                        twoFaInputBox.setBackground(makeInputBgDrawable(twoFaPasswordField != null && twoFaPasswordField.isFocused(), true));
                    }
                }), ConnectionsManager.RequestFlagWithoutLogin | ConnectionsManager.RequestFlagFailOnServerErrors);
                twoFaRequestId = reqIdHolder[0];
            });
        });
    }

    private void refreshTwoFaPasswordAndRetry(final String passwordStr) {
        cancelTwoFaRequest();
        setTwoFaBusy(true);
        final int gen = ++twoFaGeneration;
        twoFaTimeoutRunnable = () -> {
            if (isFinished || !twoFaSubmitting || gen != twoFaGeneration) {
                return;
            }
            cancelTwoFaRequest();
            setTwoFaBusy(false);
            showTwoFaError("网络连接超时，请检查网络后重试");
        };
        AndroidUtilities.runOnUIThread(twoFaTimeoutRunnable, AUTH_TIMEOUT_MS);

        TL_account.getPassword req = new TL_account.getPassword();
        final int[] reqIdHolder = new int[1];
        reqIdHolder[0] = ConnectionsManager.getInstance(currentAccount).sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (isFinished || gen != twoFaGeneration || currentPage != PAGE_2FA || twoFaRequestId == 0 || twoFaRequestId != reqIdHolder[0]) {
                return;
            }
            cancelTwoFaTimeout();
            twoFaRequestId = 0;

            if (error == null && response instanceof TL_account.Password) {
                TL_account.Password refreshed = (TL_account.Password) response;
                TwoStepVerificationActivity.initPasswordNewAlgo(refreshed);
                if (refreshed.current_algo instanceof TLRPC.TL_passwordKdfAlgoSHA256SHA256PBKDF2HMACSHA512iter100000SHA256ModPow
                        && refreshed.srp_B != null && refreshed.srp_B.length > 0 && refreshed.srp_id != 0) {
                    currentTwoFaPassword = refreshed;
                    updateTwoFaHint(refreshed.hint);
                    submitTwoFaPassword(passwordStr, true);
                    return;
                }
            }
            setTwoFaBusy(false);
            showTwoFaError(error != null ? mapAuthError(error.text, ERR_CTX_2FA) : "两步验证会话已过期，请重试");
        }), ConnectionsManager.RequestFlagWithoutLogin | ConnectionsManager.RequestFlagFailOnServerErrors);
        twoFaRequestId = reqIdHolder[0];
    }

    // ── Consumer-Friendly Error Mapping (Zero Technical Jargon) ──────────────

    private String mapAuthError(String code, int ctx) {
        if (TextUtils.isEmpty(code)) {
            return "网络连接超时，请检查网络后重试";
        }
        String upper = code.toUpperCase(Locale.US);
        if (upper.contains("PHONE_CODE_EXPIRED")) {
            return "验证码已过期，请重新获取";
        }
        if (upper.contains("PHONE_CODE_INVALID")) {
            return ctx == ERR_CTX_PASSWORD ? "账号或密码不正确" : "验证码不正确，请重新输入";
        }
        if (upper.contains("PASSWORD_HASH_INVALID")) {
            return ctx == ERR_CTX_2FA ? "两步验证密码不正确，请重试" : "账号或密码不正确";
        }
        if (upper.contains("INVALID_CREDENTIALS")) {
            return ctx == ERR_CTX_2FA ? "两步验证密码不正确，请重试" : "账号或密码不正确";
        }
        if (upper.contains("SRP_ID_INVALID")) {
            return "两步验证会话已过期，请重试";
        }
        if (upper.contains("PASSWORD_EMPTY") || upper.contains("PASSWORD_MISSING")) {
            return "当前账号未启用两步验证，请返回重新登录";
        }
        if (upper.contains("SESSION_PASSWORD_NEEDED")) {
            return "该账号已开启两步验证，请输入两步验证密码";
        }
        if (upper.contains("SMS_DISABLED")) {
            return "暂未开启短信登录，请使用账号密码登录";
        }
        if (upper.contains("SMS_SEND_FAILED")) {
            return "短信验证码发送失败，请稍后重试";
        }
        if (upper.contains("PHONE_NUMBER_UNOCCUPIED") || upper.contains("USER_NOT_FOUND") || upper.contains("USERNAME_NOT_FOUND")) {
            return ctx == ERR_CTX_PASSWORD ? "账号不存在，请核对输入或使用手机号验证码登录" : "该手机号暂未开通，请联系管理员";
        }
        if (upper.contains("USER_DEACTIVATED_BAN") || upper.contains("ACCOUNT_FROZEN")) {
            return "账号已冻结，请联系客服解冻";
        }
        if (upper.contains("PHONE_NUMBER_BANNED") || upper.contains("USER_DEACTIVATED") || upper.contains("USER_BANNED")) {
            return "该账号已被停用，请联系管理员";
        }
        if (upper.contains("PHONE_NUMBER_INVALID")) {
            return ctx == ERR_CTX_PASSWORD ? "账号格式不正确，请核对后重试" : "请输入有效的 11 位中国大陆手机号";
        }
        if (upper.contains("INVITE_REQUIRED")) {
            return "新用户需要填写邀请码，请联系管理员获取";
        }
        if (upper.contains("INVITE_HASH_INVALID") || upper.contains("INVITE_CODE_INVALID") || upper.contains("INVITE_INVALID")) {
            return "邀请码无效或已停用，请核对后重试";
        }
        if (upper.contains("SIGNUP_DISABLED") || upper.contains("REGISTER_DISABLED")) {
            return "当前暂未开放新用户注册，请联系管理员";
        }
        if (upper.contains("FLOOD_WAIT")) {
            int sec = parseFloodWaitSeconds(code);
            if (sec > 0) {
                return "操作过于频繁，请 " + sec + " 秒后再试";
            }
            return "操作过于频繁，请稍后再试";
        }
        if (upper.contains("AUTH_KEY_UNREGISTERED") || upper.contains("SESSION_REVOKED")) {
            return "登录状态已失效，请重新登录";
        }
        if (upper.contains("TIMEOUT") || upper.contains("NETWORK") || upper.contains("CONNECT")) {
            return "网络连接超时，请检查网络后重试";
        }
        FileLog.e("FdbLoginActivity auth error [ctx=" + ctx + "]: " + code);
        if (ctx == ERR_CTX_SMS) {
            return "验证码发送失败，请稍后重试";
        }
        if (ctx == ERR_CTX_OTP) {
            return "验证失败，请核对验证码后重试";
        }
        if (ctx == ERR_CTX_2FA) {
            return "两步验证失败，请稍后重试";
        }
        return "登录失败，请稍后重试";
    }

    // ── Complete Session Setup & Enter Main Chat ─────────────────────────────

    private void completeAuth(TLRPC.TL_auth_authorization res, boolean afterSignup) {
        if (res == null || res.user == null) {
            if (currentPage == PAGE_2FA) {
                showTwoFaError("登录信息异常，请重试");
            } else if (currentPage == PAGE_OTP) {
                showOtpError("登录信息异常，请重试");
            } else if (currentPage == PAGE_PASSWORD) {
                showPasswordError("登录信息异常，请重试");
            } else {
                showPhoneError("登录信息异常，请重试");
            }
            return;
        }
        MessagesController.getInstance(currentAccount).bumpLogoutGenerationAndCancelPending();
        cancelAppConfigRequest();
        cancelTwoFaRequest();
        currentTwoFaPassword = null;
        cancelSmsRequest();
        stopSmsCountdown();
        cancelOtpErrorClear();
        // Clear any stale FdbConfig state on this account slot before loading fresh appConfig
        FdbConfig.getInstance(currentAccount).clearAccountState();

        MessagesController.getInstance(currentAccount).cleanup();
        ConnectionsManager.getInstance(currentAccount).setUserId(res.user.id);
        UserConfig.getInstance(currentAccount).clearConfig();
        MessagesController.getInstance(currentAccount).cleanup();
        UserConfig.getInstance(currentAccount).syncContacts = false;
        UserConfig.getInstance(currentAccount).setCurrentUser(res.user);
        // FDB Round 9: synchronous commit() so immediate app switch / reboot never drops login state
        UserConfig.selectedAccount = currentAccount;
        UserConfig.getInstance(currentAccount).saveConfigImmediate(true);
        if (currentAccount != 0) {
            UserConfig.getInstance(0).saveConfigImmediate(false);
        }
        MessagesStorage.getInstance(currentAccount).cleanup(true);
        ArrayList<TLRPC.User> users = new ArrayList<>();
        users.add(res.user);
        MessagesStorage.getInstance(currentAccount).putUsersAndChats(users, null, true, true);
        MessagesController.getInstance(currentAccount).putUser(res.user, false);
        ContactsController.getInstance(currentAccount).checkAppAccount();
        ConnectionsManager.getInstance(currentAccount).updateDcSettings();
        MessagesController.getInstance(currentAccount).loadAppConfig();
        if (res.future_auth_token != null) {
            AuthTokensHelper.saveLogInToken(res);
        }
        if (afterSignup) {
            MessagesController.getInstance(currentAccount).putDialogsEndReachedAfterRegistration();
        }
        final int syncedAccount = currentAccount;
        final boolean isNewAccountFlow = newAccount;
        AndroidUtilities.runOnUIThread(() -> {
            if (!UserConfig.getInstance(syncedAccount).isClientActivated()) {
                return;
            }
            MessagesController.getInstance(syncedAccount).checkPromoInfo(true);
            MessagesController.getInstance(syncedAccount).loadWebBrowserConfig();
            MessagesController.getInstance(syncedAccount).checkPeerColors(false);
            DownloadController.getInstance(syncedAccount).loadAutoDownloadConfig(true);
        }, 450L);
        AndroidUtilities.runOnUIThread(() -> {
            if (!UserConfig.getInstance(syncedAccount).isClientActivated()) {
                return;
            }
            MediaDataController.getInstance(syncedAccount).checkStickers(MediaDataController.TYPE_IMAGE);
            MediaDataController.getInstance(syncedAccount).loadStickersByEmojiOrName(
                    AndroidUtilities.STICKERS_PLACEHOLDER_PACK_NAME, false, true);
            MediaDataController.getInstance(syncedAccount).loadAttachMenuBots(false, true);
            if (!isNewAccountFlow) {
                LocaleController.getInstance().loadRemoteLanguages(syncedAccount);
            }
        }, 1100L);

        if (getParentActivity() instanceof LaunchActivity) {
            LaunchActivity la = (LaunchActivity) getParentActivity();
            if (newAccount) {
                newAccount = false;
                la.switchToAccount(currentAccount, true, obj -> {
                    Bundle args = new Bundle();
                    args.putBoolean("afterSignup", afterSignup);
                    MainTabsActivity mainTabsActivity = new MainTabsActivity();
                    mainTabsActivity.prepareDialogsActivity(args);
                    return mainTabsActivity;
                });
                UserConfig.getInstance(0).saveConfigImmediate(false);
                finishFragment();
            } else {
                Bundle args = new Bundle();
                args.putBoolean("afterSignup", afterSignup);
                MainTabsActivity mainTabsActivity = new MainTabsActivity();
                mainTabsActivity.prepareDialogsActivity(args);
                presentFragment(mainTabsActivity, true);
                NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.mainUserInfoChanged);
            }
        }
    }

    /**
     * EditText subclass that intercepts soft-keyboard backspace on an empty OTP box
     * (via InputConnection.deleteSurroundingText / sendKeyEvent) so jumping to the
     * previous box works reliably across all Android IMEs.
     */
    private static class OtpDigitEditText extends EditText {
        private Runnable onEmptyBackspace;

        OtpDigitEditText(Context context) {
            super(context);
        }

        void setOnEmptyBackspace(Runnable callback) {
            this.onEmptyBackspace = callback;
        }

        @Override
        public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
            InputConnection ic = super.onCreateInputConnection(outAttrs);
            if (ic == null) return null;
            return new InputConnectionWrapper(ic, true) {
                @Override
                public boolean deleteSurroundingText(int beforeLength, int afterLength) {
                    if (beforeLength == 1 && afterLength == 0 && length() == 0 && onEmptyBackspace != null) {
                        onEmptyBackspace.run();
                        return true;
                    }
                    return super.deleteSurroundingText(beforeLength, afterLength);
                }

                @Override
                public boolean sendKeyEvent(KeyEvent event) {
                    if (event != null && event.getAction() == KeyEvent.ACTION_DOWN
                            && event.getKeyCode() == KeyEvent.KEYCODE_DEL
                            && length() == 0 && onEmptyBackspace != null) {
                        onEmptyBackspace.run();
                        return true;
                    }
                    return super.sendKeyEvent(event);
                }
            };
        }
    }
}
