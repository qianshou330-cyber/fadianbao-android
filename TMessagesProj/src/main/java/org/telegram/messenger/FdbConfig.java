package org.telegram.messenger;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.Theme;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;

/**
 * FaDianBao (发电报) centralized enterprise feature flags (48 flags),
 * runtime server override (SharedPreferences + fdb_server.json),
 * admin 6-digit invite code, screenshot protection, and in-app APK updater.
 */
public class FdbConfig {

    private static final String PREF_SERVER = "fdb_server_config";
    private static final String KEY_SERVER_HOST = "mtproto_host";
    private static final String KEY_SERVER_PORT = "mtproto_port";
    private static final String KEY_PUBLIC_BASE_URL = "public_base_url";

    private static final FdbConfig[] INSTANCES = new FdbConfig[UserConfig.MAX_ACCOUNT_COUNT];
    private static final Set<Runnable> LISTENERS = new CopyOnWriteArraySet<>();

    private static final Map<String, Boolean> DEFAULT_FLAGS;
    static {
        Map<String, Boolean> m = new HashMap<>();
        m.put("allow_send_image", true);
        m.put("allow_send_original_image", true);
        m.put("allow_send_file", true);
        m.put("allow_send_voice", true);
        m.put("allow_send_video", true);
        m.put("allow_stickers_and_gif", true);
        m.put("allow_link_preview", true);
        m.put("allow_voice_call", true);
        m.put("allow_video_call", true);
        m.put("allow_screen_share", true);
        m.put("allow_typing_indicator", true);
        m.put("allow_online_presence", true);
        m.put("allow_read_receipts", true);
        m.put("allow_reactions", true);
        m.put("allow_add_contact", false);
        m.put("allow_create_group", true);
        m.put("allow_create_channel", true);
        m.put("allow_create_poll", true);
        m.put("allow_forum_topics", true);
        m.put("allow_message_edit", true);
        m.put("allow_message_recall", true);
        m.put("allow_forward_messages", true);
        m.put("allow_auto_delete", true);
        m.put("allow_user_register", true);
        m.put("global_protect_content", false);
        m.put("allow_multi_account", true);
        m.put("allow_gif_search", true);
        m.put("allow_message_translate", true);
        m.put("allow_user_reports", true);
        m.put("allow_group_join_requests", true);
        m.put("allow_multi_invites", true);
        m.put("allow_group_call", true);
        m.put("allow_stories", true);
        m.put("allow_todo_lists", true);
        m.put("allow_quick_replies", true);
        m.put("allow_shared_folders", true);
        m.put("allow_channel_stats", true);
        // v4.0.2 (11 new -> 48 total)
        m.put("allow_stranger_dm", false);
        m.put("allow_change_profile", true);
        m.put("allow_change_avatar", true);
        m.put("allow_change_username", true);
        m.put("allow_view_group_members", true);
        m.put("allow_group_invite_link", true);
        m.put("allow_pin_messages", true);
        m.put("allow_clear_history", true);
        m.put("allow_saved_messages", true);
        m.put("allow_global_search", true);
        m.put("allow_media_download", true);
        DEFAULT_FLAGS = Collections.unmodifiableMap(m);
    }

    private final int currentAccount;
    private final Map<String, Boolean> flags = new HashMap<>(DEFAULT_FLAGS);
    private boolean isAdmin = false;
    private String adminInviteCode = "";
    private String serverVersion = FdbBuildConfig.APP_VERSION_NAME;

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

    private static void notifyListeners() {
        AndroidUtilities.runOnUIThread(() -> {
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
        }
    }

    public void applyAppConfig(TLRPC.TL_jsonObject object) {
        if (object == null || object.value == null) return;
        SharedPreferences prefs = getPrefs();
        SharedPreferences.Editor editor = prefs != null ? prefs.edit() : null;
        boolean foundAny = false;
        synchronized (this) {
            for (int i = 0, n = object.value.size(); i < n; i++) {
                TLRPC.TL_jsonObjectValue kv = object.value.get(i);
                if (kv == null || kv.key == null || kv.value == null) continue;
                String k = kv.key;
                if ("fdb_is_admin".equals(k) && kv.value instanceof TLRPC.TL_jsonBool) {
                    isAdmin = ((TLRPC.TL_jsonBool) kv.value).value;
                    if (editor != null) editor.putBoolean("fdb_is_admin", isAdmin);
                    foundAny = true;
                } else if ("fdb_admin_invite_code".equals(k) && kv.value instanceof TLRPC.TL_jsonString) {
                    adminInviteCode = ((TLRPC.TL_jsonString) kv.value).value;
                    if (editor != null) editor.putString("fdb_admin_invite_code", adminInviteCode);
                    foundAny = true;
                } else if ("fdb_version".equals(k) && kv.value instanceof TLRPC.TL_jsonString) {
                    serverVersion = ((TLRPC.TL_jsonString) kv.value).value;
                    if (editor != null) editor.putString("fdb_version", serverVersion);
                    foundAny = true;
                } else if (k.startsWith("fdb_") && kv.value instanceof TLRPC.TL_jsonBool) {
                    String flagName = k.substring(4);
                    if (DEFAULT_FLAGS.containsKey(flagName)) {
                        boolean v = ((TLRPC.TL_jsonBool) kv.value).value;
                        flags.put(flagName, v);
                        if (editor != null) editor.putBoolean(k, v);
                        foundAny = true;
                    }
                }
            }
        }
        if (editor != null && foundAny) {
            editor.apply();
        }
        if (foundAny) {
            notifyListeners();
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
        return adminInviteCode != null ? adminInviteCode : "";
    }

    public synchronized boolean shouldBlockScreenshots() {
        if (isAdmin) {
            return false;
        }
        return isAllowed("global_protect_content") || !isAllowed("allow_media_download");
    }

    // ── Runtime Server Override (SharedPreferences + fdb_server.json) ────────

    private static SharedPreferences getServerPrefs() {
        if (ApplicationLoader.applicationContext == null) return null;
        return ApplicationLoader.applicationContext.getSharedPreferences(PREF_SERVER, Context.MODE_PRIVATE);
    }

    private static JSONObject readExternalServerJson() {
        try {
            if (ApplicationLoader.applicationContext == null) return null;
            File dir = ApplicationLoader.applicationContext.getExternalFilesDir(null);
            if (dir == null) return null;
            File f = new File(dir, "fdb_server.json");
            if (!f.exists() || !f.isFile()) return null;
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    sb.append(line);
                }
            }
            return new JSONObject(sb.toString());
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static String getServerHost() {
        SharedPreferences p = getServerPrefs();
        if (p != null) {
            String saved = p.getString(KEY_SERVER_HOST, "");
            if (!TextUtils.isEmpty(saved)) return saved.trim();
        }
        JSONObject ext = readExternalServerJson();
        if (ext != null) {
            String h = ext.optString("host", "").trim();
            if (!TextUtils.isEmpty(h)) return h;
        }
        return FdbBuildConfig.DEFAULT_HOST;
    }

    public static int getServerPort() {
        SharedPreferences p = getServerPrefs();
        if (p != null) {
            int saved = p.getInt(KEY_SERVER_PORT, 0);
            if (saved > 0 && saved <= 65535) return saved;
        }
        JSONObject ext = readExternalServerJson();
        if (ext != null) {
            int port = ext.optInt("port", 0);
            if (port > 0 && port <= 65535) return port;
        }
        return FdbBuildConfig.DEFAULT_PORT;
    }

    public static String getPublicBaseUrl() {
        SharedPreferences p = getServerPrefs();
        if (p != null) {
            String saved = p.getString(KEY_PUBLIC_BASE_URL, "");
            if (!TextUtils.isEmpty(saved)) return saved.trim().replaceAll("/+$", "");
        }
        JSONObject ext = readExternalServerJson();
        if (ext != null) {
            String u = ext.optString("public_base_url", "").trim();
            if (!TextUtils.isEmpty(u)) return u.replaceAll("/+$", "");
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
        SharedPreferences p = getServerPrefs();
        if (p != null) {
            SharedPreferences.Editor ed = p.edit();
            if (TextUtils.isEmpty(host)) {
                ed.remove(KEY_SERVER_HOST);
                ed.remove(KEY_SERVER_PORT);
                ed.remove(KEY_PUBLIC_BASE_URL);
            } else {
                ed.putString(KEY_SERVER_HOST, host.trim());
                ed.putInt(KEY_SERVER_PORT, port > 0 ? port : FdbBuildConfig.DEFAULT_PORT);
                if (!TextUtils.isEmpty(baseUrl)) {
                    ed.putString(KEY_PUBLIC_BASE_URL, baseUrl.trim().replaceAll("/+$", ""));
                } else {
                    ed.putString(KEY_PUBLIC_BASE_URL, "http://" + host.trim() + ":18801");
                }
            }
            ed.apply();
        }
        String activeHost = getServerHost();
        int activePort = getServerPort();
        applySavedServerToNative();
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            try {
                ConnectionsManager cm = ConnectionsManager.getInstance(a);
                for (int dc = 1; dc <= 5; dc++) {
                    cm.applyDatacenterAddress(dc, activeHost, activePort);
                }
                cm.cleanup(true);
            } catch (Throwable ignored) {
            }
        }
    }

    public static void showServerConfigDialog(Activity activity) {
        if (activity == null || activity.isFinishing()) return;
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = AndroidUtilities.dp(20);
        box.setPadding(pad, AndroidUtilities.dp(10), pad, AndroidUtilities.dp(4));

        TextView hint = new TextView(activity);
        hint.setText("支持零重编热切换私有节点（亦支持导入 fdb_server.json）");
        hint.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        hint.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
        box.addView(hint);

        final EditText hostInput = new EditText(activity);
        hostInput.setHint("服务器 IP 或域名");
        hostInput.setText(getServerHost());
        hostInput.setSingleLine(true);
        hostInput.setTextColor(Theme.getColor(Theme.key_dialogTextBlack));
        hostInput.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = AndroidUtilities.dp(12);
        box.addView(hostInput, lp);

        final EditText portInput = new EditText(activity);
        portInput.setHint("MTProto 端口（默认 18802）");
        portInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        portInput.setText(String.valueOf(getServerPort()));
        portInput.setSingleLine(true);
        portInput.setTextColor(Theme.getColor(Theme.key_dialogTextBlack));
        portInput.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText));
        box.addView(portInput, lp);

        final EditText urlInput = new EditText(activity);
        urlInput.setHint("API/更新地址（如 http://host:18801）");
        urlInput.setText(getPublicBaseUrl());
        urlInput.setSingleLine(true);
        urlInput.setTextColor(Theme.getColor(Theme.key_dialogTextBlack));
        urlInput.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText));
        box.addView(urlInput, lp);

        AlertDialog.Builder builder = new AlertDialog.Builder(activity);
        builder.setTitle("切换发电报服务器节点");
        builder.setView(box);
        builder.setPositiveButton("保存并重连", (dialog, which) -> {
            String h = hostInput.getText().toString().trim();
            int p = FdbBuildConfig.DEFAULT_PORT;
            try {
                p = Integer.parseInt(portInput.getText().toString().trim());
            } catch (Throwable ignored) {
            }
            String u = urlInput.getText().toString().trim();
            if (TextUtils.isEmpty(h)) {
                Toast.makeText(activity, "服务器地址不能为空", Toast.LENGTH_SHORT).show();
                return;
            }
            saveServerOverride(h, p, u);
            Toast.makeText(activity, "已切换服务器至 " + h + ":" + p, Toast.LENGTH_LONG).show();
        });
        builder.setNeutralButton("恢复默认", (dialog, which) -> {
            saveServerOverride("", 0, "");
            Toast.makeText(activity, "已恢复默认服务器配置", Toast.LENGTH_SHORT).show();
        });
        builder.setNegativeButton("取消", null);
        builder.show();
    }

    public static void copyToClipboard(Context context, String label, String text) {
        if (context == null || TextUtils.isEmpty(text)) return;
        ClipboardManager cm = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText(label, text));
        }
    }

    // ── In-App APK Update Check (/api/v1/updater/check?platform=android) ─────

    public static void checkAppUpdate(Activity activity, boolean manual) {
        if (activity == null) return;
        final String checkUrl = getPublicBaseUrl()
                + "/api/v1/updater/check?platform=android&version_code="
                + FdbBuildConfig.APP_VERSION_CODE;
        Utilities.globalQueue.postRunnable(() -> {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(checkUrl).openConnection();
                conn.setConnectTimeout(6000);
                conn.setReadTimeout(6000);
                conn.setRequestMethod("GET");
                if (conn.getResponseCode() != 200) {
                    if (manual) {
                        AndroidUtilities.runOnUIThread(() ->
                                Toast.makeText(activity, "检查更新失败，请稍后重试", Toast.LENGTH_SHORT).show());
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
                    final String verName = rel.optString("version_name", "");
                    final String dlUrl = rel.optString("download_url", "");
                    final String changelog = rel.optString("changelog", "修复已知问题并优化体验");
                    final boolean force = rel.optBoolean("force_update", false);
                    if (!TextUtils.isEmpty(dlUrl)) {
                        AndroidUtilities.runOnUIThread(() -> {
                            if (activity.isFinishing()) return;
                            AlertDialog.Builder b = new AlertDialog.Builder(activity);
                            b.setTitle("发现发电报新版本 v" + verName);
                            b.setMessage(changelog);
                            b.setPositiveButton("立即下载安装", (d, w) -> {
                                try {
                                    Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(dlUrl));
                                    activity.startActivity(i);
                                } catch (Throwable e) {
                                    FileLog.e(e);
                                }
                            });
                            if (!force) {
                                b.setNegativeButton("稍后再说", null);
                            }
                            AlertDialog dlg = b.create();
                            dlg.setCancelable(!force);
                            dlg.show();
                        });
                        return;
                    }
                }
                if (manual) {
                    AndroidUtilities.runOnUIThread(() ->
                            Toast.makeText(activity, "当前已是最新版本 v" + FdbBuildConfig.APP_VERSION_NAME, Toast.LENGTH_SHORT).show());
                }
            } catch (Throwable e) {
                if (manual) {
                    AndroidUtilities.runOnUIThread(() ->
                            Toast.makeText(activity, "检查更新失败：" + e.getMessage(), Toast.LENGTH_SHORT).show());
                }
            } finally {
                if (conn != null) conn.disconnect();
            }
        });
    }
}
