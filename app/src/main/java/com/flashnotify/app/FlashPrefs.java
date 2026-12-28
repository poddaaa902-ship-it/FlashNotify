package com.flashnotify.app;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Persists user preferences and lightweight notification activity stats.
 */
public final class FlashPrefs {
    private static final String PREFS_NAME = "flash_notify_prefs";

    public static final String KEY_ENABLED = "enabled";
    public static final String KEY_BLINK_COUNT = "blink_count";
    public static final String KEY_BLINK_DURATION_MS = "blink_duration_ms";
    public static final String KEY_COOLDOWN_MS = "cooldown_ms";
    public static final String KEY_IGNORE_ONGOING = "ignore_ongoing";
    public static final String KEY_SCREEN_OFF_ONLY = "screen_off_only";
    public static final String KEY_RESPECT_DND = "respect_dnd";
    public static final String KEY_CALL_FLASH_ENABLED = "call_flash_enabled";
    public static final String KEY_TOTAL_FLASHES = "total_flashes";
    public static final String KEY_LAST_APP = "last_app";
    public static final String KEY_LAST_TIME = "last_time";
    public static final String KEY_LAST_UPDATE_CHECK_MS = "last_update_check_ms";
    public static final String KEY_TORCH_ON_MARK_MS = "torch_on_mark_ms";
    public static final String KEY_OFF_CONFIRM_SECONDS = "off_confirm_seconds";

    public static final int DEFAULT_BLINK_COUNT = 2;
    public static final int DEFAULT_BLINK_DURATION_MS = 110;
    public static final int DEFAULT_COOLDOWN_MS = 1000;
    /**
     * How many seconds after the last notification the app sends its unconditional final OFF
     * and keeps confirming the flash is really off. The old fixed value was 3 seconds; the
     * default is one second less, and the user can pick anything from 1 to 10.
     */
    public static final int DEFAULT_OFF_CONFIRM_SECONDS = 2;
    public static final int MIN_OFF_CONFIRM_SECONDS = 1;
    public static final int MAX_OFF_CONFIRM_SECONDS = 10;

    private FlashPrefs() {}

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    public static boolean isEnabled(Context context) {
        return prefs(context).getBoolean(KEY_ENABLED, true);
    }

    public static void setEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply();
    }

    public static int getBlinkCount(Context context) {
        return clamp(prefs(context).getInt(KEY_BLINK_COUNT, DEFAULT_BLINK_COUNT), 1, 5);
    }

    public static void setBlinkCount(Context context, int count) {
        prefs(context).edit().putInt(KEY_BLINK_COUNT, clamp(count, 1, 5)).apply();
    }

    public static int getBlinkDurationMs(Context context) {
        return clamp(prefs(context).getInt(KEY_BLINK_DURATION_MS, DEFAULT_BLINK_DURATION_MS), 30, 300);
    }

    public static void setBlinkDurationMs(Context context, int durationMs) {
        prefs(context).edit().putInt(KEY_BLINK_DURATION_MS, clamp(durationMs, 30, 300)).apply();
    }

    public static int getCooldownMs(Context context) {
        return clamp(prefs(context).getInt(KEY_COOLDOWN_MS, DEFAULT_COOLDOWN_MS), 500, 5000);
    }

    public static void setCooldownMs(Context context, int cooldownMs) {
        prefs(context).edit().putInt(KEY_COOLDOWN_MS, clamp(cooldownMs, 500, 5000)).apply();
    }

    public static int getOffConfirmSeconds(Context context) {
        return clamp(
                prefs(context).getInt(KEY_OFF_CONFIRM_SECONDS, DEFAULT_OFF_CONFIRM_SECONDS),
                MIN_OFF_CONFIRM_SECONDS,
                MAX_OFF_CONFIRM_SECONDS
        );
    }

    public static void setOffConfirmSeconds(Context context, int seconds) {
        prefs(context).edit()
                .putInt(
                        KEY_OFF_CONFIRM_SECONDS,
                        clamp(seconds, MIN_OFF_CONFIRM_SECONDS, MAX_OFF_CONFIRM_SECONDS)
                )
                .apply();
    }

    /** Delay before the unconditional final OFF that confirms the flash is off. */
    public static long getOffConfirmDelayMs(Context context) {
        return getOffConfirmSeconds(context) * 1000L;
    }

    public static boolean shouldIgnoreOngoing(Context context) {
        return prefs(context).getBoolean(KEY_IGNORE_ONGOING, true);
    }

    public static void setIgnoreOngoing(Context context, boolean ignore) {
        prefs(context).edit().putBoolean(KEY_IGNORE_ONGOING, ignore).apply();
    }

    public static boolean isScreenOffOnly(Context context) {
        return prefs(context).getBoolean(KEY_SCREEN_OFF_ONLY, false);
    }

    public static void setScreenOffOnly(Context context, boolean screenOffOnly) {
        prefs(context).edit().putBoolean(KEY_SCREEN_OFF_ONLY, screenOffOnly).apply();
    }

    public static boolean shouldRespectDnd(Context context) {
        return prefs(context).getBoolean(KEY_RESPECT_DND, false);
    }

    public static void setRespectDnd(Context context, boolean respectDnd) {
        prefs(context).edit().putBoolean(KEY_RESPECT_DND, respectDnd).apply();
    }

    public static boolean isCallFlashEnabled(Context context) {
        return prefs(context).getBoolean(KEY_CALL_FLASH_ENABLED, true);
    }

    public static void setCallFlashEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_CALL_FLASH_ENABLED, enabled).apply();
    }

    public static void recordFlash(Context context, String appLabel, String formattedTime) {
        SharedPreferences sp = prefs(context);
        int total = sp.getInt(KEY_TOTAL_FLASHES, 0) + 1;
        sp.edit()
                .putInt(KEY_TOTAL_FLASHES, total)
                .putString(KEY_LAST_APP, appLabel)
                .putString(KEY_LAST_TIME, formattedTime)
                .apply();
    }

    public static int getTotalFlashes(Context context) {
        return prefs(context).getInt(KEY_TOTAL_FLASHES, 0);
    }

    public static String getLastApp(Context context) {
        return prefs(context).getString(KEY_LAST_APP, null);
    }

    public static String getLastTime(Context context) {
        return prefs(context).getString(KEY_LAST_TIME, null);
    }

    public static long getLastUpdateCheckMs(Context context) {
        return prefs(context).getLong(KEY_LAST_UPDATE_CHECK_MS, 0L);
    }

    public static void setLastUpdateCheckMs(Context context, long timeMs) {
        prefs(context).edit().putLong(KEY_LAST_UPDATE_CHECK_MS, timeMs).apply();
    }

    /**
     * Wall-clock time this app switched the LED on and has not yet seen it confirmed off.
     * A mark left behind by a process that died mid-blink is how the next start knows to
     * turn the torch off again.
     */
    public static long getTorchOnMarkMs(Context context) {
        return prefs(context).getLong(KEY_TORCH_ON_MARK_MS, 0L);
    }

    public static void setTorchOnMarkMs(Context context, long wallClockMs) {
        prefs(context).edit().putLong(KEY_TORCH_ON_MARK_MS, wallClockMs).apply();
    }

    public static void clearTorchOnMark(Context context) {
        prefs(context).edit().remove(KEY_TORCH_ON_MARK_MS).apply();
    }

    public static void registerListener(
            Context context,
            SharedPreferences.OnSharedPreferenceChangeListener listener
    ) {
        prefs(context).registerOnSharedPreferenceChangeListener(listener);
    }

    public static void unregisterListener(
            Context context,
            SharedPreferences.OnSharedPreferenceChangeListener listener
    ) {
        prefs(context).unregisterOnSharedPreferenceChangeListener(listener);
    }
}
