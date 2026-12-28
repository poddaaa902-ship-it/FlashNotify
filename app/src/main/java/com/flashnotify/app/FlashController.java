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
 * 7. We never pretend the LED is off. If the camera HAL accepts OFF but keeps reporting ON,
 *    the torch stays ours and OFF is re-asserted forever (fast for a minute, then every 10s),
 *    with a full ON/OFF re-sync and the legacy camera API as escalation. A HAL that drops
 *    the OFF used to leave the LED burning with nothing retrying.
 * 8. Ownership survives a killed process. A marker is written before the LED goes on and
 *    cleared only after a confirmed OFF, so a process killed mid-blink is recovered on the
 *    next start instead of leaving the torch on.
 */
public final class FlashController {
    private static final String TAG = "FlashController";

    /** Any single continuous LED-on period longer than this is force-killed. */
    private static final long MAX_PULSE_ON_MS = 2500L;
    private static final long SAFETY_TICK_MS = 150L;
    /** After commanding OFF, a late ON report inside this window is still treated as ours. */
    private static final long OFF_GRACE_MS = 3000L;
    /**
     * An ON report this soon after an ON we commanded, with no OFF report in between, is the
     * echo of our own command, not the user switching the torch on. Getting this wrong is how
     * a late callback used to leave the LED lit with nobody owning it.
     */
    private static final long ON_ECHO_WINDOW_MS = 2000L;
    /**
     * How long after commanding OFF we must wait for an ON report before trusting the
     * silence. A HAL can report ON hundreds of milliseconds after the OFF was accepted.
     */
    private static final long ON_REPORT_GRACE_MS = 400L;
    /**
     * Kept at 0 on purpose: the user wants the original blink rhythm back, and the real fix
     * no longer depends on slowing the pulses down.
     */
    private static final long SETTLE_BEFORE_OFF_MS = 0L;
    private static final long MIN_ON_MS = 30L;
    private static final long MIN_OFF_GAP_MS = 0L;
    private static final long OFF_RETRY_MIN_MS = 150L;
    private static final long OFF_RETRY_MAX_MS = 2000L;
    /** Accepted OFF commands in the fast phase before dropping to the slow cadence. */
    private static final int FAST_PHASE_COMMANDS = 30;
    /** Slow, permanent re-assert cadence while the HAL still reports the torch ON. */
    private static final long OFF_SLOW_RETRY_MS = 10_000L;
    /** Accepted OFF commands after which a full ON/OFF transition is forced. */
    private static final int TOGGLE_RESYNC_AT = 3;
    /** Accepted OFF commands after which the legacy camera API is tried, and how often. */
    private static final int LEGACY_FALLBACK_AT = 6;
    private static final int LEGACY_FALLBACK_EVERY = 6;
    /**
     * Unconditional final OFF sent this long after a notification. It ignores torch ownership
     * and blink state entirely: if the LED is off nothing happens, if it is on it goes off.
     * Set FINAL_OFF_ENABLED to false to switch the whole thing off.
     */
    private static final boolean FINAL_OFF_ENABLED = true;
    /**
     * Fallback delay only. The real delay comes from the user's "confirm the flash is off"
     * setting: {@link FlashPrefs#getOffConfirmDelayMs} (1..10 seconds, default 2).
     */
    private static final long FINAL_OFF_DELAY_MS = 2000L;
    private static final long FINAL_OFF_RETRY_MS = 3000L;
    /** Stop repeating after this long, so a lying HAL cannot keep us busy forever. */
    private static final long FINAL_OFF_MAX_WINDOW_MS = 120_000L;
    private static final long RING_GAP_MS = 1100L;
    private static final long MAX_RING_DURATION_MS = 45_000L;

    public enum BlinkResult {
        STARTED,
        SKIPPED_NO_FLASH,
        SKIPPED_USER_TORCH_ON,
        SKIPPED_SILENT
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

    /** Own thread on purpose: the final OFF must still fire if the blink engine is stuck. */
    private static final ScheduledExecutorService finalOffExecutor =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "FlashFinalOff");
                t.setDaemon(true);
                return t;
            });

    private static final AtomicInteger finalOffGeneration = new AtomicInteger(0);
    private static volatile java.util.concurrent.ScheduledFuture<?> pendingFinalOff = null;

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
    /** Accepted OFF commands since the LED was last switched on. */
    private static final AtomicInteger offAcceptedCount = new AtomicInteger(0);
    /** Wall-clock time this process started; anything older in prefs came from a dead process. */
    private static final long PROCESS_START_MS = System.currentTimeMillis();
    /** Whether the persisted "torch is on" marker is currently written. */
    private static final AtomicBoolean torchMarkSet = new AtomicBoolean(false);
    private static final AtomicLong lastMarkWriteAt = new AtomicLong(0L);
    /** elapsedRealtime of the last OFF command we sent (success or failure). */
    private static final AtomicLong lastOffCommandAt = new AtomicLong(0L);
    /** elapsedRealtime of the last ON command we sent. */
    private static final AtomicLong lastOnCommandAt = new AtomicLong(0L);
    /** elapsedRealtime of the last OFF the HAL itself reported. */
    private static final AtomicLong lastOffReportAt = new AtomicLong(0L);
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
    private static volatile Context appContext = null;
    private static HandlerThread callbackThread = null;

    private FlashController() {}

    public static boolean isRingingActive() {
        return ringingActive.get();
    }

    public static void init(Context context) {
        Context app = context.getApplicationContext();
        appContext = app;
        if (cameraManager == null) {
            cameraManager = (CameraManager) app.getSystemService(Context.CAMERA_SERVICE);
        }
        if (cameraManager == null) return;

        startSafetyTicker();
        recoverTorchLeftOnByDeadProcess(app);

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
                            lastOffReportAt.set(SystemClock.elapsedRealtime());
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
                                    && onAt > lastOffReportAt.get()
                                    && (now - onAt) < ON_ECHO_WINDOW_MS);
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

        // Silent mode means silent: no flash, no ownership, no timers.
        if (isRingerSilent(appContext)) {
            return BlinkResult.SKIPPED_SILENT;
        }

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
        final long onMs = Math.max(MIN_ON_MS, Math.min(300, durationMs));
        final long offMs = Math.max(onMs, MIN_OFF_GAP_MS);
        final int token = blinkToken.incrementAndGet();

        // Nothing blocking happens on the caller's thread (usually the main thread).
        engineExecutor.execute(() -> runBlink(appContext, cm, count, onMs, offMs, token));
        scheduleFinalOff();
        return BlinkResult.STARTED;
    }

    public static void startRingingBlink(Context context) {
        final Context appContext = context.getApplicationContext();
        init(appContext);

        if (isRingerSilent(appContext)) {
            Log.d(TAG, "Ringer is silent; not starting the ring flash");
            return;
        }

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
                    if (isRingerSilent(appContext)) {
                        Log.d(TAG, "Ringer went silent; stopping the ring flash");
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
            offAcceptedCount.set(0);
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

    private static void runBlink(Context appContext, CameraManager cm, int count, long onMs,
                                 long offMs, int token) {
        if (blinkToken.get() != token) return;

        final String cameraId = resolveFlashCameraId(cm);
        if (cameraId == null) return;

        final long totalMs = (count * onMs) + (Math.max(0, count - 1) * offMs);
        // The CPU has to stay awake until the confirm timer has run too: the user can set it up to
        // 10 seconds, and a sleeping CPU is what made the final OFF land late with the screen off.
        final long holdMs = Math.max(totalMs, finalOffDelayMs()) + 5000L;
        final PowerManager.WakeLock wakeLock = acquireTimedWakeLock(appContext, holdMs);

        blinkInProgress = true;
        try {
            for (int i = 0; i < count; i++) {
                if (blinkToken.get() != token) break;
                if (!turnTorchOn(cm, cameraId)) break;

                sleepInterruptibly(onMs, token);
                if (SETTLE_BEFORE_OFF_MS > 0L) {
                    sleepInterruptibly(SETTLE_BEFORE_OFF_MS, token);
                }

                forceTorchOff(cm, "pulse-end");

                if (i < count - 1) {
                    if (blinkToken.get() != token) break;
                    sleepInterruptibly(offMs, token);
                }
            }
        } finally {
            blinkInProgress = false;
            // Absolute guarantee: never leave this method with the LED in our ON state.
            forceTorchOff(cm, "blink-end");
            // Keep the CPU awake until the final OFF has had its chance to run, then let go.
            releaseWakeLockLater(wakeLock, finalOffDelayMs() + 1500L);
        }
    }

    /**
     * Releases the blink wake lock after the confirm timer has run. Releasing it with the blink
     * would let the device sleep before the final OFF, and a sleeping CPU postpones that timer
     * for as long as the screen stays off. The acquire timeout stays the hard stop.
     */
    private static void releaseWakeLockLater(PowerManager.WakeLock wakeLock, long delayMs) {
        if (wakeLock == null) return;
        try {
            safetyExecutor.schedule(
                    () -> releaseWakeLockSafe(wakeLock),
                    Math.max(0L, delayMs),
                    TimeUnit.MILLISECONDS
            );
        } catch (Exception e) {
            releaseWakeLockSafe(wakeLock);
        }
    }

    private static boolean turnTorchOn(CameraManager cm, String cameraId) {
        markTorchOn();
        if (!setTorchSafe(cm, cameraId, true)) return false;
        long now = SystemClock.elapsedRealtime();
        lastOnCommandAt.set(now);
        torchOwned.set(true);
        torchOnAtElapsed.set(now);
        offAcceptedCount.set(0);
        nextOffAttemptAt.set(0L);
        offRetryDelayMs.set(OFF_RETRY_MIN_MS);
        return true;
    }

    /**
     * Records on disk that this app turned the LED on, so a process killed mid-blink is
     * recovered on the next start. Rate limited to one write per second.
     */
    private static void markTorchOn() {
        final Context ctx = appContext;
        if (ctx == null) return;
        if (torchMarkSet.get()) return;
        long now = SystemClock.elapsedRealtime();
        if (now - lastMarkWriteAt.get() < 1000L) return;
        lastMarkWriteAt.set(now);
        torchMarkSet.set(true);
        FlashPrefs.setTorchOnMarkMs(ctx, System.currentTimeMillis());
    }

    private static void recoverTorchLeftOnByDeadProcess(Context app) {
        long mark = FlashPrefs.getTorchOnMarkMs(app);
        if (mark <= 0L || mark >= PROCESS_START_MS) return;

        final CameraManager cm = cameraManager;
        Log.w(TAG, "Previous process died with the torch on; forcing OFF");
        FlashPrefs.clearTorchOnMark(app);
        torchMarkSet.set(false);
        if (cm == null) return;

        torchOwned.set(true);
        torchOnAtElapsed.set(0L);
        offAcceptedCount.set(0);
        nextOffAttemptAt.set(0L);
        offRetryDelayMs.set(OFF_RETRY_MIN_MS);
        engineExecutor.execute(() -> forceTorchOff(cm, "after-process-death"));
    }

    /**
     * Sends one OFF command. Ownership is released only once the HAL confirms OFF, so a
     * failed command always leaves the safety thread responsible for retrying.
     *
     * If the HAL accepts OFF but keeps reporting the torch ON, we never pretend it is off:
     * we escalate (a full ON/OFF re-sync, then the legacy camera API) and keep re-asserting
     * forever, fast for the first minute and then every 10 seconds.
     */
    private static boolean forceTorchOff(CameraManager cm, String reason) {
        long now = SystemClock.elapsedRealtime();
        if (offLeaseUntil.get() > now) return false;
        offLeaseUntil.set(now + OFF_LEASE_MS);
        try {
            String idToUse = cachedCameraId;
            if (idToUse == null) idToUse = resolveFlashCameraId(cm);
            if (idToUse == null) {
                // The camera id is unavailable right now (service restarting, camera in use).
                // That is not a reason to forget that the LED is ours.
                scheduleOffRetry(reason + ":no-camera-id");
                return false;
            }

            lastOffCommandAt.set(SystemClock.elapsedRealtime());

            if (!setTorchSafe(cm, idToUse, false)) {
                scheduleOffRetry(reason + ":command-failed");
                return false;
            }

            offRetryDelayMs.set(OFF_RETRY_MIN_MS);
            nextOffAttemptAt.set(0L);

            final long sinceOn = SystemClock.elapsedRealtime() - lastOnCommandAt.get();
            if (!hardwareTorchOn && sinceOn >= ON_REPORT_GRACE_MS) {
                // The HAL has had time to report, and it says off.
                resetOwnership();
                return true;
            }
            if (!hardwareTorchOn) {
                // Too early to trust the silence: a late ON report here would mean the LED is
                // still lit. Keep ownership and let the safety tick re-assert OFF.
                nextOffAttemptAt.set(SystemClock.elapsedRealtime() + ON_REPORT_GRACE_MS);
                Log.w(TAG, "OFF accepted but no OFF report yet (" + reason + "); holding ownership");
                return true;
            }

            int accepted = offAcceptedCount.incrementAndGet();
            if (accepted == TOGGLE_RESYNC_AT) {
                resyncTorch(cm, idToUse);
            }
            if (accepted >= LEGACY_FALLBACK_AT
                    && (accepted - LEGACY_FALLBACK_AT) % LEGACY_FALLBACK_EVERY == 0) {
                legacyTorchOff();
            }

            long now2 = SystemClock.elapsedRealtime();
            if (accepted < FAST_PHASE_COMMANDS) {
                offRetryDelayMs.set(OFF_RETRY_MAX_MS);
                nextOffAttemptAt.set(now2 + OFF_RETRY_MAX_MS);
                Log.w(TAG, "HAL still reports torch ON after OFF (" + reason + "); retrying fast");
            } else {
                offRetryDelayMs.set(OFF_SLOW_RETRY_MS);
                nextOffAttemptAt.set(now2 + OFF_SLOW_RETRY_MS);
                Log.w(TAG, "HAL still reports torch ON after " + accepted + " OFF commands ("
                        + reason + "); keeping the slow retry alive");
            }
            // Ownership is deliberately kept: the LED may still be lit.
            return true;
        } finally {
            offLeaseUntil.set(0L);
        }
    }

    private static void scheduleOffRetry(String why) {
        long delay = offRetryDelayMs.get();
        nextOffAttemptAt.set(SystemClock.elapsedRealtime() + delay);
        offRetryDelayMs.set(Math.min(OFF_SLOW_RETRY_MS, delay * 2));
        Log.w(TAG, "Torch OFF not sent (" + why + "); retrying in " + delay + "ms");
    }

    /**
     * Some HALs drop an OFF that lands too soon after the ON. A full ON/OFF transition
     * resynchronises the torch state on those devices.
     */
    private static void resyncTorch(CameraManager cm, String cameraId) {
        Log.w(TAG, "Re-syncing torch state (ON then OFF)");
        setTorchSafe(cm, cameraId, true);
        try {
            Thread.sleep(120L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        setTorchSafe(cm, cameraId, false);
    }

    /**
     * Last resort for a torch the camera2 path cannot switch off: open the camera through the
     * legacy API and set the flash mode to OFF. Needs the camera permission; without it this
     * does nothing.
     */
    @SuppressWarnings("deprecation")
    private static boolean legacyTorchOff() {
        final Context ctx = appContext;
        if (ctx == null) return false;
        if (ctx.checkSelfPermission(android.Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        android.hardware.Camera camera = null;
        try {
            camera = android.hardware.Camera.open();
            android.hardware.Camera.Parameters params = camera.getParameters();
            params.setFlashMode(android.hardware.Camera.Parameters.FLASH_MODE_OFF);
            camera.setParameters(params);
            Log.w(TAG, "Legacy camera API turned the torch off");
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "Legacy camera fallback failed", t);
            return false;
        } finally {
            if (camera != null) {
                try {
                    camera.release();
                } catch (Throwable ignored) {
                    // nothing useful to do
                }
            }
        }
    }

    private static void resetOwnership() {
        torchOwned.set(false);
        torchOnAtElapsed.set(0L);
        offAcceptedCount.set(0);
        offRetryDelayMs.set(OFF_RETRY_MIN_MS);
        nextOffAttemptAt.set(0L);
        clearTorchMark();
    }

    private static void clearTorchMark() {
        if (!torchMarkSet.compareAndSet(true, false)) return;
        Context ctx = appContext;
        if (ctx != null) FlashPrefs.clearTorchOnMark(ctx);
    }

    /**
     * The user's "confirm the flash is off" delay in milliseconds, read fresh from the setting
     * every time the timer is armed so a change applies without restarting the app. It is never
     * earlier than the blink sequence it guards: a 1-second setting must not cut five pulses short.
     */
    private static long finalOffDelayMs() {
        Context ctx = appContext;
        if (ctx == null) return FINAL_OFF_DELAY_MS;
        long delay = FlashPrefs.getOffConfirmDelayMs(ctx);
        int count = FlashPrefs.getBlinkCount(ctx);
        long onMs = Math.max(MIN_ON_MS, Math.min(300L, FlashPrefs.getBlinkDurationMs(ctx)));
        long sequenceMs = (count * onMs) + (Math.max(0, count - 1) * onMs);
        return Math.max(delay, sequenceMs + 500L);
    }

    /**
     * Re-arms a final OFF that has not fired yet after the user changes the delay, so the new
     * value applies to the notification that is still pending instead of the next one.
     */
    public static void onOffConfirmDelayChanged(Context context) {
        appContext = context.getApplicationContext();
        java.util.concurrent.ScheduledFuture<?> pending = pendingFinalOff;
        if (pending == null || pending.isDone() || pending.isCancelled()) return;
        scheduleFinalOff();
    }

    /**
     * Arms (or re-arms) the unconditional final OFF. Re-arming on every blink means a ringing
     * call keeps flashing and the OFF only lands once the blinks stop.
     */
    private static void scheduleFinalOff() {
        if (!FINAL_OFF_ENABLED) return;
        final Context ctx = appContext;
        if (ctx != null && isRingerSilent(ctx)) return;
        final int generation = finalOffGeneration.incrementAndGet();
        java.util.concurrent.ScheduledFuture<?> previous = pendingFinalOff;
        if (previous != null) previous.cancel(false);
        try {
            final long startedAt = SystemClock.elapsedRealtime();
            pendingFinalOff = finalOffExecutor.schedule(
                    () -> runFinalOff(generation, startedAt),
                    finalOffDelayMs(),
                    TimeUnit.MILLISECONDS
            );
        } catch (Exception e) {
            Log.w(TAG, "Could not schedule the final OFF", e);
        }
    }

    /**
     * Sends OFF with no regard for ownership, then checks the HAL and retries while it still
     * reports the torch ON. Runs on its own thread so nothing in the blink path can stop it.
     */
    private static void runFinalOff(int generation, long startedAt) {
        if (finalOffGeneration.get() != generation) return;
        final CameraManager cm = cameraManager;
        if (cm == null) return;

        String id = cachedCameraId;
        if (id == null) id = resolveFlashCameraId(cm);
        boolean sent = id != null && setTorchSafe(cm, id, false);
        Log.d(TAG, "Final OFF after notification sent=" + sent);

        if (!hardwareTorchOn) {
            // Confirmed off (or nothing of ours was lit): stop repeating.
            resetOwnership();
            return;
        }
        if (SystemClock.elapsedRealtime() - startedAt >= FINAL_OFF_MAX_WINDOW_MS) {
            Log.w(TAG, "Final OFF gave up after " + (FINAL_OFF_MAX_WINDOW_MS / 1000)
                    + "s; the slow torch retry keeps running");
            return;
        }
        try {
            finalOffExecutor.schedule(
                    () -> runFinalOff(generation, startedAt),
                    FINAL_OFF_RETRY_MS,
                    TimeUnit.MILLISECONDS
            );
        } catch (Exception e) {
            Log.w(TAG, "Could not reschedule the final OFF", e);
        }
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
    /** True when the phone is on silent, where this app must not flash at all. */
    private static boolean isRingerSilent(Context context) {
        AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return false;
        try {
            return am.getRingerMode() == AudioManager.RINGER_MODE_SILENT;
        } catch (Exception e) {
            Log.w(TAG, "Could not read the ringer mode", e);
            return false;
        }
    }

    /**
     * Called when the ringer mode changes. Switching to silent cancels everything and sends a
     * single OFF in case our LED is still lit.
     */
    public static void onRingerModeChanged(Context context) {
        Context app = context.getApplicationContext();
        if (!isRingerSilent(app)) return;
        Log.d(TAG, "Ringer switched to silent; cancelling the flash");
        stopAndTurnOff(app);
    }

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
