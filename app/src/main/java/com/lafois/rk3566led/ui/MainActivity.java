package com.lafois.rk3566led.ui;

import android.Manifest;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.localbroadcastmanager.content.LocalBroadcastManager;

import com.lafois.rk3566led.cpu.CpuFreqController;
import com.lafois.rk3566led.databinding.ActivityMainBinding;
import com.lafois.rk3566led.mqtt.MqttService;
import com.lafois.rk3566led.settings.Settings;

/**
 * Configuration screen: edit broker/topic settings, persist them, and start/stop
 * the background MQTT service. Live connection status is shown via a local broadcast
 * from {@link MqttService}.
 */
public class MainActivity extends AppCompatActivity {

    private ActivityMainBinding b;
    private Settings settings;

    private final BroadcastReceiver statusReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String status = intent.getStringExtra(MqttService.EXTRA_STATUS);
            b.status.setText("Status: " + status);
        }
    };

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        b = ActivityMainBinding.inflate(getLayoutInflater());
        setContentView(b.getRoot());

        settings = new Settings(this);
        loadIntoFields();

        b.save.setOnClickListener(v -> save());
        b.start.setOnClickListener(v -> startService());
        b.stop.setOnClickListener(v -> {
            settings.setEnabled(false);
            MqttService.stop(this);
            b.status.setText("Status: stopped");
        });

        maybeRequestNotificationPermission();

        // Raise the CPU frequency floor (not persisted by the system across reboots).
        new Thread(CpuFreqController::ensureMinFrequency, "cpufreq").start();

        // Auto-connect on app launch: if the service was previously enabled by the
        // user and we have a broker configured, (re)start it. This also revives the
        // service if Android had killed it while the app was closed. An explicit
        // Stop clears the enabled flag, so we honour that and stay disconnected.
        if (settings.isConfigured() && settings.isEnabled()) {
            MqttService.start(this);
            b.status.setText("Status: starting…");
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        LocalBroadcastManager.getInstance(this)
                .registerReceiver(statusReceiver, new IntentFilter(MqttService.ACTION_STATUS));
    }

    @Override
    protected void onStop() {
        super.onStop();
        LocalBroadcastManager.getInstance(this).unregisterReceiver(statusReceiver);
    }

    private void loadIntoFields() {
        b.host.setText(settings.getHost());
        b.port.setText(String.valueOf(settings.getPort()));
        b.tls.setChecked(settings.isTls());
        b.user.setText(settings.getUser());
        b.pass.setText(settings.getPassword());
        b.deviceName.setText(settings.getDeviceName());
        b.baseTopic.setText(settings.getBaseTopic());
        b.discoveryPrefix.setText(settings.getDiscoveryPrefix());
        if (settings.isConfigured()) {
            b.status.setText("Status: " + (settings.isEnabled() ? "enabled" : "configured"));
        }
    }

    private void save() {
        String host = text(b.host.getText());
        if (host.isEmpty()) {
            Toast.makeText(this, "Broker host is required", Toast.LENGTH_SHORT).show();
            return;
        }
        int port = parsePort(text(b.port.getText()), b.tls.isChecked() ? 8883 : 1883);
        String baseTopic = text(b.baseTopic.getText());
        if (baseTopic.isEmpty()) baseTopic = "haled/tablet";
        String discovery = text(b.discoveryPrefix.getText());
        if (discovery.isEmpty()) discovery = "homeassistant";
        String name = text(b.deviceName.getText());
        if (name.isEmpty()) name = "Tablet LED";

        settings.save(
                host,
                port,
                b.tls.isChecked(),
                text(b.user.getText()),
                text(b.pass.getText()),
                baseTopic,
                name,
                discovery);

        Toast.makeText(this, "Settings saved", Toast.LENGTH_SHORT).show();
        loadIntoFields();
        // Apply new settings to a running service (it reconnects if anything changed).
        if (settings.isEnabled()) {
            MqttService.start(this);
        }
    }

    private void startService() {
        if (!settings.isConfigured()) {
            Toast.makeText(this, "Save broker settings first", Toast.LENGTH_SHORT).show();
            return;
        }
        settings.setEnabled(true);
        MqttService.start(this);
        b.status.setText("Status: starting…");
    }

    private void maybeRequestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(
                        this, new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
            }
        }
    }

    private static String text(@Nullable CharSequence cs) {
        return cs == null ? "" : cs.toString().trim();
    }

    private static int parsePort(String s, int def) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return def;
        }
    }
}
