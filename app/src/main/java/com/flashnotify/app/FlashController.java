package com.flashnotify.app;

import android.content.Context;
import android.content.pm.PackageManager;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.PowerManager;
import android.os.SystemClock;
import android.telephony.TelephonyManager;
import android.util.Log;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Thread-safe torch controller designed around ONE absolute guarantee:
 * the camera flash ALWAYS turns itself back OFF after every notification or call.
 *
 * Safety layers:
 * 1. Atomic TORCH_LOCK guards sequenceId checks + setTorchMode(true/false), making it
 *    impossible for a cancelled blink to turn the LED back ON after a stop/off command.
 * 2. Timed PARTIAL_WAKE_LOCK during each blink AND final forced-off so Doze/screen-off
 *    cannot suspend the process with the LED still lit.
 * 3. try/finally force-off + automatic retries on CameraAccessException (up to 8 retries).
 * 4. Independent watchdog scheduler that verifies OFF at +expected+500ms.
 * 5. Hardware confirmation via TorchCallback: if the camera HAL still reports torch=ON
 *    after we commanded OFF, we automatically resend OFF at +350ms and +1000ms.
 * 6. Hard 60-second safety cap + live TelephonyManager state check for incoming calls.
 */
public final class FlashController {
    private static final String TAG = "FlashController";
    private static final int MAX_OFF_RETRIES = 8;
    private static final long OFF_RETRY_DELAY_MS = 140L;
    private static final long WATCHDOG_EXTRA_MS = 500L;
    private static final long VERIFY_OFF_FIRST_MS = 350L;
    private static final long VERIFY_OFF_SECOND_MS = 1000L;
    private static final long SETTLE_AFTER_OFF_MS = 150L;
    private static final long RING_GAP_MS = 1100L;
    private static final long MAX_RING_DURATION_MS = 60_000L;
    private static final long EXPECT_OFF_GRACE_MS = 2500L;

    public enum BlinkResult {
        STARTED,
        SKIPPED_NO_FLASH,
        SKIPPED_USER_TORCH_ON
    }

    /** Serializes sequence cancellation with every setTorchMode(true/false) call. */
    private static final Object TORCH_LOCK = new Object();

    private static final ExecutorService blinkExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "FlashBlinkWorker");
        t.setDaemon(true);
        return t;
    });

    private static final ExecutorService ringExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "FlashRingWorker");
        t.setDaemon(true);
        return t;
    });

    private static final ScheduledExecutorService watchdogExecutor =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "FlashWatchdog");
                t.setDaemon(true);
                return t;
            });

    private static final AtomicInteger activeSequenceId = new AtomicInteger(0);
    private static final AtomicInteger ringingSessionId = new AtomicInteger(0);
    private static final AtomicBoolean ringingActive = new AtomicBoolean(false);
    private static final AtomicBoolean torchSetOnByUs = new AtomicBoolean(false);
    private static final AtomicBoolean callbackRegistered = new AtomicBoolean(false);

    private static volatile String cachedCameraId = null;
    private static volatile boolean sequenceRunning = false;
    private static volatile boolean externalTorchOn = false;
    private static volatile boolean hardwareTorchOn = false;
    private static volatile long expectOffUntilElapsed = 0L;
    private static volatile ScheduledFuture<?> pendingWatchdog = null;
    private static volatile ScheduledFuture<?> pendingVerify1 = null;
    private static volatile ScheduledFuture<?> pendingVerify2 = null;
    private static HandlerThread callbackThread = null;

    private FlashController() {}

    public static boolean isRingingActive() {
        return ringingActive.get();
    }

    public static void init(Context context) {
        Context appContext = context.getApplicationContext();
        CameraManager cm = (CameraManager) appContext.getSystemService(Context.CAMERA_SERVICE);
        if (cm == null) return;
        String flashId = resolveFlashCameraId(cm);
        if (flashId == null) return;

        if (callbackRegistered.compareAndSet(false, true)) {
            HandlerThread thread = new HandlerThread("TorchCallbackThread");
            thread.start();
            callbackThread = thread;
            Handler handler = new Handler(thread.getLooper());

            try {
                cm.registerTorchCallback(new CameraManager.TorchCallback() {
                    @Override
                    public void onTorchModeChanged(String cameraId, boolean enabled) {
                        if (!cameraId.equals(cachedCameraId)) return;
                        hardwareTorchOn = enabled;

                        if (!enabled) {
                            expectOffUntilElapsed = 0L;
                            torchSetOnByUs.set(false);
                            if (!sequenceRunning) {
                                externalTorchOn = false;
                            }
                            return;
                        }

                        // Hardware reports torch=ON while we recently commanded OFF and are idle
                        if (!sequenceRunning && !ringingActive.get()) {
                            long now = SystemClock.elapsedRealtime();
                            if (now < expectOffUntilElapsed && torchSetOnByUs.get()) {
                                Log.w(TAG, "Hardware still ON after sequence ended; forcing OFF");
                                forceTorchOffWithRetry(cm, cameraId, 0);
                            } else {
                                externalTorchOn = true;
                            }
                        }
                    }

                    @Override
                    public void onTorchModeUnavailable(String cameraId) {
                        if (!cameraId.equals(cachedCameraId)) return;
                        hardwareTorchOn = false;
                        if (!sequenceRunning) {
                            externalTorchOn = false;
                        }
                    }
                }, handler);
            } catch (Exception e) {
                Log.w(TAG, "Could not register torch callback", e);
                callbackRegistered.set(false);
            }
        }
    }

    public static BlinkResult triggerBlink(Context context) {
        return triggerBlink(
                context,
                FlashPrefs.getBlinkCount(context),
                FlashPrefs.getBlinkDurationMs(context),
                false
        );
    }

    public static BlinkResult triggerBlink(
            Context context,
            int blinkCount,
            int durationMs,
            boolean ignoreExternalTorch
    ) {
        final Context appContext = context.getApplicationContext();
        init(appContext);

        final CameraManager cm = (CameraManager) appContext.getSystemService(Context.CAMERA_SERVICE);
        if (cm == null) return BlinkResult.SKIPPED_NO_FLASH;
        final String cameraId = resolveFlashCameraId(cm);
        if (cameraId == null) return BlinkResult.SKIPPED_NO_FLASH;

        // Only skip if the user genuinely had the flashlight ON prior to our blink
        if (!ignoreExternalTorch && externalTorchOn && !sequenceRunning && !torchSetOnByUs.get()) {
            Log.d(TAG, "Skipping blink: user flashlight appears to be ON");
            return BlinkResult.SKIPPED_USER_TORCH_ON;
        }

        final int count = Math.max(1, Math.min(5, blinkCount));
        final long onMs = Math.max(60, Math.min(300, durationMs));
        final long offMs = onMs;
        final long totalExpectedMs = (count * onMs) + (Math.max(0, count - 1) * offMs);

        final int sequenceId;
        synchronized (TORCH_LOCK) {
            sequenceId = activeSequenceId.incrementAndGet();
            cancelPendingChecks();
            expectOffUntilElapsed = 0L;
        }

        // Independent watchdog: guarantees OFF even if worker thread stalls or takes too long
        pendingWatchdog = watchdogExecutor.schedule(() -> {
            if (activeSequenceId.get() == sequenceId) {
                Log.d(TAG, "Watchdog checking torch OFF for sequence " + sequenceId);
                synchronized (TORCH_LOCK) {
                    if (activeSequenceId.get() == sequenceId) {
                        if (torchSetOnByUs.get() || hardwareTorchOn) {
                            forceTorchOffWithRetry(cm, cameraId, 0);
                        }
                        sequenceRunning = false;
                    }
                }
            }
        }, totalExpectedMs + WATCHDOG_EXTRA_MS, TimeUnit.MILLISECONDS);

        blinkExecutor.execute(() -> {
            if (activeSequenceId.get() != sequenceId) return;

            PowerManager.WakeLock wakeLock = acquireTimedWakeLock(appContext, totalExpectedMs + 3000L);
            synchronized (TORCH_LOCK) {
                if (activeSequenceId.get() != sequenceId) {
                    releaseWakeLockSafe(wakeLock);
                    return;
                }
                sequenceRunning = true;
            }

            try {
                for (int i = 0; i < count; i++) {
                    boolean turnedOn;
                    synchronized (TORCH_LOCK) {
                        if (activeSequenceId.get() != sequenceId) break;
                        turnedOn = setTorchSafe(cm, cameraId, true);
                        if (turnedOn) {
                            torchSetOnByUs.set(true);
                        }
                    }
                    if (!turnedOn) break;

                    sleepInterruptibly(onMs, sequenceId);

                    synchronized (TORCH_LOCK) {
                        forceTorchOffWithRetry(cm, cameraId, 0);
                    }

                    if (i < count - 1 && activeSequenceId.get() == sequenceId) {
                        sleepInterruptibly(offMs, sequenceId);
                    }
                }
            } finally {
                // Absolute guarantee: always command OFF inside TORCH_LOCK
                synchronized (TORCH_LOCK) {
                    forceTorchOffWithRetry(cm, cameraId, 0);
                    if (activeSequenceId.get() == sequenceId) {
                        expectOffUntilElapsed = SystemClock.elapsedRealtime() + EXPECT_OFF_GRACE_MS;
                        scheduleHardwareOffVerification(appContext, cm, cameraId, sequenceId);
                        watchdogExecutor.schedule(() -> {
                            synchronized (TORCH_LOCK) {
                                if (activeSequenceId.get() == sequenceId) {
                                    sequenceRunning = false;
                                }
                            }
                        }, SETTLE_AFTER_OFF_MS, TimeUnit.MILLISECONDS);
                    }
                }
                releaseWakeLockSafe(wakeLock);
            }
        });

        return BlinkResult.STARTED;
    }

    public static void startRingingBlink(Context context) {
        final Context appContext = context.getApplicationContext();
        init(appContext);

        final int mySession = ringingSessionId.incrementAndGet();
        ringingActive.set(true);
        final long startElapsed = SystemClock.elapsedRealtime();

        ringExecutor.execute(() -> {
            try {
                boolean firstBurst = true;
                while (ringingActive.get() && ringingSessionId.get() == mySession) {
                    if (!FlashPrefs.isEnabled(appContext) || !FlashPrefs.isCallFlashEnabled(appContext)) {
                        break;
                    }
                    if (SystemClock.elapsedRealtime() - startElapsed >= MAX_RING_DURATION_MS) {
                        Log.w(TAG, "Ringing loop hit max safety timeout; stopping");
                        break;
                    }
                    if (!firstBurst && !isDeviceStillRinging(appContext)) {
                        Log.d(TAG, "Device is no longer ringing; stopping");
                        break;
                    }
                    firstBurst = false;

                    int count = FlashPrefs.getBlinkCount(appContext);
                    int onMs = FlashPrefs.getBlinkDurationMs(appContext);
                    long burstMs = (count * (long) onMs) + (Math.max(0, count - 1) * (long) onMs);

                    if (!ringingActive.get() || ringingSessionId.get() != mySession) {
                        break;
                    }
                    triggerBlink(appContext, count, onMs, false);

                    if (!sleepWhileRinging(burstMs + RING_GAP_MS, mySession)) {
                        break;
                    }
                }
            } finally {
                if (ringingSessionId.get() == mySession) {
                    ringingActive.set(false);
                    forceOffNow(appContext);
                }
            }
        });
    }

    public static void stopRingingAndTurnOff(Context context) {
        ringingActive.set(false);
        ringingSessionId.incrementAndGet();
        forceOffNow(context);
    }

    public static void stopAndTurnOff(Context context) {
        ringingActive.set(false);
        ringingSessionId.incrementAndGet();
        forceOffNow(context);
    }

    private static void forceOffNow(Context context) {
        final Context appContext = context.getApplicationContext();
        final int cancelSeqId;
        synchronized (TORCH_LOCK) {
            cancelSeqId = activeSequenceId.incrementAndGet();
            cancelPendingChecks();
            expectOffUntilElapsed = SystemClock.elapsedRealtime() + EXPECT_OFF_GRACE_MS;
        }

        final CameraManager cm = (CameraManager) appContext.getSystemService(Context.CAMERA_SERVICE);
        if (cm == null) return;
        final String cameraId = resolveFlashCameraId(cm);
        if (cameraId == null) return;

        final PowerManager.WakeLock wakeLock = acquireTimedWakeLock(appContext, 2000L);
        watchdogExecutor.execute(() -> {
            try {
                synchronized (TORCH_LOCK) {
                    // Only force OFF if no newer blink started after this stop request
                    if (activeSequenceId.get() == cancelSeqId) {
                        forceTorchOffWithRetry(cm, cameraId, 0);
                        scheduleHardwareOffVerification(appContext, cm, cameraId, cancelSeqId);
                    }
                }
                watchdogExecutor.schedule(() -> {
                    synchronized (TORCH_LOCK) {
                        if (activeSequenceId.get() == cancelSeqId) {
                            sequenceRunning = false;
                        }
                    }
                }, SETTLE_AFTER_OFF_MS, TimeUnit.MILLISECONDS);
            } finally {
                releaseWakeLockSafe(wakeLock);
            }
        });
    }

    /**
     * Re-checks TorchCallback hardware state shortly after finishing so even slow/buggy
     * camera HALs cannot silently leave the LED ON.
     */
    private static void scheduleHardwareOffVerification(
            Context appContext,
            CameraManager cm,
            String cameraId,
            int seqId
    ) {
        pendingVerify1 = watchdogExecutor.schedule(() -> {
            verifyHardwareOff(appContext, cm, cameraId, seqId);
        }, VERIFY_OFF_FIRST_MS, TimeUnit.MILLISECONDS);

        pendingVerify2 = watchdogExecutor.schedule(() -> {
            verifyHardwareOff(appContext, cm, cameraId, seqId);
        }, VERIFY_OFF_SECOND_MS, TimeUnit.MILLISECONDS);
    }

    private static void verifyHardwareOff(
            Context appContext,
            CameraManager cm,
            String cameraId,
            int seqId
    ) {
        synchronized (TORCH_LOCK) {
            if (activeSequenceId.get() != seqId || ringingActive.get()) return;
            if (hardwareTorchOn || torchSetOnByUs.get()) {
                Log.w(TAG, "Hardware verification found flash still ON; forcing OFF");
                PowerManager.WakeLock wl = acquireTimedWakeLock(appContext, 1500L);
                try {
                    forceTorchOffWithRetry(cm, cameraId, 0);
                } finally {
                    releaseWakeLockSafe(wl);
                }
            }
        }
    }

    private static void cancelPendingChecks() {
        ScheduledFuture<?> w = pendingWatchdog;
        if (w != null) w.cancel(false);
        ScheduledFuture<?> v1 = pendingVerify1;
        if (v1 != null) v1.cancel(false);
        ScheduledFuture<?> v2 = pendingVerify2;
        if (v2 != null) v2.cancel(false);
    }

    private static PowerManager.WakeLock acquireTimedWakeLock(Context appContext, long timeoutMs) {
        try {
            PowerManager pm = (PowerManager) appContext.getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                PowerManager.WakeLock wl = pm.newWakeLock(
                        PowerManager.PARTIAL_WAKE_LOCK,
                        "FlashNotify::TorchWakeLock"
                );
                wl.setReferenceCounted(false);
                wl.acquire(timeoutMs);
                return wl;
            }
        } catch (Exception e) {
            Log.w(TAG, "Unable to acquire wake lock", e);
        }
        return null;
    }

    private static void releaseWakeLockSafe(PowerManager.WakeLock wakeLock) {
        if (wakeLock != null && wakeLock.isHeld()) {
            try {
                wakeLock.release();
            } catch (Exception e) {
                Log.w(TAG, "Error releasing wake lock", e);
            }
        }
    }

    private static boolean sleepWhileRinging(long durationMs, int mySession) {
        final long stepMs = 50L;
        long elapsed = 0L;
        while (elapsed < durationMs) {
            if (!ringingActive.get() || ringingSessionId.get() != mySession) {
                return false;
            }
            try {
                Thread.sleep(Math.min(stepMs, durationMs - elapsed));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
            elapsed += Math.min(stepMs, durationMs - elapsed);
        }
        return ringingActive.get() && ringingSessionId.get() == mySession;
    }

    @SuppressWarnings("deprecation")
    private static boolean isDeviceStillRinging(Context context) {
        if (context.checkSelfPermission(android.Manifest.permission.READ_PHONE_STATE)
                != PackageManager.PERMISSION_GRANTED) {
            return true;
        }
        try {
            TelephonyManager tm = (TelephonyManager) context.getSystemService(Context.TELEPHONY_SERVICE);
            return tm == null || tm.getCallState() == TelephonyManager.CALL_STATE_RINGING;
        } catch (Exception e) {
            Log.w(TAG, "Unable to verify call state", e);
            return true;
        }
    }

    private static void sleepInterruptibly(long durationMs, int sequenceId) {
        final long stepMs = 20L;
        long elapsed = 0L;
        while (elapsed < durationMs && activeSequenceId.get() == sequenceId) {
            long remaining = durationMs - elapsed;
            try {
                Thread.sleep(Math.min(stepMs, remaining));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            elapsed += Math.min(stepMs, remaining);
        }
    }

    private static boolean setTorchSafe(CameraManager cm, String cameraId, boolean enabled) {
        try {
            cm.setTorchMode(cameraId, enabled);
            return true;
        } catch (CameraAccessException e) {
            Log.w(TAG, "CameraAccessException setting torch=" + enabled + ": " + e.getReason());
            return false;
        } catch (IllegalArgumentException e) {
            Log.w(TAG, "Invalid cameraId when setting torch=" + enabled, e);
            cachedCameraId = null;
            return false;
        } catch (SecurityException e) {
            Log.w(TAG, "SecurityException setting torch=" + enabled, e);
            return false;
        } catch (Exception e) {
            Log.w(TAG, "Unexpected error setting torch=" + enabled, e);
            return false;
        }
    }

    private static void forceTorchOffWithRetry(CameraManager cm, String cameraId, int attempt) {
        String idToUse = cameraId;
        if (idToUse == null) {
            idToUse = resolveFlashCameraId(cm);
        }
        if (idToUse == null) {
            torchSetOnByUs.set(false);
            return;
        }

        boolean ok = setTorchSafe(cm, idToUse, false);
        if (ok) {
            if (!hardwareTorchOn) {
                torchSetOnByUs.set(false);
            }
            return;
        }

        if (attempt < MAX_OFF_RETRIES) {
            final int nextAttempt = attempt + 1;
            final int retrySeq = activeSequenceId.get();
            final String resolvedNext = resolveFlashCameraId(cm);
            watchdogExecutor.schedule(
                    () -> {
                        synchronized (TORCH_LOCK) {
                            if (activeSequenceId.get() == retrySeq) {
                                forceTorchOffWithRetry(cm, resolvedNext, nextAttempt);
                            }
                        }
                    },
                    OFF_RETRY_DELAY_MS,
                    TimeUnit.MILLISECONDS
            );
        } else {
            // Leave expectOffUntilElapsed active so TorchCallback can still kill it if HAL wakes up
            torchSetOnByUs.set(false);
        }
    }

    private static String resolveFlashCameraId(CameraManager cm) {
        String cached = cachedCameraId;
        if (cached != null) return cached;
        try {
            String fallbackId = null;
            for (String id : cm.getCameraIdList()) {
                CameraCharacteristics chars = cm.getCameraCharacteristics(id);
                Boolean hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
                if (hasFlash == null || !hasFlash) continue;
                Integer facing = chars.get(CameraCharacteristics.LENS_FACING);
                if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                    cachedCameraId = id;
                    return id;
                }
                if (fallbackId == null) {
                    fallbackId = id;
                }
            }
            cachedCameraId = fallbackId;
            return fallbackId;
        } catch (Exception e) {
            Log.w(TAG, "Failed to query camera list", e);
            return null;
        }
    }
}
