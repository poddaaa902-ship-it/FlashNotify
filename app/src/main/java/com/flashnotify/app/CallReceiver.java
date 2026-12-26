package com.flashnotify.app;

import android.app.NotificationManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.telephony.TelephonyManager;
import android.util.Log;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Listens for incoming SIM calls (RINGING / OFFHOOK / IDLE).
 * Repeats the double-blink flash while the phone rings and stops immediately
 * when answered, declined, or ended.
 */
public class CallReceiver extends BroadcastReceiver {
    private static final String TAG = "CallReceiver";
    private static final SimpleDateFormat TIME_FORMAT =
            new SimpleDateFormat("hh:mm a", new Locale("ar"));

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        if (!TelephonyManager.ACTION_PHONE_STATE_CHANGED.equals(intent.getAction())) return;

        String state = intent.getStringExtra(TelephonyManager.EXTRA_STATE);
        if (state == null) return;

        Log.d(TAG, "Phone state changed: " + state);

        if (TelephonyManager.EXTRA_STATE_RINGING.equals(state)) {
            if (!FlashPrefs.isEnabled(context) || !FlashPrefs.isCallFlashEnabled(context)) {
                FlashController.stopRingingAndTurnOff(context);
                return;
            }

            if (FlashPrefs.shouldRespectDnd(context)) {
                NotificationManager nm =
                        (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null
                        && nm.getCurrentInterruptionFilter() != NotificationManager.INTERRUPTION_FILTER_ALL) {
                    return;
                }
            }

            String formattedTime;
            synchronized (TIME_FORMAT) {
                formattedTime = TIME_FORMAT.format(new Date());
            }
            FlashPrefs.recordFlash(context, "مكالمة واردة", formattedTime);
            FlashController.startRingingBlink(context);
        } else {
            // OFFHOOK, IDLE, or any unexpected state -> immediately stop and force flash OFF
            FlashController.stopRingingAndTurnOff(context);
        }
    }
}
