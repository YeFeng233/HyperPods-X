package com.hyper.podsrx.hook;

/** Small versioned Binder protocol shared by the app and the scoped Bluetooth host. */
public final class SpatialWire {
    private SpatialWire() {}
    public static final String APP="com.hyper.podsrx";
    public static final String ACTION=APP+".SPATIAL_BRIDGE";
    public static final String PERMISSION=APP+".permission.SPATIAL";
    public static final String DESCRIPTOR=APP+".Spatial.v2";
    public static final int QUERY=1, FIXED=2, START=3, POSE=4, STOP=5, AUDIO_ROUTE=6, AUDIO_GATE=7, PLAYBACK_QUERY=8, VOLUME=9;

    public static final int GATE_ALLOW = 0;
    public static final int GATE_BLOCK_YIELDED = 1;
    public static final int GATE_BLOCK_STEALTH_CONTROL = 2;

    public static final int MODE_UNKNOWN = -1;
    public static final int MODE_OFF = 0;
    public static final int MODE_FIXED = 1;
    public static final int MODE_HEAD_TRACKING = 2;
}
