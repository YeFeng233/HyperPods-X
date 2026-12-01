package com.hyper.podsrx.wire;

import android.os.Bundle;
import com.hyper.podsrx.protocol.Reading;
import java.util.Map;

/** Public ContentProvider contract for the headset managed by HyperPods-X. */
public final class DeviceBridgeWire {
    private DeviceBridgeWire() {}

    public static final String AUTHORITY = "com.hyper.podsrx.bridge";
    public static final String URI = "content://" + AUTHORITY;
    public static final int VERSION = 1;

    public static final String GET_STATE = "get_state";
    public static final String SET_NOISE_MODE = "set_noise_mode";

    public static final String API_VERSION = "api_version";
    public static final String STATUS = "status";
    public static final String DEVICE_BOUND = "device_bound";
    public static final String CONTROL_CONNECTED = "control_connected";
    public static final String BATTERIES = "batteries";
    public static final String LEFT = "left", RIGHT = "right", CASE = "case";
    public static final String LEVEL = "level", CHARGING = "charging", PRECISE = "precise";
    public static final String NOISE_MODE = "noise_mode";
    public static final String AVAILABLE_NOISE_MODES = "available_noise_modes";
    public static final String NOISE_BUSY = "noise_busy";

    public static final int UNKNOWN = 0, OFF = 1, NOISE_CANCELLATION = 2, TRANSPARENCY = 3, ADAPTIVE = 4;

    public static final String OK = "ok";
    public static final String DISABLED = "disabled";
    public static final String UNKNOWN_METHOD = "unknown_method";
    public static final String INVALID_MODE = "invalid_mode";
    public static final String DISCONNECTED = "disconnected";
    public static final String UNAVAILABLE = "unavailable";
    public static final String BUSY = "busy";
    public static final String ALREADY_SET = "already_set";
    public static final String QUEUED = "queued";

    public static Bundle result(String status) {
        Bundle reply = new Bundle();
        reply.putInt(API_VERSION, VERSION);
        reply.putString(STATUS, status);
        return reply;
    }

    public static Bundle snapshot(boolean bound, boolean connected, Map<Integer, Reading> readings,
        int noiseMode, int[] availableModes, boolean noiseBusy) {
        Bundle reply = result(OK);
        reply.putBoolean(DEVICE_BOUND, bound);
        reply.putBoolean(CONTROL_CONNECTED, connected);
        Bundle batteries = new Bundle();
        putBattery(batteries, LEFT, readings.get(4));
        putBattery(batteries, RIGHT, readings.get(2));
        putBattery(batteries, CASE, readings.get(8));
        reply.putBundle(BATTERIES, batteries);
        reply.putInt(NOISE_MODE, noiseMode);
        reply.putIntArray(AVAILABLE_NOISE_MODES, availableModes);
        reply.putBoolean(NOISE_BUSY, noiseBusy);
        return reply;
    }

    private static void putBattery(Bundle batteries, String component, Reading reading) {
        if (reading == null) return;
        Integer level = reading.getLevel();
        if (level == null || level < 0 || level > 100) return;
        Bundle battery = new Bundle();
        battery.putInt(LEVEL, level);
        battery.putBoolean(CHARGING, reading.getCharging());
        battery.putBoolean(PRECISE, reading.getPrecise());
        batteries.putBundle(component, battery);
    }
}
