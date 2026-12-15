package org.telegram.messenger;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

import androidx.annotation.RequiresApi;

import org.telegram.tgnet.ConnectionsManager;

/**
 * FaDianBao Round 16 (AND-5): Exponential-backoff recovery job scheduled when
 * NotificationsService hits Android 14/15 foreground service onTimeout().
 * Uses JobScheduler (zero forbidden permissions, safe on Android 12-15 background).
 */
@RequiresApi(api = Build.VERSION_CODES.LOLLIPOP)
public class FdbKeepAliveRecoveryJob extends JobService {

    public static final int JOB_ID = 777002;
    private static final String PREF_NAME = "fdb_keepalive_recovery";
    private static final String KEY_ATTEMPT = "timeout_attempt";
    private static final String KEY_LAST_TIMEOUT_MS = "last_timeout_ms";
    private static final long RESET_WINDOW_MS = 6L * 60L * 60L * 1000L; // 6 hours
    private static final long[] BACKOFF_DELAYS_MS = new long[]{
            30_000L,       // 30s
            60_000L,       // 1m
            180_000L,      // 3m
            600_000L,      // 10m
            1_800_000L     // 30m
    };

    public static void resetBackoff(Context context) {
        if (context == null) return;
        try {
            SharedPreferences sp = context.getApplicationContext().getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
            sp.edit().putInt(KEY_ATTEMPT, 0).apply();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                JobScheduler js = (JobScheduler) context.getApplicationContext().getSystemService(Context.JOB_SCHEDULER_SERVICE);
                if (js != null) {
                    js.cancel(JOB_ID);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    public static void scheduleExponentialBackoff(Context context) {
        if (context == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
            return;
        }
        if (!org.telegram.ui.FdbPrivacyConsentDialog.hasConsented()) {
            return;
        }
        try {
            Context appCtx = context.getApplicationContext();
            SharedPreferences sp = appCtx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
            long now = System.currentTimeMillis();
            long lastMs = sp.getLong(KEY_LAST_TIMEOUT_MS, 0L);
            int attempt = sp.getInt(KEY_ATTEMPT, 0);
            if (lastMs > 0L && now - lastMs > RESET_WINDOW_MS) {
                attempt = 0;
            }
            int idx = Math.min(attempt, BACKOFF_DELAYS_MS.length - 1);
            long delayMs = BACKOFF_DELAYS_MS[idx];
            sp.edit()
                    .putInt(KEY_ATTEMPT, Math.min(attempt + 1, BACKOFF_DELAYS_MS.length))
                    .putLong(KEY_LAST_TIMEOUT_MS, now)
                    .apply();

            JobScheduler js = (JobScheduler) appCtx.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js == null) {
                return;
            }
            JobInfo.Builder builder = new JobInfo.Builder(JOB_ID, new ComponentName(appCtx, FdbKeepAliveRecoveryJob.class))
                    .setMinimumLatency(delayMs)
                    .setOverrideDeadline(delayMs * 2L)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY);
            js.schedule(builder.build());
            if (BuildVars.LOGS_ENABLED) {
                FileLog.d("FdbKeepAliveRecoveryJob scheduled backoff attempt=" + attempt + " delayMs=" + delayMs);
            }
        } catch (Throwable e) {
            if (BuildVars.LOGS_ENABLED) {
                FileLog.e("FdbKeepAliveRecoveryJob schedule failed", e);
            }
        }
    }

    @Override
    public boolean onStartJob(JobParameters params) {
        if (!org.telegram.ui.FdbPrivacyConsentDialog.hasConsented()) {
            jobFinished(params, false);
            return false;
        }
        try {
            ApplicationLoader.postInitApplication();
        } catch (Throwable e) {
            if (BuildVars.LOGS_ENABLED) {
                FileLog.e("FdbKeepAliveRecoveryJob postInit error", e);
            }
        }
        final boolean isForeground = !ApplicationLoader.mainInterfacePaused && !ApplicationLoader.mainInterfaceStopped;
        Utilities.globalQueue.postRunnable(() -> {
            try {
                if (org.telegram.ui.FdbPrivacyConsentDialog.hasConsented()) {
                    int account = UserConfig.selectedAccount;
                    if (UserConfig.isValidAccount(account) && UserConfig.getInstance(account).isClientActivated()) {
                        ConnectionsManager.getInstance(account).resumeNetworkMaybe();
                        ConnectionsManager.getInstance(account).checkConnection();
                    }
                    if (isForeground) {
                        AndroidUtilities.runOnUIThread(ApplicationLoader::startPushService);
                    }
                }
            } catch (Throwable e) {
                if (BuildVars.LOGS_ENABLED) {
                    FileLog.e("FdbKeepAliveRecoveryJob execution error", e);
                }
            } finally {
                try {
                    jobFinished(params, false);
                } catch (Throwable ignored) {
                }
            }
        });
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return true;
    }
}
