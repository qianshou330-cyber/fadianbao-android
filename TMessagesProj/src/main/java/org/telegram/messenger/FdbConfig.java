package org.telegram.messenger;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.KeyEvent;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.content.FileProvider;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.Theme;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * FaDianBao (发电报) centralized enterprise feature flags (48 flags),
 * runtime server override (SharedPreferences + async fdb_server.json),
 * admin 6-digit invite code, screenshot protection, and real in-app APK updater.
 */
public class FdbConfig {

    private static final String PREF_SERVER = "fdb_server_config";
    private static final String KEY_SERVER_HOST = "mtproto_host";
    private static final String KEY_SERVER_PORT = "mtproto_port";
    private static final String KEY_PUBLIC_BASE_URL = "public_base_url";
    private static final String KEY_LOGIN_LOGO_TGS_URL = "login_logo_tgs_url";
    private static final String KEY_LOGIN_LOGO_CACHED_URL = "login_logo_cached_url";
    private static final String KEY_MINIAPP_INSECURE_HOSTS = "fdb_miniapp_insecure_hosts";
    private static final String LOGIN_LOGO_CACHE_FILENAME = "fdb_login_logo.tgs";
    private static final int LOGIN_LOGO_MAX_BYTES = 2 * 1024 * 1024;

    private static final FdbConfig[] INSTANCES = new FdbConfig[UserConfig.MAX_ACCOUNT_COUNT];
    private static final Set<Runnable> LISTENERS = new CopyOnWriteArraySet<>();
    private static final AtomicBoolean UPDATE_CHECK_IN_FLIGHT = new AtomicBoolean(false);
    private static final AtomicBoolean UPDATE_DOWNLOAD_IN_FLIGHT = new AtomicBoolean(false);
    private static final AtomicBoolean PUBLIC_CONFIG_FETCH_IN_FLIGHT = new AtomicBoolean(false);
    private static final AtomicBoolean LOGIN_LOGO_DOWNLOAD_IN_FLIGHT = new AtomicBoolean(false);

    // Cached values from external fdb_server.json (loaded off main thread to avoid ANR/StrictMode)
    private static volatile boolean externalJsonLoaded = false;
    private static volatile boolean externalJsonLoading = false;
    private static volatile String extServerHost = "";
    private static volatile int extServerPort = 0;
    private static volatile String extPublicBaseUrl = "";

    private static final Map<String, Boolean> DEFAULT_FLAGS;
    static {
        Map<String, Boolean> m = new HashMap<>();
        // Media sending (8)
        m.put("allow_send_image", true);
        m.put("allow_send_original_image", true);
        m.put("allow_send_file", true);
        m.put("allow_send_voice", true);
        m.put("allow_send_video", true);
        m.put("allow_stickers_and_gif", true);
        m.put("allow_gif_search", true);
        m.put("allow_link_preview", true);
        // Interactive content (5)
        m.put("allow_create_poll", true);
        m.put("allow_todo_lists", true);
        m.put("allow_stories", true);
        m.put("allow_reactions", true);
        m.put("allow_message_translate", true);
        // Calls & meetings (4) — hidden globally by default, dynamically toggleable via appConfig
        m.put("allow_voice_call", false);
        m.put("allow_video_call", false);
        m.put("allow_screen_share", true);
        m.put("allow_group_call", false);
        // Social & groups (13)
        m.put("allow_add_contact", true);
        m.put("allow_stranger_dm", false);
        m.put("allow_create_group", true);
        m.put("allow_create_channel", true);
        m.put("allow_group_invite_link", true);
        m.put("allow_group_join_requests", true);
        m.put("allow_multi_invites", true);
        m.put("allow_view_group_members", true);
        m.put("allow_forum_topics", true);
        m.put("allow_global_search", true);
        m.put("allow_quick_replies", true);
        m.put("allow_shared_folders", true);
        m.put("allow_channel_stats", true);
        // Message actions (6)
        m.put("allow_message_edit", true);
        m.put("allow_message_recall", true);
        m.put("allow_forward_messages", true);
        m.put("allow_pin_messages", true);
        m.put("allow_auto_delete", true);
        m.put("allow_clear_history", true);
        // Content security (3)
        m.put("global_protect_content", false);
        m.put("allow_media_download", true);
        m.put("allow_user_reports", true);
        // Account & profile (6)
        m.put("allow_change_profile", true);
        m.put("allow_change_avatar", true);
        m.put("allow_change_username", true);
        m.put("allow_multi_account", true);
        m.put("allow_saved_messages", true);
        m.put("allow_user_register", true);
        // Presence & receipts (3)
        m.put("allow_typing_indicator", true);
        m.put("allow_online_presence", true);
        m.put("allow_read_receipts", true);
        DEFAULT_FLAGS = Collections.unmodifiableMap(m);
    }

    private final int currentAccount;
    private final Map<String, Boolean> flags = new HashMap<>(DEFAULT_FLAGS);
    private boolean isAdmin = false;
    private String adminInviteCode = "";
    private String serverVersion = FdbBuildConfig.APP_VERSION_NAME;
    private boolean smsRegisterEnabled = true;
    private String registrationMode = "";
    // Round 5: one-time username lock & contact note length (per-viewer appConfig keys)
    private boolean usernameLocked = false;
    private boolean usernameOneTimeOnly = true;
    private int contactNoteLengthLimit = 256;
    // Round 7: server-whitelisted mini-app hosts allowed to bypass non-standard SSL errors
    private final Set<String> miniAppInsecureHosts = new HashSet<>();

    public static FdbConfig getInstance(int account) {
        int idx = Math.max(0, Math.min(account, UserConfig.MAX_ACCOUNT_COUNT - 1));
        FdbConfig inst = INSTANCES[idx];
        if (inst == null) {
            synchronized (FdbConfig.class) {
                inst = INSTANCES[idx];
                if (inst == null) {
                    inst = new FdbConfig(idx);
                    INSTANCES[idx] = inst;
                }
            }
        }
        return inst;
    }

    public static void addListener(Runnable r) {
        if (r != null) {
            LISTENERS.add(r);
        }
    }

    public static void removeListener(Runnable r) {
        if (r != null) {
            LISTENERS.remove(r);
        }
    }

    private static void notifyListeners(int account) {
        AndroidUtilities.runOnUIThread(() -> {
            if (account >= 0 && account < UserConfig.MAX_ACCOUNT_COUNT) {
                try {
                    NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.fdbFlagsUpdated);
                } catch (Throwable ignored) {
                }
            }
            try {
                NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.fdbFlagsUpdated, account);
            } catch (Throwable ignored) {
            }
            for (Runnable r : LISTENERS) {
                try {
                    r.run();
                } catch (Throwable ignored) {
                }
            }
        });
    }

    private FdbConfig(int account) {
        this.currentAccount = account;
        loadFromPrefs();
        preloadExternalServerJsonAsync();
    }

    private SharedPreferences getPrefs() {
        if (ApplicationLoader.applicationContext == null) {
            return null;
        }
        return ApplicationLoader.applicationContext.getSharedPreferences("fdb_config_" + currentAccount, Context.MODE_PRIVATE);
    }

    private void loadFromPrefs() {
        SharedPreferences prefs = getPrefs();
        if (prefs == null) return;
        synchronized (this) {
            for (Map.Entry<String, Boolean> e : DEFAULT_FLAGS.entrySet()) {
                flags.put(e.getKey(), prefs.getBoolean("fdb_" + e.getKey(), e.getValue()));
            }
            isAdmin = prefs.getBoolean("fdb_is_admin", false);
            adminInviteCode = prefs.getString("fdb_admin_invite_code", "");
            serverVersion = prefs.getString("fdb_version", FdbBuildConfig.APP_VERSION_NAME);
            smsRegisterEnabled = prefs.getBoolean("fdb_sms_register_enabled", true);
            registrationMode = prefs.getString("fdb_registration_mode", "");
            usernameLocked = prefs.getBoolean("fdb_username_locked", false);
            usernameOneTimeOnly = prefs.getBoolean("fdb_username_one_time_only", true);
            contactNoteLengthLimit = prefs.getInt("fdb_contact_note_length_limit", 256);
            miniAppInsecureHosts.clear();
            Set<String> savedHosts = prefs.getStringSet(KEY_MINIAPP_INSECURE_HOSTS, null);
            if (savedHosts != null) {
                for (String h : savedHosts) {
                    String normalized = normalizeHost(h);
                    if (!TextUtils.isEmpty(normalized)) {
                        miniAppInsecureHosts.add(normalized);
                    }
                }
            }
        }
    }

    /**
     * Clear all per-account cached flags, admin status, and personal 6-digit invite code
     * on logout or account wipe so sensitive admin data never leaks across accounts.
     */
    public void clearAccountState() {
        synchronized (this) {
            flags.clear();
            flags.putAll(DEFAULT_FLAGS);
            isAdmin = false;
            adminInviteCode = "";
            serverVersion = FdbBuildConfig.APP_VERSION_NAME;
            smsRegisterEnabled = true;
            registrationMode = "";
            usernameLocked = false;
            usernameOneTimeOnly = true;
            contactNoteLengthLimit = 256;
            miniAppInsecureHosts.clear();
        }
        Utilities.globalQueue.postRunnable(() -> {
            try {
                SharedPreferences prefs = getPrefs();
                if (prefs != null) {
                    prefs.edit().clear().apply();
                }
            } catch (Throwable ignored) {
            }
        });
        notifyListeners(currentAccount);
    }

    public void applyAppConfig(TLRPC.TL_jsonObject object) {
        if (object == null || object.value == null) return;
        final Map<String, Boolean> toSaveBool = new HashMap<>();
        final Map<String, String> toSaveStr = new HashMap<>();
        final Map<String, Integer> toSaveInt = new HashMap<>();
        Set<String> toSaveInsecureHosts = null;
        boolean foundAny = false;
        boolean hasLoginLogoTgsUrl = false;
        String loginLogoTgsUrl = "";
        synchronized (this) {
            for (int i = 0, n = object.value.size(); i < n; i++) {
                TLRPC.TL_jsonObjectValue kv = object.value.get(i);
                if (kv == null || kv.key == null || kv.value == null) continue;
                String k = kv.key;
                if ("fdb_is_admin".equals(k) && kv.value instanceof TLRPC.TL_jsonBool) {
                    isAdmin = ((TLRPC.TL_jsonBool) kv.value).value;
                    toSaveBool.put("fdb_is_admin", isAdmin);
                    if (!isAdmin) {
                        adminInviteCode = "";
                        toSaveStr.put("fdb_admin_invite_code", "");
                    }
                    foundAny = true;
                } else if ("fdb_admin_invite_code".equals(k) && kv.value instanceof TLRPC.TL_jsonString) {
                    adminInviteCode = ((TLRPC.TL_jsonString) kv.value).value;
                    toSaveStr.put("fdb_admin_invite_code", adminInviteCode);
                    foundAny = true;
                } else if ("fdb_version".equals(k) && kv.value instanceof TLRPC.TL_jsonString) {
                    serverVersion = ((TLRPC.TL_jsonString) kv.value).value;
                    toSaveStr.put("fdb_version", serverVersion);
                    foundAny = true;
                } else if ("fdb_sms_register_enabled".equals(k) && kv.value instanceof TLRPC.TL_jsonBool) {
                    smsRegisterEnabled = ((TLRPC.TL_jsonBool) kv.value).value;
                    toSaveBool.put("fdb_sms_register_enabled", smsRegisterEnabled);
                    foundAny = true;
                } else if ("fdb_registration_mode".equals(k) && kv.value instanceof TLRPC.TL_jsonString) {
                    registrationMode = ((TLRPC.TL_jsonString) kv.value).value;
                    toSaveStr.put("fdb_registration_mode", registrationMode);
                    foundAny = true;
                } else if ("fdb_login_logo_tgs_url".equals(k)) {
                    if (kv.value instanceof TLRPC.TL_jsonString) {
                        loginLogoTgsUrl = ((TLRPC.TL_jsonString) kv.value).value;
                        hasLoginLogoTgsUrl = true;
                    } else if (kv.value instanceof TLRPC.TL_jsonNull) {
                        loginLogoTgsUrl = "";
                        hasLoginLogoTgsUrl = true;
                    }
                } else if (KEY_MINIAPP_INSECURE_HOSTS.equals(k)) {
                    Set<String> parsed = new HashSet<>();
                    if (kv.value instanceof TLRPC.TL_jsonArray) {
                        TLRPC.TL_jsonArray arr = (TLRPC.TL_jsonArray) kv.value;
                        if (arr.value != null) {
                            for (int j = 0, m = arr.value.size(); j < m; j++) {
                                TLRPC.JSONValue elem = arr.value.get(j);
                                if (elem instanceof TLRPC.TL_jsonString) {
                                    String normalized = normalizeHost(((TLRPC.TL_jsonString) elem).value);
                                    if (!TextUtils.isEmpty(normalized)) {
                                        parsed.add(normalized);
                                    }
                                }
                            }
                        }
                    } else if (kv.value instanceof TLRPC.TL_jsonString) {
                        String raw = ((TLRPC.TL_jsonString) kv.value).value;
                        if (!TextUtils.isEmpty(raw)) {
                            String trimmed = raw.trim();
                            if (trimmed.startsWith("[")) {
                                try {
                                    JSONArray jsonArr = new JSONArray(trimmed);
                                    for (int j = 0; j < jsonArr.length(); j++) {
                                        String normalized = normalizeHost(jsonArr.optString(j, ""));
                                        if (!TextUtils.isEmpty(normalized)) {
                                            parsed.add(normalized);
                                        }
                                    }
                                } catch (Throwable ignored) {
                                }
                            } else {
                                for (String part : trimmed.split(",")) {
                                    String normalized = normalizeHost(part);
                                    if (!TextUtils.isEmpty(normalized)) {
                                        parsed.add(normalized);
                                    }
                                }
                            }
                        }
                    }
                    miniAppInsecureHosts.clear();
                    miniAppInsecureHosts.addAll(parsed);
                    toSaveInsecureHosts = new HashSet<>(parsed);
                    foundAny = true;
                } else if ("fdb_username_locked".equals(k) && kv.value instanceof TLRPC.TL_jsonBool) {
                    usernameLocked = ((TLRPC.TL_jsonBool) kv.value).value;
                    toSaveBool.put("fdb_username_locked", usernameLocked);
                    foundAny = true;
                } else if ("fdb_username_one_time_only".equals(k) && kv.value instanceof TLRPC.TL_jsonBool) {
                    usernameOneTimeOnly = ((TLRPC.TL_jsonBool) kv.value).value;
                    toSaveBool.put("fdb_username_one_time_only", usernameOneTimeOnly);
                    foundAny = true;
                } else if ("contact_note_length_limit".equals(k) && kv.value instanceof TLRPC.TL_jsonNumber) {
                    int limit = (int) ((TLRPC.TL_jsonNumber) kv.value).value;
                    if (limit > 0) {
                        contactNoteLengthLimit = limit;
                        toSaveInt.put("fdb_contact_note_length_limit", limit);
                        foundAny = true;
                    }
                } else if (k.startsWith("fdb_") && kv.value instanceof TLRPC.TL_jsonBool) {
                    String flagName = k.substring(4);
                    if (DEFAULT_FLAGS.containsKey(flagName)) {
                        boolean v = ((TLRPC.TL_jsonBool) kv.value).value;
                        flags.put(flagName, v);
                        toSaveBool.put(k, v);
                        foundAny = true;
                    }
                }
            }
        }
        if (hasLoginLogoTgsUrl) {
            updateLoginLogoTgsUrl(loginLogoTgsUrl);
        }
        if (foundAny) {
            final Set<String> finalSaveInsecureHosts = toSaveInsecureHosts;
            Utilities.globalQueue.postRunnable(() -> {
                try {
                    SharedPreferences prefs = getPrefs();
                    if (prefs != null) {
                        SharedPreferences.Editor editor = prefs.edit();
                        for (Map.Entry<String, Boolean> e : toSaveBool.entrySet()) {
                            editor.putBoolean(e.getKey(), e.getValue());
                        }
                        for (Map.Entry<String, String> e : toSaveStr.entrySet()) {
                            editor.putString(e.getKey(), e.getValue());
                        }
                        for (Map.Entry<String, Integer> e : toSaveInt.entrySet()) {
                            editor.putInt(e.getKey(), e.getValue());
                        }
                        if (finalSaveInsecureHosts != null) {
                            editor.putStringSet(KEY_MINIAPP_INSECURE_HOSTS, finalSaveInsecureHosts);
                        }
                        editor.apply();
                    }
                } catch (Throwable ignored) {
                }
            });
            notifyListeners(currentAccount);
        }
    }

    public synchronized boolean isAllowed(String key) {
        Boolean v = flags.get(key);
        if (v != null) {
            return v;
        }
        Boolean def = DEFAULT_FLAGS.get(key);
        return def == null || def;
    }

    public synchronized boolean isAdmin() {
        return isAdmin;
    }

    public synchronized String getAdminInviteCode() {
        if (!isAdmin) {
            return "";
        }
        return adminInviteCode != null ? adminInviteCode : "";
    }

    public synchronized String getServerVersion() {
        return serverVersion != null ? serverVersion : FdbBuildConfig.APP_VERSION_NAME;
    }

    public synchronized boolean isSmsRegisterEnabled() {
        return smsRegisterEnabled;
    }

    public synchronized String getRegistrationMode() {
        return registrationMode != null ? registrationMode : "";
    }

    /** Username already set once by a non-admin → read-only. Admins are never locked. */
    public synchronized boolean isUsernameLocked() {
        return usernameLocked && !isAdmin;
    }

    /** Server policy: a username can only be set once (non-admin). */
    public synchronized boolean isUsernameOneTimeOnly() {
        return usernameOneTimeOnly && !isAdmin;
    }

    /** Locally mark the username as locked right after the first successful set. */
    public void markUsernameLocked() {
        synchronized (this) {
            if (isAdmin || !usernameOneTimeOnly) {
                return;
            }
            usernameLocked = true;
        }
        Utilities.globalQueue.postRunnable(() -> {
            try {
                SharedPreferences prefs = getPrefs();
                if (prefs != null) {
                    prefs.edit().putBoolean("fdb_username_locked", true).apply();
                }
            } catch (Throwable ignored) {
            }
        });
        notifyListeners(currentAccount);
    }

    public synchronized int getContactNoteLengthLimit() {
        return contactNoteLengthLimit > 0 ? contactNoteLengthLimit : 256;
    }

    private static String normalizeHost(String raw) {
        if (TextUtils.isEmpty(raw)) {
            return "";
        }
        String s = raw.trim().toLowerCase(Locale.US);
        if (s.contains("://")) {
            try {
                Uri u = Uri.parse(s);
                if (u != null && !TextUtils.isEmpty(u.getHost())) {
                    s = u.getHost().trim().toLowerCase(Locale.US);
                }
            } catch (Throwable ignored) {
            }
        }
        while (s.endsWith(".")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    public synchronized boolean isMiniAppInsecureSslAllowed(String host) {
        if (miniAppInsecureHosts.isEmpty() || TextUtils.isEmpty(host)) {
            return false;
        }
        String normalized = normalizeHost(host);
        return !TextUtils.isEmpty(normalized) && miniAppInsecureHosts.contains(normalized);
    }

    public static boolean isMiniAppInsecureSslAllowed(int account, String host) {
        return getInstance(account).isMiniAppInsecureSslAllowed(host);
    }

    public static final String USERNAME_LOCKED_TEXT = "用户名仅支持设置一次，已锁定不可修改；如需变更请联系管理员";
    public static final String USERNAME_ONE_TIME_CONFIRM_TEXT = "用户名只能设置一次，设置后不可修改";

    /**
     * Map FaDianBao-specific server RPC errors to friendly Simplified Chinese text.
     * Returns null when the error is not one of ours so callers keep stock handling.
     */
    public static String mapFdbError(String text) {
        if (text == null) {
            return null;
        }
        if (text.contains("USERNAME_CHANGE_LOCKED")) {
            return USERNAME_LOCKED_TEXT;
        }
        if (text.contains("CHAT_WRITE_FORBIDDEN") || text.contains("USER_MUTED") || text.contains("USER_BANNED_IN_CHANNEL")) {
            return "您已被禁言";
        }
        if (text.contains("CHAT_FORWARDS_RESTRICTED")) {
            return "对方已开启禁止转发";
        }
        if (text.contains("USER_DEACTIVATED_BAN") || text.contains("ACCOUNT_FROZEN")) {
            return "账号已冻结，请联系客服解冻";
        }
        return null;
    }

    // ── Strictly Orthogonal Content Protection Helpers (Zero Client Admin Bypass) ──

    /**
     * Global protect content (uniformly obeys server appConfig; server already evaluates AdminBypassFlags).
     * Blocks forward + copy + save/export + openForView + enforces FLAG_SECURE.
     */
    public boolean isGlobalProtectContent() {
        return isAllowed("global_protect_content");
    }

    /**
     * FLAG_SECURE screenshot/screen-recording lock is driven strictly by global_protect_content.
     */
    public boolean shouldBlockScreenshots() {
        return isGlobalProtectContent();
    }

    /**
     * Forwarding is blocked when allow_forward_messages=false OR global_protect_content=true.
     * Turning off allow_forward_messages alone NEVER blocks text copy, delete, or media viewing/saving.
     */
    public boolean isForwardAllowed() {
        return isAllowed("allow_forward_messages") && !isGlobalProtectContent();
    }

    /**
     * Media saving/export/external open/document auto-download restriction.
     * Inline viewing of photos and stickers in chat bubbles remains allowed when only allow_media_download=false.
     */
    public boolean isMediaDownloadRestricted() {
        return !isAllowed("allow_media_download") || isGlobalProtectContent();
    }

    // ── Typed Getters for All 48 Enterprise Feature Flags ────────────────────

    // Media sending (8)
    public boolean allowSendImage() { return isAllowed("allow_send_image"); }
    public boolean allowSendOriginalImage() { return isAllowed("allow_send_original_image"); }
    public boolean allowSendFile() { return isAllowed("allow_send_file"); }
    public boolean allowSendVoice() { return isAllowed("allow_send_voice"); }
    public boolean allowSendVideo() { return isAllowed("allow_send_video"); }
    public boolean allowStickersAndGif() { return isAllowed("allow_stickers_and_gif"); }
    public boolean allowGifSearch() { return isAllowed("allow_gif_search"); }
    public boolean allowLinkPreview() { return isAllowed("allow_link_preview"); }

    // Interactive content (5)
    public boolean allowCreatePoll() { return isAllowed("allow_create_poll"); }
    public boolean allowTodoLists() { return isAllowed("allow_todo_lists"); }
    public boolean allowStories() { return isAllowed("allow_stories"); }
    public boolean allowReactions() { return isAllowed("allow_reactions"); }
    public boolean allowMessageTranslate() { return isAllowed("allow_message_translate"); }

    // Calls & meetings (4)
    public boolean allowVoiceCall() { return isAllowed("allow_voice_call"); }
    public boolean allowVideoCall() { return isAllowed("allow_video_call"); }
    public boolean allowScreenShare() { return isAllowed("allow_screen_share"); }
    public boolean allowGroupCall() { return isAllowed("allow_group_call"); }

    // Social & groups (13)
    public boolean allowAddContact() { return isAllowed("allow_add_contact"); }
    public boolean allowStrangerDm() { return isAllowed("allow_stranger_dm"); }
    public boolean allowCreateGroup() { return isAllowed("allow_create_group"); }
    public boolean allowCreateChannel() { return isAllowed("allow_create_channel"); }
    public boolean allowGroupInviteLink() { return isAllowed("allow_group_invite_link"); }
    public boolean allowGroupJoinRequests() { return isAllowed("allow_group_join_requests"); }
    public boolean allowMultiInvites() { return isAllowed("allow_multi_invites"); }
    public boolean allowViewGroupMembers() { return isAllowed("allow_view_group_members"); }
    public boolean allowForumTopics() { return isAllowed("allow_forum_topics"); }
    public boolean allowGlobalSearch() { return isAllowed("allow_global_search"); }
    public boolean allowQuickReplies() { return isAllowed("allow_quick_replies"); }
    public boolean allowSharedFolders() { return isAllowed("allow_shared_folders"); }
    public boolean allowChannelStats() { return isAllowed("allow_channel_stats"); }

    // Message actions (6)
    public boolean allowMessageEdit() { return isAllowed("allow_message_edit"); }
    public boolean allowMessageRecall() { return isAllowed("allow_message_recall"); }
    public boolean allowForwardMessages() { return isAllowed("allow_forward_messages"); }
    public boolean allowPinMessages() { return isAllowed("allow_pin_messages"); }
    public boolean allowAutoDelete() { return isAllowed("allow_auto_delete"); }
    public boolean allowClearHistory() { return isAllowed("allow_clear_history"); }

    // Content security (3)
    public boolean allowMediaDownload() { return isAllowed("allow_media_download"); }
    public boolean allowUserReports() { return isAllowed("allow_user_reports"); }

    // Account & profile (6)
    public boolean allowChangeProfile() { return isAllowed("allow_change_profile"); }
    public boolean allowChangeAvatar() { return isAllowed("allow_change_avatar"); }
    public boolean allowChangeUsername() { return isAllowed("allow_change_username"); }
    public boolean allowMultiAccount() { return isAllowed("allow_multi_account"); }
    public boolean allowSavedMessages() { return isAllowed("allow_saved_messages"); }
    public boolean allowUserRegister() { return isAllowed("allow_user_register"); }

    // Presence & receipts (3)
    public boolean allowTypingIndicator() { return isAllowed("allow_typing_indicator"); }
    public boolean allowOnlinePresence() { return isAllowed("allow_online_presence"); }
    public boolean allowReadReceipts() { return isAllowed("allow_read_receipts"); }

    public static void showRestrictedToast(Context context, String message) {
        Context ctx = context != null ? context : ApplicationLoader.applicationContext;
        if (ctx == null) return;
        AndroidUtilities.runOnUIThread(() -> {
            try {
                Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show();
            } catch (Throwable ignored) {
            }
        });
    }

    // ── Runtime Server Override (SharedPreferences + async fdb_server.json) ──

    private static SharedPreferences getServerPrefs() {
        if (ApplicationLoader.applicationContext == null) return null;
        return ApplicationLoader.applicationContext.getSharedPreferences(PREF_SERVER, Context.MODE_PRIVATE);
    }

    public static void preloadExternalServerJsonAsync() {
        if (externalJsonLoaded || externalJsonLoading) {
            return;
        }
        externalJsonLoading = true;
        Utilities.globalQueue.postRunnable(() -> {
            try {
                readExternalServerJsonIntoCache();
            } finally {
                externalJsonLoaded = true;
                externalJsonLoading = false;
            }
            applySavedServerToNative();
        });
    }

    private static void readExternalServerJsonIntoCache() {
        try {
            if (ApplicationLoader.applicationContext == null) return;
            File dir = ApplicationLoader.applicationContext.getExternalFilesDir(null);
            if (dir == null) return;
            File f = new File(dir, "fdb_server.json");
            if (!f.exists() || !f.isFile()) return;
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    sb.append(line);
                }
            }
            JSONObject ext = new JSONObject(sb.toString());
            String h = ext.optString("host", "").trim();
            int p = ext.optInt("port", 0);
            String u = ext.optString("public_base_url", "").trim().replaceAll("/+$", "");
            if (isValidHost(h)) {
                extServerHost = h;
            }
            if (p >= 1 && p <= 65535) {
                extServerPort = p;
            }
            if (!TextUtils.isEmpty(u) && isValidHttpUrl(u)) {
                extPublicBaseUrl = u;
            }
        } catch (Throwable ignored) {
        }
    }

    public static boolean isValidHost(String host) {
        if (TextUtils.isEmpty(host)) return false;
        String h = host.trim();
        if (h.length() > 255) return false;
        if (h.contains("://") || h.contains("/") || h.contains("?") || h.contains("#") || h.contains("@") || h.contains(" ")) {
            return false;
        }
        for (int i = 0; i < h.length(); i++) {
            char c = h.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '.' || c == '-' || c == ':' || c == '[' || c == ']';
            if (!ok) return false;
        }
        return true;
    }

    public static boolean isValidHttpUrl(String url) {
        if (TextUtils.isEmpty(url)) return false;
        try {
            URI uri = URI.create(url.trim());
            String scheme = uri.getScheme();
            return ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                    && !TextUtils.isEmpty(uri.getHost());
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static String derivePublicBaseUrl(String newHost, String explicitUrl, String previousBaseUrl) {
        if (!TextUtils.isEmpty(explicitUrl)) {
            String trimmed = explicitUrl.trim().replaceAll("/+$", "");
            if (isValidHttpUrl(trimmed)) {
                return trimmed;
            }
        }
        String template = !TextUtils.isEmpty(previousBaseUrl) ? previousBaseUrl : FdbBuildConfig.DEFAULT_PUBLIC_BASE_URL;
        String scheme = "http";
        int port = 18800;
        boolean explicitPort = true;
        try {
            URI uri = URI.create(template.trim());
            if (!TextUtils.isEmpty(uri.getScheme())) {
                scheme = uri.getScheme().toLowerCase(Locale.US);
            }
            int p = uri.getPort();
            if (p > 0) {
                port = p;
                explicitPort = true;
            } else {
                explicitPort = false;
            }
        } catch (Throwable ignored) {
        }
        String formattedHost = newHost.contains(":") && !newHost.startsWith("[") ? ("[" + newHost + "]") : newHost;
        if (explicitPort) {
            return scheme + "://" + formattedHost + ":" + port;
        }
        return scheme + "://" + formattedHost;
    }

    public static String getServerHost() {
        SharedPreferences p = getServerPrefs();
        if (p != null) {
            String saved = p.getString(KEY_SERVER_HOST, "");
            if (!TextUtils.isEmpty(saved)) return saved.trim();
        }
        if (!externalJsonLoaded) {
            preloadExternalServerJsonAsync();
        }
        if (!TextUtils.isEmpty(extServerHost)) {
            return extServerHost;
        }
        return FdbBuildConfig.DEFAULT_HOST;
    }

    public static int getServerPort() {
        SharedPreferences p = getServerPrefs();
        if (p != null) {
            int saved = p.getInt(KEY_SERVER_PORT, 0);
            if (saved >= 1 && saved <= 65535) return saved;
        }
        if (!externalJsonLoaded) {
            preloadExternalServerJsonAsync();
        }
        if (extServerPort >= 1 && extServerPort <= 65535) {
            return extServerPort;
        }
        return FdbBuildConfig.DEFAULT_PORT;
    }

    public static String getPublicBaseUrl() {
        SharedPreferences p = getServerPrefs();
        if (p != null) {
            String saved = p.getString(KEY_PUBLIC_BASE_URL, "");
            if (!TextUtils.isEmpty(saved)) return saved.trim().replaceAll("/+$", "");
        }
        if (!externalJsonLoaded) {
            preloadExternalServerJsonAsync();
        }
        if (!TextUtils.isEmpty(extPublicBaseUrl)) {
            return extPublicBaseUrl;
        }
        if (!TextUtils.isEmpty(extServerHost)) {
            return derivePublicBaseUrl(extServerHost, "", FdbBuildConfig.DEFAULT_PUBLIC_BASE_URL);
        }
        return FdbBuildConfig.DEFAULT_PUBLIC_BASE_URL.replaceAll("/+$", "");
    }

    public static void applySavedServerToNative() {
        try {
            ConnectionsManager.native_setFdbServer(getServerHost(), getServerPort());
        } catch (Throwable t) {
            FileLog.e(t);
        }
    }

    public static void saveServerOverride(String host, int port, String baseUrl) {
        saveServerOverride(null, host, port, baseUrl);
    }

    /**
     * Apply runtime server switch cleanly:
     * - Validates host & port (1..65535)
     * - Auto-derives publicBaseUrl preserving scheme & port unless explicitly overridden
     * - Overwrites all 5 DC address vectors immediately
     * - If the endpoint changed while logged in, performs clean local logout of all active accounts
     *   (clearing FdbConfig, auth keys, and routing to FdbLoginActivity) so zero zombie session occurs.
     */
    public static boolean saveServerOverride(Activity activity, String host, int port, String baseUrl) {
        final String prevHost = getServerHost();
        final int prevPort = getServerPort();
        final String prevBaseUrl = getPublicBaseUrl();

        final boolean resetToDefault = TextUtils.isEmpty(host);
        if (!resetToDefault) {
            String trimmedHost = host.trim();
            if (!isValidHost(trimmedHost)) {
                showRestrictedToast(activity, "服务器主机格式无效（请输入合法 IP 或域名）");
                return false;
            }
            if (port < 1 || port > 65535) {
                showRestrictedToast(activity, "服务端口必须在 1 到 65535 之间");
                return false;
            }
            if (!TextUtils.isEmpty(baseUrl) && !isValidHttpUrl(baseUrl.trim())) {
                showRestrictedToast(activity, "更新地址格式无效（需以 http:// 或 https:// 开头）");
                return false;
            }
            host = trimmedHost;
        }

        SharedPreferences p = getServerPrefs();
        if (p != null) {
            SharedPreferences.Editor ed = p.edit();
            if (resetToDefault) {
                ed.remove(KEY_SERVER_HOST);
                ed.remove(KEY_SERVER_PORT);
                ed.remove(KEY_PUBLIC_BASE_URL);
            } else {
                ed.putString(KEY_SERVER_HOST, host);
                ed.putInt(KEY_SERVER_PORT, port);
                String resolvedBaseUrl = derivePublicBaseUrl(host, baseUrl, prevBaseUrl);
                ed.putString(KEY_PUBLIC_BASE_URL, resolvedBaseUrl);
            }
            ed.apply();
        }

        final String activeHost = getServerHost();
        final int activePort = getServerPort();
        final boolean endpointChanged = !TextUtils.equals(prevHost, activeHost) || prevPort != activePort;

        applySavedServerToNative();
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            try {
                ConnectionsManager cm = ConnectionsManager.getInstance(a);
                for (int dc = 1; dc <= 5; dc++) {
                    cm.applyDatacenterAddress(dc, activeHost, activePort);
                }
            } catch (Throwable ignored) {
            }
        }

        if (endpointChanged) {
            clearCachedLoginLogo();
            AndroidUtilities.runOnUIThread(() -> {
                for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                    try {
                        FdbConfig.getInstance(a).clearAccountState();
                        if (UserConfig.getInstance(a).isClientActivated()) {
                            // Local clean logout (type=2 resets auth keys without waiting on dead old server)
                            MessagesController.getInstance(a).performLogout(2);
                        } else {
                            ConnectionsManager.getInstance(a).cleanup(true);
                        }
                    } catch (Throwable t) {
                        FileLog.e(t);
                    }
                }
                notifyListeners(UserConfig.selectedAccount);
            });
        } else {
            notifyListeners(UserConfig.selectedAccount);
        }
        return true;
    }

    private static boolean isActivityAlive(Activity activity) {
        return activity != null && !activity.isFinishing() && !activity.isDestroyed();
    }

    private static void showSafeToast(String message, int duration) {
        Context ctx = ApplicationLoader.applicationContext;
        if (ctx == null || TextUtils.isEmpty(message)) return;
        AndroidUtilities.runOnUIThread(() -> {
            try {
                Toast.makeText(ctx, message, duration).show();
            } catch (Throwable ignored) {
            }
        });
    }

    private static boolean isValidSha256(String sha) {
        if (TextUtils.isEmpty(sha) || sha.length() != 64) {
            return false;
        }
        for (int i = 0; i < 64; i++) {
            char c = sha.charAt(i);
            boolean hex = (c >= '0' && c <= '9')
                    || (c >= 'a' && c <= 'f')
                    || (c >= 'A' && c <= 'F');
            if (!hex) return false;
        }
        return true;
    }

    public static void showServerConfigDialog(Activity activity) {
        showServerConfigDialog(activity, null);
    }

    public static void showServerConfigDialog(Activity activity, Runnable onSaved) {
        if (!isActivityAlive(activity)) return;
        final String currentHost = getServerHost();
        final int currentPort = getServerPort();
        final String currentUrl = getPublicBaseUrl();

        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = AndroidUtilities.dp(20);
        box.setPadding(pad, AndroidUtilities.dp(10), pad, AndroidUtilities.dp(4));

        TextView hint = new TextView(activity);
        hint.setText("切换新服务地址后将自动退出当前登录状态。");
        hint.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        hint.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
        box.addView(hint);

        final EditText hostInput = new EditText(activity);
        hostInput.setHint("服务器地址或域名");
        hostInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        hostInput.setText(currentHost);
        hostInput.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        hostInput.setSingleLine(true);
        hostInput.setTextColor(Theme.getColor(Theme.key_dialogTextBlack));
        hostInput.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText));
        LinearLayout.LayoutParams lpHost = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lpHost.topMargin = AndroidUtilities.dp(12);
        box.addView(hostInput, lpHost);

        final EditText portInput = new EditText(activity);
        portInput.setHint("服务端口（1-65535）");
        portInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        portInput.setText(String.valueOf(currentPort));
        portInput.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        portInput.setSingleLine(true);
        portInput.setTextColor(Theme.getColor(Theme.key_dialogTextBlack));
        portInput.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText));
        LinearLayout.LayoutParams lpPort = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lpPort.topMargin = AndroidUtilities.dp(10);
        box.addView(portInput, lpPort);

        final EditText urlInput = new EditText(activity);
        urlInput.setHint("更新服务地址（留空时自动推导）");
        urlInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        urlInput.setText(currentUrl);
        urlInput.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        urlInput.setSingleLine(true);
        urlInput.setTextColor(Theme.getColor(Theme.key_dialogTextBlack));
        urlInput.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText));
        LinearLayout.LayoutParams lpUrl = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lpUrl.topMargin = AndroidUtilities.dp(10);
        box.addView(urlInput, lpUrl);

        final AlertDialog[] dialogHolder = new AlertDialog[1];

        TextView resetRow = new TextView(activity);
        resetRow.setText("恢复默认配置");
        resetRow.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        resetRow.setTextColor(Theme.getColor(Theme.key_dialogTextBlue2));
        resetRow.setPadding(0, AndroidUtilities.dp(10), AndroidUtilities.dp(8), AndroidUtilities.dp(6));
        resetRow.setOnClickListener(v -> {
            saveServerOverride(activity, "", 0, "");
            showSafeToast("已恢复默认服务配置", Toast.LENGTH_SHORT);
            if (onSaved != null) {
                onSaved.run();
            }
            if (dialogHolder[0] != null) {
                try {
                    dialogHolder[0].dismiss();
                } catch (Throwable ignored) {
                }
            }
        });
        LinearLayout.LayoutParams lpReset = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lpReset.topMargin = AndroidUtilities.dp(4);
        box.addView(resetRow, lpReset);

        AlertDialog.Builder builder = new AlertDialog.Builder(activity);
        builder.setTitle("服务连接配置");
        builder.setView(box);
        builder.setPositiveButton("保存并重连", (dialog, which) -> {
            String h = hostInput.getText().toString().trim();
            String portRaw = portInput.getText().toString().trim();
            int p = -1;
            try {
                p = Integer.parseInt(portRaw);
            } catch (Throwable ignored) {
            }
            if (TextUtils.isEmpty(h) || !isValidHost(h)) {
                showSafeToast("服务器地址无效，请输入合法地址或域名", Toast.LENGTH_SHORT);
                return;
            }
            if (p < 1 || p > 65535) {
                showSafeToast("端口号无效，请输入 1-65535 之间的数字", Toast.LENGTH_SHORT);
                return;
            }
            String u = urlInput.getText().toString().trim();
            // If host changed and user left urlInput untouched, auto-derive URL preserving scheme & port!
            if (!TextUtils.equals(h, currentHost) && TextUtils.equals(u, currentUrl)) {
                u = "";
            }
            if (!TextUtils.isEmpty(u) && !isValidHttpUrl(u)) {
                showSafeToast("更新地址格式无效（需以 http:// 或 https:// 开头）", Toast.LENGTH_SHORT);
                return;
            }
            if (saveServerOverride(activity, h, p, u)) {
                showSafeToast("已切换服务配置", Toast.LENGTH_LONG);
                if (onSaved != null) {
                    onSaved.run();
                }
                try {
                    dialog.dismiss();
                } catch (Throwable ignored) {
                }
            }
        });
        builder.setNegativeButton("取消", (dialog, which) -> {
            try {
                dialog.dismiss();
            } catch (Throwable ignored) {
            }
        });
        AlertDialog dlg = builder.create();
        dlg.setDismissDialogByButtons(false);
        dialogHolder[0] = dlg;
        try {
            dlg.show();
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    public static void copyToClipboard(Context context, String label, String text) {
        if (context == null || TextUtils.isEmpty(text)) return;
        ClipboardManager cm = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText(label, text));
        }
    }

    // ── Cloud Login Logo (.tgs / Lottie JSON) Hot-Swap & Cache ───────────────

    /**
     * Fetch /api/v1/config/public asynchronously to sync pre-login branding
     * (including optional cloud fdb_login_logo_tgs_url) without blocking UI.
     */
    public static void fetchPublicConfigAsync() {
        final String url = getPublicBaseUrl() + "/api/v1/config/public";
        if (!isValidHttpUrl(url)) {
            return;
        }
        if (!PUBLIC_CONFIG_FETCH_IN_FLIGHT.compareAndSet(false, true)) {
            return;
        }
        Utilities.globalQueue.postRunnable(() -> {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setConnectTimeout(6000);
                conn.setReadTimeout(6000);
                conn.setRequestMethod("GET");
                if (conn.getResponseCode() != 200) {
                    return;
                }
                StringBuilder sb = new StringBuilder();
                try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        sb.append(line);
                        if (sb.length() > 131072) {
                            break;
                        }
                    }
                }
                JSONObject json = new JSONObject(sb.toString());
                JSONObject source = json;
                if (!source.has("fdb_login_logo_tgs_url")) {
                    JSONObject nestedData = json.optJSONObject("data");
                    JSONObject nestedCfg = json.optJSONObject("config");
                    if (nestedData != null && nestedData.has("fdb_login_logo_tgs_url")) {
                        source = nestedData;
                    } else if (nestedCfg != null && nestedCfg.has("fdb_login_logo_tgs_url")) {
                        source = nestedCfg;
                    }
                }
                if (source.has("fdb_login_logo_tgs_url")) {
                    String logoUrl = source.isNull("fdb_login_logo_tgs_url")
                            ? ""
                            : source.optString("fdb_login_logo_tgs_url", "");
                    updateLoginLogoTgsUrl(logoUrl);
                }
            } catch (Throwable ignored) {
            } finally {
                PUBLIC_CONFIG_FETCH_IN_FLIGHT.set(false);
                if (conn != null) {
                    conn.disconnect();
                }
            }
        });
    }

    /**
     * Returns the locally cached cloud login logo file (context.getCacheDir()/fdb_login_logo.tgs)
     * when a cloud URL is configured and the cached asset is present and non-empty; otherwise null.
     */
    public static File getCachedLoginLogoFile() {
        Context ctx = ApplicationLoader.applicationContext;
        if (ctx == null) {
            return null;
        }
        SharedPreferences p = getServerPrefs();
        if (p == null) {
            return null;
        }
        String configuredUrl = p.getString(KEY_LOGIN_LOGO_TGS_URL, "");
        if (TextUtils.isEmpty(configuredUrl)) {
            return null;
        }
        File f = new File(ctx.getCacheDir(), LOGIN_LOGO_CACHE_FILENAME);
        if (f.exists() && f.isFile() && f.length() > 0 && f.length() <= LOGIN_LOGO_MAX_BYTES) {
            return f;
        }
        return null;
    }

    public static void clearCachedLoginLogo() {
        SharedPreferences p = getServerPrefs();
        if (p != null) {
            p.edit()
                    .remove(KEY_LOGIN_LOGO_TGS_URL)
                    .remove(KEY_LOGIN_LOGO_CACHED_URL)
                    .apply();
        }
        Utilities.globalQueue.postRunnable(() -> {
            try {
                Context ctx = ApplicationLoader.applicationContext;
                if (ctx != null) {
                    File f = new File(ctx.getCacheDir(), LOGIN_LOGO_CACHE_FILENAME);
                    if (f.exists()) {
                        f.delete();
                    }
                    File tmp = new File(ctx.getCacheDir(), LOGIN_LOGO_CACHE_FILENAME + ".tmp");
                    if (tmp.exists()) {
                        tmp.delete();
                    }
                }
            } catch (Throwable ignored) {
            }
        });
    }

    /**
     * Persist and asynchronously download-and-cache an optional cloud login logo (.tgs / .json).
     * Passing an empty string clears the cloud override so the built-in raw animation is used.
     */
    public static void updateLoginLogoTgsUrl(String rawUrl) {
        String trimmed = rawUrl != null ? rawUrl.trim() : "";
        if (TextUtils.isEmpty(trimmed)) {
            clearCachedLoginLogo();
            return;
        }
        final String resolvedUrl = resolveUpdateUrl(trimmed);
        if (!isValidHttpUrl(resolvedUrl)) {
            return;
        }
        SharedPreferences p = getServerPrefs();
        Context ctx = ApplicationLoader.applicationContext;
        if (p == null || ctx == null) {
            return;
        }
        String alreadyCachedUrl = p.getString(KEY_LOGIN_LOGO_CACHED_URL, "");
        File cacheFile = new File(ctx.getCacheDir(), LOGIN_LOGO_CACHE_FILENAME);
        p.edit().putString(KEY_LOGIN_LOGO_TGS_URL, resolvedUrl).apply();
        if (TextUtils.equals(resolvedUrl, alreadyCachedUrl)
                && cacheFile.exists()
                && cacheFile.isFile()
                && cacheFile.length() > 0) {
            return;
        }
        if (!LOGIN_LOGO_DOWNLOAD_IN_FLIGHT.compareAndSet(false, true)) {
            return;
        }
        Utilities.globalQueue.postRunnable(() -> {
            try {
                if (downloadLoginLogoToCache(resolvedUrl, cacheFile)) {
                    SharedPreferences prefs = getServerPrefs();
                    if (prefs != null && TextUtils.equals(resolvedUrl, prefs.getString(KEY_LOGIN_LOGO_TGS_URL, ""))) {
                        prefs.edit().putString(KEY_LOGIN_LOGO_CACHED_URL, resolvedUrl).apply();
                    }
                }
            } catch (Throwable e) {
                FileLog.e(e);
            } finally {
                LOGIN_LOGO_DOWNLOAD_IN_FLIGHT.set(false);
            }
        });
    }

    private static boolean downloadLoginLogoToCache(String urlStr, File targetFile) {
        if (!isValidHttpUrl(urlStr) || targetFile == null) {
            return false;
        }
        File tmpFile = new File(targetFile.getParentFile(), targetFile.getName() + ".tmp");
        HttpURLConnection conn = null;
        try {
            String currentUrl = urlStr;
            boolean connectedOk = false;
            for (int redirect = 0; redirect < 5; redirect++) {
                conn = (HttpURLConnection) new URL(currentUrl).openConnection();
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(12000);
                conn.setRequestMethod("GET");
                int code = conn.getResponseCode();
                if (code == HttpURLConnection.HTTP_MOVED_PERM
                        || code == HttpURLConnection.HTTP_MOVED_TEMP
                        || code == HttpURLConnection.HTTP_SEE_OTHER
                        || code == 307 || code == 308) {
                    String location = conn.getHeaderField("Location");
                    conn.disconnect();
                    conn = null;
                    if (TextUtils.isEmpty(location)) {
                        return false;
                    }
                    String nextUrl = new URL(new URL(currentUrl), location).toString();
                    if (!isValidHttpUrl(nextUrl)) {
                        return false;
                    }
                    currentUrl = nextUrl;
                    continue;
                }
                if (code != 200) {
                    return false;
                }
                connectedOk = true;
                break;
            }
            if (!connectedOk || conn == null) {
                return false;
            }
            long contentLen = conn.getContentLengthLong();
            if (contentLen > LOGIN_LOGO_MAX_BYTES) {
                return false;
            }
            byte[] buf = new byte[8192];
            int total = 0;
            byte b0 = 0;
            byte b1 = 0;
            boolean haveHeader = false;
            try (InputStream is = conn.getInputStream(); FileOutputStream fos = new FileOutputStream(tmpFile)) {
                int read;
                while ((read = is.read(buf)) != -1) {
                    if (total + read > LOGIN_LOGO_MAX_BYTES) {
                        tmpFile.delete();
                        return false;
                    }
                    if (!haveHeader && read > 0) {
                        if (total == 0) {
                            b0 = buf[0];
                            if (read >= 2) {
                                b1 = buf[1];
                                haveHeader = true;
                            }
                        } else if (total == 1) {
                            b1 = buf[0];
                            haveHeader = true;
                        }
                    }
                    fos.write(buf, 0, read);
                    total += read;
                }
                fos.getFD().sync();
            }
            if (total < 16 || !haveHeader) {
                tmpFile.delete();
                return false;
            }
            boolean isGzip = (b0 == (byte) 0x1f && b1 == (byte) 0x8b);
            boolean isJson = (b0 == '{' || b0 == ' ' || b0 == '\n' || b0 == '\r' || b0 == '\t');
            if (!isGzip && !isJson) {
                tmpFile.delete();
                return false;
            }
            if (targetFile.exists() && !targetFile.delete()) {
                tmpFile.delete();
                return false;
            }
            if (!tmpFile.renameTo(targetFile)) {
                tmpFile.delete();
                return false;
            }
            return true;
        } catch (Throwable e) {
            if (tmpFile.exists()) {
                tmpFile.delete();
            }
            return false;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    // ── Real In-App Updater (/api/v1/updater/check?platform=android) ─────────

    public static void checkAppUpdate(Activity activity, boolean manual) {
        if (!isActivityAlive(activity)) return;
        if (UPDATE_DOWNLOAD_IN_FLIGHT.get()) {
            if (manual) {
                showSafeToast("正在下载更新包，请稍候", Toast.LENGTH_SHORT);
            }
            return;
        }
        if (!UPDATE_CHECK_IN_FLIGHT.compareAndSet(false, true)) {
            if (manual) {
                showSafeToast("正在检查更新，请稍候", Toast.LENGTH_SHORT);
            }
            return;
        }
        final String checkUrl = getPublicBaseUrl()
                + "/api/v1/updater/check?platform=android&version_code="
                + FdbBuildConfig.APP_VERSION_CODE
                + "&version=" + Uri.encode(FdbBuildConfig.APP_VERSION_NAME);
        if (!isValidHttpUrl(checkUrl)) {
            UPDATE_CHECK_IN_FLIGHT.set(false);
            if (manual) {
                showSafeToast("暂时无法检查更新，请稍后重试", Toast.LENGTH_SHORT);
            }
            return;
        }
        Utilities.globalQueue.postRunnable(() -> {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(checkUrl).openConnection();
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(8000);
                conn.setRequestMethod("GET");
                int code = conn.getResponseCode();
                if (code != 200) {
                    if (manual) {
                        showSafeToast("检查更新失败，请稍后重试", Toast.LENGTH_SHORT);
                    }
                    return;
                }
                StringBuilder sb = new StringBuilder();
                try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        sb.append(line);
                    }
                }
                JSONObject json = new JSONObject(sb.toString());
                boolean hasUpdate = json.optBoolean("has_update", false);
                JSONObject rel = json.optJSONObject("release");
                if (hasUpdate && rel != null) {
                    final String verName = rel.optString("version_name", json.optString("version_name", ""));
                    final String dlUrl = resolveUpdateUrl(rel.optString("download_url", json.optString("download_url", "")));
                    String fb = rel.optString("fallback_url", "");
                    if (TextUtils.isEmpty(fb)) fb = rel.optString("mirror_url", "");
                    if (TextUtils.isEmpty(fb)) fb = json.optString("fallback_url", "");
                    String resolvedFb = resolveUpdateUrl(fb);
                    final String fallbackUrl = isValidHttpUrl(resolvedFb) ? resolvedFb : "";
                    String sha = rel.optString("sha256", "");
                    if (TextUtils.isEmpty(sha)) sha = json.optString("sha256", "");
                    final String expectedSha256 = sha.trim();
                    final String changelog = rel.optString("changelog", json.optString("release_notes", "修复已知问题并优化使用体验"));
                    final boolean force = rel.optBoolean("force_update", json.optBoolean("force_update", false));
                    if (!TextUtils.isEmpty(dlUrl) && isValidHttpUrl(dlUrl)) {
                        if (!isValidSha256(expectedSha256)) {
                            FileLog.e("FdbUpdater: rejected update manifest with missing/invalid sha256");
                            if (manual) {
                                showSafeToast("更新信息暂不可用，请稍后重试", Toast.LENGTH_LONG);
                            }
                            return;
                        }
                        AndroidUtilities.runOnUIThread(() ->
                                showUpdatePromptDialog(activity, verName, changelog, dlUrl, fallbackUrl, expectedSha256, force));
                        return;
                    }
                }
                if (manual) {
                    showSafeToast("当前版本已是最新 v" + FdbBuildConfig.APP_VERSION_NAME, Toast.LENGTH_LONG);
                }
            } catch (Throwable e) {
                FileLog.e(e);
                if (manual) {
                    showSafeToast("网络连接异常，暂时无法检查更新", Toast.LENGTH_SHORT);
                }
            } finally {
                UPDATE_CHECK_IN_FLIGHT.set(false);
                if (conn != null) conn.disconnect();
            }
        });
    }

    private static String resolveUpdateUrl(String raw) {
        if (TextUtils.isEmpty(raw)) return "";
        String trimmed = raw.trim();
        if (trimmed.startsWith("/")) {
            return getPublicBaseUrl() + trimmed;
        }
        return trimmed;
    }

    private static void showUpdatePromptDialog(
            Activity activity,
            String verName,
            String changelog,
            String primaryUrl,
            String fallbackUrl,
            String expectedSha256,
            boolean force
    ) {
        if (!isActivityAlive(activity)) return;
        AlertDialog.Builder b = new AlertDialog.Builder(activity);
        b.setTitle((force ? "必须更新 · " : "发现") + "发电报新版本 v" + verName);
        b.setMessage(changelog);
        b.setPositiveButton("立即下载安装", (d, w) ->
                downloadAndInstallApk(activity, primaryUrl, fallbackUrl, expectedSha256, verName, changelog, force));
        if (!force) {
            b.setNegativeButton("稍后再说", null);
        }
        AlertDialog dlg = b.create();
        dlg.setCancelable(!force);
        dlg.setCanceledOnTouchOutside(!force);
        dlg.setCanCancel(!force);
        if (force) {
            dlg.setOnKeyListener((dialog, keyCode, event) -> keyCode == KeyEvent.KEYCODE_BACK);
        }
        try {
            dlg.show();
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    private static void downloadAndInstallApk(
            Activity activity,
            String primaryUrl,
            String fallbackUrl,
            String expectedSha256,
            String verName,
            String changelog,
            boolean force
    ) {
        if (!isActivityAlive(activity)) return;
        if (!isValidSha256(expectedSha256)) {
            showSafeToast("安装包校验信息异常，请稍后重试", Toast.LENGTH_LONG);
            return;
        }
        if (!isValidHttpUrl(primaryUrl)) {
            showSafeToast("下载地址暂不可用，请稍后重试", Toast.LENGTH_LONG);
            return;
        }
        if (!UPDATE_DOWNLOAD_IN_FLIGHT.compareAndSet(false, true)) {
            showSafeToast("正在下载更新包，请稍候", Toast.LENGTH_SHORT);
            return;
        }

        final AtomicBoolean cancelled = new AtomicBoolean(false);
        final AlertDialog progressDialog = new AlertDialog(activity, AlertDialog.ALERT_TYPE_LOADING);
        progressDialog.setTitle("正在下载发电报 v" + verName);
        progressDialog.setMessage("正在准备下载...");
        progressDialog.setProgress(0);
        progressDialog.setCancelable(!force);
        progressDialog.setCanceledOnTouchOutside(false);
        progressDialog.setCanCancel(!force);
        if (!force) {
            progressDialog.setButton(DialogInterface.BUTTON_NEGATIVE, "取消", (dialog, which) -> {
                cancelled.set(true);
                try {
                    progressDialog.dismiss();
                } catch (Throwable ignored) {
                }
            });
            progressDialog.setOnCancelListener(dialog -> cancelled.set(true));
        } else {
            progressDialog.setOnKeyListener((dialog, keyCode, event) -> keyCode == KeyEvent.KEYCODE_BACK);
        }
        try {
            progressDialog.show();
        } catch (Throwable e) {
            FileLog.e(e);
            UPDATE_DOWNLOAD_IN_FLIGHT.set(false);
            return;
        }

        Utilities.globalQueue.postRunnable(() -> {
            File cacheBase = ApplicationLoader.applicationContext != null
                    ? ApplicationLoader.applicationContext.getCacheDir()
                    : activity.getCacheDir();
            File updatesDir = new File(cacheBase, "updates");
            if (!updatesDir.exists()) {
                updatesDir.mkdirs();
            }
            String safeVer = verName.replaceAll("[^0-9A-Za-z._-]", "_");
            if (TextUtils.isEmpty(safeVer)) safeVer = "latest";
            File apkFile = new File(updatesDir, "FaDianBao-" + safeVer + ".apk");

            String lastError = null;
            boolean success = false;
            try {
                String[] candidates = (!TextUtils.isEmpty(fallbackUrl)
                        && isValidHttpUrl(fallbackUrl)
                        && !TextUtils.equals(primaryUrl, fallbackUrl))
                        ? new String[]{primaryUrl, fallbackUrl}
                        : new String[]{primaryUrl};

                for (int i = 0; i < candidates.length && !cancelled.get(); i++) {
                    String urlStr = candidates[i];
                    if (i > 0) {
                        AndroidUtilities.runOnUIThread(() -> {
                            if (isActivityAlive(activity) && progressDialog.isShowing()) {
                                progressDialog.setMessage("正在切换备用线路下载...");
                                progressDialog.setProgress(0);
                            }
                        });
                    }
                    try {
                        String actualSha = downloadFileWithSha256(urlStr, apkFile, cancelled, (percent, doneBytes, totalBytes) ->
                                AndroidUtilities.runOnUIThread(() -> {
                                    if (isActivityAlive(activity) && progressDialog.isShowing()) {
                                        progressDialog.setProgress(percent);
                                        if (totalBytes > 0) {
                                            progressDialog.setMessage(String.format(Locale.US,
                                                    "正在下载 %d%%（%.1f / %.1f MB）",
                                                    percent, doneBytes / 1048576.0, totalBytes / 1048576.0));
                                        } else {
                                            progressDialog.setMessage(String.format(Locale.US,
                                                    "正在下载 %.1f MB...", doneBytes / 1048576.0));
                                        }
                                    }
                                }));
                        if (cancelled.get()) {
                            apkFile.delete();
                            return;
                        }
                        if (!expectedSha256.equalsIgnoreCase(actualSha)) {
                            apkFile.delete();
                            lastError = "安装包校验失败，请重新下载";
                            continue;
                        }
                        success = true;
                        break;
                    } catch (Throwable e) {
                        FileLog.e(e);
                        apkFile.delete();
                        String msg = e.getMessage();
                        if (!TextUtils.isEmpty(msg) && msg.matches(".*[\\u4e00-\\u9fff].*")) {
                            lastError = msg;
                        } else {
                            lastError = "下载失败，请检查网络连接后重试";
                        }
                    }
                }
            } finally {
                UPDATE_DOWNLOAD_IN_FLIGHT.set(false);
            }

            final boolean ok = success;
            final String errMsg = lastError != null ? lastError : "下载失败，请检查网络连接后重试";
            AndroidUtilities.runOnUIThread(() -> {
                try {
                    if (progressDialog.isShowing()) {
                        progressDialog.dismiss();
                    }
                } catch (Throwable ignored) {
                }
                if (cancelled.get() || !isActivityAlive(activity)) {
                    return;
                }
                if (ok && apkFile.exists()) {
                    installVerifiedApk(activity, apkFile, verName, changelog, primaryUrl, fallbackUrl, expectedSha256, force);
                } else {
                    AlertDialog.Builder eb = new AlertDialog.Builder(activity);
                    eb.setTitle("更新下载失败");
                    eb.setMessage(errMsg);
                    eb.setPositiveButton("重试", (d, w) ->
                            downloadAndInstallApk(activity, primaryUrl, fallbackUrl, expectedSha256, verName, changelog, force));
                    if (!force) {
                        eb.setNegativeButton("取消", null);
                    }
                    AlertDialog errDlg = eb.create();
                    errDlg.setCancelable(!force);
                    errDlg.setCanceledOnTouchOutside(!force);
                    errDlg.setCanCancel(!force);
                    if (force) {
                        errDlg.setOnKeyListener((dialog, keyCode, event) -> keyCode == KeyEvent.KEYCODE_BACK);
                    }
                    try {
                        errDlg.show();
                    } catch (Throwable e) {
                        FileLog.e(e);
                    }
                }
            });
        });
    }

    private interface DownloadProgressCallback {
        void onProgress(int percent, long doneBytes, long totalBytes);
    }

    private static String downloadFileWithSha256(
            String urlStr,
            File targetFile,
            AtomicBoolean cancelled,
            DownloadProgressCallback callback
    ) throws Exception {
        if (!isValidHttpUrl(urlStr)) {
            throw new Exception("下载地址暂不可用，请稍后重试");
        }
        HttpURLConnection conn = null;
        try {
            String currentUrl = urlStr;
            boolean connectedOk = false;
            for (int redirect = 0; redirect < 5; redirect++) {
                conn = (HttpURLConnection) new URL(currentUrl).openConnection();
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(30000);
                conn.setRequestMethod("GET");
                int code = conn.getResponseCode();
                if (code == HttpURLConnection.HTTP_MOVED_PERM
                        || code == HttpURLConnection.HTTP_MOVED_TEMP
                        || code == HttpURLConnection.HTTP_SEE_OTHER
                        || code == 307 || code == 308) {
                    String location = conn.getHeaderField("Location");
                    conn.disconnect();
                    conn = null;
                    if (TextUtils.isEmpty(location)) {
                        throw new Exception("下载地址异常，请稍后重试");
                    }
                    String nextUrl = new URL(new URL(currentUrl), location).toString();
                    if (!isValidHttpUrl(nextUrl)) {
                        throw new Exception("下载地址暂不可用，请稍后重试");
                    }
                    currentUrl = nextUrl;
                    continue;
                }
                if (code != 200) {
                    throw new Exception("下载服务繁忙，请稍后重试");
                }
                connectedOk = true;
                break;
            }
            if (!connectedOk || conn == null) {
                throw new Exception("下载连接异常，请稍后重试");
            }
            long total = conn.getContentLengthLong();
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[32768];
            long done = 0;
            long lastNotify = 0;
            try (InputStream is = conn.getInputStream(); FileOutputStream fos = new FileOutputStream(targetFile)) {
                int read;
                while ((read = is.read(buf)) != -1) {
                    if (cancelled.get()) {
                        return "";
                    }
                    fos.write(buf, 0, read);
                    md.update(buf, 0, read);
                    done += read;
                    long now = System.currentTimeMillis();
                    if (now - lastNotify >= 150 || (total > 0 && done >= total)) {
                        lastNotify = now;
                        int pct = total > 0 ? (int) Math.min(100, (done * 100L) / total) : 0;
                        if (callback != null) {
                            callback.onProgress(pct, done, total);
                        }
                    }
                }
                fos.getFD().sync();
            }
            byte[] digest = md.digest();
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(String.format(Locale.US, "%02x", b & 0xff));
            }
            return hex.toString();
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private static void installVerifiedApk(
            Activity activity,
            File apkFile,
            String verName,
            String changelog,
            String primaryUrl,
            String fallbackUrl,
            String expectedSha256,
            boolean force
    ) {
        if (!isActivityAlive(activity)) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !activity.getPackageManager().canRequestPackageInstalls()) {
            AlertDialog.Builder pb = new AlertDialog.Builder(activity);
            pb.setTitle("需要允许安装应用权限");
            pb.setMessage("安装包已下载完成。请在系统设置中开启「允许来自此来源的应用」，然后返回继续安装发电报 v" + verName + "。");
            pb.setPositiveButton("前往开启权限", (d, w) -> {
                try {
                    Intent permIntent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:" + activity.getPackageName()));
                    activity.startActivity(permIntent);
                } catch (Throwable e) {
                    FileLog.e(e);
                }
                // Re-show ready-to-install dialog so user can tap immediately upon returning
                AndroidUtilities.runOnUIThread(() -> {
                    if (isActivityAlive(activity)) {
                        try {
                            AlertDialog.Builder rb = new AlertDialog.Builder(activity);
                            rb.setTitle("继续安装发电报 v" + verName);
                            rb.setMessage("开启安装权限后，点击下方按钮即可完成更新安装。");
                            rb.setPositiveButton("立即安装", (d2, w2) ->
                                    installVerifiedApk(activity, apkFile, verName, changelog, primaryUrl, fallbackUrl, expectedSha256, force));
                            if (!force) {
                                rb.setNegativeButton("稍后再说", null);
                            }
                            AlertDialog rd = rb.create();
                            rd.setCancelable(!force);
                            rd.setCanceledOnTouchOutside(!force);
                            rd.setCanCancel(!force);
                            if (force) {
                                rd.setOnKeyListener((dialog, keyCode, event) -> keyCode == KeyEvent.KEYCODE_BACK);
                            }
                            rd.show();
                        } catch (Throwable e) {
                            FileLog.e(e);
                        }
                    }
                }, 600);
            });
            if (!force) {
                pb.setNegativeButton("取消", null);
            }
            AlertDialog pd = pb.create();
            pd.setCancelable(!force);
            pd.setCanceledOnTouchOutside(!force);
            pd.setCanCancel(!force);
            if (force) {
                pd.setOnKeyListener((dialog, keyCode, event) -> keyCode == KeyEvent.KEYCODE_BACK);
            }
            try {
                pd.show();
            } catch (Throwable e) {
                FileLog.e(e);
            }
            return;
        }
        try {
            Uri uri = FileProvider.getUriForFile(activity, ApplicationLoader.getApplicationId() + ".provider", apkFile);
            Intent install = new Intent(Intent.ACTION_VIEW);
            install.setDataAndType(uri, "application/vnd.android.package-archive");
            install.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(install);
        } catch (Throwable e) {
            try {
                Uri uri = FileProvider.getUriForFile(activity, ApplicationLoader.getApplicationId() + ".provider", apkFile);
                Intent fallback = new Intent(Intent.ACTION_INSTALL_PACKAGE);
                fallback.setDataAndType(uri, "application/vnd.android.package-archive");
                fallback.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                fallback.putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true);
                activity.startActivity(fallback);
            } catch (Throwable e2) {
                FileLog.e(e2);
                showSafeToast("无法打开安装界面，请在系统设置中检查安装权限", Toast.LENGTH_LONG);
            }
        }
        if (force) {
            // Keep force-update gate active if user backs out of system installer without completing install
            AndroidUtilities.runOnUIThread(() -> {
                if (isActivityAlive(activity)) {
                    showUpdatePromptDialog(activity, verName, changelog, primaryUrl, fallbackUrl, expectedSha256, true);
                }
            }, 1500);
        }
    }
}
