package com.flashnotify.app;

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
 * A real foreground service whose only job is to keep this process alive and out of the
 * cached/frozen bucket while the screen is off.
 *
 * Why it exists: with the screen off the system freezes the process a few minutes after the
 * display goes dark. The notification listener is bound but its callbacks are held until the
 * process is unfrozen, which is exactly the "the flash comes late, and sometimes nothing
 * happens until I unlock the phone" complaint. A foreground service process is never frozen
 * and is not killed for being idle, so the listener runs the moment a notification lands.
 *
 * The flash itself is still driven by FlashNotificationService and CallReceiver in this same
 * process; this service deliberately does nothing else.
 */
public class KeepAliveService extends Service {
    private static final String TAG = "FlashKeepAlive";

    /** One id for the whole app, so there is never more than one status notification. */
    public static final int NOTIFICATION_ID = 4301;
    public static final String CHANNEL_ID = "flashnotify_background";
    public static final String CHANNEL_NAME = "خدمة الفلاش";

    /**
     * Starts (or re-asserts) the service. Returns false only when the platform refused to
     * start it, so callers can fall back to running as a foreground service themselves.
     */
    public static boolean start(Context context) {
        if (context == null) return false;
        Context app = context.getApplicationContext();
        Intent intent = new Intent(app, KeepAliveService.class);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                app.startForegroundService(intent);
            } else {
                app.startService(intent);
            }
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "Could not start the keep-alive service", t);
            return false;
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        startForegroundSafely();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // Re-assert on every start: the system can clear the foreground state on restart.
        startForegroundSafely();
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void startForegroundSafely() {
        try {
            Notification notification = buildNotification(this);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                );
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
        } catch (Throwable t) {
            Log.w(TAG, "Could not run as a foreground service", t);
        }
    }

    static NotificationChannel ensureChannel(Context context) {
        NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null;
        NotificationChannel existing = nm.getNotificationChannel(CHANNEL_ID);
        if (existing != null) return existing;
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                CHANNEL_NAME,
                NotificationManager.IMPORTANCE_LOW
        );
        channel.setShowBadge(false);
        channel.setSound(null, null);
        channel.enableVibration(false);
        channel.setDescription("تبقى شغالة عشان الفلاش يشتغل والشاشة مقفولة ويطفي صح");
        nm.createNotificationChannel(channel);
        return channel;
    }

    static Notification buildNotification(Context context) {
        ensureChannel(context);

        PendingIntent open = null;
        try {
            Intent launch = new Intent(context, MainActivity.class);
            launch.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                flags |= PendingIntent.FLAG_IMMUTABLE;
            }
            open = PendingIntent.getActivity(context, 0, launch, flags);
        } catch (Throwable t) {
            Log.w(TAG, "Could not build the notification intent", t);
        }

        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(context, CHANNEL_ID)
                : new Notification.Builder(context);

        builder.setContentTitle(context.getString(R.string.app_name) + " شغال")
                .setContentText("الفلاش شغال والشاشة مقفولة")
                .setSmallIcon(R.drawable.ic_flash_bolt)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setPriority(Notification.PRIORITY_LOW);
        if (open != null) {
            builder.setContentIntent(open);
        }
        return builder.build();
    }
}
