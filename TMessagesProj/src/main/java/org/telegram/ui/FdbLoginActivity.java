package org.telegram.ui;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.AuthTokensHelper;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.ContactsController;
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

/**
 * FaDianBao (发电报) native MTProto username+password login & 6-digit admin invite code registration.
 * Matches Windows EXE v4.0.1+ & iOS auth UX 100%, with zero SMS/Google dependency and
 * long-press Logo runtime server switching.
 */
public class FdbLoginActivity extends BaseFragment {

    private boolean newAccount = false;
    private boolean isRegisterMode = false;
    private boolean busy = false;

    private TextView tabLogin;
    private TextView tabRegister;
    private EditText usernameInput;
    private EditText nicknameInput;
    private EditText passwordInput;
    private EditText inviteInput;
    private TextView submitBtn;
    private TextView errorView;
    private TextView serverHint;

    public FdbLoginActivity() {
        super();
    }

    public FdbLoginActivity(int account) {
        super();
        currentAccount = account;
        newAccount = true;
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

        ScrollView scroll = new ScrollView(context);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(bgColor);

        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        int sidePad = AndroidUtilities.dp(24);
        root.setPadding(sidePad, AndroidUtilities.dp(56), sidePad, AndroidUtilities.dp(36));
        scroll.addView(root, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Black faceted paper airplane logo (long-press opens runtime server config)
        ImageView logo = new ImageView(context);
        logo.setImageResource(R.drawable.fdb_logo);
        logo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        logo.setOnLongClickListener(v -> {
            FdbConfig.showServerConfigDialog(getParentActivity());
            refreshServerHint();
            return true;
        });
        LinearLayout.LayoutParams logoLp = new LinearLayout.LayoutParams(AndroidUtilities.dp(92), AndroidUtilities.dp(92));
        root.addView(logo, logoLp);

        TextView title = new TextView(context);
        title.setText("发电报");
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 26);
        title.setTextColor(textColor);
        title.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        titleLp.topMargin = AndroidUtilities.dp(14);
        root.addView(title, titleLp);

        TextView subtitle = new TextView(context);
        subtitle.setText("私密加密即时通讯 · 私有节点直连");
        subtitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        subtitle.setTextColor(subTextColor);
        subtitle.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = AndroidUtilities.dp(4);
        subLp.bottomMargin = AndroidUtilities.dp(24);
        root.addView(subtitle, subLp);

        // Card container
        LinearLayout card = new LinearLayout(context);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable cardDrawable = new GradientDrawable();
        cardDrawable.setColor(cardBg);
        cardDrawable.setCornerRadius(AndroidUtilities.dp(18));
        card.setBackground(cardDrawable);
        card.setPadding(AndroidUtilities.dp(18), AndroidUtilities.dp(18), AndroidUtilities.dp(18), AndroidUtilities.dp(20));
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp.gravity = Gravity.CENTER_HORIZONTAL;
        root.addView(card, cardLp);

        // Mode toggle tabs
        LinearLayout tabs = new LinearLayout(context);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        tabs.setPadding(AndroidUtilities.dp(4), AndroidUtilities.dp(4), AndroidUtilities.dp(4), AndroidUtilities.dp(4));
        GradientDrawable tabsBg = new GradientDrawable();
        tabsBg.setColor(Theme.isCurrentThemeDark() ? 0xFF0E1016 : 0xFFE5E9F0);
        tabsBg.setCornerRadius(AndroidUtilities.dp(12));
        tabs.setBackground(tabsBg);

        tabLogin = makeTab(context, "账号密码登录");
        tabRegister = makeTab(context, "邀请码注册");
        tabs.addView(tabLogin, new LinearLayout.LayoutParams(0, AndroidUtilities.dp(38), 1f));
        tabs.addView(tabRegister, new LinearLayout.LayoutParams(0, AndroidUtilities.dp(38), 1f));
        LinearLayout.LayoutParams tabsLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tabsLp.bottomMargin = AndroidUtilities.dp(16);
        card.addView(tabs, tabsLp);

        tabLogin.setOnClickListener(v -> setMode(false));
        tabRegister.setOnClickListener(v -> setMode(true));

        usernameInput = makeInput(context, "请输入用户名（如 test01）", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD, inputBg, textColor, subTextColor);
        nicknameInput = makeInput(context, "显示昵称（选填）", InputType.TYPE_CLASS_TEXT, inputBg, textColor, subTextColor);
        passwordInput = makeInput(context, "请输入密码（至少 6 位）", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD, inputBg, textColor, subTextColor);
        inviteInput = makeInput(context, "管理员 6 位专属邀请码（选填或必填）", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD, inputBg, textColor, subTextColor);

        addInput(card, usernameInput);
        addInput(card, nicknameInput);
        addInput(card, passwordInput);
        addInput(card, inviteInput);

        errorView = new TextView(context);
        errorView.setTextColor(0xFFEF4444);
        errorView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        errorView.setVisibility(View.GONE);
        LinearLayout.LayoutParams errLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        errLp.topMargin = AndroidUtilities.dp(6);
        errLp.bottomMargin = AndroidUtilities.dp(4);
        card.addView(errorView, errLp);

        submitBtn = new TextView(context);
        submitBtn.setGravity(Gravity.CENTER);
        submitBtn.setTextColor(Color.WHITE);
        submitBtn.setTypeface(Typeface.DEFAULT_BOLD);
        submitBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        GradientDrawable btnBg = new GradientDrawable();
        btnBg.setColor(Theme.isCurrentThemeDark() ? 0xFF2563EB : accentBg);
        btnBg.setCornerRadius(AndroidUtilities.dp(12));
        submitBtn.setBackground(btnBg);
        submitBtn.setOnClickListener(v -> onSubmit());
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, AndroidUtilities.dp(48));
        btnLp.topMargin = AndroidUtilities.dp(14);
        card.addView(submitBtn, btnLp);

        // Server info / switch link below card
        serverHint = new TextView(context);
        serverHint.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        serverHint.setTextColor(subTextColor);
        serverHint.setGravity(Gravity.CENTER);
        serverHint.setPadding(AndroidUtilities.dp(8), AndroidUtilities.dp(16), AndroidUtilities.dp(8), AndroidUtilities.dp(8));
        serverHint.setOnClickListener(v -> {
            FdbConfig.showServerConfigDialog(getParentActivity());
            refreshServerHint();
        });
        root.addView(serverHint, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        refreshServerHint();

        setMode(false);
        fragmentView = scroll;
        return fragmentView;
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
        et.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        et.setPadding(AndroidUtilities.dp(14), AndroidUtilities.dp(12), AndroidUtilities.dp(14), AndroidUtilities.dp(12));
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(bg);
        gd.setCornerRadius(AndroidUtilities.dp(11));
        gd.setStroke(AndroidUtilities.dp(1), Theme.isCurrentThemeDark() ? 0xFF282E3D : 0xFFD6DCE5);
        et.setBackground(gd);
        return et;
    }

    private void addInput(LinearLayout parent, EditText et) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = AndroidUtilities.dp(10);
        parent.addView(et, lp);
    }

    private void refreshServerHint() {
        if (serverHint != null) {
            serverHint.setText("节点 " + FdbConfig.getServerHost() + ":" + FdbConfig.getServerPort()
                    + " · v" + FdbBuildConfig.APP_VERSION_NAME + "（长按图标或点此换服）");
        }
    }

    private void setMode(boolean register) {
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

        nicknameInput.setVisibility(register ? View.VISIBLE : View.GONE);
        inviteInput.setVisibility(register ? View.VISIBLE : View.GONE);
        submitBtn.setText(register ? "立即注册并登录" : "立即登录");
        showError(null);
    }

    private void showError(String msg) {
        if (errorView == null) return;
        if (TextUtils.isEmpty(msg)) {
            errorView.setVisibility(View.GONE);
            errorView.setText("");
        } else {
            errorView.setText(msg);
            errorView.setVisibility(View.VISIBLE);
        }
    }

    private void setBusy(boolean b) {
        busy = b;
        if (submitBtn != null) {
            submitBtn.setEnabled(!b);
            submitBtn.setAlpha(b ? 0.6f : 1f);
            submitBtn.setText(b ? "正在安全连接..." : (isRegisterMode ? "立即注册并登录" : "立即登录"));
        }
    }

    private void onSubmit() {
        if (busy) return;
        String username = usernameInput.getText().toString().trim();
        String password = passwordInput.getText().toString();
        if (TextUtils.isEmpty(username)) {
            showError("请输入用户名");
            return;
        }
        if (password.length() < 6) {
            showError("密码长度不能少于 6 位");
            return;
        }
        showError(null);
        setBusy(true);
        FdbConfig.applySavedServerToNative();

        if (!isRegisterMode) {
            TLRPC.TL_auth_signIn req = new TLRPC.TL_auth_signIn();
            req.flags = 1;
            req.phone_number = username;
            req.phone_code_hash = "fdb-login";
            req.phone_code = password;
            ConnectionsManager.getInstance(currentAccount).sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
                setBusy(false);
                if (error != null) {
                    showError(mapAuthError(error.text));
                } else if (response instanceof TLRPC.TL_auth_authorization) {
                    completeAuth((TLRPC.TL_auth_authorization) response, false);
                } else {
                    showError("登录响应异常，请检查服务器连接");
                }
            }), ConnectionsManager.RequestFlagWithoutLogin | ConnectionsManager.RequestFlagFailOnServerErrors);
        } else {
            String nickname = nicknameInput.getText().toString().trim();
            if (TextUtils.isEmpty(nickname)) {
                nickname = username;
            }
            String inviteCode = inviteInput.getText().toString().trim();
            TLRPC.TL_auth_signUp req = new TLRPC.TL_auth_signUp();
            req.phone_number = username;
            req.phone_code_hash = "fdb-signup:" + inviteCode;
            req.first_name = nickname;
            req.last_name = password;
            ConnectionsManager.getInstance(currentAccount).sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
                setBusy(false);
                if (error != null) {
                    showError(mapAuthError(error.text));
                } else if (response instanceof TLRPC.TL_auth_authorization) {
                    completeAuth((TLRPC.TL_auth_authorization) response, true);
                } else {
                    showError("注册响应异常，请重试");
                }
            }), ConnectionsManager.RequestFlagWithoutLogin | ConnectionsManager.RequestFlagFailOnServerErrors);
        }
    }

    private String mapAuthError(String code) {
        if (code == null) return "连接失败，请检查网络或长按图标核对服务器地址";
        if (code.contains("PHONE_CODE_INVALID")) return "用户名或密码不正确";
        if (code.contains("PHONE_NUMBER_UNOCCUPIED")) return "账号不存在，请先使用邀请码注册";
        if (code.contains("PHONE_NUMBER_BANNED")) return "该账号已被管理员封禁";
        if (code.contains("PHONE_NUMBER_OCCUPIED")) return "该用户名已被占用，请更换用户名";
        if (code.contains("INVITE_REQUIRED")) return "当前已开启邀请注册，请填写管理员 6 位专属邀请码";
        if (code.contains("INVITE_HASH_INVALID")) return "管理员 6 位邀请码无效或已停用";
        if (code.contains("SIGNUP_DISABLED")) return "管理员已关闭自助注册，请联系管理员开通账号";
        if (code.contains("PASSWORD_TOO_SHORT")) return "密码长度至少需要 6 位";
        return "认证失败：" + code;
    }

    private void completeAuth(TLRPC.TL_auth_authorization res, boolean afterSignup) {
        if (res == null || res.user == null) {
            showError("服务器未返回有效用户信息");
            return;
        }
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
