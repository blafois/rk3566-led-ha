package com.lafois.rk3566led.led;

import android.util.Log;

import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Hardware abstraction for the tablet's RGB LED.
 *
 * <p>On this device (RK3566) the LED is driven by writing a command string to the
 * write-only sysfs node {@link #LED_PATH}. The command has the form
 * {@code "w 0X66RRGGBB"} where {@code RR}, {@code GG} and {@code BB} are the two-digit
 * hex values (00-ff) of the red, green and blue channels.</p>
 *
 * <p>The node is write-only, so we never read it back. All values are 0-255.
 * The class is stateless and thread-safe; the MQTT service may call it from its
 * network thread.</p>
 */
public final class LedController {

    private static final String TAG = "LedController";

    /** Write-only sysfs node that controls the LED. */
    private static final String LED_PATH =
            "/sys/devices/platform/led_con_h/zigbee_reset";

    private LedController() {
        // static utility
    }

    /**
     * Set the RGB LED to the given color.
     *
     * @param r red component, 0-255
     * @param g green component, 0-255
     * @param b blue component, 0-255
     */
    public static synchronized void setLedColor(int r, int g, int b) {
        r = clamp(r);
        g = clamp(g);
        b = clamp(b);

        // Format: "w 0X66RRGGBB" with RR/GG/BB as two-digit uppercase hex.
        String command = String.format(Locale.US, "w 0X66%02X%02X%02X", r, g, b);

        try (FileOutputStream fos = new FileOutputStream(LED_PATH)) {
            fos.write(command.getBytes(StandardCharsets.US_ASCII));
            fos.flush();
            Log.i(TAG, "setLedColor(" + r + ", " + g + ", " + b + ") -> " + command);
        } catch (IOException e) {
            Log.e(TAG, "LED write failed (" + command + ")", e);
        }
    }

    /** Convenience: turn the LED off (black). */
    public static void off() {
        setLedColor(0, 0, 0);
    }

    private static int clamp(int v) {
        if (v < 0) return 0;
        if (v > 255) return 255;
        return v;
    }
}
