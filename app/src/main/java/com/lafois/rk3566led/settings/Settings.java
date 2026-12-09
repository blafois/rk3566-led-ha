package com.lafois.rk3566led.settings;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.UUID;

/**
 * Persisted configuration, backed by {@link SharedPreferences}.
 * Holds the MQTT broker connection details and the topics used to expose the light
 * to Home Assistant.
 */
public class Settings {

    private static final String PREFS = "haled_settings";

    private static final String KEY_HOST = "host";
    private static final String KEY_PORT = "port";
    private static final String KEY_TLS = "tls";
    private static final String KEY_USER = "user";
    private static final String KEY_PASS = "pass";
    private static final String KEY_BASE_TOPIC = "base_topic";
    private static final String KEY_DEVICE_ID = "device_id";
    private static final String KEY_DEVICE_NAME = "device_name";
    private static final String KEY_DISCOVERY_PREFIX = "discovery_prefix";
    private static final String KEY_ENABLED = "enabled";

    private final SharedPreferences prefs;

    public Settings(Context context) {
        this.prefs = context.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        // Generate a stable device id on first run so HA gets a unique entity.
        if (!prefs.contains(KEY_DEVICE_ID)) {
            prefs.edit()
                    .putString(KEY_DEVICE_ID, "tablet_led_" + UUID.randomUUID().toString().substring(0, 8))
                    .apply();
        }
    }

    // ---- Broker ----------------------------------------------------------

    public String getHost() {
        return prefs.getString(KEY_HOST, "");
    }

    public int getPort() {
        return prefs.getInt(KEY_PORT, 1883);
    }

    public boolean isTls() {
        return prefs.getBoolean(KEY_TLS, false);
    }

    public String getUser() {
        return prefs.getString(KEY_USER, "");
    }

    public String getPassword() {
        return prefs.getString(KEY_PASS, "");
    }

    // ---- Topics / identity ----------------------------------------------

    /** Base topic for state/command, e.g. "haled/tablet". */
    public String getBaseTopic() {
        return prefs.getString(KEY_BASE_TOPIC, "haled/tablet");
    }

    public String getDeviceId() {
        return prefs.getString(KEY_DEVICE_ID, "tablet_led");
    }

    public String getDeviceName() {
        return prefs.getString(KEY_DEVICE_NAME, "Tablet LED");
    }

    /** Home Assistant MQTT discovery prefix (default "homeassistant"). */
    public String getDiscoveryPrefix() {
        return prefs.getString(KEY_DISCOVERY_PREFIX, "homeassistant");
    }

    // ---- Service state ---------------------------------------------------

    /** Whether the user wants the service running (used by boot receiver). */
    public boolean isEnabled() {
        return prefs.getBoolean(KEY_ENABLED, false);
    }

    public void setEnabled(boolean enabled) {
        prefs.edit().putBoolean(KEY_ENABLED, enabled).apply();
    }

    /** True once a host has been configured. */
    public boolean isConfigured() {
        return !getHost().trim().isEmpty();
    }

    // ---- Last light state ------------------------------------------------
    // The LED can only be changed by this app, so the last state we applied is the
    // truth. Persisting it lets a restarted service report (and restore) it.

    private static final String KEY_LIGHT_ON = "light_on";
    private static final String KEY_LIGHT_BRIGHTNESS = "light_brightness";
    private static final String KEY_LIGHT_RGB = "light_rgb";

    public boolean isLightOn() {
        return prefs.getBoolean(KEY_LIGHT_ON, false);
    }

    public int getLightBrightness() {
        return prefs.getInt(KEY_LIGHT_BRIGHTNESS, 255);
    }

    /** Packed 0xRRGGBB. */
    public int getLightRgb() {
        return prefs.getInt(KEY_LIGHT_RGB, 0xFFFFFF);
    }

    public void saveLightState(boolean on, int brightness, int r, int g, int b) {
        prefs.edit()
                .putBoolean(KEY_LIGHT_ON, on)
                .putInt(KEY_LIGHT_BRIGHTNESS, brightness)
                .putInt(KEY_LIGHT_RGB, (r << 16) | (g << 8) | b)
                .apply();
    }

    // ---- Derived topics --------------------------------------------------

    public String commandTopic() {
        return getBaseTopic() + "/set";
    }

    public String stateTopic() {
        return getBaseTopic() + "/state";
    }

    public String availabilityTopic() {
        return getBaseTopic() + "/availability";
    }

    /** HA discovery config topic for this light. */
    public String discoveryTopic() {
        return getDiscoveryPrefix() + "/light/" + getDeviceId() + "/config";
    }

    // ---- Persist ---------------------------------------------------------

    public void save(String host, int port, boolean tls, String user, String pass,
                     String baseTopic, String deviceName, String discoveryPrefix) {
        prefs.edit()
                .putString(KEY_HOST, host.trim())
                .putInt(KEY_PORT, port)
                .putBoolean(KEY_TLS, tls)
                .putString(KEY_USER, user)
                .putString(KEY_PASS, pass)
                .putString(KEY_BASE_TOPIC, baseTopic.trim())
                .putString(KEY_DEVICE_NAME, deviceName.trim())
                .putString(KEY_DISCOVERY_PREFIX, discoveryPrefix.trim())
                .apply();
    }
}
