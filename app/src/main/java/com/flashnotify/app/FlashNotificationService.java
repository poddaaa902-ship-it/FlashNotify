package com.flashnotify.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioManager;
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
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Listens for notifications across ALL apps on the device and triggers a double flash blink.
 */
public class FlashNotificationService extends NotificationListenerService {
    private static final String TAG = "FlashNotifyService";
    private static volatile long lastBlinkElapsedMs = 0L;
    private static final SimpleDateFormat TIME_FORMAT =
            new SimpleDateFormat("hh:mm a", new Locale("ar"));

    /** Keeps the process alive so a killed listener cannot leave the torch without an owner. */
    private static final int FOREGROUND_ID = 4301;
    private static final String FOREGROUND_CHANNEL = "flashnotify_background";

    /**
     * Rebind retries run here rather than on a Handler: a service that is being torn down can
     * lose its main-thread callbacks, and an immediate rebind right after a disconnect is
     * usually ignored by the system.
     */
    /**
     * Dynamic (not manifest) on purpose: RINGER_MODE_CHANGED is an implicit broadcast that a
     * manifest receiver stops getting while the app is in the background on Android 8+.
     */
    private BroadcastReceiver ringerModeReceiver = null;

    private static final ScheduledExecutorService REBIND_EXECUTOR =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "FlashRebind");
                t.setDaemon(true);
                return t;
            });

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
    public void onCreate() {
        super.onCreate();
        registerRingerModeReceiver();
    }

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        FlashController.init(getApplicationContext());
        startForegroundSafely();
        registerRingerModeReceiver();
        Log.d(TAG, "Notification listener connected");
    }

    private void registerRingerModeReceiver() {
        if (ringerModeReceiver != null) return;
        try {
            ringerModeReceiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    if (intent == null) return;
                    if (!AudioManager.RINGER_MODE_CHANGED_ACTION.equals(intent.getAction())) return;
                    FlashController.onRingerModeChanged(context.getApplicationContext());
                }
            };
            IntentFilter filter = new IntentFilter(AudioManager.RINGER_MODE_CHANGED_ACTION);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(ringerModeReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(ringerModeReceiver, filter);
            }
        } catch (Throwable t) {
            Log.w(TAG, "Could not register the ringer mode receiver", t);
            ringerModeReceiver = null;
        }
    }

    private void unregisterRingerModeReceiver() {
        if (ringerModeReceiver == null) return;
        try {
            unregisterReceiver(ringerModeReceiver);
        } catch (Throwable ignored) {
            // already gone
        }
        ringerModeReceiver = null;
    }

    @Override
    public void onListenerDisconnected() {
        super.onListenerDisconnected();
        FlashController.stopAndTurnOff(getApplicationContext());

        final Context appContext = getApplicationContext();
        try {
            REBIND_EXECUTOR.schedule(() -> {
                try {
                    requestRebindIfPossible(appContext);
                } catch (Exception e) {
                    Log.w(TAG, "Delayed rebind failed", e);
                }
            }, 3L, TimeUnit.SECONDS);
        } catch (Exception e) {
            Log.w(TAG, "Could not schedule rebind", e);
            requestRebindIfPossible(appContext);
        }
    }

    /**
     * Promotes the listener to a foreground service so aggressive battery managers cannot
     * kill the process while the torch is ours. Best effort: if the platform refuses, the
     * listener keeps working exactly as before.
     */
    private void startForegroundSafely() {
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                NotificationChannel channel = new NotificationChannel(
                        FOREGROUND_CHANNEL,
                        "خدمة الفلاش",
                        NotificationManager.IMPORTANCE_MIN
                );
                channel.setShowBadge(false);
                channel.setDescription("تبقى شغالة عشان الفلاش يطفي صح");
                nm.createNotificationChannel(channel);
            }

            Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? new Notification.Builder(this, FOREGROUND_CHANNEL)
                    : new Notification.Builder(this);

            Notification notification = builder
                    .setContentTitle(getString(R.string.app_name) + " شغال")
                    .setContentText("التطبيق شغال في الخلفية عشان يطفي الفلاش صح")
                    .setSmallIcon(R.drawable.ic_flash_bolt)
                    .setOngoing(true)
                    .setPriority(Notification.PRIORITY_MIN)
                    .build();

            startForeground(FOREGROUND_ID, notification);
        } catch (Throwable t) {
            Log.w(TAG, "Could not run as a foreground service", t);
        }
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
        unregisterRingerModeReceiver();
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
