package com.lafois.rk3566led.mqtt;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.localbroadcastmanager.content.LocalBroadcastManager;

import com.lafois.rk3566led.R;
import com.lafois.rk3566led.led.LedController;
import com.lafois.rk3566led.settings.Settings;
import com.lafois.rk3566led.ui.MainActivity;
import com.hivemq.client.mqtt.MqttClient;
import com.hivemq.client.mqtt.MqttClientState;
import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.hivemq.client.mqtt.mqtt3.Mqtt3AsyncClient;
import com.hivemq.client.mqtt.mqtt3.message.connect.connack.Mqtt3ConnAck;

import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * Long-running foreground service that bridges Home Assistant MQTT to the device LED.
 *
 * <p>On connect it publishes an MQTT-discovery config so HA auto-creates a JSON-schema
 * RGB light, subscribes to the command topic, and applies received colors via
 * {@link LedController}. State and availability are published back so HA stays in sync.
 * HiveMQ's automatic reconnect keeps the connection alive indefinitely.</p>
 */
public class MqttService extends Service {

    private static final String TAG = "MqttService";

    private static final String CHANNEL_ID = "haled_service";
    private static final int NOTIFICATION_ID = 1;

    public static final String ACTION_START = "com.lafois.rk3566led.START";
    public static final String ACTION_STOP = "com.lafois.rk3566led.STOP";

    /** Broadcast sent on connection-state change so the UI can update. */
    public static final String ACTION_STATUS = "com.lafois.rk3566led.STATUS";
    public static final String EXTRA_STATUS = "status";

    private Settings settings;
    private Mqtt3AsyncClient client;

    // Current light state (mirrors what we last told HA / the LED).
    private boolean on = false;
    private int brightness = 255;   // 0-255
    private int r = 255, g = 255, b = 255;

    @Override
    public void onCreate() {
        super.onCreate();
        settings = new Settings(this);
        createNotificationChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : ACTION_START;

        if (ACTION_STOP.equals(action)) {
            shutdown("Stopped");
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }

        startForeground(NOTIFICATION_ID, buildNotification("Starting…"));
        connect();
        // START_STICKY: the OS recreates the service if it is killed.
        return START_STICKY;
    }

    // ---- MQTT ------------------------------------------------------------

    private void connect() {
        if (!settings.isConfigured()) {
            updateStatus("Not configured");
            return;
        }
        if (client != null && client.getState() != MqttClientState.DISCONNECTED) {
            return; // already connecting/connected
        }

        final String clientId = settings.getDeviceId() + "_" + UUID.randomUUID().toString().substring(0, 6);

        var base = MqttClient.builder()
                .identifier(clientId)
                .serverHost(settings.getHost())
                .serverPort(settings.getPort())
                .automaticReconnectWithDefaultConfig();   // reconnect forever

        if (settings.isTls()) {
            base.sslWithDefaultConfig();
        }

        client = base.useMqttVersion3()
                .addConnectedListener(ctx -> Log.i(TAG, "MQTT connected"))
                .addDisconnectedListener(ctx -> {
                    Log.w(TAG, "MQTT disconnected: " + ctx.getCause());
                    updateStatus("Reconnecting…");
                })
                .buildAsync();

        updateStatus("Connecting…");

        client.connectWith()
                .keepAlive(30)
                .cleanSession(true)
                .simpleAuth()
                    .username(settings.getUser())
                    .password(settings.getPassword().getBytes(StandardCharsets.UTF_8))
                    .applySimpleAuth()
                .willPublish()
                    .topic(settings.availabilityTopic())
                    .payload("offline".getBytes(StandardCharsets.UTF_8))
                    .qos(MqttQos.AT_LEAST_ONCE)
                    .retain(true)
                    .applyWillPublish()
                .send()
                .whenComplete((Mqtt3ConnAck ack, Throwable err) -> {
                    if (err != null) {
                        Log.e(TAG, "Connect failed", err);
                        updateStatus("Connect failed: " + err.getMessage());
                    } else {
                        onConnected();
                    }
                });
    }

    private void onConnected() {
        updateStatus("Connected");
        publishDiscovery();
        publishAvailability(true);
        subscribeCommands();
        publishState();   // initial state
    }

    private void subscribeCommands() {
        client.subscribeWith()
                .topicFilter(settings.commandTopic())
                .qos(MqttQos.AT_LEAST_ONCE)
                .callback(publish -> {
                    String payload = new String(
                            publish.getPayloadAsBytes(), StandardCharsets.UTF_8);
                    handleCommand(payload);
                })
                .send()
                .whenComplete((subAck, err) -> {
                    if (err != null) Log.e(TAG, "Subscribe failed", err);
                    else Log.i(TAG, "Subscribed to " + settings.commandTopic());
                });
    }

    /** Handle a JSON-schema light command from HA. */
    private void handleCommand(String payload) {
        Log.d(TAG, "CMD: " + payload);
        try {
            JSONObject json = new JSONObject(payload);

            if (json.has("state")) {
                on = "ON".equalsIgnoreCase(json.getString("state"));
            }
            if (json.has("brightness")) {
                brightness = clamp(json.getInt("brightness"));
            }
            if (json.has("color")) {
                JSONObject c = json.getJSONObject("color");
                if (c.has("r")) r = clamp(c.getInt("r"));
                if (c.has("g")) g = clamp(c.getInt("g"));
                if (c.has("b")) b = clamp(c.getInt("b"));
            }

            applyToLed();
            publishState();
        } catch (JSONException e) {
            Log.e(TAG, "Bad command payload: " + payload, e);
        }
    }

    /** Scale RGB by brightness and on/off, then drive the hardware. */
    private void applyToLed() {
        if (on) {
            int scaledR = r * brightness / 255;
            int scaledG = g * brightness / 255;
            int scaledB = b * brightness / 255;
            LedController.setLedColor(scaledR, scaledG, scaledB);
        } else {
            LedController.off();
        }
    }

    private void publishState() {
        if (client == null) return;
        try {
            JSONObject state = new JSONObject();
            state.put("state", on ? "ON" : "OFF");
            state.put("brightness", brightness);
            JSONObject color = new JSONObject();
            color.put("r", r);
            color.put("g", g);
            color.put("b", b);
            state.put("color", color);
            state.put("color_mode", "rgb");

            client.publishWith()
                    .topic(settings.stateTopic())
                    .payload(state.toString().getBytes(StandardCharsets.UTF_8))
                    .qos(MqttQos.AT_LEAST_ONCE)
                    .retain(true)
                    .send();
        } catch (JSONException e) {
            Log.e(TAG, "publishState", e);
        }
    }

    private void publishAvailability(boolean online) {
        if (client == null) return;
        client.publishWith()
                .topic(settings.availabilityTopic())
                .payload((online ? "online" : "offline").getBytes(StandardCharsets.UTF_8))
                .qos(MqttQos.AT_LEAST_ONCE)
                .retain(true)
                .send();
    }

    /** Publish Home Assistant MQTT-discovery config for a JSON-schema RGB light. */
    private void publishDiscovery() {
        try {
            JSONObject device = new JSONObject();
            device.put("identifiers", settings.getDeviceId());
            device.put("name", settings.getDeviceName());
            device.put("manufacturer", "HaLed");
            device.put("model", "Tablet RGB LED");

            JSONObject cfg = new JSONObject();
            cfg.put("schema", "json");
            cfg.put("name", settings.getDeviceName());
            cfg.put("unique_id", settings.getDeviceId());
            cfg.put("command_topic", settings.commandTopic());
            cfg.put("state_topic", settings.stateTopic());
            cfg.put("availability_topic", settings.availabilityTopic());
            cfg.put("payload_available", "online");
            cfg.put("payload_not_available", "offline");
            cfg.put("brightness", true);
            cfg.put("supported_color_modes", new org.json.JSONArray().put("rgb"));
            cfg.put("device", device);

            client.publishWith()
                    .topic(settings.discoveryTopic())
                    .payload(cfg.toString().getBytes(StandardCharsets.UTF_8))
                    .qos(MqttQos.AT_LEAST_ONCE)
                    .retain(true)
                    .send();
            Log.i(TAG, "Published discovery to " + settings.discoveryTopic());
        } catch (JSONException e) {
            Log.e(TAG, "publishDiscovery", e);
        }
    }

    private void shutdown(String status) {
        updateStatus(status);
        if (client != null) {
            try {
                publishAvailability(false);
                client.disconnect();
            } catch (Exception e) {
                Log.w(TAG, "disconnect", e);
            }
            client = null;
        }
    }

    // ---- Notification / status ------------------------------------------

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "HA LED Service", NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("Keeps the MQTT connection to Home Assistant alive");
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(channel);
        }
    }

    private Notification buildNotification(String text) {
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(
                this, 0, open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        return new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("HA LED")
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_stat_led)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }

    private void updateStatus(String status) {
        Log.i(TAG, "status=" + status);
        // Update the ongoing notification.
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) nm.notify(NOTIFICATION_ID, buildNotification(status));
        // Notify the UI if it is listening.
        Intent i = new Intent(ACTION_STATUS);
        i.putExtra(EXTRA_STATUS, status);
        LocalBroadcastManager.getInstance(this).sendBroadcast(i);
    }

    private static int clamp(int v) {
        return v < 0 ? 0 : Math.min(v, 255);
    }

    @Override
    public void onDestroy() {
        shutdown("Stopped");
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ---- Static helpers --------------------------------------------------

    public static void start(Context ctx) {
        Intent i = new Intent(ctx, MqttService.class);
        i.setAction(ACTION_START);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ctx.startForegroundService(i);
        } else {
            ctx.startService(i);
        }
    }

    public static void stop(Context ctx) {
        Intent i = new Intent(ctx, MqttService.class);
        i.setAction(ACTION_STOP);
        ctx.startService(i);
    }
}
