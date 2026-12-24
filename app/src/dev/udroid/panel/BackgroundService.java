// SPDX-License-Identifier: GPL-3.0-or-later

package dev.udroid.panel;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

/**
 * Foreground service keeping the active Linux desktop session alive in background.
 */
public final class BackgroundService extends Service {
    private static final String CHANNEL_ID = "udroid_running";
    private static final int NOTIFICATION_ID = 101;
    static final String ACTION_STOP = "dev.udroid.panel.STOP_LINUX";
    static final String EXTRA_DISTRO_NAME = "distro_name";

    private static volatile BackgroundService active;

    static void start(Context c, String distroName) {
        try {
            Intent i = new Intent(c, BackgroundService.class);
            i.putExtra(EXTRA_DISTRO_NAME, distroName);
            c.startForegroundService(i);
        } catch (RuntimeException e) {
            Log.w(UdroidApp.TAG, "Could not start foreground service", e);
        }
    }

    static void stop() {
        BackgroundService s = active;
        if (s != null) {
            s.stopForeground(STOP_FOREGROUND_REMOVE);
            s.stopSelf();
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            if (!DesktopSession.installing()) DesktopSession.stop(this, null);
            return START_NOT_STICKY;
        }
        if (!DesktopSession.busy()) {
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        active = this;
        String name = intent != null ? intent.getStringExtra(EXTRA_DISTRO_NAME) : null;
        Notification n = buildNotification(name);
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, n,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                            | ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        } else {
            startForeground(NOTIFICATION_ID, n);
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        active = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private Notification buildNotification(String distroName) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, getString(R.string.running_channel), NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(ch);
        }
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, DesktopSession.installing() ? HomeActivity.class : MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent stopIntent = PendingIntent.getService(this, 1,
                new Intent(this, BackgroundService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        String title = (distroName != null && !distroName.isEmpty())
                ? (distroName + " 正在运行") : getString(R.string.running_title);

        Notification.Builder builder = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher_monochrome)
                .setContentTitle(title)
                .setContentText(DesktopSession.installing() ? "正在准备 Ubuntu 桌面" : getString(R.string.running_text))
                .setContentIntent(open)
                .setOngoing(true);
        if (!DesktopSession.installing()) {
            builder.addAction(new Notification.Action.Builder(
                    null, getString(R.string.action_stop), stopIntent).build());
        }
        return builder.build();
    }
}
