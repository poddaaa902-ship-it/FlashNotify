package com.flashnotify.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Re-requests binding of the notification listener after reboot or app update.
 */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (Intent.ACTION_BOOT_COMPLETED.equals(action)
                || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            // A foreground service is allowed to start from BOOT_COMPLETED, and this is the only
            // moment where the process is guaranteed to be started before the first notification.
            KeepAliveService.start(context);
            FlashNotificationService.requestRebindIfPossible(context);
        }
    }
}
