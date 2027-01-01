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
import android.os.SystemClock;
import android.provider.Settings;
import android.text.InputType;
import android.text.TextUtils;
import android.util.Base64;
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
import java.math.BigInteger;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * FaDianBao (发电报) centralized enterprise feature flags (70 server flags + 1 local call flag),
 * runtime server override (SharedPreferences + async fdb_server.json),
 * anti-DDoS Ed25519 signed route failover, admin 6-digit invite code,
 * screenshot protection, multi-CDN 60s circuit-breaker failover,
 * redacted diagnostic export, and external-browser official updater.
 */
public class FdbConfig {

    public static final String OFFICIAL_DOWNLOAD_URL = "https://dl.aiwl2027.com/";
    public static final String OFFICIAL_CDN_BASE_URL = "https://cdn.aiwl2027.com";
    public static final String SHARE_DOMAIN = "aiwl2027.com";

    private static final String PREF_SERVER = "fdb_server_config";
    private static final String KEY_SERVER_HOST = "mtproto_host";
    private static final String KEY_SERVER_PORT = "mtproto_port";
    private static final String KEY_PUBLIC_BASE_URL = "public_base_url";
    private static final String KEY_ROUTE_REVISION = "route_failover_revision";
    private static final String KEY_ROUTE_EXTRA_BEACONS = "route_failover_extra_beacons";
    private static final String KEY_ROUTE_DOH_DOMAIN = "route_failover_doh_domain";
    private static final String KEY_ROUTE_DOH_HOSTS = "route_failover_doh_hosts";
    private static final String KEY_LOGIN_LOGO_TGS_URL = "login_logo_tgs_url";
    private static final String KEY_LOGIN_LOGO_CACHED_URL = "login_logo_cached_url";
    private static final String KEY_MINIAPP_INSECURE_HOSTS = "fdb_miniapp_insecure_hosts";
    private static final String KEY_MINIAPP_ROUTES = "fdb_miniapp_routes";
    private static final String KEY_MEDIA_CDN_BASE_URL = "fdb_media_cdn_base_url";
    private static final String KEY_MEDIA_CDN_URLS = "fdb_media_cdn_urls";
    private static final String KEY_DIRECT_UPLOAD_ENABLED = "fdb_direct_upload_enabled";
    private static final String KEY_DIRECT_UPLOAD_BASE_URL = "fdb_direct_upload_base_url";
    private static final String KEY_DIRECT_UPLOAD_MIN_BYTES = "fdb_direct_upload_min_bytes";
    private static final String KEY_DIRECT_UPLOAD_CHUNK_BYTES = "fdb_direct_upload_chunk_bytes";
    private static final String KEY_DIRECT_UPLOAD_CONCURRENCY = "fdb_direct_upload_concurrency";
    private static final String KEY_DIRECT_UPLOAD_TOKEN = "fdb_direct_upload_token";
    private static final long DEFAULT_DIRECT_UPLOAD_MIN_BYTES = 2L * 1024L * 1024L;
    private static final long DEFAULT_DIRECT_UPLOAD_CHUNK_BYTES = 4L * 1024L * 1024L;
    private static final int DEFAULT_DIRECT_UPLOAD_CONCURRENCY = 4;
    private static final String LOGIN_LOGO_CACHE_FILENAME = "fdb_login_logo.tgs";
    private static final int LOGIN_LOGO_MAX_BYTES = 2 * 1024 * 1024;
    private static final long MEDIA_CDN_CIRCUIT_OPEN_MS = 60_000L;
    private static final long MEDIA_CDN_FAILURE_WINDOW_MS = 30_000L;
    private static final int MEDIA_CDN_FAILURE_THRESHOLD = 3;

    private static final class MediaCdnFailureWindow {
        long windowStartMs;
        int count;
    }

    // Round 18 (P1-AND-3): Dedicated bounded daemon pool for blocking FdbConfig HTTP/failover calls (off Utilities.globalQueue)
    private static final ExecutorService FDB_NET_EXECUTOR = Executors.newFixedThreadPool(3, r -> {
        Thread t = new Thread(r, "fdb-config-net");
        t.setDaemon(true);
        return t;
    });

    private static final FdbConfig[] INSTANCES = new FdbConfig[UserConfig.MAX_ACCOUNT_COUNT];
    private static final Set<Runnable> LISTENERS = new CopyOnWriteArraySet<>();
    private static final AtomicBoolean UPDATE_CHECK_IN_FLIGHT = new AtomicBoolean(false);
    private static final AtomicBoolean PUBLIC_CONFIG_FETCH_IN_FLIGHT = new AtomicBoolean(false);
    private static final AtomicBoolean LOGIN_LOGO_DOWNLOAD_IN_FLIGHT = new AtomicBoolean(false);

    // Round 13/18: 60s per-host circuit breaker (tripped after 3 consecutive failures within 30s) + redacted health counters
    private static final ConcurrentHashMap<String, Long> MEDIA_CDN_COOLDOWN_UNTIL_MS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, MediaCdnFailureWindow> MEDIA_CDN_FAILURE_WINDOWS = new ConcurrentHashMap<>();
    private static final AtomicLong MEDIA_CDN_HIT_COUNT = new AtomicLong(0L);
    private static final AtomicLong MEDIA_CDN_FAIL_COUNT = new AtomicLong(0L);
    private static final AtomicLong MEDIA_CDN_MTPROTO_FALLBACK_COUNT = new AtomicLong(0L);
    private static final AtomicInteger MEDIA_CDN_LAST_FAIL_CODE = new AtomicInteger(0);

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
        // Calls & meetings (5) — outgoing hidden by default; incoming admin wakeup calls allowed by default
        m.put("allow_voice_call", false);
        m.put("allow_incoming_admin_call", true);
        m.put("allow_video_call", false);
        m.put("allow_screen_share", true);
        m.put("allow_group_call", false);
        // Social & groups (13)
        m.put("allow_add_contact", true);
        m.put("allow_stranger_dm", true);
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
        // Content security (4)
        m.put("global_protect_content", false);
        m.put("allow_media_download", true);
        m.put("allow_user_reports", true);
        m.put("enable_screenshot_notify", true);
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
        // Extended capabilities v4.0.25 (10)
        m.put("allow_voice_transcription", false);
        m.put("allow_mini_apps", true);
        m.put("allow_message_effects", true);
        m.put("allow_scheduled_messages", true);
        m.put("allow_video_avatar", true);
        m.put("allow_video_notes", true);
        m.put("allow_dice_games", true);
        m.put("allow_chat_folders", true);
        m.put("allow_chat_themes", true);
        m.put("allow_qr_login", true);
        // Round 27 parity capabilities v4.0.26 (5)
        m.put("allow_location_share", false);
        m.put("allow_contact_share", false);
        m.put("allow_custom_proxy", false);
        m.put("allow_cloud_drafts", true);
        m.put("allow_channel_comments", true);
        // Round 29 parity & private AI capabilities v4.0.29 (6)
        m.put("allow_welcome_messages", true);
        m.put("allow_member_tags", true);
        m.put("allow_poll_extensions", true);
        m.put("allow_repeat_scheduled", true);
        m.put("allow_group_call_comments", true);
        m.put("allow_ai_tools", false);
        DEFAULT_FLAGS = Collections.unmodifiableMap(m);
    }

    public static final class MiniAppRouteConfig {
        public final long botId;
        public final String slug;
        public final String primaryUrl;
        public final String fallbackUrl;
        public final String routeMode;

        public MiniAppRouteConfig(long botId, String slug, String primaryUrl, String fallbackUrl, String routeMode) {
            this.botId = botId;
            this.slug = slug != null ? slug : "";
            this.primaryUrl = primaryUrl != null ? primaryUrl : "";
            this.fallbackUrl = fallbackUrl != null ? fallbackUrl : "";
            this.routeMode = routeMode != null ? routeMode : "";
        }
    }

    private final int currentAccount;
    private final Map<String, Boolean> flags = new HashMap<>(DEFAULT_FLAGS);
    private boolean isAdmin = false;
    private String adminInviteCode = "";
    private String serverVersion = FdbBuildConfig.APP_VERSION_NAME;
    private boolean smsRegisterEnabled = true;
    private String registrationMode = "";
    private String voiceCallPolicy = "";
    // Round 5: one-time username lock & contact note length (per-viewer appConfig keys)
    private boolean usernameLocked = false;
    private boolean usernameOneTimeOnly = true;
    private int contactNoteLengthLimit = 256;
    // Round 7: server-whitelisted mini-app hosts allowed to bypass non-standard SSL errors
    private final Set<String> miniAppInsecureHosts = new HashSet<>();
    // Round 11: enterprise_first Mini-App route failover configs synced from appConfig fdb_miniapp_routes
    private final List<MiniAppRouteConfig> miniAppRoutes = new ArrayList<>();
    // Round 12/13: ESA CDN base URL(s) for >16KB HTTPS media download acceleration (fdb_media_cdn_urls[] + legacy fdb_media_cdn_base_url)
    private String mediaCdnBaseUrl = "";
    private final List<String> mediaCdnUrls = new ArrayList<>();
    // Round 20: Direct OSS V4 presigned / ESA chunked upload acceleration config (synced from help.getAppConfig)
    private boolean directUploadEnabled = true;
    private String directUploadBaseUrl = "";
    private long directUploadMinBytes = DEFAULT_DIRECT_UPLOAD_MIN_BYTES;
    private long directUploadChunkBytes = DEFAULT_DIRECT_UPLOAD_CHUNK_BYTES;
    private int directUploadConcurrency = DEFAULT_DIRECT_UPLOAD_CONCURRENCY;
    private String directUploadToken = "";
    // Round 16: Stories commercial activation policy (D5/D6)
    private boolean storyDefaultNoForwards = true;
    private int storyMaxVideoSec = 30;
    private int storyDailyLimit = 5;
    // Round 29: Private OpenAI-compatible AI compose availability (synced from help.getAppConfig "ai_compose_enabled")
    private boolean aiComposeEnabled = false;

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
            enforceCustomProxyPolicy(account);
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
            try {
                org.telegram.utils.pip.PipCoordinator.getInstance().refreshFloatingSecureFlags();
            } catch (Throwable ignored) {
            }
            try {
                ChatsWidgetProvider.refreshAllWidgets(ApplicationLoader.applicationContext);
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
            voiceCallPolicy = prefs.getString("fdb_voice_call_policy", "");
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
            miniAppRoutes.clear();
            String savedRoutes = prefs.getString(KEY_MINIAPP_ROUTES, "");
            if (!TextUtils.isEmpty(savedRoutes)) {
                parseMiniAppRoutesJsonString(savedRoutes, miniAppRoutes);
            }
            mediaCdnBaseUrl = normalizeHttpsBaseUrl(prefs.getString(KEY_MEDIA_CDN_BASE_URL, ""));
            mediaCdnUrls.clear();
            parseMediaCdnUrlsJsonString(prefs.getString(KEY_MEDIA_CDN_URLS, ""), mediaCdnUrls);
            directUploadEnabled = prefs.getBoolean(KEY_DIRECT_UPLOAD_ENABLED, true);
            directUploadBaseUrl = normalizeHttpsBaseUrl(prefs.getString(KEY_DIRECT_UPLOAD_BASE_URL, ""));
            long savedDirectMin = prefs.getLong(KEY_DIRECT_UPLOAD_MIN_BYTES, DEFAULT_DIRECT_UPLOAD_MIN_BYTES);
            directUploadMinBytes = savedDirectMin > 0L ? savedDirectMin : DEFAULT_DIRECT_UPLOAD_MIN_BYTES;
            long savedDirectChunk = prefs.getLong(KEY_DIRECT_UPLOAD_CHUNK_BYTES, DEFAULT_DIRECT_UPLOAD_CHUNK_BYTES);
            directUploadChunkBytes = savedDirectChunk >= (1024L * 1024L) ? savedDirectChunk : DEFAULT_DIRECT_UPLOAD_CHUNK_BYTES;
            directUploadConcurrency = Math.max(1, Math.min(6, prefs.getInt(KEY_DIRECT_UPLOAD_CONCURRENCY, DEFAULT_DIRECT_UPLOAD_CONCURRENCY)));
            directUploadToken = prefs.getString(KEY_DIRECT_UPLOAD_TOKEN, "");
            storyDefaultNoForwards = prefs.getBoolean("fdb_story_default_noforwards", true);
            storyMaxVideoSec = Math.max(5, Math.min(300, prefs.getInt("fdb_story_max_video_sec", 30)));
            storyDailyLimit = Math.max(1, prefs.getInt("fdb_story_daily_limit", 5));
            aiComposeEnabled = prefs.getBoolean("fdb_ai_compose_enabled", false);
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
            voiceCallPolicy = "";
            usernameLocked = false;
            usernameOneTimeOnly = true;
            contactNoteLengthLimit = 256;
            miniAppInsecureHosts.clear();
            miniAppRoutes.clear();
            mediaCdnBaseUrl = "";
            mediaCdnUrls.clear();
            directUploadEnabled = true;
            directUploadBaseUrl = "";
            directUploadMinBytes = DEFAULT_DIRECT_UPLOAD_MIN_BYTES;
            directUploadChunkBytes = DEFAULT_DIRECT_UPLOAD_CHUNK_BYTES;
            directUploadConcurrency = DEFAULT_DIRECT_UPLOAD_CONCURRENCY;
            directUploadToken = "";
            storyDefaultNoForwards = true;
            storyMaxVideoSec = 30;
            storyDailyLimit = 5;
            aiComposeEnabled = false;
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
        final Map<String, Long> toSaveLong = new HashMap<>();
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
                } else if ("fdb_voice_call_policy".equals(k) && kv.value instanceof TLRPC.TL_jsonString) {
                    voiceCallPolicy = ((TLRPC.TL_jsonString) kv.value).value;
                    toSaveStr.put("fdb_voice_call_policy", voiceCallPolicy);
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
                    // FaDianBao v4.0.12: SSL bypass disabled permanently; always clear insecure hosts
                    miniAppInsecureHosts.clear();
                    toSaveInsecureHosts = new HashSet<>();
                    foundAny = true;
                } else if (KEY_MINIAPP_ROUTES.equals(k)) {
                    List<MiniAppRouteConfig> parsedRoutes = new ArrayList<>();
                    parseMiniAppRoutesTLValue(kv.value, parsedRoutes);
                    miniAppRoutes.clear();
                    miniAppRoutes.addAll(parsedRoutes);
                    toSaveStr.put(KEY_MINIAPP_ROUTES, serializeMiniAppRoutes(parsedRoutes));
                    foundAny = true;
                } else if (KEY_MEDIA_CDN_URLS.equals(k)) {
                    List<String> parsedUrls = new ArrayList<>();
                    parseMediaCdnUrlsTLValue(kv.value, parsedUrls);
                    mediaCdnUrls.clear();
                    mediaCdnUrls.addAll(parsedUrls);
                    toSaveStr.put(KEY_MEDIA_CDN_URLS, serializeStringListJson(parsedUrls));
                    if (!parsedUrls.isEmpty() && TextUtils.isEmpty(mediaCdnBaseUrl)) {
                        mediaCdnBaseUrl = parsedUrls.get(0);
                        toSaveStr.put(KEY_MEDIA_CDN_BASE_URL, mediaCdnBaseUrl);
                    }
                    foundAny = true;
                } else if (KEY_MEDIA_CDN_BASE_URL.equals(k)) {
                    if (kv.value instanceof TLRPC.TL_jsonString) {
                        mediaCdnBaseUrl = normalizeHttpsBaseUrl(((TLRPC.TL_jsonString) kv.value).value);
                        toSaveStr.put(KEY_MEDIA_CDN_BASE_URL, mediaCdnBaseUrl);
                        foundAny = true;
                    } else if (kv.value instanceof TLRPC.TL_jsonNull) {
                        mediaCdnBaseUrl = "";
                        toSaveStr.put(KEY_MEDIA_CDN_BASE_URL, "");
                        foundAny = true;
                    }
                } else if (KEY_DIRECT_UPLOAD_ENABLED.equals(k) && kv.value instanceof TLRPC.TL_jsonBool) {
                    directUploadEnabled = ((TLRPC.TL_jsonBool) kv.value).value;
                    toSaveBool.put(KEY_DIRECT_UPLOAD_ENABLED, directUploadEnabled);
                    foundAny = true;
                } else if (KEY_DIRECT_UPLOAD_BASE_URL.equals(k)) {
                    if (kv.value instanceof TLRPC.TL_jsonString) {
                        directUploadBaseUrl = normalizeHttpsBaseUrl(((TLRPC.TL_jsonString) kv.value).value);
                        toSaveStr.put(KEY_DIRECT_UPLOAD_BASE_URL, directUploadBaseUrl);
                        foundAny = true;
                    } else if (kv.value instanceof TLRPC.TL_jsonNull) {
                        directUploadBaseUrl = "";
                        toSaveStr.put(KEY_DIRECT_UPLOAD_BASE_URL, "");
                        foundAny = true;
                    }
                } else if (KEY_DIRECT_UPLOAD_MIN_BYTES.equals(k) && kv.value instanceof TLRPC.TL_jsonNumber) {
                    long minBytes = (long) ((TLRPC.TL_jsonNumber) kv.value).value;
                    if (minBytes > 0L) {
                        directUploadMinBytes = minBytes;
                        toSaveLong.put(KEY_DIRECT_UPLOAD_MIN_BYTES, minBytes);
                        foundAny = true;
                    }
                } else if (KEY_DIRECT_UPLOAD_CHUNK_BYTES.equals(k) && kv.value instanceof TLRPC.TL_jsonNumber) {
                    long chunkBytes = (long) ((TLRPC.TL_jsonNumber) kv.value).value;
                    if (chunkBytes >= 1024L * 1024L) {
                        directUploadChunkBytes = chunkBytes;
                        toSaveLong.put(KEY_DIRECT_UPLOAD_CHUNK_BYTES, chunkBytes);
                        foundAny = true;
                    }
                } else if (KEY_DIRECT_UPLOAD_CONCURRENCY.equals(k) && kv.value instanceof TLRPC.TL_jsonNumber) {
                    int conc = Math.max(1, Math.min(6, (int) ((TLRPC.TL_jsonNumber) kv.value).value));
                    directUploadConcurrency = conc;
                    toSaveInt.put(KEY_DIRECT_UPLOAD_CONCURRENCY, conc);
                    foundAny = true;
                } else if (KEY_DIRECT_UPLOAD_TOKEN.equals(k)) {
                    if (kv.value instanceof TLRPC.TL_jsonString) {
                        String tok = ((TLRPC.TL_jsonString) kv.value).value;
                        directUploadToken = tok != null ? tok.trim() : "";
                        toSaveStr.put(KEY_DIRECT_UPLOAD_TOKEN, directUploadToken);
                        foundAny = true;
                    } else if (kv.value instanceof TLRPC.TL_jsonNull) {
                        directUploadToken = "";
                        toSaveStr.put(KEY_DIRECT_UPLOAD_TOKEN, "");
                        foundAny = true;
                    }
                } else if ("fdb_username_locked".equals(k) && kv.value instanceof TLRPC.TL_jsonBool) {
                    usernameLocked = ((TLRPC.TL_jsonBool) kv.value).value;
                    toSaveBool.put("fdb_username_locked", usernameLocked);
                    foundAny = true;
                } else if ("fdb_username_one_time_only".equals(k) && kv.value instanceof TLRPC.TL_jsonBool) {
                    usernameOneTimeOnly = ((TLRPC.TL_jsonBool) kv.value).value;
                    toSaveBool.put("fdb_username_one_time_only", usernameOneTimeOnly);
                    if (!usernameOneTimeOnly && usernameLocked) {
                        usernameLocked = false;
                        toSaveBool.put("fdb_username_locked", false);
                    }
                    foundAny = true;
                } else if ("contact_note_length_limit".equals(k) && kv.value instanceof TLRPC.TL_jsonNumber) {
                    int limit = (int) ((TLRPC.TL_jsonNumber) kv.value).value;
                    if (limit > 0) {
                        contactNoteLengthLimit = limit;
                        toSaveInt.put("fdb_contact_note_length_limit", limit);
                        foundAny = true;
                    }
                } else if ("fdb_story_default_noforwards".equals(k) && kv.value instanceof TLRPC.TL_jsonBool) {
                    storyDefaultNoForwards = ((TLRPC.TL_jsonBool) kv.value).value;
                    toSaveBool.put("fdb_story_default_noforwards", storyDefaultNoForwards);
                    foundAny = true;
                } else if (("fdb_story_max_video_sec".equals(k) || "story_max_video_sec".equals(k)) && kv.value instanceof TLRPC.TL_jsonNumber) {
                    int sec = (int) ((TLRPC.TL_jsonNumber) kv.value).value;
                    if (sec >= 5 && sec <= 300) {
                        storyMaxVideoSec = sec;
                        toSaveInt.put("fdb_story_max_video_sec", sec);
                        foundAny = true;
                    }
                } else if (("fdb_story_daily_limit".equals(k) || "story_daily_limit".equals(k)) && kv.value instanceof TLRPC.TL_jsonNumber) {
                    int daily = (int) ((TLRPC.TL_jsonNumber) kv.value).value;
                    if (daily > 0) {
                        storyDailyLimit = daily;
                        toSaveInt.put("fdb_story_daily_limit", daily);
                        foundAny = true;
                    }
                } else if ("ai_compose_enabled".equals(k) && kv.value instanceof TLRPC.TL_jsonBool) {
                    aiComposeEnabled = ((TLRPC.TL_jsonBool) kv.value).value;
                    toSaveBool.put("fdb_ai_compose_enabled", aiComposeEnabled);
                    foundAny = true;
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
                        for (Map.Entry<String, Long> e : toSaveLong.entrySet()) {
                            editor.putLong(e.getKey(), e.getValue());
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

    public static boolean isFeatureEnabled(int currentAccount, String key) {
        return getInstance(currentAccount).isAllowed(key);
    }

    public synchronized boolean isAdmin() {
        return isAdmin;
    }

    public static boolean isAdmin(int currentAccount) {
        return getInstance(currentAccount).isAdmin();
    }

    public boolean isScreenshotNotifyEnabled() {
        return isAllowed("enable_screenshot_notify");
    }

    public static boolean isScreenshotNotifyEnabled(int currentAccount) {
        return getInstance(currentAccount).isScreenshotNotifyEnabled();
    }

    public static String getShareDomain() {
        return SHARE_DOMAIN;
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

    public synchronized String getVoiceCallPolicy() {
        return voiceCallPolicy != null ? voiceCallPolicy : "";
    }

    public synchronized boolean isVoiceCallAdminToMember() {
        return "admin_to_member".equalsIgnoreCase(voiceCallPolicy);
    }

    /** Username already set once by a non-admin → read-only. Admins are never locked. */
    public synchronized boolean isUsernameLocked() {
        return usernameLocked && usernameOneTimeOnly && !isAdmin;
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

    private static String normalizeHttpsBaseUrl(String raw) {
        if (TextUtils.isEmpty(raw)) {
            return "";
        }
        String s = raw.trim();
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        if (!s.toLowerCase(Locale.US).startsWith("https://")) {
            return "";
        }
        try {
            Uri uri = Uri.parse(s);
            if (uri == null || TextUtils.isEmpty(uri.getHost())) {
                return "";
            }
        } catch (Throwable ignored) {
            return "";
        }
        return s;
    }

    private static void parseMediaCdnUrlsTLValue(TLRPC.JSONValue val, List<String> out) {
        if (val == null || out == null) {
            return;
        }
        if (val instanceof TLRPC.TL_jsonArray) {
            TLRPC.TL_jsonArray arr = (TLRPC.TL_jsonArray) val;
            if (arr.value != null) {
                for (int i = 0, n = arr.value.size(); i < n; i++) {
                    TLRPC.JSONValue elem = arr.value.get(i);
                    if (elem instanceof TLRPC.TL_jsonString) {
                        String norm = normalizeHttpsBaseUrl(((TLRPC.TL_jsonString) elem).value);
                        if (!TextUtils.isEmpty(norm) && !out.contains(norm)) {
                            out.add(norm);
                        }
                    }
                }
            }
        } else if (val instanceof TLRPC.TL_jsonString) {
            parseMediaCdnUrlsJsonString(((TLRPC.TL_jsonString) val).value, out);
        }
    }

    private static void parseMediaCdnUrlsJsonString(String raw, List<String> out) {
        if (TextUtils.isEmpty(raw) || out == null) {
            return;
        }
        String trimmed = raw.trim();
        if (trimmed.startsWith("[")) {
            try {
                JSONArray arr = new JSONArray(trimmed);
                for (int i = 0; i < arr.length(); i++) {
                    String norm = normalizeHttpsBaseUrl(arr.optString(i, ""));
                    if (!TextUtils.isEmpty(norm) && !out.contains(norm)) {
                        out.add(norm);
                    }
                }
                return;
            } catch (Throwable ignored) {
            }
        }
        for (String part : trimmed.split("[,\\s]+")) {
            String norm = normalizeHttpsBaseUrl(part);
            if (!TextUtils.isEmpty(norm) && !out.contains(norm)) {
                out.add(norm);
            }
        }
    }

    private static String serializeStringListJson(List<String> list) {
        JSONArray arr = new JSONArray();
        if (list != null) {
            for (String s : list) {
                if (!TextUtils.isEmpty(s)) {
                    arr.put(s);
                }
            }
        }
        return arr.toString();
    }

    public synchronized String getMediaCdnBaseUrl() {
        if (!mediaCdnUrls.isEmpty()) {
            return mediaCdnUrls.get(0);
        }
        if (!TextUtils.isEmpty(mediaCdnBaseUrl)) {
            return mediaCdnBaseUrl;
        }
        return OFFICIAL_CDN_BASE_URL;
    }

    /**
     * Ordered list of configured HTTPS CDN base URLs (from fdb_media_cdn_urls[] + legacy fdb_media_cdn_base_url),
     * falling back to OFFICIAL_CDN_BASE_URL before initial appConfig sync.
     */
    public synchronized List<String> getMediaCdnBaseUrls() {
        List<String> out = new ArrayList<>();
        for (String u : mediaCdnUrls) {
            if (!TextUtils.isEmpty(u) && !out.contains(u)) {
                out.add(u);
            }
        }
        if (!TextUtils.isEmpty(mediaCdnBaseUrl) && !out.contains(mediaCdnBaseUrl)) {
            out.add(mediaCdnBaseUrl);
        }
        if (out.isEmpty()) {
            out.add(OFFICIAL_CDN_BASE_URL);
        }
        return out;
    }

    public synchronized boolean isDirectUploadEnabled() {
        return directUploadEnabled;
    }

    public synchronized String getDirectUploadBaseUrl() {
        if (!TextUtils.isEmpty(directUploadBaseUrl)) {
            return directUploadBaseUrl;
        }
        List<String> cdnUrls = getMediaCdnBaseUrls();
        if (!cdnUrls.isEmpty() && !TextUtils.isEmpty(cdnUrls.get(0))) {
            return cdnUrls.get(0);
        }
        return OFFICIAL_CDN_BASE_URL;
    }

    public synchronized long getDirectUploadMinBytes() {
        return directUploadMinBytes > 0L ? directUploadMinBytes : DEFAULT_DIRECT_UPLOAD_MIN_BYTES;
    }

    public synchronized long getDirectUploadChunkBytes() {
        return directUploadChunkBytes >= (1024L * 1024L) ? directUploadChunkBytes : DEFAULT_DIRECT_UPLOAD_CHUNK_BYTES;
    }

    public synchronized int getDirectUploadConcurrency() {
        return Math.max(1, Math.min(6, directUploadConcurrency));
    }

    public synchronized String getDirectUploadToken() {
        return directUploadToken != null ? directUploadToken : "";
    }

    /**
     * Returns ordered healthy CDN base URLs excluding hosts currently inside their 60s circuit-breaker cooldown.
     */
    public List<String> getHealthyMediaCdnBaseUrls() {
        List<String> all = getMediaCdnBaseUrls();
        if (all.isEmpty()) {
            return all;
        }
        long now = SystemClock.elapsedRealtime();
        List<String> healthy = new ArrayList<>(all.size());
        for (String base : all) {
            String host = normalizeHost(base);
            Long openUntil = TextUtils.isEmpty(host) ? null : MEDIA_CDN_COOLDOWN_UNTIL_MS.get(host);
            if (openUntil == null || openUntil <= now) {
                if (openUntil != null && openUntil <= now) {
                    MEDIA_CDN_COOLDOWN_UNTIL_MS.remove(host, openUntil);
                }
                healthy.add(base);
            }
        }
        return healthy;
    }

    public static void reportMediaCdnFailure(String baseUrl, int httpCode, String reason) {
        MEDIA_CDN_FAIL_COUNT.incrementAndGet();
        if (httpCode > 0) {
            MEDIA_CDN_LAST_FAIL_CODE.set(httpCode);
        }
        String host = normalizeHost(baseUrl);
        if (!TextUtils.isEmpty(host)) {
            long now = SystemClock.elapsedRealtime();
            MediaCdnFailureWindow win = MEDIA_CDN_FAILURE_WINDOWS.get(host);
            if (win == null) {
                MediaCdnFailureWindow created = new MediaCdnFailureWindow();
                MediaCdnFailureWindow existing = MEDIA_CDN_FAILURE_WINDOWS.putIfAbsent(host, created);
                win = existing != null ? existing : created;
            }
            int failCount;
            synchronized (win) {
                if (win.windowStartMs <= 0L || now - win.windowStartMs > MEDIA_CDN_FAILURE_WINDOW_MS) {
                    win.windowStartMs = now;
                    win.count = 1;
                } else {
                    win.count++;
                }
                failCount = win.count;
                if (failCount >= MEDIA_CDN_FAILURE_THRESHOLD) {
                    win.windowStartMs = 0L;
                    win.count = 0;
                    MEDIA_CDN_COOLDOWN_UNTIL_MS.put(host, now + MEDIA_CDN_CIRCUIT_OPEN_MS);
                }
            }
            if (failCount >= MEDIA_CDN_FAILURE_THRESHOLD) {
                FileLog.w("FdbMediaCDN: circuit open 60s for host=" + host + " code=" + httpCode + " failures=" + failCount + " reason=" + (reason != null ? reason : "error"));
            } else if (BuildVars.LOGS_ENABLED) {
                FileLog.d("FdbMediaCDN: transient failure " + failCount + "/" + MEDIA_CDN_FAILURE_THRESHOLD + " for host=" + host + " code=" + httpCode + " reason=" + (reason != null ? reason : "error"));
            }
        }
    }

    public static void reportMediaCdnSuccess(String baseUrl) {
        MEDIA_CDN_HIT_COUNT.incrementAndGet();
        String host = normalizeHost(baseUrl);
        if (!TextUtils.isEmpty(host)) {
            MEDIA_CDN_COOLDOWN_UNTIL_MS.remove(host);
            MEDIA_CDN_FAILURE_WINDOWS.remove(host);
        }
    }

    public static void reportMediaCdnMtprotoFallback() {
        MEDIA_CDN_MTPROTO_FALLBACK_COUNT.incrementAndGet();
    }

    public synchronized JSONObject getMediaCdnHealthSnapshot() {
        JSONObject obj = new JSONObject();
        try {
            JSONArray hosts = new JSONArray();
            for (String u : getMediaCdnBaseUrls()) {
                String h = normalizeHost(u);
                if (!TextUtils.isEmpty(h)) {
                    hosts.put(h);
                }
            }
            JSONArray openCircuits = new JSONArray();
            long now = SystemClock.elapsedRealtime();
            for (Map.Entry<String, Long> entry : MEDIA_CDN_COOLDOWN_UNTIL_MS.entrySet()) {
                if (entry.getValue() != null && entry.getValue() > now) {
                    openCircuits.put(entry.getKey());
                }
            }
            obj.put("configured_hosts", hosts);
            obj.put("open_circuit_hosts", openCircuits);
            obj.put("cdn_hits", MEDIA_CDN_HIT_COUNT.get());
            obj.put("cdn_failures", MEDIA_CDN_FAIL_COUNT.get());
            obj.put("mtproto_fallbacks", MEDIA_CDN_MTPROTO_FALLBACK_COUNT.get());
            obj.put("last_failure_http_code", MEDIA_CDN_LAST_FAIL_CODE.get());
        } catch (Throwable ignored) {
        }
        return obj;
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
        // FaDianBao v4.0.12: SSL bypass permanently removed.
        return false;
    }

    public static boolean isMiniAppInsecureSslAllowed(int account, String host) {
        return false;
    }

    private static String stripUrlFragment(String url) {
        if (TextUtils.isEmpty(url)) return "";
        int hash = url.indexOf('#');
        return (hash >= 0 ? url.substring(0, hash) : url).trim();
    }

    private static String extractUrlFragment(String url) {
        if (TextUtils.isEmpty(url)) return "";
        int hash = url.indexOf('#');
        return hash >= 0 ? url.substring(hash) : "";
    }

    private static String normalizeUrlNoFragment(String url) {
        String base = stripUrlFragment(url);
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base;
    }

    private static void parseMiniAppRoutesTLValue(TLRPC.JSONValue val, List<MiniAppRouteConfig> out) {
        if (val == null || out == null) return;
        if (val instanceof TLRPC.TL_jsonString) {
            parseMiniAppRoutesJsonString(((TLRPC.TL_jsonString) val).value, out);
        } else if (val instanceof TLRPC.TL_jsonArray) {
            TLRPC.TL_jsonArray arr = (TLRPC.TL_jsonArray) val;
            if (arr.value == null) return;
            for (int i = 0; i < arr.value.size(); i++) {
                TLRPC.JSONValue elem = arr.value.get(i);
                if (elem instanceof TLRPC.TL_jsonObject) {
                    MiniAppRouteConfig cfg = parseMiniAppRouteTLObject((TLRPC.TL_jsonObject) elem, 0L, "");
                    if (cfg != null) out.add(cfg);
                }
            }
        } else if (val instanceof TLRPC.TL_jsonObject) {
            TLRPC.TL_jsonObject obj = (TLRPC.TL_jsonObject) val;
            if (obj.value == null) return;
            for (int i = 0; i < obj.value.size(); i++) {
                TLRPC.TL_jsonObjectValue entry = obj.value.get(i);
                if (entry == null || !(entry.value instanceof TLRPC.TL_jsonObject)) continue;
                long keyBotId = 0L;
                String keySlug = "";
                if (!TextUtils.isEmpty(entry.key)) {
                    try {
                        keyBotId = Long.parseLong(entry.key.trim());
                    } catch (NumberFormatException ignored) {
                        keySlug = entry.key.trim();
                    }
                }
                MiniAppRouteConfig cfg = parseMiniAppRouteTLObject((TLRPC.TL_jsonObject) entry.value, keyBotId, keySlug);
                if (cfg != null) out.add(cfg);
            }
        }
    }

    private static MiniAppRouteConfig parseMiniAppRouteTLObject(TLRPC.TL_jsonObject obj, long defaultBotId, String defaultKey) {
        if (obj == null || obj.value == null) return null;
        long botId = defaultBotId;
        String slug = defaultKey != null && !defaultKey.contains("://") ? defaultKey : "";
        String primaryUrl = defaultKey != null && defaultKey.contains("://") ? defaultKey : "";
        String fallbackUrl = "";
        String routeMode = "";
        for (int i = 0; i < obj.value.size(); i++) {
            TLRPC.TL_jsonObjectValue kv = obj.value.get(i);
            if (kv == null || kv.key == null || kv.value == null) continue;
            String k = kv.key;
            if (("bot_id".equals(k) || "botId".equals(k))) {
                if (kv.value instanceof TLRPC.TL_jsonNumber) {
                    botId = (long) ((TLRPC.TL_jsonNumber) kv.value).value;
                } else if (kv.value instanceof TLRPC.TL_jsonString) {
                    try {
                        botId = Long.parseLong(((TLRPC.TL_jsonString) kv.value).value.trim());
                    } catch (NumberFormatException ignored) {
                    }
                }
            } else if (("slug".equals(k) || "short_name".equals(k)) && kv.value instanceof TLRPC.TL_jsonString) {
                slug = ((TLRPC.TL_jsonString) kv.value).value.trim();
            } else if (("primary_url".equals(k) || "url".equals(k)) && kv.value instanceof TLRPC.TL_jsonString) {
                String u = ((TLRPC.TL_jsonString) kv.value).value.trim();
                if (!TextUtils.isEmpty(u)) primaryUrl = u;
            } else if (("fallback_url".equals(k) || "cdn_url".equals(k) || "hosted_url".equals(k)) && kv.value instanceof TLRPC.TL_jsonString) {
                String u = ((TLRPC.TL_jsonString) kv.value).value.trim();
                if (!TextUtils.isEmpty(u) && TextUtils.isEmpty(fallbackUrl)) fallbackUrl = u;
            } else if ("route_mode".equals(k) && kv.value instanceof TLRPC.TL_jsonString) {
                routeMode = ((TLRPC.TL_jsonString) kv.value).value.trim();
            }
        }
        if (TextUtils.isEmpty(fallbackUrl) || !isValidHttpUrl(fallbackUrl)) {
            return null;
        }
        return new MiniAppRouteConfig(botId, slug, primaryUrl, fallbackUrl, routeMode);
    }

    private static void parseMiniAppRoutesJsonString(String raw, List<MiniAppRouteConfig> out) {
        if (TextUtils.isEmpty(raw) || out == null) return;
        String trimmed = raw.trim();
        try {
            if (trimmed.startsWith("[")) {
                JSONArray arr = new JSONArray(trimmed);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject item = arr.optJSONObject(i);
                    MiniAppRouteConfig cfg = parseMiniAppRouteJsonObject(item, 0L, "");
                    if (cfg != null) out.add(cfg);
                }
            } else if (trimmed.startsWith("{")) {
                JSONObject obj = new JSONObject(trimmed);
                java.util.Iterator<String> it = obj.keys();
                while (it.hasNext()) {
                    String key = it.next();
                    JSONObject item = obj.optJSONObject(key);
                    if (item == null) continue;
                    long keyBotId = 0L;
                    String keySlug = "";
                    try {
                        keyBotId = Long.parseLong(key.trim());
                    } catch (NumberFormatException ignored) {
                        keySlug = key.trim();
                    }
                    MiniAppRouteConfig cfg = parseMiniAppRouteJsonObject(item, keyBotId, keySlug);
                    if (cfg != null) out.add(cfg);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static MiniAppRouteConfig parseMiniAppRouteJsonObject(JSONObject item, long defaultBotId, String defaultKey) {
        if (item == null) return null;
        long botId = item.optLong("bot_id", item.optLong("botId", defaultBotId));
        String slug = item.optString("slug", item.optString("short_name", defaultKey != null && !defaultKey.contains("://") ? defaultKey : "")).trim();
        String primaryUrl = item.optString("primary_url", item.optString("url", defaultKey != null && defaultKey.contains("://") ? defaultKey : "")).trim();
        String fallbackUrl = item.optString("fallback_url", "").trim();
        if (TextUtils.isEmpty(fallbackUrl)) fallbackUrl = item.optString("cdn_url", "").trim();
        if (TextUtils.isEmpty(fallbackUrl)) fallbackUrl = item.optString("hosted_url", "").trim();
        String routeMode = item.optString("route_mode", "").trim();
        if (TextUtils.isEmpty(fallbackUrl) || !isValidHttpUrl(fallbackUrl)) {
            return null;
        }
        return new MiniAppRouteConfig(botId, slug, primaryUrl, fallbackUrl, routeMode);
    }

    private static String serializeMiniAppRoutes(List<MiniAppRouteConfig> routes) {
        JSONArray arr = new JSONArray();
        if (routes != null) {
            for (MiniAppRouteConfig r : routes) {
                try {
                    JSONObject obj = new JSONObject();
                    obj.put("bot_id", r.botId);
                    obj.put("slug", r.slug);
                    obj.put("primary_url", r.primaryUrl);
                    obj.put("fallback_url", r.fallbackUrl);
                    obj.put("route_mode", r.routeMode);
                    arr.put(obj);
                } catch (Throwable ignored) {
                }
            }
        }
        return arr.toString();
    }

    /**
     * Resolve enterprise_first fallback_url for a Mini-App by botId or primaryUrl.
     * Preserves any `#tgWebAppData=...` URL fragment when failing over to the CDN/hosted fallback.
     */
    public synchronized String getMiniAppEnterpriseFallbackUrl(long botId, String currentUrl) {
        if (miniAppRoutes.isEmpty() || TextUtils.isEmpty(currentUrl)) {
            return null;
        }
        String normCurrent = normalizeUrlNoFragment(currentUrl);
        MiniAppRouteConfig matched = null;
        if (botId > 0) {
            for (MiniAppRouteConfig r : miniAppRoutes) {
                if (r.botId == botId) {
                    matched = r;
                    break;
                }
            }
        }
        if (matched == null) {
            for (MiniAppRouteConfig r : miniAppRoutes) {
                String normPrimary = normalizeUrlNoFragment(r.primaryUrl);
                if (!TextUtils.isEmpty(normPrimary) && (normCurrent.equalsIgnoreCase(normPrimary) || normCurrent.toLowerCase(Locale.US).startsWith(normPrimary.toLowerCase(Locale.US) + "?"))) {
                    matched = r;
                    break;
                }
            }
        }
        if (matched == null || TextUtils.isEmpty(matched.fallbackUrl) || !isValidHttpUrl(matched.fallbackUrl)) {
            return null;
        }
        if (!TextUtils.isEmpty(matched.routeMode) && !"enterprise_first".equalsIgnoreCase(matched.routeMode)) {
            return null;
        }
        String normFallback = normalizeUrlNoFragment(matched.fallbackUrl);
        if (normCurrent.equalsIgnoreCase(normFallback)) {
            return null;
        }
        String fragment = extractUrlFragment(currentUrl);
        if (!TextUtils.isEmpty(fragment) && !matched.fallbackUrl.contains("#")) {
            return matched.fallbackUrl + fragment;
        }
        return matched.fallbackUrl;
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
        if (text.contains("PEER_STRANGER_DM_DISABLED")) {
            return "对方已开启防陌生人私聊，请先添加对方为联系人";
        }
        if (text.contains("METHOD_NOT_IMPLEMENTED")) {
            return "当前功能暂未开放";
        }
        if (text.contains("SUPPORT_UNAVAILABLE")) {
            return "客服通道暂时不可用，请稍后重试";
        }
        if (text.contains("FLOOD_WAIT_")) {
            try {
                int idx = text.indexOf("FLOOD_WAIT_") + "FLOOD_WAIT_".length();
                int end = idx;
                while (end < text.length() && Character.isDigit(text.charAt(end))) {
                    end++;
                }
                if (end > idx) {
                    int sec = Integer.parseInt(text.substring(idx, end));
                    if (sec > 0) {
                        return "操作过于频繁，请 " + sec + " 秒后再试";
                    }
                }
            } catch (Throwable ignored) {
            }
            return "操作过于频繁，请稍后再试";
        }
        if (text.contains("SLOWMODE_WAIT_")) {
            return "当前群组已开启慢速模式，请稍后再发送";
        }
        if (text.contains("CHAT_WRITE_FORBIDDEN") || text.contains("USER_MUTED") || text.contains("USER_BANNED_IN_CHANNEL")) {
            return "您已被禁言";
        }
        if (text.contains("CHAT_SEND_MEDIA_FORBIDDEN") || text.contains("CHAT_SEND_PLAIN_FORBIDDEN")
                || text.contains("CHAT_SEND_STICKERS_FORBIDDEN") || text.contains("CHAT_SEND_GIFS_FORBIDDEN")) {
            return "当前群组已限制发送此类消息";
        }
        if (text.contains("CHAT_FORWARDS_RESTRICTED")) {
            return "对方已开启禁止转发";
        }
        if (text.contains("USER_DEACTIVATED_BAN") || text.contains("ACCOUNT_FROZEN")) {
            return "账号已冻结，请联系客服解冻";
        }
        if (text.contains("USER_PRIVACY_RESTRICTED")) {
            return "对方隐私设置限制了此操作";
        }
        if (text.contains("CHANNEL_PRIVATE") || text.contains("CHAT_RESTRICTED")) {
            return "该群组或频道无法访问";
        }
        if (text.contains("FRESH_CHANGE_AUTHORISATION_FORBIDDEN")) {
            return "新设备登录未满 24 小时，暂不允许修改安全设置";
        }
        if (text.contains("AI_DAILY_LIMIT_EXCEEDED")) {
            return "今日 AI 使用次数已达上限，请明天再试";
        }
        if (text.contains("AI_NOT_CONFIGURED")) {
            return "服务端尚未配置 AI 服务，请联系管理员";
        }
        if (text.contains("AI_DISABLED_BY_ADMIN")) {
            return "管理员已关闭 AI 功能";
        }
        if (text.contains("AI_UPSTREAM_FAILED")) {
            return "AI 服务暂时不可用，请稍后重试";
        }
        if (text.contains("AICOMPOSE_TONES_TOO_MUCH")) {
            return "自定义风格数量已达上限";
        }
        if (text.contains("POLL_EXTENSIONS_DISABLED_BY_ADMIN")) {
            return "管理员已关闭高级投票功能";
        }
        if (text.contains("WELCOME_MESSAGES_DISABLED_BY_ADMIN")) {
            return "管理员已关闭欢迎消息功能";
        }
        if (text.contains("MEMBER_TAGS_DISABLED_BY_ADMIN")) {
            return "管理员已关闭成员头衔功能";
        }
        if (text.contains("TRANSCRIPTION_DISABLED_BY_ADMIN")) {
            return "管理员已关闭语音转文字功能";
        }
        if (text.contains("TRANSCRIPTION_FAILED")) {
            return "语音转文字失败，请稍后重试";
        }
        if (text.contains("FILE_REFERENCE_EXPIRED")) {
            return "文件引用已过期，请刷新后重试";
        }
        if (text.contains("OPTION_INVALID")) {
            return "投票选项无效，请刷新后重试";
        }
        if (text.contains("POLL_ANSWERS_INVALID")) {
            return "无法删除测验的正确答案选项";
        }
        if (text.contains("SRP_ID_INVALID")) {
            return "两步验证会话已过期，请重试";
        }
        if (text.contains("ALGO_INVALID")) {
            return "两步验证加密校验失败，请重试";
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
     * Returns true if any activated account (or selected account) enforces global_protect_content.
     * Used by process-global overlays such as FloatingHost PiP windows.
     */
    public static boolean isAnyAccountGlobalProtectContent() {
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (UserConfig.getInstance(a).isClientActivated() && getInstance(a).isGlobalProtectContent()) {
                return true;
            }
        }
        return getInstance(UserConfig.selectedAccount).isGlobalProtectContent();
    }

    /**
     * Custom proxy settings are process-global in Android; deny if any activated account disables allow_custom_proxy.
     */
    public static boolean isCustomProxyAllowed() {
        boolean hasActivated = false;
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (UserConfig.getInstance(a).isClientActivated()) {
                hasActivated = true;
                if (!getInstance(a).allowCustomProxy()) {
                    return false;
                }
            }
        }
        return hasActivated || getInstance(UserConfig.selectedAccount).allowCustomProxy();
    }

    /**
     * Immediately force-disable any active custom proxy back to direct connection when allow_custom_proxy is revoked.
     */
    public static void enforceCustomProxyPolicy(int account) {
        if (getInstance(account).allowCustomProxy() && isCustomProxyAllowed()) {
            return;
        }
        try {
            SharedPreferences prefs = MessagesController.getGlobalMainSettings();
            boolean wasEnabled = prefs.getBoolean("proxy_enabled", false) || SharedConfig.isProxyEnabled();
            if (wasEnabled) {
                prefs.edit().putBoolean("proxy_enabled", false).apply();
                ConnectionsManager.setProxySettings(false, null);
                NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxySettingsChanged);
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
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

    // ── Typed Getters for All 70 Enterprise Feature Flags ────────────────────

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
    public synchronized boolean storyDefaultNoForwards() { return storyDefaultNoForwards; }
    public boolean isStoryNoForwardsLocked() { return isGlobalProtectContent() || !allowMediaDownload(); }
    public synchronized int getStoryMaxVideoSec() { return storyMaxVideoSec > 0 ? storyMaxVideoSec : 30; }
    public long getStoryMaxVideoMs() { return getStoryMaxVideoSec() * 1000L; }
    public synchronized int getStoryDailyLimit() { return storyDailyLimit > 0 ? storyDailyLimit : 5; }
    public static long getMaxStoryVideoDurationMs(int account) {
        return getInstance(account).getStoryMaxVideoMs();
    }
    public boolean allowReactions() { return isAllowed("allow_reactions"); }
    public boolean allowMessageTranslate() { return isAllowed("allow_message_translate"); }

    // Calls & meetings (5)
    public boolean allowVoiceCall() { return isAllowed("allow_voice_call"); }
    public boolean allowIncomingAdminCall() { return isAllowed("allow_incoming_admin_call"); }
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

    // Extended capabilities v4.0.25 (10)
    public boolean allowVoiceTranscription() { return isAllowed("allow_voice_transcription"); }
    public boolean allowMiniApps() { return isAllowed("allow_mini_apps"); }
    public boolean allowMessageEffects() { return isAllowed("allow_message_effects"); }
    public boolean allowScheduledMessages() { return isAllowed("allow_scheduled_messages"); }
    public boolean allowVideoAvatar() { return isAllowed("allow_video_avatar"); }
    public boolean allowVideoNotes() { return isAllowed("allow_video_notes"); }
    public boolean allowDiceGames() { return isAllowed("allow_dice_games"); }
    public boolean allowChatFolders() { return isAllowed("allow_chat_folders"); }
    public boolean allowChatThemes() { return isAllowed("allow_chat_themes"); }
    public boolean allowQrLogin() { return isAllowed("allow_qr_login"); }

    // Round 27 parity capabilities v4.0.26 (5)
    public boolean allowLocationShare() { return isAllowed("allow_location_share"); }
    public boolean allowContactShare() { return isAllowed("allow_contact_share"); }
    public boolean allowCustomProxy() { return isAllowed("allow_custom_proxy"); }
    public boolean allowCloudDrafts() { return isAllowed("allow_cloud_drafts"); }
    public boolean allowChannelComments() { return isAllowed("allow_channel_comments"); }

    // Round 29 parity & private AI capabilities v4.0.29 (6)
    public boolean allowWelcomeMessages() { return isAllowed("allow_welcome_messages"); }
    public boolean allowMemberTags() { return isAllowed("allow_member_tags"); }
    public boolean allowPollExtensions() { return isAllowed("allow_poll_extensions"); }
    public boolean allowRepeatScheduled() { return isAllowed("allow_repeat_scheduled"); }
    public boolean allowGroupCallComments() { return isAllowed("allow_group_call_comments"); }
    public boolean allowAiTools() { return isAllowed("allow_ai_tools"); }
    public synchronized boolean isAiComposeEnabled() { return allowAiTools() && aiComposeEnabled; }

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
                    || c == '.' || c == '-' || c == '_' || c == ':' || c == '[' || c == ']';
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

    private static boolean isAiwlDomain(String host) {
        if (TextUtils.isEmpty(host)) {
            return false;
        }
        String lower = host.trim().toLowerCase(Locale.US);
        return "aiwl2027.com".equals(lower) || lower.endsWith(".aiwl2027.com");
    }

    private static String normalizePublicBaseUrl(String raw) {
        if (TextUtils.isEmpty(raw)) {
            return "";
        }
        String trimmed = raw.trim().replaceAll("/+$", "");
        if (!isValidHttpUrl(trimmed)) {
            return trimmed;
        }
        try {
            URI uri = URI.create(trimmed);
            String host = uri.getHost();
            if (isAiwlDomain(host) && "http".equalsIgnoreCase(uri.getScheme())) {
                int port = uri.getPort();
                StringBuilder sb = new StringBuilder("https://").append(host);
                if (port > 0 && port != 80 && port != 443) {
                    sb.append(':').append(port);
                }
                String path = uri.getRawPath();
                if (!TextUtils.isEmpty(path) && !"/".equals(path)) {
                    sb.append(path.replaceAll("/+$", ""));
                }
                return sb.toString();
            }
        } catch (Throwable ignored) {
        }
        return trimmed;
    }

    public static String derivePublicBaseUrl(String newHost, String explicitUrl, String previousBaseUrl) {
        if (!TextUtils.isEmpty(explicitUrl)) {
            String normalized = normalizePublicBaseUrl(explicitUrl);
            if (isValidHttpUrl(normalized)) {
                return normalized;
            }
        }
        if (isAiwlDomain(newHost)) {
            return "https://" + newHost.trim();
        }
        String template = !TextUtils.isEmpty(previousBaseUrl) ? previousBaseUrl : FdbBuildConfig.DEFAULT_PUBLIC_BASE_URL;
        String scheme = "https";
        int port = -1;
        boolean explicitPort = false;
        try {
            URI uri = URI.create(template.trim());
            String tmplHost = uri.getHost();
            boolean tmplIsLoopback = "127.0.0.1".equals(tmplHost) || "localhost".equalsIgnoreCase(tmplHost) || "::1".equals(tmplHost);
            boolean newIsLoopback = "127.0.0.1".equals(newHost) || "localhost".equalsIgnoreCase(newHost) || "::1".equals(newHost);
            if (!tmplIsLoopback || newIsLoopback) {
                if (!TextUtils.isEmpty(uri.getScheme())) {
                    scheme = uri.getScheme().toLowerCase(Locale.US);
                }
                int p = uri.getPort();
                if (p > 0) {
                    port = p;
                    explicitPort = true;
                }
            }
        } catch (Throwable ignored) {
        }
        String formattedHost = newHost.contains(":") && !newHost.startsWith("[") ? ("[" + newHost + "]") : newHost;
        if (explicitPort && port > 0) {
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
            if (!TextUtils.isEmpty(saved)) return normalizePublicBaseUrl(saved);
        }
        if (!externalJsonLoaded) {
            preloadExternalServerJsonAsync();
        }
        if (!TextUtils.isEmpty(extPublicBaseUrl)) {
            return normalizePublicBaseUrl(extPublicBaseUrl);
        }
        if (!TextUtils.isEmpty(extServerHost)) {
            return normalizePublicBaseUrl(derivePublicBaseUrl(extServerHost, "", FdbBuildConfig.DEFAULT_PUBLIC_BASE_URL));
        }
        return normalizePublicBaseUrl(FdbBuildConfig.DEFAULT_PUBLIC_BASE_URL);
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
            ed.remove(KEY_ROUTE_REVISION);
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

    /**
     * FDB Round 9: Anti-DDoS seamless hot-failover!
     * Persists and applies a verified signed route (mtproto_host:mtproto_port + api_url)
     * across all DCs via ConnectionsManager WITHOUT clearing auth_key or logging out the user.
     */
    public static boolean hotApplyFailoverRoute(String newHost, int newPort, String newApiUrl, long revision) {
        if (TextUtils.isEmpty(newHost) || !isValidHost(newHost.trim()) || newPort < 1 || newPort > 65535) {
            return false;
        }
        final String host = newHost.trim();
        final String prevBaseUrl = getPublicBaseUrl();
        final String resolvedBaseUrl = derivePublicBaseUrl(host, newApiUrl, prevBaseUrl);

        SharedPreferences p = getServerPrefs();
        if (p != null) {
            SharedPreferences.Editor ed = p.edit();
            ed.putString(KEY_SERVER_HOST, host);
            ed.putInt(KEY_SERVER_PORT, newPort);
            if (!TextUtils.isEmpty(resolvedBaseUrl) && isValidHttpUrl(resolvedBaseUrl)) {
                ed.putString(KEY_PUBLIC_BASE_URL, resolvedBaseUrl);
            }
            if (revision > 0) {
                ed.putLong(KEY_ROUTE_REVISION, revision);
            }
            ed.commit();
        }

        applySavedServerToNative();
        boolean resumedAny = false;
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            try {
                ConnectionsManager cm = ConnectionsManager.getInstance(a);
                for (int dc = 1; dc <= 5; dc++) {
                    cm.applyDatacenterAddress(dc, host, newPort);
                }
                if (UserConfig.getInstance(a).isClientActivated()) {
                    cm.resumeNetworkMaybe();
                    cm.checkConnection();
                    resumedAny = true;
                }
            } catch (Throwable t) {
                FileLog.e(t);
            }
        }
        if (!resumedAny) {
            try {
                ConnectionsManager cm0 = ConnectionsManager.getInstance(0);
                cm0.resumeNetworkMaybe();
                cm0.checkConnection();
            } catch (Throwable t) {
                FileLog.e(t);
            }
        }
        FileLog.d("FdbRouteFailover: hot-applied verified route rev=" + revision + " port=" + newPort + " (zero logout, auth_key preserved)");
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
        final List<String> candidates = new ArrayList<>(2);
        final String primary = getPublicBaseUrl() + "/api/v1/config/public";
        if (isValidHttpUrl(primary)) {
            candidates.add(primary);
        }
        final String fallback = OFFICIAL_CDN_BASE_URL + "/api/v1/config/public";
        if (!candidates.contains(fallback)) {
            candidates.add(fallback);
        }
        if (candidates.isEmpty()) {
            return;
        }
        if (!PUBLIC_CONFIG_FETCH_IN_FLIGHT.compareAndSet(false, true)) {
            return;
        }
        FDB_NET_EXECUTOR.execute(() -> {
            try {
                for (int i = 0; i < candidates.size(); i++) {
                    HttpURLConnection conn = null;
                    try {
                        conn = (HttpURLConnection) new URL(candidates.get(i)).openConnection();
                        conn.setConnectTimeout(6000);
                        conn.setReadTimeout(6000);
                        conn.setRequestMethod("GET");
                        if (conn.getResponseCode() != 200) {
                            continue;
                        }
                        String ct = conn.getContentType();
                        if (ct != null && ct.toLowerCase(Locale.US).contains("text/html")) {
                            continue;
                        }
                        String body = readBoundedUtf8Body(conn.getInputStream(), 131072);
                        if (body == null) {
                            continue;
                        }
                        JSONObject json = new JSONObject(body);
                        JSONObject source = json;
                        if (!source.has("fdb_login_logo_tgs_url") && !source.has("allow_user_register") && !source.has("fdb_allow_user_register")) {
                            JSONObject nestedData = json.optJSONObject("data");
                            JSONObject nestedCfg = json.optJSONObject("config");
                            if (nestedData != null) {
                                source = nestedData;
                            } else if (nestedCfg != null) {
                                source = nestedCfg;
                            }
                        }
                        if (source.has("fdb_login_logo_tgs_url")) {
                            String logoUrl = source.isNull("fdb_login_logo_tgs_url")
                                    ? ""
                                    : source.optString("fdb_login_logo_tgs_url", "");
                            updateLoginLogoTgsUrl(logoUrl);
                        }
                        applyPublicRegistrationFlags(source);
                        return;
                    } catch (Throwable ignored) {
                    } finally {
                        if (conn != null) {
                            conn.disconnect();
                        }
                    }
                }
            } finally {
                PUBLIC_CONFIG_FETCH_IN_FLIGHT.set(false);
            }
        });
    }

    private static void applyPublicRegistrationFlags(JSONObject source) {
        if (source == null) {
            return;
        }
        FdbConfig inst = getInstance(UserConfig.selectedAccount);
        boolean changed = false;
        synchronized (inst) {
            if (source.has("fdb_allow_user_register") && !source.isNull("fdb_allow_user_register")) {
                inst.flags.put("allow_user_register", source.optBoolean("fdb_allow_user_register", true));
                changed = true;
            } else if (source.has("allow_user_register") && !source.isNull("allow_user_register")) {
                inst.flags.put("allow_user_register", source.optBoolean("allow_user_register", true));
                changed = true;
            }
            if (source.has("fdb_sms_register_enabled") && !source.isNull("fdb_sms_register_enabled")) {
                inst.smsRegisterEnabled = source.optBoolean("fdb_sms_register_enabled", true);
                changed = true;
            } else if (source.has("sms_register_enabled") && !source.isNull("sms_register_enabled")) {
                inst.smsRegisterEnabled = source.optBoolean("sms_register_enabled", true);
                changed = true;
            }
            if (source.has("fdb_registration_mode") && !source.isNull("fdb_registration_mode")) {
                inst.registrationMode = source.optString("fdb_registration_mode", "");
                changed = true;
            } else if (source.has("registration_mode") && !source.isNull("registration_mode")) {
                inst.registrationMode = source.optString("registration_mode", "");
                changed = true;
            }
        }
        if (changed) {
            notifyListeners(inst.currentAccount);
        }
    }

    private static String readBoundedUtf8Body(InputStream is, int maxBytes) throws java.io.IOException {
        if (is == null) {
            return null;
        }
        try (InputStream in = is; java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int total = 0;
            int read;
            while ((read = in.read(buf)) != -1) {
                total += read;
                if (total > maxBytes) {
                    return null;
                }
                baos.write(buf, 0, read);
            }
            return new String(baos.toByteArray(), StandardCharsets.UTF_8);
        }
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

    public static void invalidateCachedLoginLogoFile() {
        SharedPreferences p = getServerPrefs();
        if (p != null) {
            p.edit().remove(KEY_LOGIN_LOGO_CACHED_URL).apply();
        }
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
        FDB_NET_EXECUTOR.execute(() -> {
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
            String contentType = conn.getContentType();
            if (contentType != null && contentType.toLowerCase(Locale.US).contains("text/html")) {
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
            int firstNonWsByte = -1;
            int bomSkipRemaining = 0;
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
                    if (firstNonWsByte < 0) {
                        for (int idx = 0; idx < read; idx++) {
                            int posGlobal = total + idx;
                            int unsigned = buf[idx] & 0xFF;
                            if (posGlobal == 0 && unsigned == 0xEF) {
                                bomSkipRemaining = 2;
                                continue;
                            }
                            if (bomSkipRemaining > 0) {
                                if ((bomSkipRemaining == 2 && unsigned == 0xBB) || (bomSkipRemaining == 1 && unsigned == 0xBF)) {
                                    bomSkipRemaining--;
                                    continue;
                                }
                                bomSkipRemaining = 0;
                            }
                            if (unsigned == ' ' || unsigned == '\t' || unsigned == '\r' || unsigned == '\n') {
                                continue;
                            }
                            firstNonWsByte = unsigned;
                            break;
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
            boolean isJson = (firstNonWsByte == '{');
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

    // ── External-Browser Updater (/api/v1/updater/check?platform=android) ────

    private static boolean isAllowedDownloadUrl(String url) {
        if (TextUtils.isEmpty(url)) {
            return false;
        }
        try {
            Uri uri = Uri.parse(url.trim());
            if (!"https".equalsIgnoreCase(uri.getScheme())) {
                return false;
            }
            String host = uri.getHost();
            if (TextUtils.isEmpty(host)) {
                return false;
            }
            String lower = host.toLowerCase(Locale.US);
            return "dl.aiwl2027.com".equals(lower)
                    || "aiwl2027.com".equals(lower)
                    || "www.aiwl2027.com".equals(lower)
                    || lower.endsWith(".aiwl2027.com");
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static void openOfficialDownloadPage(Context context) {
        openOfficialDownloadPage(context, null);
    }

    public static void openOfficialDownloadPage(Context context, String downloadUrl) {
        if (context == null) {
            context = ApplicationLoader.applicationContext;
        }
        if (context == null) {
            return;
        }
        final String targetUrl = isAllowedDownloadUrl(downloadUrl) ? downloadUrl.trim() : OFFICIAL_DOWNLOAD_URL;
        final Context ctx = context;
        AndroidUtilities.runOnUIThread(() -> {
            try {
                Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(targetUrl));
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(intent);
            } catch (Throwable e) {
                FileLog.e(e);
                showSafeToast("请使用系统浏览器访问 " + targetUrl + " 下载最新版本", Toast.LENGTH_LONG);
            }
        });
    }

    public static void checkAppUpdate(Activity activity, boolean manual) {
        if (!isActivityAlive(activity)) return;
        if (!UPDATE_CHECK_IN_FLIGHT.compareAndSet(false, true)) {
            if (manual) {
                showSafeToast("正在检查更新，请稍候", Toast.LENGTH_SHORT);
            }
            return;
        }
        final String queryPath = "/api/v1/updater/check?platform=android&version_code="
                + FdbBuildConfig.APP_VERSION_CODE
                + "&version=" + Uri.encode(FdbBuildConfig.APP_VERSION_NAME);
        final List<String> candidates = new ArrayList<>(2);
        final String primaryUrl = getPublicBaseUrl() + queryPath;
        if (isValidHttpUrl(primaryUrl)) {
            candidates.add(primaryUrl);
        }
        final String cdnFallbackUrl = OFFICIAL_CDN_BASE_URL + queryPath;
        if (!candidates.contains(cdnFallbackUrl)) {
            candidates.add(cdnFallbackUrl);
        }
        if (candidates.isEmpty()) {
            UPDATE_CHECK_IN_FLIGHT.set(false);
            if (manual) {
                showSafeToast("暂时无法检查更新，请稍后重试", Toast.LENGTH_SHORT);
            }
            return;
        }
        FDB_NET_EXECUTOR.execute(() -> {
            Throwable lastError = null;
            int lastHttpCode = -1;
            try {
                for (int i = 0; i < candidates.size(); i++) {
                    HttpURLConnection conn = null;
                    try {
                        conn = (HttpURLConnection) new URL(candidates.get(i)).openConnection();
                        conn.setConnectTimeout(8000);
                        conn.setReadTimeout(8000);
                        conn.setRequestMethod("GET");
                        int code = conn.getResponseCode();
                        lastHttpCode = code;
                        if (code != 200) {
                            continue;
                        }
                        String contentType = conn.getContentType();
                        if (contentType != null && contentType.toLowerCase(Locale.US).contains("text/html")) {
                            continue;
                        }
                        long contentLen = conn.getContentLengthLong();
                        if (contentLen > 131072L) {
                            continue;
                        }
                        String body = readBoundedUtf8Body(conn.getInputStream(), 131072);
                        if (body == null) {
                            continue;
                        }
                        JSONObject json = new JSONObject(body);
                        boolean hasUpdate = json.optBoolean("has_update", false);
                        JSONObject rel = json.optJSONObject("release");
                        if (hasUpdate && rel != null) {
                            final String verName = rel.optString("version_name", json.optString("version_name", ""));
                            final String changelog = rel.optString("changelog", json.optString("release_notes", "修复已知问题并优化使用体验"));
                            final boolean force = rel.optBoolean("force_update", json.optBoolean("force_update", false));
                            final String rawDownloadUrl = rel.optString("download_url", json.optString("download_url", ""));
                            final String resolvedDownloadUrl = resolveUpdateUrl(rawDownloadUrl);
                            AndroidUtilities.runOnUIThread(() ->
                                    showUpdatePromptDialog(activity, verName, changelog, force, resolvedDownloadUrl));
                            return;
                        }
                        if (manual) {
                            showSafeToast("当前版本已是最新 v" + FdbBuildConfig.APP_VERSION_NAME, Toast.LENGTH_LONG);
                        }
                        return;
                    } catch (Throwable e) {
                        lastError = e;
                        FileLog.e(e);
                    } finally {
                        if (conn != null) conn.disconnect();
                    }
                }
                if (manual) {
                    if (lastHttpCode > 0 && lastHttpCode != 200 && lastError == null) {
                        showSafeToast("检查更新失败，请稍后重试", Toast.LENGTH_SHORT);
                    } else {
                        showSafeToast("网络连接异常，暂时无法检查更新", Toast.LENGTH_SHORT);
                    }
                }
            } finally {
                UPDATE_CHECK_IN_FLIGHT.set(false);
            }
        });
    }

    private static String resolveUpdateUrl(String raw) {
        if (TextUtils.isEmpty(raw)) return "";
        String trimmed = raw.trim();
        if (trimmed.startsWith("/")) {
            String base = getPublicBaseUrl();
            if (!base.toLowerCase(Locale.US).startsWith("https://")) {
                base = OFFICIAL_CDN_BASE_URL;
            }
            return base + trimmed;
        }
        return normalizePublicBaseUrl(trimmed);
    }

    private static void showUpdatePromptDialog(
            Activity activity,
            String verName,
            String changelog,
            boolean force,
            String downloadUrl
    ) {
        if (!isActivityAlive(activity)) return;
        AlertDialog.Builder b = new AlertDialog.Builder(activity);
        b.setTitle((force ? "必须更新 · " : "发现") + "发电报新版本 v" + verName);
        b.setMessage(changelog + "\n\n点击下方按钮将通过系统浏览器打开官方下载页获取最新版安装包。");
        b.setPositiveButton("前往官网下载", (d, w) -> openOfficialDownloadPage(activity, downloadUrl));
        if (!force) {
            b.setNegativeButton("稍后再说", null);
        }
        AlertDialog dlg = b.create();
        dlg.setCancelable(!force);
        dlg.setCanceledOnTouchOutside(!force);
        dlg.setCanCancel(!force);
        if (force) {
            dlg.setDismissDialogByButtons(false);
            dlg.setOnKeyListener((dialog, keyCode, event) -> keyCode == KeyEvent.KEYCODE_BACK);
        }
        try {
            dlg.show();
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    // ── Redacted Diagnostic Log Export (Zero Tokens / Phones / Chats / SQLite) ─

    public static void exportDiagnosticLog(Activity activity) {
        if (!isActivityAlive(activity)) {
            return;
        }
        Utilities.globalQueue.postRunnable(() -> {
            try {
                final int account = UserConfig.selectedAccount;
                JSONObject report = new JSONObject();
                report.put("schema", "fdb-android-diagnostic-v1");
                report.put("exported_at_utc", new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US) {{
                    setTimeZone(TimeZone.getTimeZone("UTC"));
                }}.format(new Date()));
                report.put("app_version", FdbBuildConfig.APP_VERSION_NAME);
                report.put("version_code", FdbBuildConfig.APP_VERSION_CODE);
                report.put("android_sdk", Build.VERSION.SDK_INT);
                report.put("device_manufacturer", Build.MANUFACTURER != null ? Build.MANUFACTURER : "");
                report.put("device_model", Build.MODEL != null ? Build.MODEL : "");
                report.put("supported_abis", Build.SUPPORTED_ABIS != null ? TextUtils.join(",", Build.SUPPORTED_ABIS) : "");

                JSONObject net = new JSONObject();
                net.put("network_online", ApplicationLoader.isNetworkOnline());
                net.put("wifi", ApplicationLoader.isConnectedOrConnectingToWiFi());
                net.put("roaming", ApplicationLoader.isRoaming());
                net.put("connection_state", ConnectionsManager.getInstance(account).getConnectionState());
                SharedPreferences sp = getServerPrefs();
                net.put("route_revision", sp != null ? sp.getLong(KEY_ROUTE_REVISION, 0L) : 0L);
                net.put("api_host", normalizeHost(getPublicBaseUrl()));
                report.put("network", net);

                report.put("cdn_health", getInstance(account).getMediaCdnHealthSnapshot());
                report.put("cache_limit_gb", SharedConfig.getPreferences().getInt("cache_limit", 5));

                JSONArray errorsArr = new JSONArray();
                for (String line : FileLog.getRecentRedactedErrors()) {
                    errorsArr.put(FileLog.redactSensitive(line));
                }
                report.put("recent_errors", errorsArr);

                File cacheBase = ApplicationLoader.applicationContext != null
                        ? ApplicationLoader.applicationContext.getCacheDir()
                        : activity.getCacheDir();
                File diagDir = new File(cacheBase, "diagnostics");
                if (!diagDir.exists()) {
                    diagDir.mkdirs();
                }
                // Keep only the latest diagnostic file
                File[] oldFiles = diagDir.listFiles();
                if (oldFiles != null) {
                    for (File old : oldFiles) {
                        old.delete();
                    }
                }
                String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
                File outFile = new File(diagDir, "fdb_diagnostic_" + stamp + ".json");
                byte[] bytes = report.toString(2).getBytes(StandardCharsets.UTF_8);
                try (FileOutputStream fos = new FileOutputStream(outFile)) {
                    fos.write(bytes);
                    fos.getFD().sync();
                }

                AndroidUtilities.runOnUIThread(() -> {
                    if (!isActivityAlive(activity)) {
                        return;
                    }
                    try {
                        Uri uri = FileProvider.getUriForFile(activity, ApplicationLoader.getApplicationId() + ".provider", outFile);
                        Intent share = new Intent(Intent.ACTION_SEND);
                        share.setType("application/json");
                        share.putExtra(Intent.EXTRA_SUBJECT, "发电报脱敏诊断日志 v" + FdbBuildConfig.APP_VERSION_NAME);
                        share.putExtra(Intent.EXTRA_STREAM, uri);
                        share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        activity.startActivity(Intent.createChooser(share, "导出脱敏诊断日志"));
                    } catch (Throwable e) {
                        FileLog.e(e);
                        showSafeToast("诊断日志已生成至应用缓存目录（已脱敏）", Toast.LENGTH_LONG);
                    }
                });
            } catch (Throwable e) {
                FileLog.e(e);
                showSafeToast("导出诊断日志失败，请稍后重试", Toast.LENGTH_SHORT);
            }
        });
    }

    // ── Anti-DDoS Seamless Failover (Ed25519 Signed Beacons + China DoH TXT) ─

    public static final class FdbRouteFailoverManager {

        private static final String EMBEDDED_ED25519_PUBKEY_B64 = "3FVtzCDKphxRWY5Z/KaYuhJFmVjUYxxLTbF+c/FWurQ=";
        private static final String[] DEFAULT_BEACONS = new String[]{
                "https://dl.aiwl2027.com/downloads/routes.signed.json",
                "https://github.com/qianshou330-cyber/fadianbao-im/releases/latest/download/routes.signed.json"
        };
        private static final String[] CHINA_DOH_ENDPOINTS = new String[]{
                "https://dns.alidns.com/resolve",
                "https://223.5.5.5/resolve",
                "https://doh.pub/resolve",
                "https://1.12.12.12/resolve"
        };
        private static final String DEFAULT_DOH_TXT_DOMAIN = "_fdb-routes.aiwl2027.com";

        private static final long[] FAILOVER_BACKOFF_DELAYS_MS = new long[]{5_000L, 15_000L, 30_000L, 60_000L};
        private static final long FAILOVER_MIN_DISCONNECT_MS = 5_000L;
        private static final long FAILOVER_COOLDOWN_MS = 12_000L;
        private static final int BEACON_CONNECT_TIMEOUT_MS = 3500;
        private static final int BEACON_READ_TIMEOUT_MS = 3500;
        private static final int PROBE_TIMEOUT_MS = 3000;
        private static final int MAX_MANIFEST_BYTES = 131072;

        private static final AtomicBoolean FAILOVER_IN_FLIGHT = new AtomicBoolean(false);
        private static final AtomicLong LAST_FAILOVER_ATTEMPT_MS = new AtomicLong(0L);
        private static final Object FAILOVER_STATE_LOCK = new Object();
        private static final long[] DISCONNECT_START_MS = new long[UserConfig.MAX_ACCOUNT_COUNT];
        private static final int[] BACKOFF_STEPS = new int[UserConfig.MAX_ACCOUNT_COUNT];
        private static final Runnable[] PENDING_CHECKS = new Runnable[UserConfig.MAX_ACCOUNT_COUNT];

        private static final byte[] EMBEDDED_PUBKEY_BYTES = decodeBase64Flexible(EMBEDDED_ED25519_PUBKEY_B64);

        public static final class RouteCandidate {
            public final String mtprotoHost;
            public final int mtprotoPort;
            public final String apiUrl;
            public final int priority;

            RouteCandidate(String mtprotoHost, int mtprotoPort, String apiUrl, int priority) {
                this.mtprotoHost = mtprotoHost;
                this.mtprotoPort = mtprotoPort;
                this.apiUrl = apiUrl;
                this.priority = priority;
            }
        }

        public static final class VerifiedRouteManifest {
            public final long revision;
            public final long expiresAtSec;
            public final List<RouteCandidate> candidates;
            public final List<String> extraBeacons;
            public final String dohTxtDomain;
            public final List<String> dohTxtHosts;

            VerifiedRouteManifest(long revision, long expiresAtSec, List<RouteCandidate> candidates, List<String> extraBeacons, String dohTxtDomain, List<String> dohTxtHosts) {
                this.revision = revision;
                this.expiresAtSec = expiresAtSec;
                this.candidates = candidates;
                this.extraBeacons = extraBeacons;
                this.dohTxtDomain = dohTxtDomain != null ? dohTxtDomain : "";
                this.dohTxtHosts = dohTxtHosts != null ? dohTxtHosts : Collections.emptyList();
            }
        }

        private FdbRouteFailoverManager() {}

        /**
         * Only the selected account or an actually logged-in account should trigger route failover.
         * Background unactivated slots (accounts 1..3 on fresh install) stay ConnectionStateConnecting
         * indefinitely and must never schedule beacon races or disturb the active account.
         */
        private static boolean isFailoverEligibleAccount(int account) {
            if (account < 0 || account >= UserConfig.MAX_ACCOUNT_COUNT) {
                return false;
            }
            if (account == UserConfig.selectedAccount) {
                return true;
            }
            try {
                return UserConfig.getInstance(account).isClientActivated();
            } catch (Throwable ignored) {
                return false;
            }
        }

        private static boolean isAccountStateHealthy(int account) {
            if (account < 0 || account >= UserConfig.MAX_ACCOUNT_COUNT) {
                return false;
            }
            int state = ConnectionsManager.getInstance(account).getConnectionState();
            return state == ConnectionsManager.ConnectionStateConnected
                    || state == ConnectionsManager.ConnectionStateUpdating;
        }

        private static boolean isAnyActiveAccountHealthy() {
            int selected = UserConfig.selectedAccount;
            if (isAccountStateHealthy(selected)) {
                return true;
            }
            for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                try {
                    if (UserConfig.getInstance(a).isClientActivated() && isAccountStateHealthy(a)) {
                        return true;
                    }
                } catch (Throwable ignored) {
                }
            }
            return false;
        }

        /**
         * Hook called from ConnectionsManager.onConnectionStateChanged on the UI thread.
         * Triggers Ed25519 signed beacon failover with exponential backoff polling (5s -> 15s -> 30s -> 60s)
         * until connection recovers.
         */
        public static void onConnectionStateChanged(int state, int account) {
            if (!org.telegram.ui.FdbPrivacyConsentDialog.hasConsented()) {
                return;
            }
            if (account < 0 || account >= UserConfig.MAX_ACCOUNT_COUNT) {
                return;
            }
            if (!isFailoverEligibleAccount(account)
                    || state == ConnectionsManager.ConnectionStateConnected
                    || state == ConnectionsManager.ConnectionStateUpdating
                    || state == ConnectionsManager.ConnectionStateWaitingForNetwork) {
                Runnable toCancel;
                synchronized (FAILOVER_STATE_LOCK) {
                    DISCONNECT_START_MS[account] = 0L;
                    BACKOFF_STEPS[account] = 0;
                    toCancel = PENDING_CHECKS[account];
                    PENDING_CHECKS[account] = null;
                }
                if (toCancel != null) {
                    AndroidUtilities.cancelRunOnUIThread(toCancel);
                }
                return;
            }
            // ConnectionStateConnecting or ConnectionStateConnectingToProxy
            long now = SystemClock.elapsedRealtime();
            synchronized (FAILOVER_STATE_LOCK) {
                if (DISCONNECT_START_MS[account] == 0L) {
                    DISCONNECT_START_MS[account] = now;
                    BACKOFF_STEPS[account] = 0;
                }
            }
            scheduleNextFailoverPoll(account);
        }

        private static void scheduleNextFailoverPoll(final int account) {
            if (account < 0 || account >= UserConfig.MAX_ACCOUNT_COUNT || !isFailoverEligibleAccount(account)) {
                return;
            }
            final Runnable[] checkRef = new Runnable[1];
            Runnable check = () -> {
                synchronized (FAILOVER_STATE_LOCK) {
                    if (PENDING_CHECKS[account] != checkRef[0]) {
                        return;
                    }
                    PENDING_CHECKS[account] = null;
                }
                if (!org.telegram.ui.FdbPrivacyConsentDialog.hasConsented() || !isFailoverEligibleAccount(account)) {
                    synchronized (FAILOVER_STATE_LOCK) {
                        DISCONNECT_START_MS[account] = 0L;
                        BACKOFF_STEPS[account] = 0;
                    }
                    return;
                }
                int curState = ConnectionsManager.getInstance(account).getConnectionState();
                if (curState == ConnectionsManager.ConnectionStateConnected
                        || curState == ConnectionsManager.ConnectionStateUpdating
                        || curState == ConnectionsManager.ConnectionStateWaitingForNetwork) {
                    synchronized (FAILOVER_STATE_LOCK) {
                        DISCONNECT_START_MS[account] = 0L;
                        BACKOFF_STEPS[account] = 0;
                    }
                    return;
                }
                long started;
                synchronized (FAILOVER_STATE_LOCK) {
                    started = DISCONNECT_START_MS[account];
                }
                if (started > 0L && SystemClock.elapsedRealtime() - started >= FAILOVER_MIN_DISCONNECT_MS) {
                    triggerFailoverAsync(account);
                }
                synchronized (FAILOVER_STATE_LOCK) {
                    if (BACKOFF_STEPS[account] < FAILOVER_BACKOFF_DELAYS_MS.length - 1) {
                        BACKOFF_STEPS[account]++;
                    }
                }
                scheduleNextFailoverPoll(account);
            };
            checkRef[0] = check;

            final long delayMs;
            synchronized (FAILOVER_STATE_LOCK) {
                if (PENDING_CHECKS[account] != null) {
                    return;
                }
                int step = Math.max(0, Math.min(BACKOFF_STEPS[account], FAILOVER_BACKOFF_DELAYS_MS.length - 1));
                delayMs = FAILOVER_BACKOFF_DELAYS_MS[step];
                PENDING_CHECKS[account] = check;
            }
            AndroidUtilities.runOnUIThread(check, delayMs);
        }

        /**
         * Hook called from ConnectionsManager.onRequestNewServerIpAndPort when native tgnet
         * reports repeated socket/handshake failures.
         */
        public static void onRequestNewServerIpAndPort(int account) {
            if (!org.telegram.ui.FdbPrivacyConsentDialog.hasConsented() || !isFailoverEligibleAccount(account)) {
                return;
            }
            triggerFailoverAsync(account);
        }

        private static void cancelScheduledCheck(int account) {
            if (account < 0 || account >= UserConfig.MAX_ACCOUNT_COUNT) {
                return;
            }
            Runnable r;
            synchronized (FAILOVER_STATE_LOCK) {
                r = PENDING_CHECKS[account];
                PENDING_CHECKS[account] = null;
            }
            if (r != null) {
                AndroidUtilities.cancelRunOnUIThread(r);
            }
        }

        public static void triggerFailoverAsync(int account) {
            if (!org.telegram.ui.FdbPrivacyConsentDialog.hasConsented() || !isFailoverEligibleAccount(account)) {
                return;
            }
            long now = SystemClock.elapsedRealtime();
            long last = LAST_FAILOVER_ATTEMPT_MS.get();
            if (last > 0L && now - last < FAILOVER_COOLDOWN_MS) {
                return;
            }
            if (!FAILOVER_IN_FLIGHT.compareAndSet(false, true)) {
                return;
            }
            LAST_FAILOVER_ATTEMPT_MS.set(now);

            FDB_NET_EXECUTOR.execute(() -> {
                try {
                    runFailoverRace(account);
                } catch (Throwable t) {
                    FileLog.e(t);
                } finally {
                    FAILOVER_IN_FLIGHT.set(false);
                }
            });
        }

        private static void runFailoverRace(int account) {
            if (!isFailoverEligibleAccount(account) || isAnyActiveAccountHealthy()) {
                if (account >= 0 && account < UserConfig.MAX_ACCOUNT_COUNT) {
                    synchronized (FAILOVER_STATE_LOCK) {
                        DISCONNECT_START_MS[account] = 0L;
                        BACKOFF_STEPS[account] = 0;
                    }
                }
                return;
            }
            final long persistedRev = getPersistedRevision();
            final String curHost = getServerHost();
            final int curPort = getServerPort();

            List<String> beaconUrls = buildBeaconUrlList();
            VerifiedRouteManifest manifest = raceHttpBeacons(beaconUrls, persistedRev);

            if (manifest == null || manifest.candidates.isEmpty()) {
                List<String> dohHosts = getDohTxtHosts();
                VerifiedRouteManifest bestDoh = null;
                for (String host : dohHosts) {
                    VerifiedRouteManifest m = raceChinaDohTxtFallback(host, persistedRev);
                    if (m != null && !m.candidates.isEmpty() && (bestDoh == null || m.revision > bestDoh.revision)) {
                        bestDoh = m;
                    }
                }
                manifest = bestDoh;
            }
            if (manifest == null || manifest.candidates.isEmpty()) {
                FileLog.d("FdbRouteFailover: no valid signed route manifest obtained from beacons or DoH TXT");
                return;
            }

            persistBeaconMetadata(manifest);

            // Re-check live connection state after async beacon race: if the account or selected account
            // already connected while the HTTP/DoH race was in flight, do not disturb active sockets.
            if (isAccountStateHealthy(account) || isAnyActiveAccountHealthy()) {
                if (account >= 0 && account < UserConfig.MAX_ACCOUNT_COUNT) {
                    synchronized (FAILOVER_STATE_LOCK) {
                        DISCONNECT_START_MS[account] = 0L;
                        BACKOFF_STEPS[account] = 0;
                    }
                }
                SharedPreferences p = getServerPrefs();
                if (p != null && manifest.revision > persistedRev) {
                    p.edit().putLong(KEY_ROUTE_REVISION, manifest.revision).apply();
                }
                FileLog.d("FdbRouteFailover: connection already healthy, skipping disruptive route swap");
                return;
            }

            RouteCandidate winner = pickBestCandidate(manifest.candidates, curHost, curPort);
            if (winner == null) {
                return;
            }

            boolean sameEndpoint = TextUtils.equals(winner.mtprotoHost, curHost) && winner.mtprotoPort == curPort;
            if (sameEndpoint) {
                // Endpoint unchanged: record revision and only nudge accounts that are still disconnected.
                SharedPreferences p = getServerPrefs();
                if (p != null && manifest.revision > persistedRev) {
                    p.edit().putLong(KEY_ROUTE_REVISION, manifest.revision).apply();
                }
                ConnectionsManager.clearDnsCache();
                applySavedServerToNative();
                for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                    if (isFailoverEligibleAccount(a) && !isAccountStateHealthy(a)) {
                        ConnectionsManager.getInstance(a).resumeNetworkMaybe();
                        ConnectionsManager.getInstance(a).checkConnection();
                    }
                }
                return;
            }

            hotApplyFailoverRoute(winner.mtprotoHost, winner.mtprotoPort, winner.apiUrl, manifest.revision);
            if (account >= 0 && account < UserConfig.MAX_ACCOUNT_COUNT) {
                long now = SystemClock.elapsedRealtime();
                synchronized (FAILOVER_STATE_LOCK) {
                    DISCONNECT_START_MS[account] = now;
                }
            }
        }

        private static long getPersistedRevision() {
            SharedPreferences p = getServerPrefs();
            return p != null ? p.getLong(KEY_ROUTE_REVISION, 0L) : 0L;
        }

        private static List<String> getDohTxtHosts() {
            List<String> hosts = new ArrayList<>();
            SharedPreferences p = getServerPrefs();
            if (p != null) {
                Set<String> savedSet = p.getStringSet(KEY_ROUTE_DOH_HOSTS, null);
                if (savedSet != null) {
                    for (String h : savedSet) {
                        if (!TextUtils.isEmpty(h) && isValidHost(h.trim()) && !hosts.contains(h.trim())) {
                            hosts.add(h.trim());
                        }
                    }
                }
                String saved = p.getString(KEY_ROUTE_DOH_DOMAIN, "");
                if (!TextUtils.isEmpty(saved) && isValidHost(saved.trim()) && !hosts.contains(saved.trim())) {
                    hosts.add(saved.trim());
                }
            }
            if (!TextUtils.isEmpty(DEFAULT_DOH_TXT_DOMAIN) && !hosts.contains(DEFAULT_DOH_TXT_DOMAIN)) {
                hosts.add(DEFAULT_DOH_TXT_DOMAIN);
            }
            return hosts;
        }

        private static List<String> buildBeaconUrlList() {
            List<String> list = new ArrayList<>();
            Collections.addAll(list, DEFAULT_BEACONS);
            SharedPreferences p = getServerPrefs();
            if (p != null) {
                Set<String> extras = p.getStringSet(KEY_ROUTE_EXTRA_BEACONS, null);
                if (extras != null) {
                    for (String u : extras) {
                        if (isValidHttpUrl(u) && !list.contains(u)) {
                            list.add(u);
                        }
                    }
                }
            }
            return list;
        }

        private static void persistBeaconMetadata(VerifiedRouteManifest manifest) {
            SharedPreferences p = getServerPrefs();
            if (p == null || manifest == null) return;
            SharedPreferences.Editor ed = p.edit();
            if (manifest.extraBeacons != null && !manifest.extraBeacons.isEmpty()) {
                ed.putStringSet(KEY_ROUTE_EXTRA_BEACONS, new HashSet<>(manifest.extraBeacons));
            }
            if (manifest.dohTxtHosts != null && !manifest.dohTxtHosts.isEmpty()) {
                ed.putStringSet(KEY_ROUTE_DOH_HOSTS, new HashSet<>(manifest.dohTxtHosts));
            }
            if (!TextUtils.isEmpty(manifest.dohTxtDomain) && isValidHost(manifest.dohTxtDomain)) {
                ed.putString(KEY_ROUTE_DOH_DOMAIN, manifest.dohTxtDomain);
            }
            ed.apply();
        }

        private static VerifiedRouteManifest raceHttpBeacons(List<String> urls, long minRevision) {
            if (urls == null || urls.isEmpty()) return null;
            int threads = Math.min(4, urls.size());
            ExecutorService pool = Executors.newFixedThreadPool(threads);
            CountDownLatch allDone = new CountDownLatch(urls.size());
            CountDownLatch firstValid = new CountDownLatch(1);
            final AtomicReference<VerifiedRouteManifest> best = new AtomicReference<>(null);
            final Object lock = new Object();

            for (String url : urls) {
                pool.execute(() -> {
                    try {
                        String body = httpGetString(url, null);
                        VerifiedRouteManifest m = verifyAndParseManifest(body, minRevision);
                        if (m != null && !m.candidates.isEmpty()) {
                            synchronized (lock) {
                                VerifiedRouteManifest prev = best.get();
                                if (prev == null || m.revision > prev.revision) {
                                    best.set(m);
                                }
                            }
                            firstValid.countDown();
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        allDone.countDown();
                    }
                });
            }

            try {
                if (firstValid.await(5500L, TimeUnit.MILLISECONDS)) {
                    // Brief grace window to allow a slightly slower beacon with a newer revision to finish
                    allDone.await(700L, TimeUnit.MILLISECONDS);
                } else {
                    allDone.await(500L, TimeUnit.MILLISECONDS);
                }
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } finally {
                pool.shutdownNow();
            }
            return best.get();
        }

        private static VerifiedRouteManifest raceChinaDohTxtFallback(String txtDomain, long minRevision) {
            if (TextUtils.isEmpty(txtDomain)) return null;
            ExecutorService pool = Executors.newFixedThreadPool(CHINA_DOH_ENDPOINTS.length);
            CountDownLatch allDone = new CountDownLatch(CHINA_DOH_ENDPOINTS.length);
            CountDownLatch firstValid = new CountDownLatch(1);
            final AtomicReference<VerifiedRouteManifest> best = new AtomicReference<>(null);
            final Object lock = new Object();

            for (String dohBase : CHINA_DOH_ENDPOINTS) {
                pool.execute(() -> {
                    try {
                        String queryUrl = dohBase + "?name=" + Uri.encode(txtDomain) + "&type=16";
                        String body = httpGetString(queryUrl, "application/dns-json");
                        VerifiedRouteManifest m = parseDohTxtResponse(body, minRevision);
                        if (m != null && !m.candidates.isEmpty()) {
                            synchronized (lock) {
                                VerifiedRouteManifest prev = best.get();
                                if (prev == null || m.revision > prev.revision) {
                                    best.set(m);
                                }
                            }
                            firstValid.countDown();
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        allDone.countDown();
                    }
                });
            }

            try {
                if (firstValid.await(5500L, TimeUnit.MILLISECONDS)) {
                    allDone.await(500L, TimeUnit.MILLISECONDS);
                }
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } finally {
                pool.shutdownNow();
            }
            return best.get();
        }

        private static VerifiedRouteManifest parseDohTxtResponse(String rawJson, long minRevision) {
            if (TextUtils.isEmpty(rawJson)) return null;
            try {
                JSONObject root = new JSONObject(rawJson);
                JSONArray answers = root.optJSONArray("Answer");
                if (answers == null) return null;

                VerifiedRouteManifest best = null;
                List<String> discoveredUrls = new ArrayList<>();
                for (int i = 0; i < answers.length(); i++) {
                    JSONObject ans = answers.optJSONObject(i);
                    if (ans == null) continue;
                    int type = ans.optInt("type", 0);
                    if (type != 16) continue;
                    String txt = unquoteDnsTxt(ans.optString("data", ""));
                    if (TextUtils.isEmpty(txt)) continue;

                    VerifiedRouteManifest direct = null;
                    if (txt.startsWith("{")) {
                        direct = verifyAndParseManifest(txt, minRevision);
                    } else if (txt.startsWith("v1.") || txt.startsWith("fdb1:")) {
                        direct = parseCompactSignedTxt(txt, minRevision);
                    } else if (txt.startsWith("url=")) {
                        String u = txt.substring(4).trim();
                        if (isValidHttpUrl(u) && !discoveredUrls.contains(u)) discoveredUrls.add(u);
                    } else if (isValidHttpUrl(txt)) {
                        if (!discoveredUrls.contains(txt)) discoveredUrls.add(txt);
                    } else if (txt.contains("=")) {
                        // Windows/Web dual DoH TXT schema: `p=<payload_b64>;s=<sig_b64>` or `beacon=https://...`
                        Map<String, String> kv = new HashMap<>();
                        for (String part : txt.split("[;\\s]+")) {
                            int eq = part.indexOf('=');
                            if (eq > 0 && eq < part.length() - 1) {
                                kv.put(part.substring(0, eq).trim().toLowerCase(Locale.US), part.substring(eq + 1).trim());
                            }
                        }
                        String kvPayload = kv.get("p");
                        String kvSig = kv.get("s");
                        if (!TextUtils.isEmpty(kvPayload) && !TextUtils.isEmpty(kvSig)) {
                            try {
                                JSONObject env = new JSONObject();
                                env.put("payload_b64", kvPayload);
                                env.put("sig_b64", kvSig);
                                direct = verifyAndParseManifest(env.toString(), minRevision);
                            } catch (Throwable ignored) {
                            }
                        } else {
                            String[] urlKeys = new String[]{"beacon", "url", "routes", "fdb-beacon", "fdb-route"};
                            for (String k : urlKeys) {
                                String u = kv.get(k);
                                if (isValidHttpUrl(u) && !discoveredUrls.contains(u)) {
                                    discoveredUrls.add(u);
                                }
                            }
                        }
                    }
                    if (direct != null && (best == null || direct.revision > best.revision)) {
                        best = direct;
                    }
                }
                if (best != null) {
                    return best;
                }
                if (!discoveredUrls.isEmpty()) {
                    return raceHttpBeacons(discoveredUrls, minRevision);
                }
            } catch (Throwable ignored) {
            }
            return null;
        }

        private static String unquoteDnsTxt(String raw) {
            if (TextUtils.isEmpty(raw)) return "";
            String s = raw.trim();
            if (!s.contains("\"")) {
                return s;
            }
            StringBuilder sb = new StringBuilder(s.length());
            boolean inQuotes = false;
            boolean escape = false;
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (escape) {
                    sb.append(c);
                    escape = false;
                } else if (c == '\\') {
                    escape = true;
                } else if (c == '"') {
                    inQuotes = !inQuotes;
                } else if (inQuotes || !Character.isWhitespace(c)) {
                    sb.append(c);
                }
            }
            return sb.toString().trim();
        }

        private static VerifiedRouteManifest parseCompactSignedTxt(String txt, long minRevision) {
            String[] parts = txt.startsWith("v1.") ? txt.split("\\.", 3) : txt.split(":", 3);
            if (parts.length != 3) return null;
            try {
                JSONObject env = new JSONObject();
                env.put("payload_b64", parts[1].trim());
                env.put("sig_b64", parts[2].trim());
                return verifyAndParseManifest(env.toString(), minRevision);
            } catch (Throwable ignored) {
                return null;
            }
        }

        public static VerifiedRouteManifest verifyAndParseManifest(String rawJson, long minRevision) {
            if (TextUtils.isEmpty(rawJson) || EMBEDDED_PUBKEY_BYTES == null || EMBEDDED_PUBKEY_BYTES.length != 32) {
                return null;
            }
            try {
                JSONObject envelope = new JSONObject(rawJson);
                String payloadB64 = envelope.optString("payload_b64", "").trim();
                String sigB64 = envelope.optString("sig_b64", "").trim();
                if (TextUtils.isEmpty(sigB64)) {
                    sigB64 = envelope.optString("signature_b64", "").trim();
                }
                if (TextUtils.isEmpty(sigB64)) {
                    sigB64 = envelope.optString("signature", "").trim();
                }
                if (TextUtils.isEmpty(payloadB64) || TextUtils.isEmpty(sigB64)) {
                    return null;
                }
                byte[] payloadBytes = decodeBase64Flexible(payloadB64);
                byte[] sigBytes = decodeBase64Flexible(sigB64);
                if (payloadBytes == null || payloadBytes.length == 0 || sigBytes == null || sigBytes.length != 64) {
                    return null;
                }
                // Canonical v4.5+ routesign signs the raw payload_b64 ASCII bytes; fallback to decoded payloadBytes for legacy manifests.
                boolean sigValid = Ed25519Verifier.verify(EMBEDDED_PUBKEY_BYTES, payloadB64.getBytes(StandardCharsets.US_ASCII), sigBytes)
                        || Ed25519Verifier.verify(EMBEDDED_PUBKEY_BYTES, payloadBytes, sigBytes);
                if (!sigValid) {
                    FileLog.e("FdbRouteFailover: rejected manifest with invalid Ed25519 signature");
                    return null;
                }

                JSONObject payload = new JSONObject(new String(payloadBytes, StandardCharsets.UTF_8));
                long revision = payload.optLong("revision", 0L);
                if (revision <= 0L) {
                    revision = payload.optLong("version", 0L);
                }
                if (revision <= 0L || revision < minRevision) {
                    FileLog.w("FdbRouteFailover: rejected manifest revision=" + revision + " < minRevision=" + minRevision);
                    return null;
                }
                long expiresAtSec = parseExpiresAtSeconds(payload);
                long nowSec = System.currentTimeMillis() / 1000L;
                if (expiresAtSec <= 0L || nowSec >= expiresAtSec) {
                    FileLog.w("FdbRouteFailover: rejected expired manifest expires_at=" + expiresAtSec + " now=" + nowSec);
                    return null;
                }

                List<RouteCandidate> candidates = new ArrayList<>();
                JSONArray arr = payload.optJSONArray("routes");
                if (arr == null) {
                    arr = payload.optJSONArray("endpoints");
                }
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject item = arr.optJSONObject(i);
                        if (item == null) continue;
                        RouteCandidate rc = parseCandidate(item, i);
                        if (rc != null) {
                            candidates.add(rc);
                        }
                    }
                }
                RouteCandidate topLevel = parseCandidate(payload, candidates.size());
                if (topLevel != null) {
                    boolean dup = false;
                    for (RouteCandidate existing : candidates) {
                        if (TextUtils.equals(existing.mtprotoHost, topLevel.mtprotoHost)
                                && existing.mtprotoPort == topLevel.mtprotoPort) {
                            dup = true;
                            break;
                        }
                    }
                    if (!dup) {
                        candidates.add(topLevel);
                    }
                }
                if (candidates.isEmpty()) {
                    return null;
                }
                Collections.sort(candidates, Comparator.comparingInt(c -> c.priority));

                List<String> extraBeacons = new ArrayList<>();
                JSONArray beaconsArr = payload.optJSONArray("beacon_urls");
                if (beaconsArr == null) {
                    beaconsArr = payload.optJSONArray("beacons");
                }
                if (beaconsArr != null) {
                    for (int i = 0; i < beaconsArr.length(); i++) {
                        String u = beaconsArr.optString(i, "").trim();
                        if (isValidHttpUrl(u) && !extraBeacons.contains(u)) {
                            extraBeacons.add(u);
                        }
                    }
                }
                List<String> dohHosts = new ArrayList<>();
                JSONArray dohHostsArr = payload.optJSONArray("doh_txt_hosts");
                if (dohHostsArr != null) {
                    for (int i = 0; i < dohHostsArr.length(); i++) {
                        String h = dohHostsArr.optString(i, "").trim();
                        if (isValidHost(h) && !dohHosts.contains(h)) {
                            dohHosts.add(h);
                        }
                    }
                }
                String dohDomain = payload.optString("doh_txt_domain", "").trim();
                if (isValidHost(dohDomain) && !dohHosts.contains(dohDomain)) {
                    dohHosts.add(dohDomain);
                }
                String primaryDohDomain = dohHosts.isEmpty() ? "" : dohHosts.get(0);

                return new VerifiedRouteManifest(revision, expiresAtSec, candidates, extraBeacons, primaryDohDomain, dohHosts);
            } catch (Throwable e) {
                FileLog.e(e);
                return null;
            }
        }

        private static RouteCandidate parseCandidate(JSONObject obj, int fallbackPriority) {
            if (obj == null) return null;
            String host = obj.optString("mtproto_host", "").trim();
            if (TextUtils.isEmpty(host)) {
                host = obj.optString("host", "").trim();
            }
            int port = obj.optInt("mtproto_port", 0);
            if (port <= 0) {
                port = obj.optInt("port", 0);
            }
            if (port <= 0) {
                port = getServerPort();
            }
            String apiUrl = obj.optString("api_url", "").trim();
            if (TextUtils.isEmpty(apiUrl)) {
                apiUrl = obj.optString("public_base_url", "").trim();
            }
            if (!TextUtils.isEmpty(apiUrl) && !isValidHttpUrl(apiUrl)) {
                apiUrl = "";
            }
            int priority = obj.optInt("priority", fallbackPriority);
            if (!isValidHost(host) || port < 1 || port > 65535) {
                return null;
            }
            return new RouteCandidate(host, port, apiUrl, priority);
        }

        private static long parseExpiresAtSeconds(JSONObject payload) {
            Object raw = payload.opt("expires_at");
            if (raw instanceof Number) {
                long v = ((Number) raw).longValue();
                return v > 1_000_000_000_000L ? (v / 1000L) : v;
            }
            if (raw instanceof String) {
                String s = ((String) raw).trim();
                if (TextUtils.isEmpty(s)) return 0L;
                try {
                    long v = Long.parseLong(s);
                    return v > 1_000_000_000_000L ? (v / 1000L) : v;
                } catch (NumberFormatException ignored) {
                }
                // ISO-8601 UTC string (e.g. 2027-01-01T00:00:00Z or with fractional seconds)
                String normalized = s.replaceFirst("\\.\\d+(Z|[+-]\\d\\d:?\\d\\d)$", "$1");
                String[] patterns = new String[]{
                        "yyyy-MM-dd'T'HH:mm:ss'Z'",
                        "yyyy-MM-dd'T'HH:mm:ssZ",
                        "yyyy-MM-dd'T'HH:mm:ssXXX"
                };
                for (String pattern : patterns) {
                    try {
                        SimpleDateFormat sdf = new SimpleDateFormat(pattern, Locale.US);
                        sdf.setTimeZone(TimeZone.getTimeZone("UTC"));
                        Date d = sdf.parse(normalized);
                        if (d != null) {
                            return d.getTime() / 1000L;
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
            return 0L;
        }

        private static RouteCandidate pickBestCandidate(List<RouteCandidate> candidates, String curHost, int curPort) {
            if (candidates.size() == 1) {
                return candidates.get(0);
            }
            int threads = Math.min(4, candidates.size());
            ExecutorService pool = Executors.newFixedThreadPool(threads);
            CountDownLatch allDone = new CountDownLatch(candidates.size());
            CountDownLatch firstAlternate = new CountDownLatch(1);
            final AtomicReference<RouteCandidate> fastestAlternate = new AtomicReference<>(null);
            final AtomicReference<RouteCandidate> fastestAny = new AtomicReference<>(null);

            for (RouteCandidate rc : candidates) {
                pool.execute(() -> {
                    try {
                        if (probeTcp(rc.mtprotoHost, rc.mtprotoPort, PROBE_TIMEOUT_MS)) {
                            fastestAny.compareAndSet(null, rc);
                            boolean isCurrent = TextUtils.equals(rc.mtprotoHost, curHost) && rc.mtprotoPort == curPort;
                            if (!isCurrent && fastestAlternate.compareAndSet(null, rc)) {
                                firstAlternate.countDown();
                            }
                        }
                    } finally {
                        allDone.countDown();
                    }
                });
            }

            try {
                if (!firstAlternate.await(PROBE_TIMEOUT_MS + 300L, TimeUnit.MILLISECONDS)) {
                    allDone.await(300L, TimeUnit.MILLISECONDS);
                }
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } finally {
                pool.shutdownNow();
            }

            if (fastestAlternate.get() != null) {
                return fastestAlternate.get();
            }
            if (fastestAny.get() != null) {
                return fastestAny.get();
            }
            for (RouteCandidate rc : candidates) {
                if (!TextUtils.equals(rc.mtprotoHost, curHost) || rc.mtprotoPort != curPort) {
                    return rc;
                }
            }
            return candidates.get(0);
        }

        private static boolean probeTcp(String host, int port, int timeoutMs) {
            Socket socket = new Socket();
            try {
                socket.connect(new InetSocketAddress(host, port), timeoutMs);
                return true;
            } catch (Throwable ignored) {
                return false;
            } finally {
                try {
                    socket.close();
                } catch (Throwable ignored) {
                }
            }
        }

        private static String httpGetString(String urlStr, String acceptHeader) {
            if (!isValidHttpUrl(urlStr)) return null;
            HttpURLConnection conn = null;
            try {
                String currentUrl = urlStr;
                boolean connected = false;
                for (int redirect = 0; redirect < 5; redirect++) {
                    conn = (HttpURLConnection) new URL(currentUrl).openConnection();
                    conn.setInstanceFollowRedirects(false);
                    conn.setConnectTimeout(BEACON_CONNECT_TIMEOUT_MS);
                    conn.setReadTimeout(BEACON_READ_TIMEOUT_MS);
                    conn.setRequestMethod("GET");
                    conn.setRequestProperty("Cache-Control", "no-cache");
                    if (!TextUtils.isEmpty(acceptHeader)) {
                        conn.setRequestProperty("Accept", acceptHeader);
                    }
                    int code = conn.getResponseCode();
                    if (code == HttpURLConnection.HTTP_MOVED_PERM
                            || code == HttpURLConnection.HTTP_MOVED_TEMP
                            || code == HttpURLConnection.HTTP_SEE_OTHER
                            || code == 307 || code == 308) {
                        String location = conn.getHeaderField("Location");
                        conn.disconnect();
                        conn = null;
                        if (TextUtils.isEmpty(location)) return null;
                        String nextUrl = new URL(new URL(currentUrl), location).toString();
                        if (!isValidHttpUrl(nextUrl)) return null;
                        currentUrl = nextUrl;
                        continue;
                    }
                    if (code != 200) return null;
                    connected = true;
                    break;
                }
                if (!connected || conn == null) return null;
                StringBuilder sb = new StringBuilder();
                try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    char[] buf = new char[4096];
                    int read;
                    while ((read = br.read(buf)) != -1) {
                        sb.append(buf, 0, read);
                        if (sb.length() > MAX_MANIFEST_BYTES) {
                            return null;
                        }
                    }
                }
                return sb.toString();
            } catch (Throwable ignored) {
                return null;
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
        }

        private static byte[] decodeBase64Flexible(String raw) {
            if (TextUtils.isEmpty(raw)) return null;
            try {
                String s = raw.replaceAll("\\s+", "").replace('-', '+').replace('_', '/');
                int rem = s.length() % 4;
                if (rem == 2) s += "==";
                else if (rem == 3) s += "=";
                else if (rem == 1) return null;
                return Base64.decode(s, Base64.NO_WRAP);
            } catch (Throwable ignored) {
                return null;
            }
        }

        /**
         * Pure-Java RFC 8032 Ed25519 signature verifier (API 23..36 compatible, zero third-party deps).
         */
        static final class Ed25519Verifier {
            private static final BigInteger P = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19));
            private static final BigInteger L = BigInteger.ONE.shiftLeft(252)
                    .add(new BigInteger("27742317777372353535851937790883648493"));
            private static final BigInteger TWO = BigInteger.valueOf(2);
            private static final BigInteger D = BigInteger.valueOf(-121665)
                    .multiply(BigInteger.valueOf(121666).modInverse(P)).mod(P);
            private static final BigInteger TWO_D = D.multiply(TWO).mod(P);
            private static final BigInteger I = TWO.modPow(P.subtract(BigInteger.ONE).shiftRight(2), P);
            private static final BigInteger P_MINUS_5_DIV_8 = P.subtract(BigInteger.valueOf(5)).shiftRight(3);
            private static final Point BASE_POINT;

            static {
                BigInteger by = BigInteger.valueOf(4).multiply(BigInteger.valueOf(5).modInverse(P)).mod(P);
                BigInteger bx = new BigInteger("15112221349535400772501151409588531511454012693041857206046113283949847762202");
                BASE_POINT = new Point(bx, by, BigInteger.ONE, bx.multiply(by).mod(P));
            }

            private static final Point IDENTITY = new Point(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO);

            private static final class Point {
                final BigInteger x, y, z, t;

                Point(BigInteger x, BigInteger y, BigInteger z, BigInteger t) {
                    this.x = x;
                    this.y = y;
                    this.z = z;
                    this.t = t;
                }
            }

            static boolean verify(byte[] publicKey32, byte[] message, byte[] signature64) {
                if (publicKey32 == null || publicKey32.length != 32
                        || message == null
                        || signature64 == null || signature64.length != 64) {
                    return false;
                }
                try {
                    Point aPoint = decodePoint(publicKey32);
                    if (aPoint == null) return false;

                    byte[] rBytes = Arrays.copyOfRange(signature64, 0, 32);
                    byte[] sBytes = Arrays.copyOfRange(signature64, 32, 64);

                    Point rPoint = decodePoint(rBytes);
                    if (rPoint == null) return false;

                    BigInteger s = fromLittleEndian(sBytes);
                    if (s.signum() < 0 || s.compareTo(L) >= 0) {
                        return false;
                    }

                    MessageDigest sha512 = MessageDigest.getInstance("SHA-512");
                    sha512.update(rBytes);
                    sha512.update(publicKey32);
                    sha512.update(message);
                    BigInteger h = fromLittleEndian(sha512.digest()).mod(L);

                    Point lhs = scalarMult(BASE_POINT, s);
                    Point rhs = add(rPoint, scalarMult(aPoint, h));
                    return pointEquals(lhs, rhs);
                } catch (Throwable ignored) {
                    return false;
                }
            }

            private static Point decodePoint(byte[] enc) {
                if (enc == null || enc.length != 32) return null;
                int signBit = (enc[31] & 0x80) != 0 ? 1 : 0;
                byte[] copy = Arrays.copyOf(enc, 32);
                copy[31] &= 0x7F;
                BigInteger y = fromLittleEndian(copy);
                if (y.compareTo(P) >= 0) {
                    return null;
                }
                BigInteger y2 = y.multiply(y).mod(P);
                BigInteger u = y2.subtract(BigInteger.ONE).mod(P);
                BigInteger v = D.multiply(y2).add(BigInteger.ONE).mod(P);
                BigInteger v2 = v.multiply(v).mod(P);
                BigInteger v3 = v2.multiply(v).mod(P);
                BigInteger v7 = v3.multiply(v3).mod(P).multiply(v).mod(P);
                BigInteger uv7 = u.multiply(v7).mod(P);
                BigInteger x = u.multiply(v3).mod(P).multiply(uv7.modPow(P_MINUS_5_DIV_8, P)).mod(P);

                BigInteger vx2 = v.multiply(x).mod(P).multiply(x).mod(P);
                if (!vx2.equals(u)) {
                    if (vx2.equals(P.subtract(u).mod(P))) {
                        x = x.multiply(I).mod(P);
                    } else {
                        return null;
                    }
                }
                if (x.signum() == 0 && signBit == 1) {
                    return null;
                }
                if (x.testBit(0) != (signBit == 1)) {
                    x = P.subtract(x).mod(P);
                }
                return new Point(x, y, BigInteger.ONE, x.multiply(y).mod(P));
            }

            private static Point add(Point p1, Point p2) {
                BigInteger a = p1.y.subtract(p1.x).multiply(p2.y.subtract(p2.x)).mod(P);
                BigInteger b = p1.y.add(p1.x).multiply(p2.y.add(p2.x)).mod(P);
                BigInteger c = TWO_D.multiply(p1.t).mod(P).multiply(p2.t).mod(P);
                BigInteger d = TWO.multiply(p1.z).mod(P).multiply(p2.z).mod(P);
                BigInteger e = b.subtract(a).mod(P);
                BigInteger f = d.subtract(c).mod(P);
                BigInteger g = d.add(c).mod(P);
                BigInteger h = b.add(a).mod(P);
                return new Point(
                        e.multiply(f).mod(P),
                        g.multiply(h).mod(P),
                        f.multiply(g).mod(P),
                        e.multiply(h).mod(P)
                );
            }

            private static Point scalarMult(Point base, BigInteger k) {
                Point result = IDENTITY;
                Point addend = base;
                int bitLen = k.bitLength();
                for (int i = 0; i < bitLen; i++) {
                    if (k.testBit(i)) {
                        result = add(result, addend);
                    }
                    addend = add(addend, addend);
                }
                return result;
            }

            private static boolean pointEquals(Point p1, Point p2) {
                BigInteger x1z2 = p1.x.multiply(p2.z).mod(P);
                BigInteger x2z1 = p2.x.multiply(p1.z).mod(P);
                if (!x1z2.equals(x2z1)) return false;
                BigInteger y1z2 = p1.y.multiply(p2.z).mod(P);
                BigInteger y2z1 = p2.y.multiply(p1.z).mod(P);
                return y1z2.equals(y2z1);
            }

            private static BigInteger fromLittleEndian(byte[] le) {
                byte[] be = new byte[le.length];
                for (int i = 0; i < le.length; i++) {
                    be[i] = le[le.length - 1 - i];
                }
                return new BigInteger(1, be);
            }
        }
    }
}
