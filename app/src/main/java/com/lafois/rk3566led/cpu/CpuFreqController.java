package com.lafois.rk3566led.cpu;

import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.TimeUnit;

/**
 * Raises the CPU's minimum frequency (cpufreq {@code scaling_min_freq}).
 *
 * <p>The RK3566 boots with a 408 MHz floor, which makes the tablet sluggish. The setting
 * lives in sysfs and is not persisted across reboots, so the app re-applies it on start.</p>
 *
 * <p>The node is {@code system:system 0660}, so a normal app cannot write it directly. These
 * tablets ship a setuid-root {@code /system/xbin/su} (AOSP style: {@code su 0 cmd...}) that
 * any uid may run, with SELinux permissive, so we apply it through {@code su} and then make
 * the node read-only so the power HAL cannot reset it (see {@link #applyAsRoot}).
 * Every call is blocking: run it off the main thread.</p>
 */
public final class CpuFreqController {

    private static final String TAG = "CpuFreq";

    /** Requested floor: 1.1 GHz, rounded up to the next frequency the SoC supports. */
    public static final int TARGET_MIN_KHZ = 1_100_000;

    private static final File CPUFREQ_DIR = new File("/sys/devices/system/cpu/cpufreq");
    private static final String[] SU_PATHS = {"/system/xbin/su", "/system/bin/su", "/sbin/su"};

    private CpuFreqController() {
    }

    /** Apply {@link #TARGET_MIN_KHZ} to every cpufreq policy. Returns true if all are set. */
    public static synchronized boolean ensureMinFrequency() {
        File[] policies = CPUFREQ_DIR.listFiles(
                f -> f.isDirectory() && f.getName().startsWith("policy"));
        if (policies == null || policies.length == 0) {
            Log.w(TAG, "No cpufreq policies found");
            return false;
        }
        boolean ok = true;
        for (File policy : policies) {
            ok &= ensurePolicy(policy);
        }
        return ok;
    }

    private static boolean ensurePolicy(File policy) {
        File minFile = new File(policy, "scaling_min_freq");
        int target = resolveTarget(policy);
        if (target <= 0) {
            Log.w(TAG, policy.getName() + ": cannot determine target frequency");
            return false;
        }
        // Once applied the node is 0444, so a normal read works; before that it is
        // 0660 system:system and unreadable (-1), which also triggers a (re)apply.
        int current = readInt(minFile);
        if (current == target && !minFile.canWrite()) {
            return true; // applied and locked
        }

        String result = applyAsRoot(minFile, target);
        if (Integer.toString(target).equals(result)) {
            Log.i(TAG, policy.getName() + ": scaling_min_freq " + current + " -> "
                    + target + " kHz (locked read-only)");
            return true;
        }
        Log.e(TAG, policy.getName() + ": failed to set scaling_min_freq to " + target
                + " (read back: " + result + ")");
        return false;
    }

    /**
     * Lowest available frequency >= {@link #TARGET_MIN_KHZ}, never above the policy's max.
     * Falls back to the raw target if the SoC doesn't list its frequencies.
     */
    private static int resolveTarget(File policy) {
        int max = readInt(new File(policy, "scaling_max_freq")); // -1 if unreadable
        String avail = readLine(new File(policy, "scaling_available_frequencies"));
        int best = -1;
        if (avail != null) {
            for (String tok : avail.trim().split("\\s+")) {
                try {
                    int f = Integer.parseInt(tok);
                    if (f >= TARGET_MIN_KHZ && (best < 0 || f < best)) best = f;
                } catch (NumberFormatException ignored) {
                }
            }
        }
        if (best < 0) best = TARGET_MIN_KHZ;
        if (max > 0 && best > max) best = max;
        return best;
    }

    /**
     * Write the floor and make the node read-only, as root.
     *
     * <p>The Rockchip power HAL ({@code vendor.power-aidl-rockchip}, running as
     * {@code system}) boosts on every interaction / app launch and then writes the lowest
     * available frequency (408 MHz) back into {@code scaling_min_freq}, wiping our value
     * within a second. Making the node 0444 stops it (it just logs "Permission denied");
     * the governor still scales up to max under load. Permissions reset on reboot, when
     * we re-apply.</p>
     *
     * @return the value read back after applying, or null on failure
     */
    private static String applyAsRoot(File file, int khz) {
        String su = findSu();
        if (su == null) {
            Log.e(TAG, "No su binary found; cannot write " + file);
            return null;
        }
        // Path and value are ours (sysfs path, integer): no quoting concerns.
        String f = file.getAbsolutePath();
        String cmd = "chmod 0664 " + f + " && echo " + khz + " > " + f
                + "; chmod 0444 " + f + "; cat " + f;
        Process p = null;
        try {
            p = new ProcessBuilder(su, "0", "sh", "-c", cmd).redirectErrorStream(true).start();
            String output = drain(p.getInputStream()).trim();
            if (!p.waitFor(5, TimeUnit.SECONDS)) {
                Log.e(TAG, "su timed out");
                return null;
            }
            if (p.exitValue() != 0) {
                Log.e(TAG, "su exited " + p.exitValue() + ": " + output);
            }
            return output;
        } catch (IOException e) {
            Log.e(TAG, "su failed", e);
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            if (p != null) p.destroy();
        }
    }

    private static String findSu() {
        for (String path : SU_PATHS) {
            if (new File(path).canExecute()) return path;
        }
        return null;
    }

    private static int readInt(File file) {
        String s = readLine(file);
        if (s == null) return -1;
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static String readLine(File file) {
        try (BufferedReader r = new BufferedReader(new FileReader(file))) {
            return r.readLine();
        } catch (IOException e) {
            return null;
        }
    }

    private static String drain(InputStream in) throws IOException {
        // InputStream.readAllBytes() is API 33+; the tablet runs API 30.
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[512];
        int n;
        while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
        return out.toString("UTF-8");
    }
}
