# CONTEXT.md

Background for anyone (human or AI agent) working on this repo. The [README](README.md) covers
features, build, usage and topics; this file records **how the code works, why it is built
this way, and how to debug it on the device**.

## What this is

A single-purpose Android app that exposes the RGB LED strip of a cheap RK3566 wall tablet
(AliExpress/Alibaba) to Home Assistant over MQTT. It is a **bridge, not a UI app**: a
foreground service holds an MQTT connection 24/7, the screen is just for configuration.

- Package / applicationId: `com.lafois.rk3566led`
- minSdk 30 (Android 11, what the tablet runs), targetSdk 34, Java 17
- MQTT library: HiveMQ MQTT Client 1.3.3, MQTT **3.1.1**
- Broker: Home Assistant's Mosquitto add-on (auth handled by HA)

## Code map

| File | Role |
|------|------|
| `mqtt/MqttService.java` | Everything that matters: connection lifecycle, reconnect, HA discovery, command handling, state reporting. |
| `led/LedController.java` | Writes `w 0X66RRGGBB` to the write-only sysfs node `/sys/devices/platform/led_con_h/zigbee_reset`. Stateless, synchronized. |
| `cpu/CpuFreqController.java` | Raises the CPU frequency floor to 1.1 GHz via `su` and locks the sysfs node read-only. |
| `settings/Settings.java` | `SharedPreferences` (`haled_settings`): broker config, topics, enabled flag, **and the last applied light state**. |
| `ui/MainActivity.java` | Config form + Start/Stop. Save restarts a running service so new settings apply. |
| `mqtt/BootReceiver.java` | Re-applies the CPU floor after every boot; starts the service if it was enabled. |

## Design decisions (and the bugs behind them)

### 1. We do our own reconnect — no `automaticReconnect()`
HiveMQ's automatic reconnect replays the *same* client/session forever. In the field the
broker started rejecting that client with `CONNACK NOT_AUTHORIZED` and kept doing so, while
brand-new connections with identical credentials, Last Will and source IP were accepted
(verified from both a laptop and the tablet itself). The old service never rebuilt its
client, and `connect()` returned early when state ≠ `DISCONNECTED`, so only killing the app
recovered it. Root cause on the broker side is unknown (likely the HA auth backend hiccuping
during an HA restart and the rejection sticking to that client).

Current behaviour (`connectNow()`):
- every attempt builds a **new client with a fresh client id** (`<device_id>_<random6>`);
- exponential backoff 2 s → 60 s with jitter;
- `ConnectivityManager` default-network callback triggers an immediate retry when the
  network returns;
- the disconnected listener *and* the connect future both report failure; handling is
  idempotent per generation.

### 2. The full "on connect" sequence runs on *every* connect
Subscribe (command, `<discovery_prefix>/status`, own availability topic) → publish discovery
→ publish `online` → publish state. Previously this ran only after the very first connect,
so after a reconnect the broker's retained Last Will `offline` stuck and HA showed the light
unavailable; and if the first connect failed (e.g. boot before Wi-Fi), commands were never
subscribed at all.

Related self-healing:
- **HA birth message**: on `homeassistant/status` = `online` (HA restarted) we re-publish
  discovery, availability and state.
- **Stale Last Will**: because each attempt uses a new client id, an old half-dead session
  can fire its `offline` will *after* we said `online`. We subscribe to our own availability
  topic and correct any `offline` we see while connected.

### 3. Threading: one worker thread + generation counter
All service state is touched only on the `mqtt-worker` `HandlerThread`. HiveMQ callbacks
(Netty threads) just `post()` to it. Each client gets a `generation`; callbacks from a
superseded client are dropped, and a client that finishes connecting after being replaced
is disconnected so it doesn't linger as a zombie session.

### 4. Light state is persisted; the app is the source of truth
The LED is write-only and only this app changes it, so the last state we applied *is* the
truth. It is saved to prefs on every command, restored in `onCreate()`, re-applied to the
LED (covers reboots, where the hardware may reset) and reported to HA on connect. Before
this, a process restart reported the in-memory default (`OFF`, white) while the LED was
still lit, desyncing HA.

### 5. Wake lock + Wi-Fi lock are held while running
Partial wake lock and `WIFI_MODE_FULL_HIGH_PERF` lock, so keep-alive pings (30 s) go out
on time. Acceptable because the tablet is mains-powered and this is its only job.

### 6. CPU floor: write via `su`, then lock the node read-only
`scaling_min_freq` is `system:system 0660`. These tablets ship a setuid-root
`/system/xbin/su` usable by any uid (AOSP syntax: `su 0 sh -c '…'` — `su -c` is **not**
supported) and SELinux is permissive, so the app writes through it.

A plain write does not stick: the Rockchip power HAL (`vendor.power-aidl-rockchip`, runs as
`system`) boosts to max on every touch / app launch and then writes the *lowest available*
frequency (408 MHz) back into `scaling_min_freq`, within ~1 s. Verified by watching the node
around `am start`. The fix is `chmod 0444` after writing: the HAL's writes fail
(`PowerAIDL: Error opening …: Permission denied` in logcat — expected noise), the floor holds,
and the interactive governor still reaches 1.8 GHz under load. Trade-off: the HAL's touch boost
is lost (the 1.1 GHz floor makes it mostly moot). Value and permissions reset on reboot, so
`BootReceiver` re-applies; the service also re-checks every 5 min.

Testing tip: `run-as com.lafois.rk3566led /system/xbin/su 0 sh -c '…'` runs as root from adb
(useful to reset the node: `chmod 0664 …; echo 408000 > …; chmod 0660 …`). Note `run-as`
results can differ from the real app process — confirm in logcat (`CpuFreq` tag).

## Debugging on the device

The tablet is reached over **wireless ADB**; the port changes whenever wireless debugging
restarts (check Developer options → Wireless debugging).

> ⚠️ **Do not run `adb root`** over wireless ADB. It restarts adbd, the wireless session
> does not come back, and someone has to re-enable it on the tablet. The build is
> `userdebug`, but nothing here needs root: `run-as com.lafois.rk3566led` works (debug APK).

Useful commands:

```sh
# App logs (tags: MqttService, LedController, BootReceiver, CpuFreq)
adb logcat -v time | grep -E "MqttService|LedController|CpuFreq"

# Service state
adb shell dumpsys activity services com.lafois.rk3566led

# Persisted config + light state (contains the broker password — don't paste it anywhere)
adb shell run-as com.lafois.rk3566led cat shared_prefs/haled_settings.xml

# Restart the app/service
adb shell am force-stop com.lafois.rk3566led
adb shell am start -n com.lafois.rk3566led/.ui.MainActivity
```

Healthy startup looks like:

```
Restored light state: on=true bri=255 rgb=#00FF22
status=Connecting…
MQTT connected
Subscribed to haled/tablet/set
Published discovery to homeassistant/light/<device_id>/config
...
```

Broker-side checks (from a machine with `mosquitto-clients`, same credentials as the app):

```sh
# What HA sees (retained availability + state)
mosquitto_sub -h <broker> -u <user> -P <pass> -v -t 'haled/tablet/#' -W 3

# Send a command as HA would
mosquitto_pub -h <broker> -u <user> -P <pass> -q 1 -t haled/tablet/set \
  -m '{"state":"ON","brightness":255,"color":{"r":0,"g":255,"b":34}}'
```

To tell "broker rejects credentials" apart from "app sends something wrong", a raw MQTT
CONNECT can be sent **from the tablet** with `nc` (available in `/system/bin`): build the
packet on the host, `adb push` it, `cat pkt | nc <broker> 1883 | od -An -tx1`. A reply of
`20 02 00 00` means accepted; `20 02 00 05` means not authorized.

Logcat's ring buffer on this device is small (minutes, not hours), so grab logs soon after
an incident.

## Known gaps / ideas

- Connection-drop recovery has been verified by reasoning and by restarts, not yet by a
  controlled broker outage (restart the Mosquitto add-on and watch for
  `retrying in Ns` → `Connected`).
- CPU floor at boot is implemented (`BootReceiver`) but not yet verified across a real reboot.
- API level: the tablet is API 30 — avoid newer JDK/Android APIs (e.g. `InputStream.readAllBytes()`
  is API 33 and crashed the app).
- No unit tests; the service logic is tightly coupled to Android + HiveMQ.
- sysfs write permission depends on device setup (see README); `LedController` only logs
  on failure.
