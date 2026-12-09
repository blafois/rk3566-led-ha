package com.lafois.rk3566led.mqtt;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import com.lafois.rk3566led.cpu.CpuFreqController;
import com.lafois.rk3566led.settings.Settings;

/**
 * Restarts the MQTT service after a reboot, but only if the user had it enabled.
 */
public class BootReceiver extends BroadcastReceiver {

    private static final String TAG = "BootReceiver";

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent != null ? intent.getAction() : null;
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !Intent.ACTION_LOCKED_BOOT_COMPLETED.equals(action)) {
            return;
        }
        // Always restore the CPU frequency floor after boot, even if MQTT is disabled.
        final PendingResult pending = goAsync();
        new Thread(() -> {
            try {
                CpuFreqController.ensureMinFrequency();
            } finally {
                pending.finish();
            }
        }, "cpufreq-boot").start();

        Settings settings = new Settings(context);
        if (settings.isEnabled() && settings.isConfigured()) {
            Log.i(TAG, "Boot completed — starting MQTT service");
            MqttService.start(context);
        }
    }
}
