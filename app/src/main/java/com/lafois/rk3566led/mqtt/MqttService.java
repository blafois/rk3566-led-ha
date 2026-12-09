package com.lafois.rk3566led.mqtt;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.localbroadcastmanager.content.LocalBroadcastManager;

import com.lafois.rk3566led.R;
import com.lafois.rk3566led.cpu.CpuFreqController;
import com.lafois.rk3566led.led.LedController;
import com.lafois.rk3566led.settings.Settings;
import com.lafois.rk3566led.ui.MainActivity;
import com.hivemq.client.mqtt.MqttClient;
import com.hivemq.client.mqtt.MqttGlobalPublishFilter;
import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.hivemq.client.mqtt.mqtt3.Mqtt3AsyncClient;
import com.hivemq.client.mqtt.mqtt3.message.publish.Mqtt3Publish;

import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Long-running foreground service that bridges Home Assistant MQTT to the device LED.
 *
 * <p>On every (re)connect it publishes an MQTT-discovery config so HA auto-creates a
 * JSON-schema RGB light, marks itself online, subscribes to the command topic and
 * publishes its state.</p>
 *
 * <p>Reconnection is handled here rather than by HiveMQ's automatic reconnect: every
 * attempt builds a brand-new client (fresh client id, fresh session), with exponential
 * backoff, and is kicked immediately when the network comes back. All state changes run
 * on a single worker thread; callbacks from a superseded client are ignored via a
 * generation counter.</p>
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

    private static final long BACKOFF_INITIAL_MS = 2_000;
    private static final long BACKOFF_MAX_MS = 60_000;
    /** How often to verify the CPU frequency floor is still applied. */
    private static final long CPU_CHECK_INTERVAL_MS = 5 * 60_000;

    private Settings settings;

    // ---- Worker-thread state (only touched on `worker`) -------------------
    private HandlerThread workerThread;
    private Handler worker;
    private Mqtt3AsyncClient client;
    /** Incremented whenever the current client is replaced; stale callbacks are dropped. */
    private int generation = 0;
    private boolean running = false;
    private boolean connecting = false;
    private boolean connected = false;
    private boolean reconnectPending = false;
    private long backoffMs = BACKOFF_INITIAL_MS;
    private String activeConfig;

    // Current light state (mirrors what we last told HA / the LED).
    private boolean on = false;
    private int brightness = 255;   // 0-255
    private int r = 255, g = 255, b = 255;

    private ConnectivityManager.NetworkCallback networkCallback;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;

    /** Re-apply the CPU floor periodically in case something else lowered it. */
    private final Runnable cpuFreqCheck = new Runnable() {
        @Override
        public void run() {
            CpuFreqController.ensureMinFrequency();
            worker.postDelayed(this, CPU_CHECK_INTERVAL_MS);
        }
    };

    private final Runnable reconnectRunnable = () -> {
        reconnectPending = false;
        if (running) connectNow();
    };

    @Override
    public void onCreate() {
        super.onCreate();
        settings = new Settings(this);
        createNotificationChannel();
        workerThread = new HandlerThread("mqtt-worker");
        workerThread.start();
        worker = new Handler(workerThread.getLooper());
        worker.post(this::restoreLightState);
        worker.post(cpuFreqCheck);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : ACTION_START;

        if (ACTION_STOP.equals(action)) {
            worker.post(() -> shutdown("Stopped"));
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }

        startForeground(NOTIFICATION_ID, buildNotification("Starting…"));
        acquireLocks();
        registerNetworkCallback();
        worker.post(this::start);
        // START_STICKY: the OS recreates the service if it is killed.
        return START_STICKY;
    }

    // ---- Connection lifecycle (worker thread) ----------------------------

    /** (Re)start unless already healthy with the same configuration. */
    private void start() {
        if (!settings.isConfigured()) {
            updateStatus("Not configured");
            return;
        }
        String cfg = configFingerprint();
        if (running && cfg.equals(activeConfig) && (connected || connecting)) {
            return; // healthy, nothing to do
        }
        if (connected) publishAvailability(false); // config changed: leave cleanly
        running = true;
        activeConfig = cfg;
        backoffMs = BACKOFF_INITIAL_MS;
        connectNow();
    }

    /** Drop any existing client and connect with a brand-new one. */
    private void connectNow() {
        cancelReconnect();
        discardClient();

        final int gen = ++generation;
        final String clientId = settings.getDeviceId() + "_"
                + UUID.randomUUID().toString().substring(0, 6);

        var builder = MqttClient.builder()
                .identifier(clientId)
                .serverHost(settings.getHost())
                .serverPort(settings.getPort());
        if (settings.isTls()) {
            builder.sslWithDefaultConfig();
        }

        // No automaticReconnect(): we rebuild the client ourselves on every failure.
        Mqtt3AsyncClient c = builder.useMqttVersion3()
                .addDisconnectedListener(ctx ->
                        worker.post(() -> onConnectionLost(gen, ctx.getCause())))
                .buildAsync();
        // Register the message handler before connecting so nothing is missed.
        c.publishes(MqttGlobalPublishFilter.SUBSCRIBED,
                publish -> worker.post(() -> onMessage(gen, publish)));
        client = c;
        connecting = true;
        connected = false;
        updateStatus("Connecting…");

        c.connectWith()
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
                .whenComplete((ack, err) -> worker.post(() -> {
                    if (gen != generation) {
                        // Superseded while connecting: don't leave a zombie session open.
                        if (err == null) c.disconnect();
                        return;
                    }
                    if (err != null) onConnectionLost(gen, err);
                    else onConnected(gen);
                }));
    }

    private void onConnected(int gen) {
        if (gen != generation || !running) return;
        connecting = false;
        connected = true;
        backoffMs = BACKOFF_INITIAL_MS;
        Log.i(TAG, "MQTT connected");
        updateStatus("Connected");

        subscribe(settings.commandTopic());
        subscribe(haStatusTopic());            // HA birth message → re-announce
        subscribe(settings.availabilityTopic()); // self-heal a stale "offline" will
        publishDiscovery();
        publishAvailability(true);
        publishState();
    }

    /** Called for failed connect attempts and for drops of an established connection. */
    private void onConnectionLost(int gen, Throwable cause) {
        if (gen != generation || !running) return;
        if (!connecting && !connected) return; // already handled for this generation
        connecting = false;
        connected = false;
        Log.w(TAG, "MQTT connection lost: " + cause);
        scheduleReconnect();
    }

    private void scheduleReconnect() {
        if (reconnectPending) return;
        long jitter = ThreadLocalRandom.current().nextLong(backoffMs / 4 + 1);
        long delay = backoffMs + jitter;
        backoffMs = Math.min(backoffMs * 2, BACKOFF_MAX_MS);
        reconnectPending = true;
        worker.postDelayed(reconnectRunnable, delay);
        updateStatus("Disconnected – retrying in " + (delay / 1000) + "s");
    }

    private void cancelReconnect() {
        worker.removeCallbacks(reconnectRunnable);
        reconnectPending = false;
    }

    /** Network came back: retry right away instead of waiting out the backoff. */
    private void onNetworkAvailable() {
        if (!running || connected || connecting) return;
        Log.i(TAG, "Network available – reconnecting now");
        backoffMs = BACKOFF_INITIAL_MS;
        connectNow();
    }

    private void discardClient() {
        Mqtt3AsyncClient old = client;
        client = null;
        connecting = false;
        connected = false;
        if (old != null) {
            try {
                old.disconnect();
            } catch (Exception e) {
                Log.d(TAG, "discard disconnect", e);
            }
        }
    }

    private void shutdown(String status) {
        running = false;
        generation++; // ignore any further callbacks from the current client
        cancelReconnect();
        Mqtt3AsyncClient c = client;
        if (c != null && connected) {
            c.publishWith()
                    .topic(settings.availabilityTopic())
                    .payload("offline".getBytes(StandardCharsets.UTF_8))
                    .qos(MqttQos.AT_LEAST_ONCE)
                    .retain(true)
                    .send()
                    .whenComplete((res, err) -> c.disconnect());
            client = null;
            connected = false;
        } else {
            discardClient();
        }
        activeConfig = null;
        updateStatus(status);
    }

    // ---- Messages (worker thread) ----------------------------------------

    private void onMessage(int gen, Mqtt3Publish publish) {
        if (gen != generation || !connected) return;
        String topic = publish.getTopic().toString();
        String payload = new String(publish.getPayloadAsBytes(), StandardCharsets.UTF_8);

        if (topic.equals(settings.commandTopic())) {
            handleCommand(payload);
        } else if (topic.equals(haStatusTopic())) {
            if ("online".equals(payload)) {
                Log.i(TAG, "Home Assistant came online – re-announcing");
                publishDiscovery();
                publishAvailability(true);
                publishState();
            }
        } else if (topic.equals(settings.availabilityTopic())) {
            // A previous session's Last Will can land after we said "online".
            if ("offline".equals(payload)) {
                Log.i(TAG, "Stale 'offline' on availability topic – correcting");
                publishAvailability(true);
            }
        }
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
            settings.saveLightState(on, brightness, r, g, b);
            publishState();
        } catch (JSONException e) {
            Log.e(TAG, "Bad command payload: " + payload, e);
        }
    }

    /**
     * Reload the last applied state and drive the LED with it, so the in-memory state,
     * the hardware and what we report to HA agree after a process restart or reboot.
     */
    private void restoreLightState() {
        on = settings.isLightOn();
        brightness = settings.getLightBrightness();
        int rgb = settings.getLightRgb();
        r = (rgb >> 16) & 0xFF;
        g = (rgb >> 8) & 0xFF;
        b = rgb & 0xFF;
        Log.i(TAG, "Restored light state: on=" + on + " bri=" + brightness
                + String.format(" rgb=#%06X", rgb));
        applyToLed();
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

    // ---- Publishing helpers (worker thread) ------------------------------

    private void subscribe(String topic) {
        if (client == null) return;
        client.subscribeWith()
                .topicFilter(topic)
                .qos(MqttQos.AT_LEAST_ONCE)
                .send()
                .whenComplete((subAck, err) -> {
                    if (err != null) Log.e(TAG, "Subscribe failed: " + topic, err);
                    else Log.i(TAG, "Subscribed to " + topic);
                });
    }

    private void publish(String topic, String payload) {
        if (client == null) return;
        client.publishWith()
                .topic(topic)
                .payload(payload.getBytes(StandardCharsets.UTF_8))
                .qos(MqttQos.AT_LEAST_ONCE)
                .retain(true)
                .send()
                .whenComplete((res, err) -> {
                    if (err != null) Log.w(TAG, "Publish failed: " + topic + ": " + err);
                });
    }

    private void publishState() {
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
            publish(settings.stateTopic(), state.toString());
        } catch (JSONException e) {
            Log.e(TAG, "publishState", e);
        }
    }

    private void publishAvailability(boolean online) {
        publish(settings.availabilityTopic(), online ? "online" : "offline");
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

            publish(settings.discoveryTopic(), cfg.toString());
            Log.i(TAG, "Published discovery to " + settings.discoveryTopic());
        } catch (JSONException e) {
            Log.e(TAG, "publishDiscovery", e);
        }
    }

    private String haStatusTopic() {
        return settings.getDiscoveryPrefix() + "/status";
    }

    private String configFingerprint() {
        return settings.getHost() + '|' + settings.getPort() + '|' + settings.isTls() + '|'
                + settings.getUser() + '|' + settings.getPassword() + '|'
                + settings.getBaseTopic() + '|' + settings.getDeviceName() + '|'
                + settings.getDiscoveryPrefix();
    }

    // ---- Network / power -------------------------------------------------

    private void registerNetworkCallback() {
        if (networkCallback != null) return;
        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        if (cm == null) return;
        networkCallback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(@NonNull Network network) {
                worker.post(MqttService.this::onNetworkAvailable);
            }
        };
        try {
            cm.registerDefaultNetworkCallback(networkCallback);
        } catch (RuntimeException e) {
            Log.w(TAG, "registerDefaultNetworkCallback", e);
            networkCallback = null;
        }
    }

    private void unregisterNetworkCallback() {
        if (networkCallback == null) return;
        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        if (cm != null) {
            try {
                cm.unregisterNetworkCallback(networkCallback);
            } catch (RuntimeException ignored) {
            }
        }
        networkCallback = null;
    }

    /**
     * Keep the CPU and Wi-Fi radio awake so keep-alive pings go out on time. This is a
     * mains-powered wall tablet whose whole job is to hold this connection open.
     */
    @SuppressLint("WakelockTimeout")
    @SuppressWarnings("deprecation") // WIFI_MODE_FULL_HIGH_PERF: still honoured on API 30
    private void acquireLocks() {
        if (wakeLock == null) {
            PowerManager pm = getSystemService(PowerManager.class);
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "haled:mqtt");
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire();
            }
        }
        if (wifiLock == null) {
            WifiManager wm = getApplicationContext().getSystemService(WifiManager.class);
            if (wm != null) {
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "haled:mqtt");
                wifiLock.setReferenceCounted(false);
                wifiLock.acquire();
            }
        }
    }

    private void releaseLocks() {
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        wakeLock = null;
        wifiLock = null;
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
        unregisterNetworkCallback();
        worker.post(() -> shutdown("Stopped"));
        workerThread.quitSafely();
        releaseLocks();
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
