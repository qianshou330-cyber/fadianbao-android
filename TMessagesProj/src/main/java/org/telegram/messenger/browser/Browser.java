/*
 * This is the source code of Telegram for Android v. 5.x.x.
 * It is licensed under GNU GPL v. 2 or later.
 * You should have received a copy of the license in this archive (see LICENSE).
 *
 * Copyright Nikolai Kudashov, 2013-2018.
 */

package org.telegram.messenger.browser;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.TextUtils;

import org.telegram.messenger.AccountInstance;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.CustomTabsCopyReceiver;
import org.telegram.messenger.FeedReports;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.ShareBroadcastReceiver;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.support.customtabs.CustomTabsCallback;
import org.telegram.messenger.support.customtabs.CustomTabsClient;
import org.telegram.messenger.support.customtabs.CustomTabsIntent;
import org.telegram.messenger.support.customtabs.CustomTabsServiceConnection;
import org.telegram.messenger.support.customtabs.CustomTabsSession;
import org.telegram.messenger.support.customtabsclient.shared.CustomTabsHelper;
import org.telegram.messenger.support.customtabsclient.shared.ServiceConnection;
import org.telegram.messenger.support.customtabsclient.shared.ServiceConnectionCallback;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_account;
import org.telegram.ui.ActionBar.ActionBarLayout;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheetTabs;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.BubbleActivity;
import org.telegram.ui.LaunchActivity;

import java.lang.ref.WeakReference;
import java.net.IDN;
import java.net.URISyntaxException;
import java.net.URLEncoder;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class Browser {

    private static WeakReference<CustomTabsSession> customTabsCurrentSession;
    private static CustomTabsSession customTabsSession;
    private static CustomTabsClient customTabsClient;
    private static CustomTabsServiceConnection customTabsServiceConnection;
    private static String customTabsPackageToBind;
    private static WeakReference<Activity> currentCustomTabsActivity;

    private static CustomTabsSession getCurrentSession() {
        return customTabsCurrentSession == null ? null : customTabsCurrentSession.get();
    }

    private static void setCurrentSession(CustomTabsSession session) {
        customTabsCurrentSession = new WeakReference<>(session);
    }

    private static CustomTabsSession getSession() {
        if (customTabsClient == null) {
            customTabsSession = null;
        } else if (customTabsSession == null) {
            customTabsSession = customTabsClient.newSession(new NavigationCallback());
            setCurrentSession(customTabsSession);
        }
        return customTabsSession;
    }

    public static void bindCustomTabsService(Activity activity) {
        Activity currentActivity = currentCustomTabsActivity == null ? null : currentCustomTabsActivity.get();
        if (currentActivity != null && currentActivity != activity) {
            unbindCustomTabsService(currentActivity);
        }
        if (customTabsClient != null) {
            return;
        }
        currentCustomTabsActivity = new WeakReference<>(activity);
        try {
            if (TextUtils.isEmpty(customTabsPackageToBind)) {
                customTabsPackageToBind = CustomTabsHelper.getPackageNameToUse(activity);
                if (customTabsPackageToBind == null) {
                    return;
                }
            }
            customTabsServiceConnection = new ServiceConnection(new ServiceConnectionCallback() {
                @Override
                public void onServiceConnected(CustomTabsClient client) {
                    customTabsClient = client;
                    if (MessagesController.getInstance(UserConfig.selectedAccount).isWebBrowserUseCustomTabs()) {
                        if (customTabsClient != null) {
                            try {
                                customTabsClient.warmup(0);
                            } catch (Exception e) {
                                FileLog.e(e);
                            }
                        }
                    }
                }

                @Override
                public void onServiceDisconnected() {
                    customTabsClient = null;
                }
            });
            if (!CustomTabsClient.bindCustomTabsService(activity, customTabsPackageToBind, customTabsServiceConnection)) {
                customTabsServiceConnection = null;
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    public static void unbindCustomTabsService(Activity activity) {
        if (customTabsServiceConnection == null) {
            return;
        }
        Activity currentActivity = currentCustomTabsActivity == null ? null : currentCustomTabsActivity.get();
        if (currentActivity == activity) {
            currentCustomTabsActivity.clear();
        }
        try {
            activity.unbindService(customTabsServiceConnection);
        } catch (Exception ignore) {

        }
        customTabsClient = null;
        customTabsSession = null;
    }

    private static class NavigationCallback extends CustomTabsCallback {
        @Override
        public void onNavigationEvent(int navigationEvent, Bundle extras) {

        }
    }

    public static void openUrl(Context context, String url) {
        if (url == null) {
            return;
        }
        openUrl(context, Uri.parse(url), true);
    }

    public static void openUrlInSystemBrowser(Context context, String url) {
        openUrlInSystemBrowser(context, url, false);
    }

    public static void openUrlInSystemBrowser(Context context, String url, boolean keepWebAuthTokens) {
        if (url == null) {
            return;
        }
        openUrl(context, Uri.parse(url), false, true, false, null, null, false, false, false, keepWebAuthTokens);
    }

    public static void openUrl(Context context, Uri uri) {
        openUrl(context, uri, true);
    }

    public static void openUrl(Context context, String url, boolean allowCustom) {
        if (context == null || url == null) {
            return;
        }
        openUrl(context, Uri.parse(url), allowCustom);
    }

    public static void openUrl(Context context, Uri uri, boolean allowCustom) {
        openUrl(context, uri, allowCustom, true);
    }

    public static void openUrl(final Context context, final String url, final boolean allowCustom, boolean tryTelegraph) {
        openUrl(context, Uri.parse(url), allowCustom, tryTelegraph);
    }

    public static boolean isTelegraphUrl(String url, boolean equals) {
        return isTelegraphUrl(url, equals, false);
    }
    public static boolean isTelegraphUrl(String url, boolean equals, boolean forceHttps) {
        if (equals) {
            return url.equals("telegra.ph") || url.equals("te.legra.ph") || url.equals("graph.org");
        }
        return url.matches("^(https" + (forceHttps ? "" : "?") + "://)?(te\\.?legra\\.ph|graph\\.org)(/.*|$)"); // telegra.ph, te.legra.ph, graph.org
    }

    private static final java.util.regex.Pattern FDB_ROOT_USERNAME_PATH_PATTERN =
            java.util.regex.Pattern.compile("^/([A-Za-z0-9_]{5,32})/?$");
    private static final java.util.regex.Pattern FDB_MULTI_STORY_PATH_PATTERN =
            java.util.regex.Pattern.compile("^/([A-Za-z][A-Za-z0-9_]{4,31})/s/([0-9]+|live)/?$", java.util.regex.Pattern.CASE_INSENSITIVE);
    private static final java.util.regex.Pattern FDB_MULTI_ALBUM_PATH_PATTERN =
            java.util.regex.Pattern.compile("^/([A-Za-z][A-Za-z0-9_]{4,31})/a/([0-9]+)/?$");
    private static final java.util.regex.Pattern FDB_MULTI_POST_PATH_PATTERN =
            java.util.regex.Pattern.compile("^/([A-Za-z][A-Za-z0-9_]{4,31})/([0-9]+)(?:/([0-9]+))?/?$");
    private static final java.util.Set<String> FDB_RESERVED_ROOT_PATHS = new java.util.HashSet<>(java.util.Arrays.asList(
            "admin", "api", "assets", "data", "uploads", "privacy", "terms",
            "about", "news", "download", "downloads", "index", "robots", "sitemap",
            "joinchat", "contact", "addlist", "folder", "addstickers", "addemoji", "addtheme", "addstyle", "boost", "login", "share"
    ));

    public static String extractFdbRootUsernamePath(String path) {
        if (TextUtils.isEmpty(path)) {
            return null;
        }
        Matcher m = FDB_ROOT_USERNAME_PATH_PATTERN.matcher(path);
        if (!m.matches()) {
            return null;
        }
        String candidate = m.group(1);
        if (TextUtils.isEmpty(candidate) || FDB_RESERVED_ROOT_PATHS.contains(candidate.toLowerCase(java.util.Locale.US))) {
            return null;
        }
        return candidate;
    }

    /**
     * Parses multi-segment branded root paths like /&lt;user&gt;/s/&lt;storyId|live&gt;, /&lt;user&gt;/a/&lt;albumId&gt;,
     * /&lt;user&gt;/&lt;postId&gt;, or /&lt;group&gt;/&lt;topicId&gt;/&lt;postId&gt; while strictly rejecting reserved root website paths.
     * Returns {username, kind ("story"|"album"|"post"), id} or {username, "thread_post", threadId, postId} or null.
     */
    public static String[] parseFdbMultiSegmentUsernamePath(String path) {
        if (TextUtils.isEmpty(path)) {
            return null;
        }
        Matcher ms = FDB_MULTI_STORY_PATH_PATTERN.matcher(path);
        if (ms.matches()) {
            String candidate = ms.group(1);
            if (!TextUtils.isEmpty(candidate) && !FDB_RESERVED_ROOT_PATHS.contains(candidate.toLowerCase(java.util.Locale.US))) {
                return new String[]{candidate, "story", ms.group(2).toLowerCase(java.util.Locale.US)};
            }
            return null;
        }
        Matcher ma = FDB_MULTI_ALBUM_PATH_PATTERN.matcher(path);
        if (ma.matches()) {
            String candidate = ma.group(1);
            if (!TextUtils.isEmpty(candidate) && !FDB_RESERVED_ROOT_PATHS.contains(candidate.toLowerCase(java.util.Locale.US))) {
                return new String[]{candidate, "album", ma.group(2)};
            }
            return null;
        }
        Matcher mp = FDB_MULTI_POST_PATH_PATTERN.matcher(path);
        if (mp.matches()) {
            String candidate = mp.group(1);
            if (!TextUtils.isEmpty(candidate) && !FDB_RESERVED_ROOT_PATHS.contains(candidate.toLowerCase(java.util.Locale.US))) {
                if (!TextUtils.isEmpty(mp.group(3))) {
                    return new String[]{candidate, "thread_post", mp.group(2), mp.group(3)};
                }
                return new String[]{candidate, "post", mp.group(2)};
            }
            return null;
        }
        return null;
    }

    public static boolean isFdbBrandedPath(String path) {
        if (TextUtils.isEmpty(path) || path.length() <= 1) {
            return false;
        }
        String pathLower = path.toLowerCase(java.util.Locale.US);
        if (pathLower.startsWith("/u/") || pathLower.startsWith("/join/")
                || pathLower.startsWith("/contact/") || pathLower.startsWith("/+")
                || pathLower.startsWith("/joinchat/") || pathLower.startsWith("/addlist/")
                || pathLower.startsWith("/folder/") || pathLower.startsWith("/addstickers/")
                || pathLower.startsWith("/addemoji/") || pathLower.startsWith("/addtheme/")
                || pathLower.startsWith("/addstyle/")
                || pathLower.startsWith("/bg/") || pathLower.startsWith("/c/")) {
            return true;
        }
        return extractFdbRootUsernamePath(path) != null || parseFdbMultiSegmentUsernamePath(path) != null;
    }

    public static String extractUsername(String link) {
        if (link == null || TextUtils.isEmpty(link)) {
            return null;
        }
        String trimmed = link.trim();
        if (trimmed.startsWith("@")) {
            return trimmed.substring(1);
        }
        String lower = trimmed.toLowerCase(java.util.Locale.US);
        String[] prefixes = new String[]{
                "https://aiwl2027.com/u/",
                "http://aiwl2027.com/u/",
                "aiwl2027.com/u/",
                "https://www.aiwl2027.com/u/",
                "http://www.aiwl2027.com/u/",
                "www.aiwl2027.com/u/",
                "https://fdb.im/u/",
                "http://fdb.im/u/",
                "fdb.im/u/",
                "https://fdb.im/",
                "http://fdb.im/",
                "fdb.im/",
                "fdb://u/"
        };
        for (String prefix : prefixes) {
            if (lower.startsWith(prefix)) {
                String rest = trimmed.substring(prefix.length());
                int q = rest.indexOf('?');
                if (q >= 0) rest = rest.substring(0, q);
                int s = rest.indexOf('/');
                if (s >= 0) rest = rest.substring(0, s);
                return TextUtils.isEmpty(rest) ? null : rest;
            }
        }
        if (lower.startsWith("https://") || lower.startsWith("http://")) {
            try {
                Uri uri = Uri.parse(trimmed);
                String host = uri != null && uri.getHost() != null ? uri.getHost().toLowerCase(java.util.Locale.US) : "";
                if ("aiwl2027.com".equals(host) || "www.aiwl2027.com".equals(host)) {
                    String rootUser = extractFdbRootUsernamePath(uri.getPath());
                    if (!TextUtils.isEmpty(rootUser)) {
                        return rootUser;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    public static boolean urlMustNotHaveConfirmation(String url) {
        if (TextUtils.isEmpty(url)) {
            return false;
        }
        return isTelegraphUrl(url, false, true);
    }

    public static boolean isGetPremiumUrl(String url) {
        return url != null && url.matches("(?i)^(https?://)?(t\\.me|telegram\\.me|telegram\\.dog)/getpremium([/?#].*)?$");
    }

    public static class Progress {

        private Runnable onInitListener;
        private Runnable onCancelListener;
        private Runnable onEndListener;

        public Progress() {

        }

        public Progress(Runnable init, Runnable end) {
            this.onInitListener = init;
            this.onEndListener = end;
        }

        public void init() {
            if (onInitListener != null) {
                onInitListener.run();
                onInitListener = null;
            }
        }
        public void end() {
            end(false);
        }
        public void end(boolean replaced) {
            if (onEndListener != null) {
                onEndListener.run();
            }
        }

        public void cancel() {
            cancel(false);
        }
        public void cancel(boolean replaced) {
            if (onCancelListener != null) {
                onCancelListener.run();
            }
            end(replaced);
        }

        public Progress onCancel(Runnable onCancelListener) {
            this.onCancelListener = onCancelListener;
            return this;
        }

        public Progress onEnd(Runnable onEndListener) {
            this.onEndListener = onEndListener;
            return this;
        }
    }

    public static void openUrl(final Context context, Uri uri, final boolean allowCustom, boolean tryTelegraph) {
        openUrl(context, uri, allowCustom, tryTelegraph, false, null, null, false, true, false);
    }

    public static void openUrl(final Context context, Uri uri, final boolean allowCustom, boolean tryTelegraph, Progress inCaseLoading) {
        openUrl(context, uri, allowCustom, tryTelegraph, false, inCaseLoading, null, false, true, false);
    }

    private static boolean isWebAuthTokenParam(String part) {
        final int eq = part.indexOf('=');
        String name = eq < 0 ? part : part.substring(0, eq);
        for (int i = 0; i < 4; ++i) {
            final String decoded = Uri.decode(name);
            if (TextUtils.equals(decoded, name)) break;
            name = decoded;
        }
        while (name.startsWith("?")) {
            name = name.substring(1);
        }
        name = name.toLowerCase();
        return name.startsWith("tgwebauth") || name.equals("autologin_token");
    }

    private static String withoutWebAuthTokenParams(String encoded) {
        if (encoded == null) return null;
        final StringBuilder sb = new StringBuilder();
        boolean removed = false, first = true;
        for (String part : encoded.split("&", -1)) {
            if (isWebAuthTokenParam(part)) {
                removed = true;
                continue;
            }
            if (!first) sb.append('&');
            first = false;
            sb.append(part);
        }
        return removed ? sb.toString() : null;
    }

    private static String withoutWebAuthTokenFragmentParams(String encoded) {
        if (encoded == null) return null;
        final int question = encoded.indexOf('?');
        if (question < 0) {
            return withoutWebAuthTokenParams(encoded);
        }
        final String routePart = encoded.substring(0, question);
        final String paramsPart = encoded.substring(question + 1);
        final String route = withoutWebAuthTokenParams(routePart);
        final String params = withoutWebAuthTokenParams(paramsPart);
        if (route == null && params == null) return null;
        final String rest = params != null ? params : paramsPart;
        return (route != null ? route : routePart) + (rest.isEmpty() ? "" : "?" + rest);
    }

    public static Uri withoutWebAuthTokens(Uri uri) {
        if (uri == null || !("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))) {
            return uri;
        }
        final String query = withoutWebAuthTokenParams(uri.getEncodedQuery());
        final String fragment = withoutWebAuthTokenFragmentParams(uri.getEncodedFragment());
        if (query == null && fragment == null) {
            return uri;
        }
        final Uri.Builder builder = uri.buildUpon();
        if (query != null) builder.encodedQuery(query.isEmpty() ? null : query);
        if (fragment != null) builder.encodedFragment(fragment.isEmpty() ? null : fragment);
        return builder.build();
    }

    public static void openUrl(final Context context, Uri uri, boolean _allowCustom, boolean tryTelegraph, boolean forceNotInternalForApps, Progress inCaseLoading, String browser, boolean allowIntent, boolean allowInAppBrowser, boolean forceRequest) {
        openUrl(context, uri, _allowCustom, tryTelegraph, forceNotInternalForApps, inCaseLoading, browser, allowIntent, allowInAppBrowser, forceRequest, false);
    }

    public static void openUrl(final Context context, Uri uri, boolean _allowCustom, boolean tryTelegraph, boolean forceNotInternalForApps, Progress inCaseLoading, String browser, boolean allowIntent, boolean allowInAppBrowser, boolean forceRequest, boolean keepWebAuthTokens) {
        if (context == null || uri == null) {
            return;
        }
        final String rawScheme = uri.getScheme() != null ? uri.getScheme().trim().toLowerCase(Locale.US) : "";
        if ("javascript".equals(rawScheme) || "file".equals(rawScheme) || "data".equals(rawScheme)
                || "content".equals(rawScheme) || "vbscript".equals(rawScheme)) {
            FileLog.w("Browser: blocked unsafe URI scheme=" + rawScheme);
            return;
        }
        if ("intent".equals(rawScheme)) {
            Uri safeFallback = extractSafeIntentFallback(uri.toString());
            if (safeFallback == null) {
                FileLog.w("Browser: blocked intent:// URI without safe http/https/fdb browser_fallback_url");
                return;
            }
            uri = safeFallback;
        }
        FeedReports.pendingLink.opened(uri.toString()); // a chat's open_link, sent at the open
        if (!keepWebAuthTokens) {
            uri = withoutWebAuthTokens(uri);
        }
        final int currentAccount = UserConfig.selectedAccount;
        boolean[] forceBrowser = new boolean[]{false};
        boolean internalUri = isInternalUri(uri, forceBrowser);
        String browserPackage = getBrowserPackageName(browser);
        if (browserPackage != null) {
            tryTelegraph = false;
            _allowCustom = false;
        }
        final boolean allowCustom = _allowCustom;
        if (tryTelegraph) {
            try {
                String host = AndroidUtilities.getHostAuthority(uri);
                String shareDomain = org.telegram.messenger.FdbConfig.SHARE_DOMAIN;
                String lowerUrl = uri.toString().toLowerCase(java.util.Locale.US);
                if (UserConfig.getInstance(UserConfig.selectedAccount).getCurrentUser() != null && (isTelegraphUrl(host, true) || shareDomain.equalsIgnoreCase(host) && (lowerUrl.contains(shareDomain + "/faq") || lowerUrl.contains(shareDomain + "/privacy") || lowerUrl.contains(shareDomain + "/blog")))) {
                    final AlertDialog[] progressDialog = new AlertDialog[] {
                        new AlertDialog(context, AlertDialog.ALERT_TYPE_SPINNER)
                    };

                    Uri finalUri = uri;
                    TL_account.getWebPagePreview req = new TL_account.getWebPagePreview();
                    req.message = uri.toString();
                    final int reqId = ConnectionsManager.getInstance(UserConfig.selectedAccount).sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
                        if (inCaseLoading != null) {
                            inCaseLoading.end();
                        } else {
                            try {
                                progressDialog[0].dismiss();
                            } catch (Throwable ignore) {}
                            progressDialog[0] = null;
                        }

                        boolean ok = false;
                        if (response instanceof TL_account.webPagePreview) {
                            final TL_account.webPagePreview preview = (TL_account.webPagePreview) response;
                            MessagesController.getInstance(currentAccount).putUsers(preview.users, false);
                            MessagesController.getInstance(currentAccount).putChats(preview.chats, false);
                            if (preview.media instanceof TLRPC.TL_messageMediaWebPage) {
                                TLRPC.TL_messageMediaWebPage webPage = (TLRPC.TL_messageMediaWebPage) preview.media;
                                if (webPage.webpage instanceof TLRPC.TL_webPage && webPage.webpage.cached_page != null) {
                                    NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.openArticle, webPage.webpage, finalUri.toString());
                                    ok = true;
                                }
                            }
                        }
                        FeedReports.instantViewAnswered(finalUri.toString(), ok); // News's open_iv of this link: a fallback is external
                        if (!ok) {
                            openUrl(context, finalUri, allowCustom, false);
                        }
                    }));
                    if (inCaseLoading != null) {
                        inCaseLoading.init();
                    } else {
                        AndroidUtilities.runOnUIThread(() -> {
                            if (progressDialog[0] == null) {
                                return;
                            }
                            try {
                                progressDialog[0].setOnCancelListener(dialog -> ConnectionsManager.getInstance(UserConfig.selectedAccount).cancelRequest(reqId, true));
                                progressDialog[0].show();
                            } catch (Exception ignore) {}
                        }, 1000);
                    }
                    return;
                }
            } catch (Exception ignore) {

            }
        }
        try {
            String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase() : "";
            if (scheme != null && scheme.contains("."))
                return;
            if ("http".equals(scheme) || "https".equals(scheme)) {
                try {
                    uri = uri.normalizeScheme();
                } catch (Exception e) {
                    FileLog.e(e);
                }
            }
            String host = AndroidUtilities.getHostAuthority(uri.toString().toLowerCase());
            if (AccountInstance.getInstance(currentAccount).getMessagesController().config.autologinDomains.get().contains(host)) {
                final String autologin_token = URLEncoder.encode(AccountInstance.getInstance(UserConfig.selectedAccount).getMessagesController().autologinToken, "UTF-8");
                uri = uri.buildUpon()
                    .appendQueryParameter("autologin_token", autologin_token)
                    .build();
            }
            if (allowCustom && !(uri != null && MessagesController.getInstance(currentAccount).isWebBrowserOpenInApp(uri.toString())) && MessagesController.getInstance(currentAccount).isWebBrowserUseCustomTabs() && !internalUri && !scheme.equals("tel") && !isTonsite(uri.toString())) {
                if (forceBrowser[0] || !openInExternalApp(context, uri.toString(), false) || !hasAppToOpen(context, uri.toString())) {
                    if (MessagesController.getInstance(currentAccount).config.authDomains.get().contains(host)) {
                        Intent intent = new Intent(Intent.ACTION_VIEW, uri);
                        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        ApplicationLoader.applicationContext.startActivity(intent);
                        return;
                    }

                    Intent share = new Intent(ApplicationLoader.applicationContext, ShareBroadcastReceiver.class);
                    share.setAction(Intent.ACTION_SEND);

                    PendingIntent copy = PendingIntent.getBroadcast(ApplicationLoader.applicationContext, 0, new Intent(ApplicationLoader.applicationContext, CustomTabsCopyReceiver.class), PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

                    CustomTabsIntent.Builder builder = new CustomTabsIntent.Builder(getSession());

                    builder.addMenuItem(LocaleController.getString(R.string.CopyLink), copy);

                    builder.setToolbarColor(Theme.getColor(Theme.key_actionBarBrowser));
                    builder.setShowTitle(true);
                    builder.setActionButton(BitmapFactory.decodeResource(context.getResources(), R.drawable.msg_filled_shareout), LocaleController.getString(R.string.ShareFile), PendingIntent.getBroadcast(ApplicationLoader.applicationContext, 0, share, PendingIntent.FLAG_MUTABLE ), true);

                    CustomTabsIntent intent = builder.build();
                    intent.setUseNewTask();
                    intent.launchUrl(context, uri);
                    return;
                }
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        try {


            final boolean inappBrowser = (
                allowInAppBrowser && BubbleActivity.instance == null &&
                uri != null && MessagesController.getInstance(currentAccount).isWebBrowserOpenInApp(uri.toString()) &&
                TextUtils.isEmpty(browserPackage) &&
                (uri.getScheme() == null || "https".equals(uri.getScheme()) || "http".equals(uri.getScheme()) || "tonsite".equals(uri.getScheme()))
                ||
                isTonsite(uri.toString())
            );
            final boolean isIntentScheme = uri.getScheme() != null && uri.getScheme().equalsIgnoreCase("intent");
            if (internalUri && LaunchActivity.instance != null) {
                openAsInternalIntent(LaunchActivity.instance, uri.toString(), forceNotInternalForApps, forceRequest, inCaseLoading);
            } else {
                if (inappBrowser) {
                    if (!openInExternalApp(context, uri.toString(), allowIntent)) {
                        if (uri != null && uri.getScheme() != null && uri.getScheme().equalsIgnoreCase("intent")) {
                            Uri safeFallback = extractSafeIntentFallback(uri.toString());
                            if (safeFallback == null) {
                                return;
                            }
                            uri = safeFallback;
                        }
                        if (!isSafeFallbackUrl(uri != null ? uri.toString() : null)) {
                            return;
                        }
                        openInTelegramBrowser(context, uri.toString(), inCaseLoading);
                    }
                } else {
                    openInExternalBrowser(context, uri.toString(), allowIntent, browserPackage);
                }
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    /**
     * Strictly validate fallback/deeplink URLs to http, https, or fdb schemes only.
     * Blocks javascript:, file:, intent:, data:, content:, etc.
     */
    public static boolean isSafeFallbackUrl(String url) {
        if (TextUtils.isEmpty(url)) {
            return false;
        }
        try {
            Uri parsed = Uri.parse(url.trim());
            if (parsed == null) {
                return false;
            }
            String scheme = parsed.getScheme();
            if (TextUtils.isEmpty(scheme)) {
                return false;
            }
            String s = scheme.trim().toLowerCase(Locale.US);
            if ("http".equals(s) || "https".equals(s)) {
                return !TextUtils.isEmpty(parsed.getHost());
            }
            return "fdb".equals(s);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static Uri extractSafeIntentFallback(String intentUri) {
        if (TextUtils.isEmpty(intentUri)) {
            return null;
        }
        try {
            final Intent intent = Intent.parseUri(intentUri, Intent.URI_INTENT_SCHEME);
            final String fallbackUrl = intent.getStringExtra("browser_fallback_url");
            if (isSafeFallbackUrl(fallbackUrl)) {
                return Uri.parse(fallbackUrl.trim());
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    public static boolean openAsInternalIntent(Context context, String url) {
        return openAsInternalIntent(context, url, false, false, null);
    }
    public static boolean openAsInternalIntent(Context context, String url, Browser.Progress progress) {
        return openAsInternalIntent(context, url, false, false, progress);
    }
    public static boolean openAsInternalIntent(Context context, String url,  boolean forceNotInternalForApps) {
        return openAsInternalIntent(context, url, forceNotInternalForApps, false, null);
    }
    public static boolean openAsInternalIntent(Context context, String url, boolean forceNotInternalForApps, boolean forceRequest, Progress progress) {
        if (url == null) return false;
        LaunchActivity activity = null;
        if (AndroidUtilities.findActivity(context) instanceof LaunchActivity) {
            activity = (LaunchActivity) AndroidUtilities.findActivity(context);
        } else if (LaunchActivity.instance != null) {
            activity = LaunchActivity.instance;
        } else {
            return false;
        }
        if (activity == null) return false;
        final Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
        ComponentName componentName = new ComponentName(context.getPackageName(), LaunchActivity.class.getName());
        intent.setComponent(componentName);
        intent.putExtra(android.provider.Browser.EXTRA_CREATE_NEW_TAB, true);
        intent.putExtra(android.provider.Browser.EXTRA_APPLICATION_ID, context.getPackageName());
        intent.putExtra(LaunchActivity.EXTRA_FORCE_NOT_INTERNAL_APPS, forceNotInternalForApps);
        intent.putExtra(LaunchActivity.EXTRA_FORCE_REQUEST, forceRequest);
        activity.onNewIntent(intent, progress);
        return true;
    }

    public static boolean openInTelegramBrowser(Context context, String url, Browser.Progress progress) {
        FeedReports.pendingLink.opened(url); // a chat's open_link, sent at the open
        if (LaunchActivity.instance != null) {
            BottomSheetTabs tabs = LaunchActivity.instance.getBottomSheetTabs();
            if (tabs != null && tabs.tryReopenTab(url) != null) {
                return true;
            }
        }
        BaseFragment fragment = LaunchActivity.getSafeLastFragment();
        if (fragment != null && fragment.getArticleViewer() != null) {
            fragment.getArticleViewer().open(url, progress);
            return true;
        }
        if (fragment != null && fragment.getParentLayout() instanceof ActionBarLayout) {
            fragment = ((ActionBarLayout) fragment.getParentLayout()).getSheetFragment();
        }
        if (fragment == null) return false;
        fragment.createArticleViewer(false).open(url, progress);
        return true;
    }

    public static boolean openInExternalBrowser(Context context, String url, boolean allowIntent) {
        return openInExternalBrowser(context, url, allowIntent, null);
    }
    public static boolean openInExternalBrowser(Context context, String url, boolean allowIntent, String browser) {
        if (url == null) return false;
        FeedReports.pendingLink.opened(url); // a chat's open_link, sent at the open
        try {
            Uri uri = Uri.parse(url);
            final boolean isIntentScheme = uri.getScheme() != null && uri.getScheme().equalsIgnoreCase("intent");
            if (isIntentScheme && !allowIntent) return false;
            final Intent intent = isIntentScheme ?
                    parseWebIntent(uri.toString()) :
                    new Intent(Intent.ACTION_VIEW, uri);
            if (!TextUtils.isEmpty(browser)) {
                intent.setPackage(browser);
            }
            intent.putExtra(android.provider.Browser.EXTRA_CREATE_NEW_TAB, true);
            intent.putExtra(android.provider.Browser.EXTRA_APPLICATION_ID, context.getPackageName());
            context.startActivity(intent);
            return true;
        } catch (Exception e) {
            FileLog.e(e);
        }
        return false;
    }

    public static boolean isTonsite(String url) {
        String domain = AndroidUtilities.getHostAuthority(url, true);
        if (domain != null && (domain.endsWith(".ton") || domain.endsWith(".adnl"))) {
            return true;
        }
        Uri uri = Uri.parse(url);
        if (uri.getScheme() != null && uri.getScheme().equalsIgnoreCase("tonsite")) {
            return true;
        }
        return false;
    }

    private static Pattern domainPattern;
    public static boolean isTonsitePunycode(String url) {
        if (domainPattern == null) domainPattern = Pattern.compile("^[a-zA-Z0-9\\-\\_\\.]+\\.[a-zA-Z0-9\\-\\_]+$");
        String domain = AndroidUtilities.getHostAuthority(url, true);
        if (domain != null && (domain.endsWith(".ton") || domain.endsWith(".adnl"))) {
            return !domainPattern.matcher(domain).matches();
        }
        Uri uri = Uri.parse(url);
        if (uri.getScheme() != null && uri.getScheme().equalsIgnoreCase("tonsite")) {
            return !domainPattern.matcher(uri.getScheme()).matches();
        }
        return false;
    }

    // intent:// links come from web content: like Chrome, only let them reach browsable activities
    public static Intent parseWebIntent(String url) throws URISyntaxException {
        final Intent intent = Intent.parseUri(url, Intent.URI_INTENT_SCHEME);
        intent.addCategory(Intent.CATEGORY_BROWSABLE);
        intent.setComponent(null);
        final Intent selector = intent.getSelector();
        if (selector != null) {
            selector.addCategory(Intent.CATEGORY_BROWSABLE);
            selector.setComponent(null);
        }
        return intent;
    }

    public static boolean openInExternalApp(Context context, String url, boolean allowIntent) {
        if (url == null) return false;
        try {
            if (isTonsite(url) || isInternalUrl(url, null)) return false;
            Uri uri = Uri.parse(url);
            url = Browser.replace(
                uri,
                uri.getScheme() == null ? "https" : uri.getScheme(),
                    null, uri.getHost() != null ? uri.getHost().toLowerCase() : uri.getHost(),
                TextUtils.isEmpty(uri.getEncodedPath()) ? "/" : uri.getEncodedPath()
            );
            uri = Uri.parse(url);
            final boolean isIntentScheme = url.startsWith("intent://") || uri.getScheme() != null && uri.getScheme().equalsIgnoreCase("intent");
            if (isIntentScheme && !allowIntent) return false;
            final Intent intent = isIntentScheme ?
                parseWebIntent(uri.toString()) :
                new Intent(Intent.ACTION_VIEW, uri);
            if (!isIntentScheme && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                intent.addCategory(Intent.CATEGORY_BROWSABLE);
                intent.addCategory(Intent.CATEGORY_DEFAULT);
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                intent.addFlags(Intent.FLAG_ACTIVITY_REQUIRE_NON_BROWSER);
            } else if (!isIntentScheme && !hasAppToOpen(context, url)) {
                return false;
            }
            context.startActivity(intent);
            return true;
        } catch (ActivityNotFoundException e) {
            FileLog.e(e, false);
        } catch (Exception e) {
            FileLog.e(e);
        }
        return false;
    }

    public static boolean hasAppToOpen(Context context, String url) {
        if (url == null) return false;

        String[] browserPackageNames = null;
        try {
            Intent browserIntent = new Intent(Intent.ACTION_VIEW, Uri.parse("https://aiwl2027.com"));
            List<ResolveInfo> list = context.getPackageManager().queryIntentActivities(browserIntent, 0);
            if (list != null && !list.isEmpty()) {
                browserPackageNames = new String[list.size()];
                for (int a = 0; a < list.size(); a++) {
                    browserPackageNames[a] = list.get(a).activityInfo.packageName;
                    if (BuildVars.LOGS_ENABLED) {
                        FileLog.d("default browser name = " + browserPackageNames[a]);
                    }
                }
            }
        } catch (Exception ignore) {}

        List<ResolveInfo> allActivities = null;
        try {
            Intent viewIntent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            allActivities = context.getPackageManager().queryIntentActivities(viewIntent, 0);
            if (browserPackageNames != null) {
                for (int a = 0; a < allActivities.size(); a++) {
                    for (int b = 0; b < browserPackageNames.length; b++) {
                        if (browserPackageNames[b].equals(allActivities.get(a).activityInfo.packageName)) {
                            allActivities.remove(a);
                            a--;
                            break;
                        }
                    }
                }
            } else {
                for (int a = 0; a < allActivities.size(); a++) {
                    final String packageName = allActivities.get(a).activityInfo.packageName.toLowerCase();
                    if (isBrowserPackageName(packageName)) {
                        allActivities.remove(a);
                        a--;
                    }
                }
            }
            if (BuildVars.LOGS_ENABLED) {
                for (int a = 0; a < allActivities.size(); a++) {
                    FileLog.d("device has " + allActivities.get(a).activityInfo.packageName + " to open " + url);
                }
            }
        } catch (Exception ignore) {}

        return allActivities != null && !allActivities.isEmpty();
    }

    public static boolean isInternalUrl(String url, boolean[] forceBrowser) {
        return isInternalUri(Uri.parse(url), false, forceBrowser);
    }

    public static boolean isInternalUrl(String url, boolean all, boolean[] forceBrowser) {
        return isInternalUri(Uri.parse(url), all, forceBrowser);
    }

    public static boolean isPassportUrl(String url) {
        if (url == null) {
            return false;
        }
        try {
            url = url.toLowerCase();
            if (url.startsWith("tg:passport") || url.startsWith("tg://passport") || url.startsWith("tg:secureid") || url.contains("resolve") && url.contains("domain=telegrampassport")) {
                return true;
            }
        } catch (Throwable ignore) {

        }
        return false;
    }

    public static boolean isTMe(String url) {
        try {
            final String host = AndroidUtilities.getHostAuthority(url);
            if (TextUtils.isEmpty(host)) return false;
            final String linkHost = MessagesController.getLinkHost(MessagesController.getInstance(UserConfig.selectedAccount).linkPrefix);
            return TextUtils.equals(host, linkHost)
                    || "fdb.im".equalsIgnoreCase(host)
                    || "fadianbao.im".equalsIgnoreCase(host)
                    || "aiwl2027.com".equalsIgnoreCase(host)
                    || "www.aiwl2027.com".equalsIgnoreCase(host);
        } catch (Exception e) {
            FileLog.e(e);
        }
        return false;
    }

    public static boolean isInternalUri(Uri uri, boolean[] forceBrowser) {
        return isInternalUri(uri, false, forceBrowser);
    }

    public static boolean isInternalUri(Uri uri, boolean all, boolean[] forceBrowser) {
        if (uri == null) {
            return false;
        }
        String scheme = uri.getScheme();
        String host = AndroidUtilities.getHostAuthority(uri);
        host = host != null ? host.toLowerCase(java.util.Locale.US) : "";

        if (MessagesController.getInstance(UserConfig.selectedAccount).config.authDomains.get().contains(host)) {
            if (forceBrowser != null) {
                forceBrowser[0] = true;
            }
            return false;
        }

        if ("ton".equals(scheme)) {
            try {
                Intent viewIntent = new Intent(Intent.ACTION_VIEW, uri);
                List<ResolveInfo> allActivities = ApplicationLoader.applicationContext.getPackageManager().queryIntentActivities(viewIntent, 0);
                if (allActivities != null && allActivities.size() >= 1) {
                    return false;
                }
            } catch (Exception ignore) {

            }
            return true;
        } else if ("tg".equalsIgnoreCase(scheme) || "fdb".equalsIgnoreCase(scheme)) {
            return true;
        } else if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
            return false;
        } else if ("fdb.im".equals(host) || "fadianbao.im".equals(host)) {
            String path = uri.getPath();
            if (path != null && path.length() > 1) {
                if (all) {
                    return true;
                }
                path = path.substring(1).toLowerCase(java.util.Locale.US);
                if (path.equals("iv") || path.startsWith("s/")) {
                    if (forceBrowser != null) {
                        forceBrowser[0] = true;
                    }
                    return false;
                }
                return true;
            }
        } else if (org.telegram.messenger.FdbConfig.SHARE_DOMAIN.equals(host) && uri.getPath() != null && uri.getPath().startsWith("/blog/")) {
            return true;
        } else if (!TextUtils.isEmpty(host)) {
            String path = uri.getPath();
            if (path != null && path.length() > 1) {
                boolean isKnownImPath = isFdbBrandedPath(path);
                if (isKnownImPath) {
                    String linkHost = MessagesController.getLinkHost(MessagesController.getInstance(UserConfig.selectedAccount).linkPrefix);
                    String pubBase = org.telegram.messenger.FdbConfig.getPublicBaseUrl();
                    String pubHost = !TextUtils.isEmpty(pubBase) ? Uri.parse(pubBase).getHost() : null;
                    String srvHost = org.telegram.messenger.FdbConfig.getServerHost();
                    if ("aiwl2027.com".equals(host) || "www.aiwl2027.com".equals(host)
                            || (!TextUtils.isEmpty(linkHost) && host.equalsIgnoreCase(linkHost))
                            || (!TextUtils.isEmpty(pubHost) && host.equalsIgnoreCase(pubHost))
                            || (!TextUtils.isEmpty(srvHost) && host.equalsIgnoreCase(srvHost))) {
                        return true;
                    }
                }
            }
            if (all && (host.endsWith(org.telegram.messenger.FdbConfig.SHARE_DOMAIN) || host.endsWith("fdb.im") || host.endsWith("fadianbao.im"))) {
                return true;
            }
        }
        return false;
    }

    public static String getBrowserPackageName(String browser) {
        if (browser == null) return null;
        switch (browser) {
            case "google-chrome":
            case "chrome":
                return "com.android.chrome";
            case "mozilla-firefox":
            case "firefox":
                return "org.mozilla.firefox";
            case "microsoft-edge":
            case "edge":
                return "com.microsoft.emmx";
            case "opera":
                return "com.opera.browser";
            case "opera-mini":
                return "com.opera.mini.native";
            case "brave":
            case "brave-browser":
                return "com.brave.browser";
            case "duckduckgo":
            case "duckduckgo-browser":
                return "com.duckduckgo.mobile.android";
            case "samsung":
            case "samsung-browser":
                return "com.sec.android.app.sbrowser";
            case "vivaldi":
            case "vivaldi-browser":
                return "com.vivaldi.browser";
            case "kiwi":
            case "kiwi-browser":
                return "com.kiwibrowser.browser";
            case "uc":
            case "uc-browser":
                return "com.UCMobile.intl";
            case "tor":
            case "tor-browser":
                return "org.torproject.torbrowser";
        }
        return null;
    }

    public static boolean isBrowserPackageName(String name) {
        return name != null && (
            name.contains("browser") ||
            name.contains("chrome") ||
            name.contains("firefox") ||
            "com.microsoft.emmx".equals(name) ||
            "com.opera.mini.native".equals(name) ||
            "com.duckduckgo.mobile.android".equals(name) ||
            "com.UCMobile.intl".equals(name)
        );
    }

    public static boolean isPunycodeAllowed(String host) {
        if (host == null) return true;
        String[] levels = host.split("\\.");
        if (levels.length <= 0) return true;
        String topLevel = levels[levels.length - 1];
        return topLevel.startsWith("xn--");
    }

    public static String IDN_toUnicode(String host) {
        try {
            host = IDN.toASCII(host, IDN.ALLOW_UNASSIGNED);
        } catch (Exception e) {
            FileLog.e(e);
        }
        if (!isPunycodeAllowed(host)) return host;
        try {
            host = IDN.toUnicode(host, IDN.ALLOW_UNASSIGNED);
        } catch (Exception e) {
            FileLog.e(e);
        }
        return host;
    }

    public static String replaceHostname(Uri originalUri, String newHostname, String newScheme) {
        return replace(originalUri, newScheme, null, newHostname, null);
    }

    public static String replace(Uri originalUri, String newScheme, String newUserInfo, String newHostname, String newPath) {
        final StringBuilder modifiedUriBuilder = new StringBuilder();
        final String scheme = newScheme == null ? originalUri.getScheme() : newScheme;
        if (scheme != null) {
            modifiedUriBuilder.append(scheme).append("://");
        }
        if (newUserInfo == null) {
            if (originalUri.getEncodedUserInfo() != null) {
                modifiedUriBuilder.append(originalUri.getEncodedUserInfo()).append("@");
            }
        } else if (!TextUtils.isEmpty(newUserInfo)) {
            modifiedUriBuilder.append(newUserInfo).append("@");
        }
        if (newHostname == null) {
            if (originalUri.getHost() != null) {
                modifiedUriBuilder.append(originalUri.getHost());
            }
        } else {
            modifiedUriBuilder.append(newHostname);
        }
        if (originalUri.getPort() != -1) {
            modifiedUriBuilder.append(":").append(originalUri.getPort());
        }
        if (newPath != null) {
            modifiedUriBuilder.append(newPath);
        } else if (originalUri.getEncodedPath() != null) {
            modifiedUriBuilder.append(originalUri.getEncodedPath());
        }
        if (originalUri.getEncodedQuery() != null) {
            modifiedUriBuilder.append("?").append(originalUri.getEncodedQuery());
        }
        if (originalUri.getEncodedFragment() != null) {
            modifiedUriBuilder.append("#").append(originalUri.getEncodedFragment());
        }
        return modifiedUriBuilder.toString();
    }

    // readable url for confirmation dialogs: %xx decoded in path, query and fragment only
    public static String formatUrlForDisplay(String url, boolean unicodeHost) {
        if (url == null) return null;
        try {
            final Uri uri = Uri.parse(url);
            if (uri.getHost() == null) return url;
            final StringBuilder sb = new StringBuilder();
            if (uri.getScheme() != null) {
                sb.append(uri.getScheme()).append("://");
            }
            if (uri.getEncodedUserInfo() != null) {
                sb.append(uri.getEncodedUserInfo()).append("@");
            }
            sb.append(unicodeHost ? IDN_toUnicode(uri.getHost()) : uri.getHost());
            if (uri.getPort() != -1) {
                sb.append(":").append(uri.getPort());
            }
            if (uri.getEncodedPath() != null) {
                sb.append(decodeForDisplay(uri.getEncodedPath()));
            }
            if (uri.getEncodedQuery() != null) {
                sb.append("?").append(decodeForDisplay(uri.getEncodedQuery()));
            }
            if (uri.getEncodedFragment() != null) {
                sb.append("#").append(decodeForDisplay(uri.getEncodedFragment()));
            }
            return sb.toString();
        } catch (Exception e) {
            FileLog.e(e, false);
            return url;
        }
    }

    private static String decodeForDisplay(String encoded) {
        if (encoded.indexOf('%') < 0) return encoded;
        final String decoded = Uri.decode(encoded);
        if (decoded.indexOf('\uFFFD') >= 0) return encoded;
        final StringBuilder sb = new StringBuilder(decoded.length());
        for (int i = 0; i < decoded.length(); ) {
            final int cp = decoded.codePointAt(i);
            final int len = Character.charCount(cp);
            if (Character.isISOControl(cp) || Character.getType(cp) == Character.FORMAT) {
                // keep invisible and bidi characters encoded
                sb.append(Uri.encode(decoded.substring(i, i + len)));
            } else {
                sb.append(decoded, i, i + len);
            }
            i += len;
        }
        return sb.toString();
    }

}
