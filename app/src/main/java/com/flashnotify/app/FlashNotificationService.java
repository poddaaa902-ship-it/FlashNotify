package com.flashnotify.app;

import android.app.Notification;
import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.os.SystemClock;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.util.Log;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Listens for notifications across ALL apps on the device and triggers a double flash blink.
 */
public class FlashNotificationService extends NotificationListenerService {
    private static final String TAG = "FlashNotifyService";
    private static volatile long lastBlinkElapsedMs = 0L;
    private static final SimpleDateFormat TIME_FORMAT =
            new SimpleDateFormat("hh:mm a", new Locale("ar"));

    public static void requestRebindIfPossible(Context context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                requestRebind(new ComponentName(context, FlashNotificationService.class));
            } catch (Exception e) {
                Log.w(TAG, "Rebind request failed", e);
            }
        }
    }

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        FlashController.init(getApplicationContext());
        Log.d(TAG, "Notification listener connected");
    }

    @Override
    public void onListenerDisconnected() {
        super.onListenerDisconnected();
        FlashController.stopAndTurnOff(getApplicationContext());
        requestRebindIfPossible(getApplicationContext());
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn == null) return;

        // Ignore our own notifications
        if (getPackageName().equals(sbn.getPackageName())) return;

        // Respect master toggle
        if (!FlashPrefs.isEnabled(this)) return;

        Notification notification = sbn.getNotification();
        if (notification == null) return;
        int flags = notification.flags;

        // Skip silent group summary wrappers so grouped messages don't double-trigger
        if ((flags & Notification.FLAG_GROUP_SUMMARY) != 0) return;

        boolean isIncomingCallNotif = Notification.CATEGORY_CALL.equals(notification.category)
                && FlashPrefs.isCallFlashEnabled(this)
                && (!sbn.isOngoing() || notification.fullScreenIntent != null);

        // Optionally ignore ongoing / foreground / download progress notifications
        // (except incoming call notifications like WhatsApp/Telegram calls when call flash is enabled)
        if (FlashPrefs.shouldIgnoreOngoing(this) && !isIncomingCallNotif) {
            if (sbn.isOngoing()) return;
            if ((flags & Notification.FLAG_ONGOING_EVENT) != 0) return;
            if ((flags & Notification.FLAG_FOREGROUND_SERVICE) != 0) return;

            Bundle extras = notification.extras;
            if (extras != null) {
                int maxProgress = extras.getInt(Notification.EXTRA_PROGRESS_MAX, 0);
                boolean indeterminate = extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, false);
                if (maxProgress > 0 || indeterminate) return;
            }
        }

        // Optional: only blink when screen is off (always allow calls because screen lights up)
        if (FlashPrefs.isScreenOffOnly(this) && !isIncomingCallNotif) {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null && pm.isInteractive()) return;
        }

        // Optional: respect Do Not Disturb mode
        if (FlashPrefs.shouldRespectDnd(this)) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null && nm.getCurrentInterruptionFilter() != NotificationManager.INTERRUPTION_FILTER_ALL) {
                return;
            }
        }

        // Do not interrupt an active incoming-call ringing loop with a single notification blink
        if (FlashController.isRingingActive()) return;

        // Cooldown debounce so rapid bursts don't blink endlessly or overheat LED
        long nowElapsed = SystemClock.elapsedRealtime();
        long cooldownMs = FlashPrefs.getCooldownMs(this);
        if (nowElapsed - lastBlinkElapsedMs < cooldownMs) return;
        lastBlinkElapsedMs = nowElapsed;

        FlashController.BlinkResult result = FlashController.triggerBlink(getApplicationContext());
        if (result == FlashController.BlinkResult.STARTED) {
            String label = resolveAppLabel(sbn.getPackageName());
            String formattedTime;
            synchronized (TIME_FORMAT) {
                formattedTime = TIME_FORMAT.format(new Date());
            }
            FlashPrefs.recordFlash(this, label, formattedTime);
        }
    }

    @Override
    public void onDestroy() {
        // Waits briefly so the OFF command really reaches the camera service before the
        // process can be killed (this was a real cause of a flash left burning).
        FlashController.shutdownBlocking(getApplicationContext(), 400L);
        super.onDestroy();
    }

    private String resolveAppLabel(String pkg) {
        if (pkg == null || pkg.isEmpty()) return "تطبيق";
        try {
            PackageManager pm = getPackageManager();
            ApplicationInfo info = pm.getApplicationInfo(pkg, 0);
            return pm.getApplicationLabel(info).toString();
        } catch (Exception ignored) {
            int dot = pkg.lastIndexOf('.');
            String tail = (dot >= 0 && dot < pkg.length() - 1) ? pkg.substring(dot + 1) : pkg;
            return tail.substring(0, 1).toUpperCase(Locale.ROOT) + tail.substring(1);
        }
    }
}
