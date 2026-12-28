package com.flashnotify.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.util.Locale;

public class MainActivity extends Activity {

    private static final int REQ_PHONE_STATE = 101;
    private static final int REQ_CAMERA = 102;

    private Switch switchMaster;
    private TextView tvMasterStatus;
    private Button btnTestFlash;
    private TextView btnForceOff;

    private ImageView ivNotifStatus;
    private TextView tvNotifStatus;
    private Button btnGrantNotif;
    private TextView tvRestrictedHint;

    private ImageView ivBatteryStatus;
    private TextView tvBatteryStatus;
    private Button btnExemptBattery;
    private Button btnOemHelp;

    private ImageView ivPhoneStatus;
    private TextView tvPhoneStatus;
    private Button btnGrantPhone;

    private SeekBar seekBlinkCount;
    private TextView tvBlinkCountVal;
    private SeekBar seekBlinkSpeed;
    private TextView tvBlinkSpeedVal;
    private SeekBar seekCooldown;
    private TextView tvCooldownVal;
    private SeekBar seekOffConfirm;
    private TextView tvOffConfirmVal;

    private Switch switchCallFlash;
    private Switch switchIgnoreOngoing;
    private Switch switchScreenOffOnly;
    private Switch switchRespectDnd;

    private TextView tvStats;
    private TextView tvLastNotif;

    private TextView tvAppVersion;
    private TextView tvUpdateStatus;
    private Button btnCheckUpdates;

    private final SharedPreferences.OnSharedPreferenceChangeListener prefsListener =
            (sp, key) -> {
                if (FlashPrefs.KEY_TOTAL_FLASHES.equals(key)
                        || FlashPrefs.KEY_LAST_APP.equals(key)
                        || FlashPrefs.KEY_LAST_TIME.equals(key)) {
                    runOnUiThread(this::refreshStats);
                }
            };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        ScrollView rootScroll = findViewById(R.id.rootScroll);
        rootScroll.setOnApplyWindowInsetsListener((v, insets) -> {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Insets bars = insets.getInsets(WindowInsets.Type.systemBars());
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            } else {
                v.setPadding(
                        insets.getSystemWindowInsetLeft(),
                        insets.getSystemWindowInsetTop(),
                        insets.getSystemWindowInsetRight(),
                        insets.getSystemWindowInsetBottom()
                );
            }
            return insets;
        });

        bindViews();
        FlashController.init(getApplicationContext());
        // Keeps the process out of the frozen bucket so the listener fires while the screen is off.
        KeepAliveService.start(this);
        bindInitialState();
        bindListeners();
        requestCameraPermissionOnce();
        maybeShowBackgroundHelp();
        AppUpdater.checkForUpdates(this, false, msg -> tvUpdateStatus.setText(msg));
    }

    /**
     * Optional: lets the controller fall back to the legacy camera API when the camera2 torch
     * call is accepted but the LED stays lit. Everything keeps working if it is denied.
     */
    private void requestCameraPermissionOnce() {
        try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return;
            if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                return;
            }
            if (getPreferences(MODE_PRIVATE).getBoolean("camera_perm_asked", false)) return;
            getPreferences(MODE_PRIVATE).edit().putBoolean("camera_perm_asked", true).apply();
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
        } catch (Exception ignored) {
            // never block the UI for an optional permission
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshPermissionStatuses();
        refreshStats();
        FlashPrefs.registerListener(this, prefsListener);
        if (isNotificationAccessGranted()) {
            FlashNotificationService.requestRebindIfPossible(this);
        }
        AppUpdater.maybeResumePendingInstall(this);
    }

    @Override
    protected void onPause() {
        FlashPrefs.unregisterListener(this, prefsListener);
        super.onPause();
    }

    private void bindViews() {
        switchMaster = findViewById(R.id.switchMaster);
        tvMasterStatus = findViewById(R.id.tvMasterStatus);
        btnTestFlash = findViewById(R.id.btnTestFlash);
        btnForceOff = findViewById(R.id.btnForceOff);

        ivNotifStatus = findViewById(R.id.ivNotifStatus);
        tvNotifStatus = findViewById(R.id.tvNotifStatus);
        btnGrantNotif = findViewById(R.id.btnGrantNotif);
        tvRestrictedHint = findViewById(R.id.tvRestrictedHint);

        ivBatteryStatus = findViewById(R.id.ivBatteryStatus);
        tvBatteryStatus = findViewById(R.id.tvBatteryStatus);
        btnExemptBattery = findViewById(R.id.btnExemptBattery);
        btnOemHelp = findViewById(R.id.btnOemHelp);

        ivPhoneStatus = findViewById(R.id.ivPhoneStatus);
        tvPhoneStatus = findViewById(R.id.tvPhoneStatus);
        btnGrantPhone = findViewById(R.id.btnGrantPhone);

        seekBlinkCount = findViewById(R.id.seekBlinkCount);
        tvBlinkCountVal = findViewById(R.id.tvBlinkCountVal);
        seekBlinkSpeed = findViewById(R.id.seekBlinkSpeed);
        tvBlinkSpeedVal = findViewById(R.id.tvBlinkSpeedVal);
        seekCooldown = findViewById(R.id.seekCooldown);
        tvCooldownVal = findViewById(R.id.tvCooldownVal);
        seekOffConfirm = findViewById(R.id.seekOffConfirm);
        tvOffConfirmVal = findViewById(R.id.tvOffConfirmVal);

        switchCallFlash = findViewById(R.id.switchCallFlash);
        switchIgnoreOngoing = findViewById(R.id.switchIgnoreOngoing);
        switchScreenOffOnly = findViewById(R.id.switchScreenOffOnly);
        switchRespectDnd = findViewById(R.id.switchRespectDnd);

        tvStats = findViewById(R.id.tvStats);
        tvLastNotif = findViewById(R.id.tvLastNotif);

        tvAppVersion = findViewById(R.id.tvAppVersion);
        tvUpdateStatus = findViewById(R.id.tvUpdateStatus);
        btnCheckUpdates = findViewById(R.id.btnCheckUpdates);
    }

    private void bindInitialState() {
        tvAppVersion.setText("الإصدار الحالي: v" + AppUpdater.getCurrentVersionName(this));

        boolean enabled = FlashPrefs.isEnabled(this);
        switchMaster.setChecked(enabled);
        updateMasterStatusText(enabled);

        int count = FlashPrefs.getBlinkCount(this);
        seekBlinkCount.setProgress(count - 1);
        updateBlinkCountLabels(count);

        int speed = FlashPrefs.getBlinkDurationMs(this);
        seekBlinkSpeed.setProgress((speed - 30) / 10);
        updateBlinkSpeedLabel(speed);

        int cooldown = FlashPrefs.getCooldownMs(this);
        seekCooldown.setProgress((cooldown - 500) / 500);
        updateCooldownLabel(cooldown);

        int offConfirm = FlashPrefs.getOffConfirmSeconds(this);
        seekOffConfirm.setProgress(offConfirm - FlashPrefs.MIN_OFF_CONFIRM_SECONDS);
        updateOffConfirmLabel(offConfirm);

        switchCallFlash.setChecked(FlashPrefs.isCallFlashEnabled(this));
        switchIgnoreOngoing.setChecked(FlashPrefs.shouldIgnoreOngoing(this));
        switchScreenOffOnly.setChecked(FlashPrefs.isScreenOffOnly(this));
        switchRespectDnd.setChecked(FlashPrefs.shouldRespectDnd(this));
    }

    private void bindListeners() {
        switchMaster.setOnCheckedChangeListener((buttonView, isChecked) -> {
            FlashPrefs.setEnabled(this, isChecked);
            updateMasterStatusText(isChecked);
            if (!isChecked) {
                FlashController.stopAndTurnOff(getApplicationContext());
            }
        });

        btnTestFlash.setOnClickListener(v -> {
            FlashController.BlinkResult result = FlashController.triggerBlink(
                    getApplicationContext(),
                    FlashPrefs.getBlinkCount(this),
                    FlashPrefs.getBlinkDurationMs(this),
                    false
            );
            switch (result) {
                case STARTED:
                    Toast.makeText(this, R.string.toast_test_done, Toast.LENGTH_SHORT).show();
                    break;
                case SKIPPED_NO_FLASH:
                    Toast.makeText(this, R.string.toast_no_flash, Toast.LENGTH_SHORT).show();
                    break;
                case SKIPPED_USER_TORCH_ON:
                    Toast.makeText(this, R.string.toast_torch_busy, Toast.LENGTH_SHORT).show();
                    break;
                case SKIPPED_SILENT:
                    Toast.makeText(this, R.string.toast_silent_mode, Toast.LENGTH_SHORT).show();
                    break;
            }
        });

        btnForceOff.setOnClickListener(v -> {
            FlashController.forceOffNow(getApplicationContext());
            Toast.makeText(this, R.string.toast_forced_off, Toast.LENGTH_SHORT).show();
        });

        btnGrantNotif.setOnClickListener(v -> openNotificationAccessSettings());
        btnExemptBattery.setOnClickListener(v -> requestBatteryExemption());
        btnOemHelp.setOnClickListener(v -> showOemHelp());
        btnGrantPhone.setOnClickListener(v -> requestPhonePermission());
        btnCheckUpdates.setOnClickListener(v ->
                AppUpdater.checkForUpdates(this, true, msg -> tvUpdateStatus.setText(msg))
        );

        seekBlinkCount.setOnSeekBarChangeListener(new SimpleSeekListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                int count = progress + 1;
                updateBlinkCountLabels(count);
                if (fromUser) {
                    FlashPrefs.setBlinkCount(MainActivity.this, count);
                }
            }
        });

        seekBlinkSpeed.setOnSeekBarChangeListener(new SimpleSeekListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                int ms = 30 + (progress * 10);
                updateBlinkSpeedLabel(ms);
                if (fromUser) {
                    FlashPrefs.setBlinkDurationMs(MainActivity.this, ms);
                }
            }
        });

        seekCooldown.setOnSeekBarChangeListener(new SimpleSeekListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                int ms = 500 + (progress * 500);
                updateCooldownLabel(ms);
                if (fromUser) {
                    FlashPrefs.setCooldownMs(MainActivity.this, ms);
                }
            }
        });

        seekOffConfirm.setOnSeekBarChangeListener(new SimpleSeekListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                int seconds = FlashPrefs.MIN_OFF_CONFIRM_SECONDS + progress;
                updateOffConfirmLabel(seconds);
                if (fromUser) {
                    FlashPrefs.setOffConfirmSeconds(MainActivity.this, seconds);
                    FlashController.onOffConfirmDelayChanged(getApplicationContext());
                }
            }
        });

        switchCallFlash.setOnCheckedChangeListener((btn, checked) -> {
            FlashPrefs.setCallFlashEnabled(this, checked);
            if (!checked) {
                FlashController.stopRingingAndTurnOff(getApplicationContext());
            }
        });
        switchIgnoreOngoing.setOnCheckedChangeListener(
                (btn, checked) -> FlashPrefs.setIgnoreOngoing(this, checked)
        );
        switchScreenOffOnly.setOnCheckedChangeListener(
                (btn, checked) -> FlashPrefs.setScreenOffOnly(this, checked)
        );
        switchRespectDnd.setOnCheckedChangeListener(
                (btn, checked) -> FlashPrefs.setRespectDnd(this, checked)
        );
    }

    private void updateMasterStatusText(boolean enabled) {
        if (enabled) {
            tvMasterStatus.setText(R.string.master_status_on);
            tvMasterStatus.setTextColor(getColor(R.color.amber_bright));
        } else {
            tvMasterStatus.setText(R.string.master_status_off);
            tvMasterStatus.setTextColor(getColor(R.color.text_muted));
        }
    }

    private void updateBlinkCountLabels(int count) {
        String label;
        if (count == 1) {
            label = "رعشة واحدة";
        } else if (count == 2) {
            label = "رعشتين";
        } else {
            label = count + " رعشات";
        }
        tvBlinkCountVal.setText(label);
        btnTestFlash.setText("تجربة الفلاش الآن (" + label + ")");
    }

    private void updateBlinkSpeedLabel(int ms) {
        tvBlinkSpeedVal.setText(ms + " مللي ثانية");
    }

    private void updateCooldownLabel(int ms) {
        double seconds = ms / 1000.0;
        String text = (seconds % 1.0 == 0.0)
                ? ((int) seconds) + " ثانية"
                : String.format(Locale.US, "%.1f ثانية", seconds);
        tvCooldownVal.setText(text);
    }

    private void updateOffConfirmLabel(int seconds) {
        String text;
        if (seconds == 1) {
            text = "ثانية واحدة";
        } else if (seconds == 2) {
            text = "ثانيتين";
        } else {
            text = seconds + " ثواني";
        }
        tvOffConfirmVal.setText(text);
    }

    /**
     * One-time explanation of why the app has to be exempt from battery optimisation: without it
     * the system freezes the process with the screen off and the flash arrives late or not at all.
     */
    private void maybeShowBackgroundHelp() {
        try {
            if (isIgnoringBatteryOptimizations()) return;
            if (getPreferences(MODE_PRIVATE).getBoolean("bg_help_shown", false)) return;
            getPreferences(MODE_PRIVATE).edit().putBoolean("bg_help_shown", true).apply();
        } catch (Exception ignored) {
            return;
        }
        try {
            new AlertDialog.Builder(this)
                    .setTitle(R.string.bg_help_title)
                    .setMessage(R.string.bg_help_body)
                    .setPositiveButton(R.string.bg_help_exempt, (d, w) -> requestBatteryExemption())
                    .setNeutralButton(R.string.bg_help_oem, (d, w) -> showOemHelp())
                    .setNegativeButton(R.string.bg_help_ok, null)
                    .show();
        } catch (Exception ignored) {
            // never block the screen for a dialog
        }
    }

    private void showOemHelp() {
        try {
            new AlertDialog.Builder(this)
                    .setTitle(R.string.oem_help_title)
                    .setMessage(R.string.oem_help_body)
                    .setPositiveButton(R.string.oem_help_open, (d, w) -> openOemAutostart())
                    .setNegativeButton(R.string.oem_help_close, null)
                    .show();
        } catch (Exception ignored) {
            // ignore
        }
    }

    /**
     * OEM autostart screens are not part of the public API, so try the known ones in order and
     * fall back to the app's own settings page.
     */
    private void openOemAutostart() {
        String[][] candidates = {
                {"com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"},
                {"com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"},
                {"com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity"},
                {"com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"},
                {"com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"},
                {"com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"},
                {"com.transsion.phonemaster", "com.cyin.himgr.autostart.AutoStartActivity"},
                {"com.samsung.android.lool", "com.samsung.android.sm.ui.battery.BatteryActivity"}
        };
        for (String[] candidate : candidates) {
            try {
                Intent intent = new Intent();
                intent.setClassName(candidate[0], candidate[1]);
                startActivity(intent);
                return;
            } catch (Exception ignored) {
                // not this one
            }
        }
        try {
            Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            intent.setData(Uri.parse("package:" + getPackageName()));
            startActivity(intent);
        } catch (Exception ignored) {
            try {
                startActivity(new Intent(Settings.ACTION_SETTINGS));
            } catch (Exception ignored2) {
                // give up quietly
            }
        }
    }

    private void refreshPermissionStatuses() {
        boolean notifOk = isNotificationAccessGranted();
        if (notifOk) {
            ivNotifStatus.setImageResource(R.drawable.ic_check_circle);
            tvNotifStatus.setText(R.string.perm_notif_ok);
            tvNotifStatus.setTextColor(getColor(R.color.status_ok));
            btnGrantNotif.setText(R.string.btn_open_settings);
            tvRestrictedHint.setVisibility(View.GONE);
        } else {
            ivNotifStatus.setImageResource(R.drawable.ic_warning);
            tvNotifStatus.setText(R.string.perm_notif_missing);
            tvNotifStatus.setTextColor(getColor(R.color.status_warn));
            btnGrantNotif.setText(R.string.btn_grant_notif);
            tvRestrictedHint.setVisibility(
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU ? View.VISIBLE : View.GONE
            );
        }

        boolean batteryOk = isIgnoringBatteryOptimizations();
        if (batteryOk) {
            ivBatteryStatus.setImageResource(R.drawable.ic_check_circle);
            tvBatteryStatus.setText(R.string.perm_battery_ok);
            tvBatteryStatus.setTextColor(getColor(R.color.status_ok));
            btnExemptBattery.setText(R.string.btn_open_settings);
        } else {
            ivBatteryStatus.setImageResource(R.drawable.ic_warning);
            tvBatteryStatus.setText(R.string.perm_battery_missing);
            tvBatteryStatus.setTextColor(getColor(R.color.text_secondary));
            btnExemptBattery.setText(R.string.btn_exempt_battery);
        }

        boolean phoneOk = isPhonePermissionGranted();
        if (phoneOk) {
            ivPhoneStatus.setImageResource(R.drawable.ic_check_circle);
            tvPhoneStatus.setText(R.string.perm_phone_ok);
            tvPhoneStatus.setTextColor(getColor(R.color.status_ok));
            btnGrantPhone.setText(R.string.btn_open_settings);
        } else {
            ivPhoneStatus.setImageResource(R.drawable.ic_warning);
            tvPhoneStatus.setText(R.string.perm_phone_missing);
            tvPhoneStatus.setTextColor(getColor(R.color.status_warn));
            btnGrantPhone.setText(R.string.btn_grant_notif);
        }
    }

    private boolean isPhonePermissionGranted() {
        return checkSelfPermission(Manifest.permission.READ_PHONE_STATE)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void requestPhonePermission() {
        if (isPhonePermissionGranted()) {
            try {
                Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                intent.setData(Uri.parse("package:" + getPackageName()));
                startActivity(intent);
            } catch (Exception ignored) {
                startActivity(new Intent(Settings.ACTION_SETTINGS));
            }
            return;
        }
        requestPermissions(new String[]{Manifest.permission.READ_PHONE_STATE}, REQ_PHONE_STATE);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PHONE_STATE) {
            boolean granted = grantResults.length > 0
                    && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            Toast.makeText(
                    this,
                    granted ? R.string.toast_phone_granted : R.string.toast_phone_denied,
                    Toast.LENGTH_SHORT
            ).show();
            refreshPermissionStatuses();
        }
    }

    private void refreshStats() {
        int total = FlashPrefs.getTotalFlashes(this);
        String lastApp = FlashPrefs.getLastApp(this);
        String lastTime = FlashPrefs.getLastTime(this);

        tvStats.setText("إجمالي ومضات الإشعارات: " + total);
        if (lastApp != null && lastTime != null) {
            tvLastNotif.setText("آخر إشعار: " + lastApp + " • الساعة " + lastTime);
        } else {
            tvLastNotif.setText("آخر إشعار: لم يصل إشعار بعد");
        }
    }

    private boolean isNotificationAccessGranted() {
        String enabled = Settings.Secure.getString(
                getContentResolver(),
                "enabled_notification_listeners"
        );
        if (enabled == null || enabled.isEmpty()) return false;
        ComponentName myComponent = new ComponentName(this, FlashNotificationService.class);
        for (String item : enabled.split(":")) {
            if (myComponent.equals(ComponentName.unflattenFromString(item))) {
                return true;
            }
        }
        return false;
    }

    private void openNotificationAccessSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS));
        } catch (Exception ignored) {
            startActivity(new Intent(Settings.ACTION_SETTINGS));
        }
    }

    private boolean isIgnoringBatteryOptimizations() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true;
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        return pm == null || pm.isIgnoringBatteryOptimizations(getPackageName());
    }

    @SuppressLint("BatteryLife")
    private void requestBatteryExemption() {
        if (isIgnoringBatteryOptimizations()) {
            try {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Exception ignored) {
                Toast.makeText(this, R.string.toast_battery_ok, Toast.LENGTH_SHORT).show();
            }
            return;
        }
        try {
            Intent intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            intent.setData(Uri.parse("package:" + getPackageName()));
            startActivity(intent);
        } catch (Exception ignored) {
            try {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Exception ignored2) {
                Toast.makeText(this, R.string.toast_battery_ok, Toast.LENGTH_SHORT).show();
            }
        }
    }

    private abstract static class SimpleSeekListener implements SeekBar.OnSeekBarChangeListener {
        @Override
        public void onStartTrackingTouch(SeekBar seekBar) {}

        @Override
        public void onStopTrackingTouch(SeekBar seekBar) {}
    }
}
