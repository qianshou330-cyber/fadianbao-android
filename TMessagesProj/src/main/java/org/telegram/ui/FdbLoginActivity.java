package org.telegram.ui;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.AuthTokensHelper;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.ContactsController;
import org.telegram.messenger.DownloadController;
import org.telegram.messenger.FdbBuildConfig;
import org.telegram.messenger.FdbConfig;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Locale;

/**
 * FaDianBao (发电报) native MTProto login & SMS / 6-digit admin invite code registration.
 * Features:
 * - Account / username / phone + password login
 * - Phone SMS verification code registration via TL_auth_sendCode + fdb-signup-v2 TL_auth_signUp
 * - Pre-login TL_help_getAppConfig sync for all 5 registration modes (invite_only, open, admin_only, sms_open, sms_and_invite)
 * - 60-second SMS cooldown timer, 15-second request timeout & clean cancellation in onFragmentDestroy()
 * - Back/cancel button when adding a secondary account
 * - IME_ACTION_DONE / Enter key submit
 * - Complete Chinese SMS & auth error mapping
 * - Undocumented 7-rapid-tap ops version footer escape hatch (zero visible server UI)
 */
public class FdbLoginActivity extends BaseFragment {

    private static final long AUTH_TIMEOUT_MS = 15000L;
    private static final long SMS_TIMEOUT_MS = 15000L;
    private static final int DEFAULT_SMS_COOLDOWN_SEC = 60;
    private static final int OPS_TAP_REQUIRED = 7;
    private static final long OPS_TAP_WINDOW_MS = 3000L;

    private static final int ERR_CTX_LOGIN = 0;
    private static final int ERR_CTX_SIGNUP = 1;
    private static final int ERR_CTX_SMS = 2;

    private boolean newAccount = false;
    private boolean isRegisterMode = false;
    private boolean busy = false;
    private int pendingRequestId = 0;
    private Runnable requestTimeoutRunnable = null;
    private int appConfigRequestId = 0;

    private boolean smsSending = false;
    private int smsRequestId = 0;
    private Runnable smsTimeoutRunnable = null;
    private int smsCooldownSec = 0;
    private Runnable smsCountdownRunnable = null;

    private final long[] opsTapTimestamps = new long[OPS_TAP_REQUIRED];
    private int opsTapCursor = 0;

    private LinearLayout tabsContainer;
    private TextView tabLogin;
    private TextView tabRegister;
    private EditText phoneField;
    private LinearLayout smsRow;
    private EditText smsCodeField;
    private TextView sendSmsBtn;
    private EditText usernameField;
    private EditText nicknameField;
    private EditText passwordField;
    private EditText inviteField;
    private TextView submitBtn;
    private TextView errorView;
    private TextView serverHint;

    private final Runnable fdbListener = () -> {
        refreshServerHint();
        applyRegisterVisibility();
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
        fetchPreLoginAppConfig();
        return super.onFragmentCreate();
    }

    @Override
    public void onFragmentDestroy() {
        cancelAppConfigRequest();
        cancelPendingRequest();
        cancelSmsRequest();
        stopSmsCountdown();
        FdbConfig.removeListener(fdbListener);
        super.onFragmentDestroy();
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
        cancelAppConfigRequest();
        FdbConfig.applySavedServerToNative();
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
        cancelPendingRequest();
        cancelSmsRequest();
        stopSmsCountdown();
        setBusy(false);
        showError(null);
        refreshServerHint();
        applyRegisterVisibility();
        fetchPreLoginAppConfig();
    }

    private void cancelPendingRequest() {
        if (requestTimeoutRunnable != null) {
            AndroidUtilities.cancelRunOnUIThread(requestTimeoutRunnable);
            requestTimeoutRunnable = null;
        }
        if (pendingRequestId != 0) {
            try {
                ConnectionsManager.getInstance(currentAccount).cancelRequest(pendingRequestId, true);
            } catch (Throwable ignored) {
            }
            pendingRequestId = 0;
        }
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

    @Override
    public View createView(Context context) {
        actionBar.setAddToContainer(false);

        int bgColor = Theme.getColor(Theme.key_windowBackgroundWhite);
        int textColor = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText);
        int subTextColor = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText);
        int cardBg = Theme.isCurrentThemeDark() ? 0xFF171A21 : 0xFFF3F5F8;
        int inputBg = Theme.isCurrentThemeDark() ? 0xFF0E1016 : 0xFFFFFFFF;
        int accentBg = 0xFF111827;
        int primaryBtnBg = Theme.isCurrentThemeDark() ? 0xFF2563EB : accentBg;

        ScrollView scroll = new ScrollView(context);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(bgColor);

        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        int sidePad = AndroidUtilities.dp(24);
        root.setPadding(sidePad, AndroidUtilities.dp(newAccount ? 20 : 34), sidePad, AndroidUtilities.dp(24));
        scroll.addView(root, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Top back/cancel bar when adding a secondary account
        if (newAccount) {
            LinearLayout topBar = new LinearLayout(context);
            topBar.setOrientation(LinearLayout.HORIZONTAL);
            topBar.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            TextView backBtn = new TextView(context);
            backBtn.setText("← 取消返回");
            backBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
            backBtn.setTypeface(Typeface.DEFAULT_BOLD);
            backBtn.setTextColor(Theme.isCurrentThemeDark() ? 0xFF60A5FA : 0xFF1F2937);
            backBtn.setPadding(AndroidUtilities.dp(4), AndroidUtilities.dp(10), AndroidUtilities.dp(12), AndroidUtilities.dp(10));
            backBtn.setOnClickListener(v -> {
                cancelPendingRequest();
                cancelSmsRequest();
                stopSmsCountdown();
                AndroidUtilities.hideKeyboard(fragmentView);
                finishFragment();
            });
            topBar.addView(backBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            LinearLayout.LayoutParams topLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            topLp.bottomMargin = AndroidUtilities.dp(6);
            root.addView(topBar, topLp);
        }

        // Black faceted paper airplane logo
        ImageView logo = new ImageView(context);
        logo.setImageResource(R.drawable.fdb_logo);
        logo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        LinearLayout.LayoutParams logoLp = new LinearLayout.LayoutParams(AndroidUtilities.dp(76), AndroidUtilities.dp(76));
        root.addView(logo, logoLp);

        TextView title = new TextView(context);
        title.setText(newAccount ? "添加发电报账号" : "发电报");
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 24);
        title.setTextColor(textColor);
        title.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        titleLp.topMargin = AndroidUtilities.dp(10);
        root.addView(title, titleLp);

        TextView subtitle = new TextView(context);
        subtitle.setText("安全加密即时通讯");
        subtitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        subtitle.setTextColor(subTextColor);
        subtitle.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = AndroidUtilities.dp(4);
        subLp.bottomMargin = AndroidUtilities.dp(18);
        root.addView(subtitle, subLp);

        // Card container
        LinearLayout card = new LinearLayout(context);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable cardDrawable = new GradientDrawable();
        cardDrawable.setColor(cardBg);
        cardDrawable.setCornerRadius(AndroidUtilities.dp(18));
        card.setBackground(cardDrawable);
        card.setPadding(AndroidUtilities.dp(16), AndroidUtilities.dp(14), AndroidUtilities.dp(16), AndroidUtilities.dp(16));
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp.gravity = Gravity.CENTER_HORIZONTAL;
        root.addView(card, cardLp);

        // Mode toggle tabs
        tabsContainer = new LinearLayout(context);
        tabsContainer.setOrientation(LinearLayout.HORIZONTAL);
        tabsContainer.setPadding(AndroidUtilities.dp(4), AndroidUtilities.dp(4), AndroidUtilities.dp(4), AndroidUtilities.dp(4));
        GradientDrawable tabsBg = new GradientDrawable();
        tabsBg.setColor(Theme.isCurrentThemeDark() ? 0xFF0E1016 : 0xFFE5E9F0);
        tabsBg.setCornerRadius(AndroidUtilities.dp(12));
        tabsContainer.setBackground(tabsBg);

        tabLogin = makeTab(context, "账号密码登录");
        tabRegister = makeTab(context, "新用户注册");
        tabsContainer.addView(tabLogin, new LinearLayout.LayoutParams(0, AndroidUtilities.dp(36), 1f));
        tabsContainer.addView(tabRegister, new LinearLayout.LayoutParams(0, AndroidUtilities.dp(36), 1f));
        LinearLayout.LayoutParams tabsLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tabsLp.bottomMargin = AndroidUtilities.dp(12);
        card.addView(tabsContainer, tabsLp);

        tabLogin.setOnClickListener(v -> setMode(false));
        tabRegister.setOnClickListener(v -> setMode(true));

        // Register-only phone & SMS verification code row
        phoneField = makeInput(context, "手机号（11位）", InputType.TYPE_CLASS_PHONE, inputBg, textColor, subTextColor);
        phoneField.setFilters(new InputFilter[]{new InputFilter.LengthFilter(18)});
        phoneField.setImeOptions(EditorInfo.IME_ACTION_NEXT);

        smsRow = new LinearLayout(context);
        smsRow.setOrientation(LinearLayout.HORIZONTAL);
        smsRow.setGravity(Gravity.CENTER_VERTICAL);

        smsCodeField = makeInput(context, "6 位短信验证码", InputType.TYPE_CLASS_NUMBER, inputBg, textColor, subTextColor);
        smsCodeField.setFilters(new InputFilter[]{new InputFilter.LengthFilter(6)});
        smsCodeField.setImeOptions(EditorInfo.IME_ACTION_NEXT);
        smsRow.addView(smsCodeField, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        sendSmsBtn = new TextView(context);
        sendSmsBtn.setText("获取验证码");
        sendSmsBtn.setGravity(Gravity.CENTER);
        sendSmsBtn.setSingleLine(true);
        sendSmsBtn.setMaxLines(1);
        sendSmsBtn.setTextColor(Color.WHITE);
        sendSmsBtn.setTypeface(Typeface.DEFAULT_BOLD);
        sendSmsBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        sendSmsBtn.setMinWidth(AndroidUtilities.dp(108));
        sendSmsBtn.setMinHeight(AndroidUtilities.dp(42));
        sendSmsBtn.setPadding(AndroidUtilities.dp(12), 0, AndroidUtilities.dp(12), 0);
        GradientDrawable smsBtnBg = new GradientDrawable();
        smsBtnBg.setColor(primaryBtnBg);
        smsBtnBg.setCornerRadius(AndroidUtilities.dp(11));
        sendSmsBtn.setBackground(smsBtnBg);
        sendSmsBtn.setOnClickListener(v -> onSendSmsCode());
        LinearLayout.LayoutParams smsBtnLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT);
        smsBtnLp.leftMargin = AndroidUtilities.dp(8);
        smsRow.addView(sendSmsBtn, smsBtnLp);

        usernameField = makeInput(context, "账号 / 用户名 / 手机号", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD, inputBg, textColor, subTextColor);
        nicknameField = makeInput(context, "昵称（选填）", InputType.TYPE_CLASS_TEXT, inputBg, textColor, subTextColor);
        passwordField = makeInput(context, "密码（至少 6 位）", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD, inputBg, textColor, subTextColor);
        inviteField = makeInput(context, "管理员 6 位邀请码（选填）", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD, inputBg, textColor, subTextColor);

        usernameField.setImeOptions(EditorInfo.IME_ACTION_NEXT);
        nicknameField.setImeOptions(EditorInfo.IME_ACTION_NEXT);
        passwordField.setImeOptions(EditorInfo.IME_ACTION_DONE);
        inviteField.setImeOptions(EditorInfo.IME_ACTION_DONE);

        TextView.OnEditorActionListener submitActionListener = (v, actionId, event) -> {
            boolean isEnterKey = event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER && event.getAction() == KeyEvent.ACTION_DOWN;
            if (actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_SEND || isEnterKey) {
                onSubmit();
                return true;
            }
            return false;
        };
        passwordField.setOnEditorActionListener((v, actionId, event) -> {
            if (isRegisterMode && actionId == EditorInfo.IME_ACTION_NEXT) {
                inviteField.requestFocus();
                return true;
            }
            return submitActionListener.onEditorAction(v, actionId, event);
        });
        inviteField.setOnEditorActionListener(submitActionListener);

        addInput(card, phoneField);
        LinearLayout.LayoutParams smsRowLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        smsRowLp.bottomMargin = AndroidUtilities.dp(8);
        card.addView(smsRow, smsRowLp);
        addInput(card, usernameField);
        addInput(card, nicknameField);
        addInput(card, passwordField);
        addInput(card, inviteField);

        errorView = new TextView(context);
        errorView.setTextColor(0xFFEF4444);
        errorView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        errorView.setVisibility(View.GONE);
        LinearLayout.LayoutParams errLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        errLp.topMargin = AndroidUtilities.dp(4);
        errLp.bottomMargin = AndroidUtilities.dp(4);
        card.addView(errorView, errLp);

        submitBtn = new TextView(context);
        submitBtn.setGravity(Gravity.CENTER);
        submitBtn.setTextColor(Color.WHITE);
        submitBtn.setTypeface(Typeface.DEFAULT_BOLD);
        submitBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        GradientDrawable btnBg = new GradientDrawable();
        btnBg.setColor(primaryBtnBg);
        btnBg.setCornerRadius(AndroidUtilities.dp(12));
        submitBtn.setBackground(btnBg);
        submitBtn.setOnClickListener(v -> onSubmit());
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, AndroidUtilities.dp(46));
        btnLp.topMargin = AndroidUtilities.dp(10);
        card.addView(submitBtn, btnLp);

        // Quiet version footer below card (undocumented 7-rapid-tap ops escape hatch)
        serverHint = new TextView(context);
        serverHint.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        serverHint.setTextColor(subTextColor);
        serverHint.setGravity(Gravity.CENTER);
        serverHint.setPadding(AndroidUtilities.dp(8), AndroidUtilities.dp(12), AndroidUtilities.dp(8), AndroidUtilities.dp(8));
        serverHint.setOnClickListener(v -> onVersionFooterTapped());
        root.addView(serverHint, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        refreshServerHint();

        setMode(false);
        applyRegisterVisibility();
        fragmentView = scroll;
        return fragmentView;
    }

    private boolean isSelfRegisterAllowed(FdbConfig cfg) {
        if (cfg == null || !cfg.allowUserRegister()) {
            return false;
        }
        return !"admin_only".equalsIgnoreCase(cfg.getRegistrationMode());
    }

    private boolean isSmsRequiredMode(FdbConfig cfg) {
        if (cfg == null) {
            return false;
        }
        String regMode = cfg.getRegistrationMode();
        if ("sms_open".equalsIgnoreCase(regMode) || "sms_and_invite".equalsIgnoreCase(regMode)) {
            return true;
        }
        if ("open".equalsIgnoreCase(regMode) || "invite_only".equalsIgnoreCase(regMode)
                || "invite".equalsIgnoreCase(regMode) || "admin_only".equalsIgnoreCase(regMode)) {
            return false;
        }
        return cfg.isSmsRegisterEnabled();
    }

    private boolean isInviteRequiredMode(FdbConfig cfg) {
        if (cfg == null) {
            return false;
        }
        String regMode = cfg.getRegistrationMode();
        return "invite".equalsIgnoreCase(regMode)
                || "invite_only".equalsIgnoreCase(regMode)
                || "sms_and_invite".equalsIgnoreCase(regMode);
    }

    private void applyRegisterVisibility() {
        FdbConfig cfg = FdbConfig.getInstance(currentAccount);
        boolean allowReg = isSelfRegisterAllowed(cfg);
        if (tabRegister != null) {
            tabRegister.setVisibility(allowReg ? View.VISIBLE : View.GONE);
        }
        if (!allowReg && isRegisterMode) {
            setMode(false);
            return;
        }
        boolean smsRequired = isSmsRequiredMode(cfg);
        if (smsRow != null) {
            smsRow.setVisibility(isRegisterMode && smsRequired ? View.VISIBLE : View.GONE);
        }
        if (phoneField != null && isRegisterMode) {
            phoneField.setHint(smsRequired ? "手机号（11位，必填）" : "手机号（11位）");
        }
        if (inviteField != null && isRegisterMode) {
            inviteField.setHint(isInviteRequiredMode(cfg) ? "管理员 6 位邀请码（必填）" : "管理员 6 位邀请码（选填）");
        }
    }

    private TextView makeTab(Context context, String label) {
        TextView tv = new TextView(context);
        tv.setText(label);
        tv.setGravity(Gravity.CENTER);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        return tv;
    }

    private EditText makeInput(Context context, String hint, int inputType, int bg, int fg, int hintColor) {
        EditText et = new EditText(context);
        et.setHint(hint);
        et.setInputType(inputType);
        et.setSingleLine(true);
        et.setTextColor(fg);
        et.setHintTextColor(hintColor);
        et.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);
        et.setMinHeight(AndroidUtilities.dp(42));
        et.setPadding(AndroidUtilities.dp(14), AndroidUtilities.dp(10), AndroidUtilities.dp(14), AndroidUtilities.dp(10));
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(bg);
        gd.setCornerRadius(AndroidUtilities.dp(11));
        gd.setStroke(AndroidUtilities.dp(1), Theme.isCurrentThemeDark() ? 0xFF282E3D : 0xFFD6DCE5);
        et.setBackground(gd);
        return et;
    }

    private void addInput(LinearLayout parent, EditText et) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = AndroidUtilities.dp(8);
        parent.addView(et, lp);
    }

    private void refreshServerHint() {
        if (serverHint != null) {
            serverHint.setText("发电报 v" + FdbBuildConfig.APP_VERSION_NAME);
        }
    }

    private void setMode(boolean register) {
        FdbConfig cfg = FdbConfig.getInstance(currentAccount);
        if (register && !isSelfRegisterAllowed(cfg)) {
            showError("管理员已关闭自助注册，请联系管理员开通账号");
            register = false;
        }
        isRegisterMode = register;
        int activeBg = Theme.isCurrentThemeDark() ? 0xFF2563EB : 0xFF111827;
        int inactiveText = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText);

        GradientDrawable activeDrawable = new GradientDrawable();
        activeDrawable.setColor(activeBg);
        activeDrawable.setCornerRadius(AndroidUtilities.dp(9));

        tabLogin.setBackground(register ? null : activeDrawable);
        tabLogin.setTextColor(register ? inactiveText : Color.WHITE);
        tabRegister.setBackground(register ? activeDrawable : null);
        tabRegister.setTextColor(register ? Color.WHITE : inactiveText);

        boolean smsRequired = isSmsRequiredMode(cfg);
        phoneField.setVisibility(register ? View.VISIBLE : View.GONE);
        phoneField.setHint(smsRequired ? "手机号（11位，必填）" : "手机号（11位）");
        smsRow.setVisibility(register && smsRequired ? View.VISIBLE : View.GONE);
        nicknameField.setVisibility(register ? View.VISIBLE : View.GONE);
        inviteField.setVisibility(register ? View.VISIBLE : View.GONE);

        usernameField.setHint(register ? "用户名（选填，默认用手机号）" : "账号 / 用户名 / 手机号");
        inviteField.setHint(isInviteRequiredMode(cfg) ? "管理员 6 位邀请码（必填）" : "管理员 6 位邀请码（选填）");

        passwordField.setImeOptions(register ? EditorInfo.IME_ACTION_NEXT : EditorInfo.IME_ACTION_DONE);
        submitBtn.setText(register ? "立即注册并登录" : "立即登录");
        updateSmsButtonState();
        showError(null);
    }

    private void showError(String msg) {
        if (errorView == null) return;
        if (TextUtils.isEmpty(msg)) {
            errorView.setVisibility(View.GONE);
            errorView.setText("");
        } else {
            errorView.setTextColor(0xFFEF4444);
            errorView.setText(msg);
            errorView.setVisibility(View.VISIBLE);
        }
    }

    private void showNotice(String msg) {
        if (errorView == null || TextUtils.isEmpty(msg)) return;
        errorView.setTextColor(0xFF10B981);
        errorView.setText(msg);
        errorView.setVisibility(View.VISIBLE);
    }

    private void setBusy(boolean b) {
        busy = b;
        if (submitBtn != null) {
            submitBtn.setEnabled(!b);
            submitBtn.setAlpha(b ? 0.6f : 1f);
            submitBtn.setText(b ? "正在安全连接..." : (isRegisterMode ? "立即注册并登录" : "立即登录"));
        }
        updateSmsButtonState();
    }

    private void updateSmsButtonState() {
        if (sendSmsBtn == null) return;
        if (smsSending) {
            sendSmsBtn.setEnabled(false);
            sendSmsBtn.setAlpha(0.6f);
            sendSmsBtn.setText("发送中...");
        } else if (smsCooldownSec > 0) {
            sendSmsBtn.setEnabled(false);
            sendSmsBtn.setAlpha(0.6f);
            sendSmsBtn.setText(smsCooldownSec + "s 后重发");
        } else {
            sendSmsBtn.setEnabled(!busy);
            sendSmsBtn.setAlpha(busy ? 0.6f : 1f);
            sendSmsBtn.setText("获取验证码");
        }
    }

    private void startSmsCountdown(int seconds) {
        stopSmsCountdown();
        smsCooldownSec = Math.max(1, seconds);
        updateSmsButtonState();
        smsCountdownRunnable = new Runnable() {
            @Override
            public void run() {
                if (isFinished || sendSmsBtn == null) {
                    stopSmsCountdown();
                    return;
                }
                if (smsCooldownSec <= 1) {
                    smsCooldownSec = 0;
                    smsCountdownRunnable = null;
                    updateSmsButtonState();
                    return;
                }
                smsCooldownSec--;
                updateSmsButtonState();
                AndroidUtilities.runOnUIThread(this, 1000L);
            }
        };
        AndroidUtilities.runOnUIThread(smsCountdownRunnable, 1000L);
    }

    private static String normalizeChinaMobile(String raw) {
        if (raw == null) {
            return "";
        }
        String cleaned = raw.trim().replaceAll("[\\s\\-()]+", "");
        if (cleaned.startsWith("+86")) {
            cleaned = cleaned.substring(3);
        } else if (cleaned.startsWith("0086")) {
            cleaned = cleaned.substring(4);
        } else if (cleaned.startsWith("86") && cleaned.length() == 13) {
            cleaned = cleaned.substring(2);
        }
        return cleaned;
    }

    private static boolean isValidChinaMobile(String phone) {
        if (phone == null || phone.length() != 11) {
            return false;
        }
        if (phone.charAt(0) != '1') {
            return false;
        }
        char second = phone.charAt(1);
        if (second < '3' || second > '9') {
            return false;
        }
        for (int i = 2; i < 11; i++) {
            char c = phone.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    private static String maskPhone(String phone) {
        if (phone != null && phone.length() == 11) {
            return phone.substring(0, 3) + "****" + phone.substring(7);
        }
        return phone != null ? phone : "";
    }

    private static String encodeQueryComponent(String value) {
        return Uri.encode(value != null ? value : "");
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

    private void onSendSmsCode() {
        if (smsSending || smsCooldownSec > 0 || busy) return;
        FdbConfig cfg = FdbConfig.getInstance(currentAccount);
        if (!isSelfRegisterAllowed(cfg)) {
            showError("管理员已关闭自助注册，请联系管理员开通账号");
            return;
        }
        if (!isSmsRequiredMode(cfg)) {
            showError("当前未开启短信验证码注册");
            return;
        }
        String phone = normalizeChinaMobile(phoneField.getText().toString());
        if (!isValidChinaMobile(phone)) {
            showError("请输入有效的 11 位中国大陆手机号");
            phoneField.requestFocus();
            return;
        }
        showError(null);
        cancelSmsRequest();
        smsSending = true;
        updateSmsButtonState();
        FdbConfig.applySavedServerToNative();

        final int[] smsReqIdHolder = new int[1];
        smsTimeoutRunnable = () -> {
            if (!smsSending || smsRequestId == 0 || smsRequestId != smsReqIdHolder[0]) {
                return;
            }
            cancelSmsRequest();
            updateSmsButtonState();
            if (isRegisterMode) {
                showError("获取验证码超时，请检查网络连接后重试");
            }
        };
        AndroidUtilities.runOnUIThread(smsTimeoutRunnable, SMS_TIMEOUT_MS);

        TLRPC.TL_auth_sendCode req = new TLRPC.TL_auth_sendCode();
        req.phone_number = "sms:" + phone;
        req.api_id = BuildVars.APP_ID;
        req.api_hash = BuildVars.APP_HASH;
        req.settings = new TLRPC.TL_codeSettings();

        smsReqIdHolder[0] = ConnectionsManager.getInstance(currentAccount).sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (isFinished || smsRequestId == 0 || smsRequestId != smsReqIdHolder[0]) {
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
                    updateSmsButtonState();
                }
                if (isRegisterMode) {
                    showError(mapAuthError(error.text, ERR_CTX_SMS));
                }
            } else if (response instanceof TLRPC.auth_SentCode) {
                TLRPC.auth_SentCode sent = (TLRPC.auth_SentCode) response;
                int cooldown = sent.timeout > 0 ? sent.timeout : DEFAULT_SMS_COOLDOWN_SEC;
                startSmsCountdown(cooldown);
                if (isRegisterMode) {
                    showNotice("短信验证码已发送至 " + maskPhone(phone) + "，请注意查收");
                    if (smsCodeField != null) {
                        smsCodeField.requestFocus();
                    }
                }
            } else {
                updateSmsButtonState();
                if (isRegisterMode) {
                    showError("短信验证码响应异常，请稍后重试");
                }
            }
        }), ConnectionsManager.RequestFlagWithoutLogin | ConnectionsManager.RequestFlagFailOnServerErrors);
        smsRequestId = smsReqIdHolder[0];
    }

    private void onSubmit() {
        if (busy) return;
        FdbConfig cfg = FdbConfig.getInstance(currentAccount);
        if (isRegisterMode && !isSelfRegisterAllowed(cfg)) {
            showError("管理员已关闭自助注册，请联系管理员开通账号");
            return;
        }
        String password = passwordField.getText().toString();
        if (!isRegisterMode) {
            String account = usernameField.getText().toString().trim();
            if (TextUtils.isEmpty(account)) {
                showError("请输入账号、用户名或手机号");
                return;
            }
            if (password.length() < 6) {
                showError("密码长度不能少于 6 位");
                return;
            }
            AndroidUtilities.hideKeyboard(fragmentView);
            showError(null);
            cancelPendingRequest();
            setBusy(true);
            FdbConfig.applySavedServerToNative();

            final int[] reqIdHolder = new int[1];
            requestTimeoutRunnable = () -> {
                if (!busy || pendingRequestId == 0 || pendingRequestId != reqIdHolder[0]) {
                    return;
                }
                cancelPendingRequest();
                setBusy(false);
                showError("连接超时，请检查网络连接后重试");
            };
            AndroidUtilities.runOnUIThread(requestTimeoutRunnable, AUTH_TIMEOUT_MS);

            TLRPC.TL_auth_signIn req = new TLRPC.TL_auth_signIn();
            req.flags = 1;
            req.phone_number = account;
            req.phone_code_hash = "fdb-login";
            req.phone_code = password;
            reqIdHolder[0] = ConnectionsManager.getInstance(currentAccount).sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
                if (isFinished || pendingRequestId == 0 || pendingRequestId != reqIdHolder[0]) {
                    return;
                }
                if (requestTimeoutRunnable != null) {
                    AndroidUtilities.cancelRunOnUIThread(requestTimeoutRunnable);
                    requestTimeoutRunnable = null;
                }
                pendingRequestId = 0;
                setBusy(false);
                if (error != null) {
                    showError(mapAuthError(error.text, ERR_CTX_LOGIN));
                } else if (response instanceof TLRPC.TL_auth_authorization) {
                    completeAuth((TLRPC.TL_auth_authorization) response, false);
                } else {
                    showError("登录响应异常，请检查网络连接后重试");
                }
            }), ConnectionsManager.RequestFlagWithoutLogin | ConnectionsManager.RequestFlagFailOnServerErrors);
            pendingRequestId = reqIdHolder[0];
        } else {
            String phone = normalizeChinaMobile(phoneField.getText().toString());
            String smsCode = smsCodeField.getText().toString().replaceAll("\\s+", "");
            String username = usernameField.getText().toString().trim();
            String nickname = nicknameField.getText().toString().trim();
            String inviteCode = inviteField.getText().toString().replaceAll("\\s+", "");

            boolean smsRequired = isSmsRequiredMode(cfg);
            boolean inviteRequired = isInviteRequiredMode(cfg);

            if (smsRequired) {
                if (!isValidChinaMobile(phone)) {
                    showError("请输入有效的 11 位中国大陆手机号");
                    phoneField.requestFocus();
                    return;
                }
                if (smsCode.length() != 6) {
                    showError("请先获取并输入 6 位短信验证码");
                    smsCodeField.requestFocus();
                    return;
                }
            } else {
                if (TextUtils.isEmpty(phone) && TextUtils.isEmpty(username)) {
                    showError("请填写 11 位手机号或用户名");
                    return;
                }
                if (!TextUtils.isEmpty(phone) && !isValidChinaMobile(phone)) {
                    showError("请输入有效的 11 位中国大陆手机号");
                    phoneField.requestFocus();
                    return;
                }
            }
            if (password.length() < 6) {
                showError("密码长度不能少于 6 位");
                passwordField.requestFocus();
                return;
            }
            if (inviteRequired && TextUtils.isEmpty(inviteCode)) {
                showError("当前已开启邀请注册，请填写管理员 6 位专属邀请码");
                inviteField.requestFocus();
                return;
            }

            String effectiveUsername = !TextUtils.isEmpty(username) ? username : phone;
            String effectiveNickname = !TextUtils.isEmpty(nickname) ? nickname : effectiveUsername;

            AndroidUtilities.hideKeyboard(fragmentView);
            showError(null);
            cancelPendingRequest();
            setBusy(true);
            FdbConfig.applySavedServerToNative();

            final int[] reqIdHolder = new int[1];
            requestTimeoutRunnable = () -> {
                if (!busy || pendingRequestId == 0 || pendingRequestId != reqIdHolder[0]) {
                    return;
                }
                cancelPendingRequest();
                setBusy(false);
                showError("连接超时，请检查网络连接后重试");
            };
            AndroidUtilities.runOnUIThread(requestTimeoutRunnable, AUTH_TIMEOUT_MS);

            TLRPC.TL_auth_signUp req = new TLRPC.TL_auth_signUp();
            req.phone_number = effectiveUsername;
            req.phone_code_hash = "fdb-signup-v2:phone=" + encodeQueryComponent(phone)
                    + "&code=" + encodeQueryComponent(smsCode)
                    + "&invite=" + encodeQueryComponent(inviteCode);
            req.first_name = effectiveNickname;
            req.last_name = password;
            reqIdHolder[0] = ConnectionsManager.getInstance(currentAccount).sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
                if (isFinished || pendingRequestId == 0 || pendingRequestId != reqIdHolder[0]) {
                    return;
                }
                if (requestTimeoutRunnable != null) {
                    AndroidUtilities.cancelRunOnUIThread(requestTimeoutRunnable);
                    requestTimeoutRunnable = null;
                }
                pendingRequestId = 0;
                setBusy(false);
                if (error != null) {
                    showError(mapAuthError(error.text, ERR_CTX_SIGNUP));
                } else if (response instanceof TLRPC.TL_auth_authorization) {
                    completeAuth((TLRPC.TL_auth_authorization) response, true);
                } else {
                    showError("注册响应异常，请重试");
                }
            }), ConnectionsManager.RequestFlagWithoutLogin | ConnectionsManager.RequestFlagFailOnServerErrors);
            pendingRequestId = reqIdHolder[0];
        }
    }

    private String mapAuthError(String code, int ctx) {
        if (TextUtils.isEmpty(code)) return "连接超时，请检查网络连接后重试";
        String upper = code.toUpperCase(Locale.US);
        if (upper.contains("SMS_REQUIRED")) {
            return "请先获取并输入 6 位短信验证码";
        }
        if (upper.contains("PHONE_CODE_EXPIRED")) {
            return "短信验证码已过期，请重新获取验证码";
        }
        if (upper.contains("PHONE_CODE_INVALID")) {
            if (ctx == ERR_CTX_LOGIN) {
                return "账号或密码不正确";
            }
            return "短信验证码不正确，请核对后重试";
        }
        if (upper.contains("PASSWORD_HASH_INVALID") || upper.contains("INVALID_CREDENTIALS")) {
            return "账号或密码不正确";
        }
        if (upper.contains("SMS_DISABLED")) {
            return "当前未开启短信验证码注册，请使用管理员邀请码注册或联系管理员";
        }
        if (upper.contains("SMS_SEND_FAILED")) {
            return "短信验证码发送失败，请稍后重试或联系管理员";
        }
        if (upper.contains("PHONE_NUMBER_UNOCCUPIED") || upper.contains("USER_NOT_FOUND") || upper.contains("USERNAME_NOT_FOUND")) {
            return "账号不存在，请先注册新账号";
        }
        if (upper.contains("PHONE_NUMBER_BANNED") || upper.contains("USER_DEACTIVATED") || upper.contains("USER_BANNED")) {
            return "该账号已被管理员封禁或停用";
        }
        if (upper.contains("PHONE_NUMBER_OCCUPIED")) {
            if (ctx == ERR_CTX_SMS) {
                return "该手机号已注册，请直接返回登录";
            }
            return "该手机号或用户名已被注册，请更换或直接登录";
        }
        if (upper.contains("USERNAME_OCCUPIED")) {
            return "该用户名已被占用，请更换用户名";
        }
        if (upper.contains("PHONE_NUMBER_INVALID")) {
            if (ctx == ERR_CTX_SMS) {
                return "手机号格式无效，请输入 11 位中国大陆手机号";
            }
            if (ctx == ERR_CTX_SIGNUP) {
                return "手机号或用户名格式无效（手机号需为 11 位，用户名仅支持字母、数字和下划线）";
            }
            return "账号格式无效，请输入正确的用户名或手机号";
        }
        if (upper.contains("USERNAME_INVALID")) {
            return "用户名格式无效（仅支持字母、数字和下划线）";
        }
        if (upper.contains("INVITE_REQUIRED")) {
            return "当前已开启邀请注册，请填写管理员 6 位专属邀请码";
        }
        if (upper.contains("INVITE_HASH_INVALID") || upper.contains("INVITE_CODE_INVALID") || upper.contains("INVITE_INVALID")) {
            return "管理员 6 位邀请码无效或已停用";
        }
        if (upper.contains("SIGNUP_DISABLED") || upper.contains("REGISTER_DISABLED")) {
            return "管理员已关闭自助注册，请联系管理员开通账号";
        }
        if (upper.contains("PASSWORD_TOO_SHORT") || upper.contains("FIRSTNAME_INVALID")) {
            return "密码长度至少需要 6 位，或昵称格式无效";
        }
        if (upper.contains("FLOOD_WAIT")) {
            int sec = parseFloodWaitSeconds(code);
            if (sec > 0) {
                return "操作过于频繁，请 " + sec + " 秒后再试";
            }
            return "尝试过于频繁，请稍候 1 分钟再试";
        }
        if (upper.contains("AUTH_KEY_UNREGISTERED") || upper.contains("SESSION_REVOKED")) {
            return "安全会话已失效，请重新登录";
        }
        if (upper.contains("TIMEOUT") || upper.contains("NETWORK") || upper.contains("CONNECT")) {
            return "连接超时，请检查网络连接后重试";
        }
        return (ctx == ERR_CTX_SMS ? "获取验证码失败：" : "认证失败：") + code;
    }

    private void completeAuth(TLRPC.TL_auth_authorization res, boolean afterSignup) {
        if (res == null || res.user == null) {
            showError("服务器未返回有效用户信息");
            return;
        }
        cancelAppConfigRequest();
        cancelSmsRequest();
        stopSmsCountdown();
        // Clear any stale FdbConfig state on this account slot before loading fresh appConfig
        FdbConfig.getInstance(currentAccount).clearAccountState();

        MessagesController.getInstance(currentAccount).cleanup();
        ConnectionsManager.getInstance(currentAccount).setUserId(res.user.id);
        UserConfig.getInstance(currentAccount).clearConfig();
        MessagesController.getInstance(currentAccount).cleanup();
        UserConfig.getInstance(currentAccount).syncContacts = false;
        UserConfig.getInstance(currentAccount).setCurrentUser(res.user);
        UserConfig.getInstance(currentAccount).saveConfig(true);
        MessagesStorage.getInstance(currentAccount).cleanup(true);
        ArrayList<TLRPC.User> users = new ArrayList<>();
        users.add(res.user);
        MessagesStorage.getInstance(currentAccount).putUsersAndChats(users, null, true, true);
        MessagesController.getInstance(currentAccount).putUser(res.user, false);
        ContactsController.getInstance(currentAccount).checkAppAccount();
        MessagesController.getInstance(currentAccount).checkPromoInfo(true);
        ConnectionsManager.getInstance(currentAccount).updateDcSettings();
        MessagesController.getInstance(currentAccount).loadAppConfig();
        MessagesController.getInstance(currentAccount).loadWebBrowserConfig();
        MessagesController.getInstance(currentAccount).checkPeerColors(false);
        // D-P0-4: immediately pull server auto-download settings (FileSizeMax=0) right after login
        DownloadController.getInstance(currentAccount).loadAutoDownloadConfig(true);
        if (res.future_auth_token != null) {
            AuthTokensHelper.saveLogInToken(res);
        }
        if (afterSignup) {
            MessagesController.getInstance(currentAccount).putDialogsEndReachedAfterRegistration();
        }
        MediaDataController.getInstance(currentAccount).loadStickersByEmojiOrName(
                AndroidUtilities.STICKERS_PLACEHOLDER_PACK_NAME, false, true);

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
                finishFragment();
            } else {
                Bundle args = new Bundle();
                args.putBoolean("afterSignup", afterSignup);
                MainTabsActivity mainTabsActivity = new MainTabsActivity();
                mainTabsActivity.prepareDialogsActivity(args);
                presentFragment(mainTabsActivity, true);
                NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.mainUserInfoChanged);
                LocaleController.getInstance().loadRemoteLanguages(currentAccount);
            }
        }
    }
}
