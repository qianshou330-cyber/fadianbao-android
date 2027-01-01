/*
 * This is the source code of Telegram for Android v. 1.3.x.
 * It is licensed under GNU GPL v. 2 or later.
 * You should have received a copy of the license in this archive (see LICENSE).
 *
 * Copyright Nikolai Kudashov, 2013-2018.
 */

package org.telegram.messenger;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

import androidx.core.app.NotificationCompat;

import org.telegram.ui.LaunchActivity;

public class NotificationsService extends Service {

    private static final int FDB_KEEPALIVE_NOTIF_ID = 777001;
    private static final String FDB_KEEPALIVE_CHANNEL_ID = "fdb_keepalive_push_channel";
    private static final String FDB_KEEPALIVE_CHANNEL_NAME = "发电报消息推送服务";

    private boolean foregroundStarted = false;
    private boolean startFailedInCreate = false;

    @Override
    public void onCreate() {
        super.onCreate();
        if (!org.telegram.ui.FdbPrivacyConsentDialog.hasConsented() || !ApplicationLoader.isPushServiceEnabled()) {
            startFailedInCreate = true;
            stopSafelyWhenDisabled();
            return;
        }
        if (!ensureKeepAliveForeground()) {
            startFailedInCreate = true;
            return;
        }
        ApplicationLoader.postInitApplication();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (!org.telegram.ui.FdbPrivacyConsentDialog.hasConsented() || !ApplicationLoader.isPushServiceEnabled()) {
            stopSafelyWhenDisabled();
            return START_NOT_STICKY;
        }
        if (startFailedInCreate) {
            return START_NOT_STICKY;
        }
        boolean ok = ensureKeepAliveForeground();
        if (!ok) {
            return START_NOT_STICKY;
        }
        FdbKeepAliveRecoveryJob.resetBackoff(this);
        return START_STICKY;
    }

    private void stopSafelyWhenDisabled() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                ensureKeepAliveForeground();
            } catch (Throwable ignore) {
            }
            try {
                stopForeground(true);
            } catch (Throwable ignore) {
            }
            foregroundStarted = false;
        }
        try {
            stopSelf();
        } catch (Throwable ignore) {
        }
    }

    @Override
    public void onTimeout(int startId, int fgsType) {
        foregroundStarted = false;
        try {
            stopForeground(true);
        } catch (Throwable ignore) {
        }
        try {
            stopSelf(startId);
        } catch (Throwable ignore) {
        }
        // FaDianBao Round 16 (AND-5): schedule exponential-backoff JobScheduler recovery
        FdbKeepAliveRecoveryJob.scheduleExponentialBackoff(this);
    }

    private boolean ensureKeepAliveForeground() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return true;
        }
        if (foregroundStarted) {
            return true;
        }
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                NotificationChannel channel = nm.getNotificationChannel(FDB_KEEPALIVE_CHANNEL_ID);
                if (channel == null) {
                    channel = new NotificationChannel(
                            FDB_KEEPALIVE_CHANNEL_ID,
                            FDB_KEEPALIVE_CHANNEL_NAME,
                            NotificationManager.IMPORTANCE_MIN
                    );
                    channel.setDescription("保持后台消息连接，锁屏也可稳定接收新消息");
                    channel.enableLights(false);
                    channel.enableVibration(false);
                    channel.setSound(null, null);
                    channel.setShowBadge(false);
                    channel.setLockscreenVisibility(Notification.VISIBILITY_SECRET);
                    nm.createNotificationChannel(channel);
                }
            }

            Intent launchIntent = new Intent(this, LaunchActivity.class);
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            int pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                pendingFlags |= PendingIntent.FLAG_IMMUTABLE;
            }
            PendingIntent contentIntent = PendingIntent.getActivity(this, 0, launchIntent, pendingFlags);

            Notification notification = new NotificationCompat.Builder(this, FDB_KEEPALIVE_CHANNEL_ID)
                    .setSmallIcon(R.drawable.notification)
                    .setContentTitle("发电报消息服务运行中")
                    .setContentText("点击打开发电报")
                    .setOngoing(true)
                    .setSilent(true)
                    .setShowWhen(false)
                    .setLocalOnly(true)
                    .setCategory(NotificationCompat.CATEGORY_SERVICE)
                    .setPriority(NotificationCompat.PRIORITY_MIN)
                    .setVisibility(NotificationCompat.VISIBILITY_SECRET)
                    .setContentIntent(contentIntent)
                    .build();

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                try {
                    startForeground(FDB_KEEPALIVE_NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING);
                } catch (Throwable e1) {
                    startForeground(FDB_KEEPALIVE_NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
                }
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(FDB_KEEPALIVE_NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(FDB_KEEPALIVE_NOTIF_ID, notification);
            }
            foregroundStarted = true;
            return true;
        } catch (Throwable e) {
            foregroundStarted = false;
            if (BuildVars.LOGS_ENABLED) {
                FileLog.e("NotificationsService startForeground failed", e);
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP
                    && org.telegram.ui.FdbPrivacyConsentDialog.hasConsented()
                    && ApplicationLoader.isPushServiceEnabled()) {
                FdbKeepAliveRecoveryJob.scheduleExponentialBackoff(this);
            }
            try {
                stopSelf();
            } catch (Throwable ignore) {
            }
            return false;
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    public void onDestroy() {
        foregroundStarted = false;
        startFailedInCreate = false;
        super.onDestroy();
    }
}
