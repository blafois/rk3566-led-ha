# HA LED

An Android app that connects to a Home Assistant MQTT broker and exposes the tablet's
RGB LED as a controllable light. It runs as a persistent **foreground service**, auto-restarts
on boot, and reconnects to the broker indefinitely.

Target: **Android 11 (API 30)** minimum.

## Device specificity

⚠️ **This app is specific to a particular device.** It targets the cheap **RK3566-based
Android tablets** widely sold on AliExpress / Alibaba that ship with an **integrated RGB LED
strip**. The LED is driven through a device-specific sysfs node
(`/sys/devices/platform/led_con_h/zigbee_reset`) using a proprietary command format — see
[LED hardware logic](#led-hardware-logic) below.

If your tablet is a different model, the MQTT / Home Assistant plumbing will still work, but
you will need to adapt the sysfs path and command format in
[`LedController.java`](app/src/main/java/com/lafois/rk3566led/led/LedController.java) to match
your hardware.

## Features

- Simple configuration screen (broker host/port/TLS, username, password, topics, friendly name).
- Settings persisted in `SharedPreferences` (`haled_settings`); saving while the service runs
  applies the new settings immediately.
- Foreground service (`START_STICKY`) keeps the MQTT connection alive forever. Reconnection is
  handled by the app: a fresh client on every attempt, exponential backoff (2 s → 60 s), and an
  immediate retry when the network comes back.
- Restarts automatically after device reboot (`BootReceiver`), if the service was enabled.
- **Home Assistant MQTT Discovery**: the light auto-registers in HA — no YAML needed. Discovery,
  availability and state are re-published on every reconnect and whenever HA restarts
  (HA birth message on `homeassistant/status`).
- JSON-schema light supporting **on/off, brightness, and RGB color**.
- **CPU frequency floor raised to 1.1 GHz** (stock: 408 MHz) at boot and whenever the app or
  service starts — see [CPU frequency floor](#cpu-frequency-floor).
- **Last light state is persisted**: after an app restart or reboot the LED is restored and HA
  is told the real state, so they never drift apart.

See [CONTEXT.md](CONTEXT.md) for design notes and on-device debugging.

## LED hardware logic

The LED driver lives in
[`LedController.java`](app/src/main/java/com/lafois/rk3566led/led/LedController.java).
It writes to the write-only sysfs node
`/sys/devices/platform/led_con_h/zigbee_reset`, using the command format
`w 0X66RRGGBB`, where `RR`, `GG`, `BB` are the two-digit hex values (00-ff) of the
red, green and blue channels:

```java
String command = String.format(Locale.US, "w 0X66%02X%02X%02X", r, g, b);
try (FileOutputStream fos = new FileOutputStream(LED_PATH)) {
    fos.write(command.getBytes(StandardCharsets.US_ASCII));
    fos.flush();
} catch (IOException e) {
    Log.e(TAG, "LED write failed", e);
}
```

The service scales RGB by brightness and calls `off()` (i.e. `setLedColor(0,0,0)`)
when the light is turned off.

> **Permissions:** the sysfs node must be writable by the app's UID. On a stock device
> this typically requires the app to run as a system/privileged app or for the node's
> ownership/permissions to be relaxed at boot (e.g. via an init script or `chmod`/`chown`).

## CPU frequency floor

The tablet boots with a 408 MHz minimum CPU frequency, which makes it sluggish, and the value
in sysfs is not persisted across reboots. The app raises `scaling_min_freq` of every cpufreq
policy to the lowest supported frequency ≥ 1.1 GHz (1104 MHz on the RK3566) — at boot (even if
the MQTT service is disabled), when the app opens, when the service starts, and re-checks it
every 5 minutes.

Implementation: [`CpuFreqController.java`](app/src/main/java/com/lafois/rk3566led/cpu/CpuFreqController.java).

- The node is `system:system 0660`, so the app writes it through the tablet's setuid-root
  `/system/xbin/su` (AOSP syntax `su 0 sh -c …`; SELinux is permissive on these tablets).
- The Rockchip power HAL (`vendor.power-aidl-rockchip`) resets the floor to 408 MHz after every
  touch/app-launch boost, so after writing, the app makes the node **read-only (0444)**. The HAL
  then logs harmless `PowerAIDL: Error opening …scaling_min_freq: Permission denied` lines and
  no longer applies its interaction boost; the governor still scales up to 1.8 GHz under load.
- Permissions and value reset on reboot; the app re-applies them at boot.

To change the floor, edit `CpuFreqController.TARGET_MIN_KHZ`.

## Build

Requires JDK 17 and the Android SDK (platform 36, build-tools 36+).

```sh
export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
./gradlew :app:assembleDebug
```

Output: `app/build/outputs/apk/debug/app-debug.apk`

Install on a connected device:

```sh
~/Library/Android/sdk/platform-tools/adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## Usage

1. Open the app, fill in the broker host/IP, port, credentials, and (optionally) the
   base topic and friendly name. Tap **Save settings**.
2. Tap **Start service**. Grant the notification permission when asked (Android 13+).
3. The light appears in Home Assistant automatically (Settings → Devices & Services → MQTT).

## MQTT topics

Derived from the base topic (default `haled/tablet`):

| Purpose       | Topic                       | Retained |
|---------------|-----------------------------|----------|
| Command (HA→) | `haled/tablet/set`          | no       |
| State (→HA)   | `haled/tablet/state`        | yes      |
| Availability  | `haled/tablet/availability` | yes      |
| Discovery     | `homeassistant/light/<device_id>/config` | yes |
| HA status (subscribed) | `homeassistant/status` | — |

`homeassistant` is the configurable discovery prefix. Availability is `online` / `offline`;
`offline` is also the MQTT Last Will, so the broker publishes it if the tablet drops off.
The app subscribes to its own availability topic and corrects a stale `offline` left behind
by an earlier session.

Command/state payloads use HA's JSON light schema:

```json
{ "state": "ON", "brightness": 200, "color": { "r": 255, "g": 80, "b": 0 } }
```

## Notes / battery

Android aggressively kills background apps. For 24/7 reliability on this tablet:

- Disable battery optimization for the app (Settings → Apps → HA LED → Battery → Unrestricted).
- Keep the tablet on its charger; some OEMs only allow persistent services while charging.

While running, the service holds a partial wake lock and a Wi-Fi lock so MQTT keep-alives
(every 30 s) go out on time. That suits a mains-powered wall tablet but would drain a battery.

The foreground notification is required by Android and cannot be removed while the service runs.
```
