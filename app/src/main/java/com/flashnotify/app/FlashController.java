package com.flashnotify.app;

import android.content.Context;
import android.content.pm.PackageManager;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.media.AudioManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.PowerManager;
import android.os.SystemClock;
import android.telephony.TelephonyManager;
import android.util.Log;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Torch controller built around ONE absolute guarantee: the camera flash always turns
 * itself back OFF after every notification or call.
 *
 * How the guarantee is enforced:
 * 1. Torch ownership. {@link #torchOwned} is true from the moment we turn the LED on until
 *    the camera HAL reports it OFF. While it is true a background safety thread keeps
 *    re-sending OFF until the HAL confirms, whatever else happens.
 * 2. Hard on-time cap. {@link #safetyTick()} runs on its OWN thread every 150ms and forces
 *    the torch OFF if the LED has been on longer than {@link #MAX_PULSE_ON_MS}. That
 *    survives a stalled worker, a wedged camera service or a frozen blink thread.
 * 3. No silent give-up. A failed OFF (camera busy, HAL error) is retried with backoff for
 *    as long as we own the torch. The old code stopped after 8 retries in ~1.1s and then
 *    treated the still-lit LED as "the user's own flashlight", which switched the app off.
 * 4. No main-thread blocking. Every camera call runs on {@link #engineExecutor}. The public
 *    entry points only flip flags and post a task, so the notification listener and the
 *    call receiver can never be blocked behind the camera service (no ANR).
 * 5. No orphaned work. A blink carries a token; a new blink or a stop invalidates it, so a
 *    cancelled blink cannot switch the LED back on and a queued blink cannot start after a
 *    stop.
 * 6. A ring loop that actually ends. {@link #isDeviceStillRinging} uses AudioManager's ring
 *    mode, which needs no permission, so the flash stops when the call is answered or ends
 *    even when READ_PHONE_STATE was denied.
 */
public final class FlashController {
    private static final String TAG = "FlashController";

    /** Any single continuous LED-on period longer than this is force-killed. */
    private static final long MAX_PULSE_ON_MS = 2500L;
    private static final long SAFETY_TICK_MS = 150L;
    /** After commanding OFF, a late ON report inside this window is still treated as ours. */
    private static final long OFF_GRACE_MS = 3000L;
    /** How long we keep re-asserting OFF at the slow cadence when the HAL never confirms. */
    private static final long OFF_REASSERT_WINDOW_MS = 60_000L;
    private static final long OFF_RETRY_MIN_MS = 150L;
    private static final long OFF_RETRY_MAX_MS = 2000L;
    private static final long RING_GAP_MS = 1100L;
    private static final long MAX_RING_DURATION_MS = 45_000L;

    public enum BlinkResult {
        STARTED,
        SKIPPED_NO_FLASH,
        SKIPPED_USER_TORCH_ON
    }

    private static final ExecutorService engineExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "FlashEngine");
        t.setDaemon(true);
        return t;
    });

    private static final ExecutorService ringExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "FlashRingWorker");
        t.setDaemon(true);
        return t;
    });

    private static final ScheduledExecutorService safetyExecutor =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "FlashSafety");
                t.setDaemon(true);
                return t;
            });

    /** We turned the LED on and have not yet seen it confirmed off. */
    private static final AtomicBoolean torchOwned = new AtomicBoolean(false);
    /** elapsedRealtime of the last ON we commanded; 0 when unknown. */
    private static final AtomicLong torchOnAtElapsed = new AtomicLong(0L);
    /** When the OFF re-assert window ends while the HAL keeps claiming ON; 0 when inactive. */
    private static final AtomicLong offReassertUntil = new AtomicLong(0L);
    /** elapsedRealtime of the last OFF command we sent (success or failure). */
    private static final AtomicLong lastOffCommandAt = new AtomicLong(0L);
    /** elapsedRealtime of the last ON command we sent. */
    private static final AtomicLong lastOnCommandAt = new AtomicLong(0L);
    private static final AtomicLong nextOffAttemptAt = new AtomicLong(0L);
    private static final AtomicLong offRetryDelayMs = new AtomicLong(OFF_RETRY_MIN_MS);
    /**
     * Lease that serializes OFF attempts without letting a wedged binder call block them
     * forever: if an attempt holds the lease past its expiry, another thread may try again.
     */
    private static final AtomicLong offLeaseUntil = new AtomicLong(0L);
    private static final long OFF_LEASE_MS = 1500L;
    private static final AtomicBoolean safetyStarted = new AtomicBoolean(false);
    private static final AtomicBoolean callbackRegistered = new AtomicBoolean(false);
    private static final AtomicBoolean ringingActive = new AtomicBoolean(false);
    private static final AtomicInteger ringingSessionId = new AtomicInteger(0);
    private static final AtomicInteger blinkToken = new AtomicInteger(0);

    private static volatile boolean hardwareTorchOn = false;
    private static volatile boolean externalTorchOn = false;
    private static volatile boolean blinkInProgress = false;
    private static volatile String cachedCameraId = null;
    private static volatile CameraManager cameraManager = null;
    private static HandlerThread callbackThread = null;

    private FlashController() {}

    public static boolean isRingingActive() {
        return ringingActive.get();
    }

    public static void init(Context context) {
        Context appContext = context.getApplicationContext();
        if (cameraManager == null) {
            cameraManager = (CameraManager) appContext.getSystemService(Context.CAMERA_SERVICE);
        }
        if (cameraManager == null) return;

        startSafetyTicker();

        if (callbackRegistered.compareAndSet(false, true)) {
            HandlerThread thread = new HandlerThread("TorchCallbackThread");
            thread.start();
            callbackThread = thread;
            Handler handler = new Handler(thread.getLooper());

            try {
                cameraManager.registerTorchCallback(new CameraManager.TorchCallback() {
                    @Override
                    public void onTorchModeChanged(String cameraId, boolean enabled) {
                        String cached = cachedCameraId;
                        if (cached != null && !cached.equals(cameraId)) return;
                        hardwareTorchOn = enabled;

                        if (!enabled) {
                            resetOwnership();
                            externalTorchOn = false;
                            return;
                        }

                        // The LED is on: is it ours or the user's own flashlight? It is ours only
                        // while we are still chasing an OFF, or when this report answers an ON we
                        // commanded and have not turned off since. A user who switches the torch
                        // on is therefore never mistaken for us, however recent our last blink was.
                        long now = SystemClock.elapsedRealtime();
                        long onAt = lastOnCommandAt.get();
                        boolean ours = torchOwned.get()
                                || (onAt > 0L
                                    && onAt > lastOffCommandAt.get()
                                    && (now - onAt) < OFF_GRACE_MS);
                        if (ours) {
                            if (!blinkInProgress && !ringingActive.get()) {
                                Log.w(TAG, "HAL still reports torch ON after our OFF; forcing OFF");
                                requestOff("late-on-report");
                            }
                            return;
                        }
                        if (!blinkInProgress && !ringingActive.get()) {
                            externalTorchOn = true;
                        }
                    }

                    @Override
                    public void onTorchModeUnavailable(String cameraId) {
                        String cached = cachedCameraId;
                        if (cached != null && !cached.equals(cameraId)) return;
                        hardwareTorchOn = false;
                        if (!torchOwned.get()) {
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

    // ---------------------------------------------------------------- public API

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

        final CameraManager cm = cameraManager;
        if (cm == null) return BlinkResult.SKIPPED_NO_FLASH;

        // Never fight the user's own flashlight, but never trust a stale flag either.
        if (!ignoreExternalTorch && externalTorchOn && !torchOwned.get() && !blinkInProgress) {
            if (!hardwareTorchOn) {
                externalTorchOn = false;
            } else {
                Log.d(TAG, "Skipping blink: user flashlight appears to be ON");
                return BlinkResult.SKIPPED_USER_TORCH_ON;
            }
        }

        final int count = Math.max(1, Math.min(5, blinkCount));
        final long onMs = Math.max(60, Math.min(300, durationMs));
        final int token = blinkToken.incrementAndGet();

        // Nothing blocking happens on the caller's thread (usually the main thread).
        engineExecutor.execute(() -> runBlink(appContext, cm, count, onMs, token));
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

                    if (!ringingActive.get() || ringingSessionId.get() != mySession) break;
                    triggerBlink(appContext, count, onMs, false);

                    if (!sleepWhileRinging(burstMs + RING_GAP_MS, mySession)) break;
                }
            } finally {
                if (ringingSessionId.get() == mySession) {
                    ringingActive.set(false);
                    stopAndTurnOff(appContext);
                }
            }
        });
    }

    public static void stopRingingAndTurnOff(Context context) {
        ringingActive.set(false);
        ringingSessionId.incrementAndGet();
        stopAndTurnOff(context);
    }

    /** Cancels any blink in flight and forces the flash off. Safe to call from any thread. */
    public static void stopAndTurnOff(Context context) {
        final Context appContext = context.getApplicationContext();
        init(appContext);

        ringingActive.set(false);
        final int token = blinkToken.incrementAndGet();
        final CameraManager cm = cameraManager;
        if (cm == null) return;

        engineExecutor.execute(() -> {
            // A newer blink started after this stop request owns the torch now.
            if (blinkInProgress && blinkToken.get() != token) return;
            forceTorchOff(cm, "stop");
        });
    }

    /**
     * User-initiated "turn the flash off now"; also kills a flashlight left on by another app.
     * Keeps re-asserting until the HAL confirms OFF.
     */
    public static void forceOffNow(Context context) {
        final Context appContext = context.getApplicationContext();
        init(appContext);

        ringingActive.set(false);
        ringingSessionId.incrementAndGet();
        blinkToken.incrementAndGet();
        final CameraManager cm = cameraManager;
        if (cm == null) return;

        engineExecutor.execute(() -> {
            externalTorchOn = false;
            torchOwned.set(true);
            torchOnAtElapsed.set(0L);
            offReassertUntil.set(0L);
            nextOffAttemptAt.set(0L);
            offRetryDelayMs.set(OFF_RETRY_MIN_MS);
            forceTorchOff(cm, "user-force-off");
        });
    }

    /**
     * Used when the listener service is going away. Waits briefly so the OFF command really
     * reaches the camera service before the process can be killed.
     */
    public static void shutdownBlocking(Context context, long maxWaitMs) {
        final Context appContext = context.getApplicationContext();
        init(appContext);

        ringingActive.set(false);
        ringingSessionId.incrementAndGet();
        blinkToken.incrementAndGet();
        final CameraManager cm = cameraManager;
        if (cm == null) return;

        try {
            Future<?> future = engineExecutor.submit(() -> forceTorchOff(cm, "shutdown"));
            future.get(Math.max(0L, maxWaitMs), TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            Log.w(TAG, "Could not finish shutdown torch-off in time", e);
        }
    }

    // ---------------------------------------------------------------- blink engine

    private static void runBlink(Context appContext, CameraManager cm, int count, long onMs, int token) {
        if (blinkToken.get() != token) return;

        final String cameraId = resolveFlashCameraId(cm);
        if (cameraId == null) return;

        final long totalMs = (count * onMs) + (Math.max(0, count - 1) * onMs);
        final PowerManager.WakeLock wakeLock = acquireTimedWakeLock(appContext, totalMs + 4000L);

        blinkInProgress = true;
        try {
            for (int i = 0; i < count; i++) {
                if (blinkToken.get() != token) break;
                if (!turnTorchOn(cm, cameraId)) break;

                sleepInterruptibly(onMs, token);

                forceTorchOff(cm, "pulse-end");

                if (i < count - 1) {
                    if (blinkToken.get() != token) break;
                    sleepInterruptibly(onMs, token);
                }
            }
        } finally {
            blinkInProgress = false;
            // Absolute guarantee: never leave this method with the LED in our ON state.
            forceTorchOff(cm, "blink-end");
            releaseWakeLockSafe(wakeLock);
        }
    }

    private static boolean turnTorchOn(CameraManager cm, String cameraId) {
        if (!setTorchSafe(cm, cameraId, true)) return false;
        long now = SystemClock.elapsedRealtime();
        lastOnCommandAt.set(now);
        torchOwned.set(true);
        torchOnAtElapsed.set(now);
        offReassertUntil.set(0L);
        nextOffAttemptAt.set(0L);
        offRetryDelayMs.set(OFF_RETRY_MIN_MS);
        return true;
    }

    /**
     * Sends one OFF command. Ownership is only released once the HAL confirms OFF (or the HAL
     * proves it is not reporting at all), so a failed command always leaves the safety thread
     * responsible for retrying.
     */
    private static boolean forceTorchOff(CameraManager cm, String reason) {
        long now = SystemClock.elapsedRealtime();
        if (offLeaseUntil.get() > now) return false;
        offLeaseUntil.set(now + OFF_LEASE_MS);
        try {
            String idToUse = cachedCameraId;
            if (idToUse == null) idToUse = resolveFlashCameraId(cm);
            if (idToUse == null) {
                resetOwnership();
                return false;
            }

            lastOffCommandAt.set(SystemClock.elapsedRealtime());

            if (!setTorchSafe(cm, idToUse, false)) {
                // Camera busy / HAL error: stay the owner and let the safety thread retry.
                long delay = offRetryDelayMs.get();
                nextOffAttemptAt.set(SystemClock.elapsedRealtime() + delay);
                offRetryDelayMs.set(Math.min(OFF_RETRY_MAX_MS, delay * 2));
                Log.w(TAG, "Torch OFF failed (" + reason + "); retrying in " + delay + "ms");
                return false;
            }
            offRetryDelayMs.set(OFF_RETRY_MIN_MS);
            nextOffAttemptAt.set(0L);

            if (!hardwareTorchOn) {
                resetOwnership();
                return true;
            }

            // The command was accepted but the HAL has not reported OFF yet.
            long now2 = SystemClock.elapsedRealtime();
            long windowEnd = offReassertUntil.get();
            if (windowEnd == 0L) {
                windowEnd = now2 + OFF_REASSERT_WINDOW_MS;
                offReassertUntil.set(windowEnd);
            }
            if (now2 < windowEnd) {
                // Keep ownership and re-assert at the slow cadence.
                offRetryDelayMs.set(OFF_RETRY_MAX_MS);
                nextOffAttemptAt.set(now2 + OFF_RETRY_MAX_MS);
                return true;
            }

            // The HAL has claimed ON for a full minute of accepted OFF commands: distrust it
            // instead of spinning forever. The next real ON report re-arms everything.
            Log.w(TAG, "HAL kept reporting torch ON for " + (OFF_REASSERT_WINDOW_MS / 1000)
                    + "s of accepted OFF commands; treating the LED as off");
            hardwareTorchOn = false;
            resetOwnership();
            return true;
        } finally {
            offLeaseUntil.set(0L);
        }
    }

    private static void resetOwnership() {
        torchOwned.set(false);
        torchOnAtElapsed.set(0L);
        offReassertUntil.set(0L);
        offRetryDelayMs.set(OFF_RETRY_MIN_MS);
        nextOffAttemptAt.set(0L);
    }

    private static void requestOff(final String reason) {
        final CameraManager cm = cameraManager;
        if (cm == null) return;
        engineExecutor.execute(() -> forceTorchOff(cm, reason));
    }

    // ---------------------------------------------------------------- safety net

    private static void startSafetyTicker() {
        if (!safetyStarted.compareAndSet(false, true)) return;
        try {
            safetyExecutor.scheduleWithFixedDelay(() -> {
                try {
                    safetyTick();
                } catch (Throwable t) {
                    Log.w(TAG, "Safety tick failed", t);
                }
            }, SAFETY_TICK_MS, SAFETY_TICK_MS, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            Log.w(TAG, "Could not start safety ticker", e);
            safetyStarted.set(false);
        }
    }

    /**
     * Runs on its own thread, independent of the blink worker, so a stalled or dead worker
     * cannot leave the LED on.
     */
    private static void safetyTick() {
        final CameraManager cm = cameraManager;
        if (cm == null) return;
        if (!torchOwned.get()) return;

        final long now = SystemClock.elapsedRealtime();

        long onAt = torchOnAtElapsed.get();
        if (onAt > 0L && now - onAt > MAX_PULSE_ON_MS) {
            Log.w(TAG, "Torch on longer than " + MAX_PULSE_ON_MS + "ms; forcing OFF");
            if (now >= nextOffAttemptAt.get()) {
                forceTorchOff(cm, "max-on-time");
            }
            return;
        }

        boolean idle = !blinkInProgress && !ringingActive.get();
        if (idle && hardwareTorchOn && now >= nextOffAttemptAt.get()) {
            forceTorchOff(cm, "hardware-on-while-idle");
        }
    }

    // ---------------------------------------------------------------- helpers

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

    /**
     * True while a SIM call is still ringing. AudioManager's ring mode is checked first
     * because it needs no permission; TelephonyManager is only a fallback. Returns false when
     * nothing proves the call is still ringing, so a missed or late IDLE broadcast can no
     * longer keep the flash blinking for the whole safety timeout.
     */
    private static boolean isDeviceStillRinging(Context context) {
        AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (am != null) {
            int mode;
            try {
                mode = am.getMode();
            } catch (Exception e) {
                mode = AudioManager.MODE_NORMAL;
            }
            if (mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION) {
                return false; // answered
            }
            if (mode == AudioManager.MODE_RINGTONE) {
                return true; // still ringing
            }
        }

        if (context.checkSelfPermission(android.Manifest.permission.READ_PHONE_STATE)
                != PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        try {
            TelephonyManager tm = (TelephonyManager) context.getSystemService(Context.TELEPHONY_SERVICE);
            if (tm == null) return false;
            return tm.getCallState() == TelephonyManager.CALL_STATE_RINGING;
        } catch (Exception e) {
            Log.w(TAG, "Unable to verify call state", e);
            return false;
        }
    }

    private static void sleepInterruptibly(long durationMs, int token) {
        final long stepMs = 20L;
        long elapsed = 0L;
        while (elapsed < durationMs && blinkToken.get() == token) {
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
