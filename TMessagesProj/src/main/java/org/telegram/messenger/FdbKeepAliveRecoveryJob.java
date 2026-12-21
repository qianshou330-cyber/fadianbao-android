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

import java.util.ArrayList;
import java.util.List;

/**
 * FaDianBao Round 16/18 (AND-5 / P1-AND-2): Exponential-backoff recovery job scheduled when
 * NotificationsService hits Android 14/15 foreground service onTimeout().
 * Uses JobScheduler (zero forbidden permissions, safe on Android 12-15 background).
 */
@RequiresApi(api = Build.VERSION_CODES.LOLLIPOP)
public class FdbKeepAliveRecoveryJob extends JobService implements NotificationCenter.NotificationCenterDelegate {

    public static final int JOB_ID = 777002;
    private static final String PREF_NAME = "fdb_keepalive_recovery";
    private static final String KEY_ATTEMPT = "timeout_attempt";
    private static final String KEY_LAST_TIMEOUT_MS = "last_timeout_ms";
    private static final long RESET_WINDOW_MS = 6L * 60L * 60L * 1000L; // 6 hours
    private static final long RECOVERY_MAX_WAIT_MS = 12_000L;
    private static final long CONNECTED_GRACE_MS = 1_000L;
    private static final long[] BACKOFF_DELAYS_MS = new long[]{
            30_000L,       // 30s
            60_000L,       // 1m
            180_000L,      // 3m
            600_000L,      // 10m
            1_800_000L     // 30m
    };

    private JobParameters activeParams;
    private boolean jobCompleted;
    private boolean jobStopped;
    private Runnable finishTimeoutRunnable;
    private Runnable connectedGraceRunnable;
    private final List<Integer> observedAccounts = new ArrayList<>();

    private static void resetBackoffAttemptOnly(Context context) {
        if (context == null) return;
        try {
            SharedPreferences sp = context.getApplicationContext().getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
            sp.edit().putInt(KEY_ATTEMPT, 0).apply();
        } catch (Throwable ignored) {
        }
    }

    public static void resetBackoff(Context context) {
        if (context == null) return;
        resetBackoffAttemptOnly(context);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                JobScheduler js = (JobScheduler) context.getApplicationContext().getSystemService(Context.JOB_SCHEDULER_SERVICE);
                if (js != null) {
                    js.cancel(JOB_ID);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static boolean hasActiveLoggedInAccount() {
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (UserConfig.isValidAccount(a) && UserConfig.getInstance(a).isClientActivated()) {
                return true;
            }
        }
        return false;
    }

    public static void scheduleExponentialBackoff(Context context) {
        if (context == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
            return;
        }
        if (!org.telegram.ui.FdbPrivacyConsentDialog.hasConsented()
                || !hasActiveLoggedInAccount()
                || !ApplicationLoader.isPushServiceEnabled()) {
            resetBackoff(context);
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

    private void cleanupObserversAndTimers() {
        if (finishTimeoutRunnable != null) {
            AndroidUtilities.cancelRunOnUIThread(finishTimeoutRunnable);
            finishTimeoutRunnable = null;
        }
        if (connectedGraceRunnable != null) {
            AndroidUtilities.cancelRunOnUIThread(connectedGraceRunnable);
            connectedGraceRunnable = null;
        }
        for (int i = 0; i < observedAccounts.size(); i++) {
            int acc = observedAccounts.get(i);
            try {
                NotificationCenter.getInstance(acc).removeObserver(this, NotificationCenter.didUpdateConnectionState);
            } catch (Throwable ignored) {
            }
        }
        observedAccounts.clear();
    }

    private boolean areAllObservedAccountsConnected() {
        if (observedAccounts.isEmpty()) {
            return true;
        }
        for (int i = 0; i < observedAccounts.size(); i++) {
            int acc = observedAccounts.get(i);
            if (ConnectionsManager.getInstance(acc).getConnectionState() != ConnectionsManager.ConnectionStateConnected) {
                return false;
            }
        }
        return true;
    }

    private void completeJob(boolean fromStop) {
        completeJob(fromStop, true);
    }

    private void completeJob(boolean fromStop, boolean allowReschedule) {
        if (jobCompleted) {
            return;
        }
        jobCompleted = true;
        cleanupObserversAndTimers();
        JobParameters params = activeParams;
        activeParams = null;
        if (!fromStop) {
            if (params != null) {
                try {
                    jobFinished(params, false);
                } catch (Throwable ignored) {
                }
            }
            if (!hasActiveLoggedInAccount() || !ApplicationLoader.isPushServiceEnabled()) {
                resetBackoffAttemptOnly(FdbKeepAliveRecoveryJob.this);
            } else if (allowReschedule) {
                boolean isForeground = !ApplicationLoader.mainInterfacePaused && !ApplicationLoader.mainInterfaceStopped;
                if (!isForeground && org.telegram.ui.FdbPrivacyConsentDialog.hasConsented()) {
                    scheduleExponentialBackoff(FdbKeepAliveRecoveryJob.this);
                }
            }
        }
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (id == NotificationCenter.didUpdateConnectionState && !jobCompleted && !jobStopped) {
            if (areAllObservedAccountsConnected()) {
                if (connectedGraceRunnable == null) {
                    connectedGraceRunnable = () -> completeJob(false);
                    AndroidUtilities.runOnUIThread(connectedGraceRunnable, CONNECTED_GRACE_MS);
                }
            }
        }
    }

    @Override
    public boolean onStartJob(JobParameters params) {
        if (!org.telegram.ui.FdbPrivacyConsentDialog.hasConsented() || !ApplicationLoader.isPushServiceEnabled()) {
            resetBackoffAttemptOnly(this);
            return false;
        }
        cleanupObserversAndTimers();
        jobCompleted = false;
        jobStopped = false;
        activeParams = params;
        try {
            ApplicationLoader.postInitApplication();
        } catch (Throwable e) {
            if (BuildVars.LOGS_ENABLED) {
                FileLog.e("FdbKeepAliveRecoveryJob postInit error", e);
            }
        }
        if (!ApplicationLoader.isPushServiceEnabled()) {
            resetBackoffAttemptOnly(this);
            cleanupObserversAndTimers();
            activeParams = null;
            jobCompleted = true;
            return false;
        }
        final boolean isForeground = !ApplicationLoader.mainInterfacePaused && !ApplicationLoader.mainInterfaceStopped;
        try {
            for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                if (UserConfig.isValidAccount(a) && UserConfig.getInstance(a).isClientActivated()) {
                    observedAccounts.add(a);
                    NotificationCenter.getInstance(a).addObserver(this, NotificationCenter.didUpdateConnectionState);
                }
            }
            if (observedAccounts.isEmpty()) {
                resetBackoffAttemptOnly(this);
                cleanupObserversAndTimers();
                activeParams = null;
                jobCompleted = true;
                return false;
            }
            ConnectionsManager.clearDnsCache();
            for (int i = 0; i < observedAccounts.size(); i++) {
                int acc = observedAccounts.get(i);
                ConnectionsManager.getInstance(acc).resumeNetworkMaybe();
                ConnectionsManager.getInstance(acc).checkConnection();
            }
            if (isForeground) {
                resetBackoffAttemptOnly(this);
                ApplicationLoader.startPushService();
            }
            finishTimeoutRunnable = () -> completeJob(false);
            AndroidUtilities.runOnUIThread(finishTimeoutRunnable, RECOVERY_MAX_WAIT_MS);
            if (areAllObservedAccountsConnected()) {
                connectedGraceRunnable = () -> completeJob(false);
                AndroidUtilities.runOnUIThread(connectedGraceRunnable, CONNECTED_GRACE_MS);
            }
            return true;
        } catch (Throwable e) {
            if (BuildVars.LOGS_ENABLED) {
                FileLog.e("FdbKeepAliveRecoveryJob execution error", e);
            }
            completeJob(false);
            return false;
        }
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        jobStopped = true;
        completeJob(true, false);
        if (!hasActiveLoggedInAccount() || !ApplicationLoader.isPushServiceEnabled()) {
            resetBackoffAttemptOnly(this);
            return false;
        }
        return true;
    }
}
