package com.hyper.podsrx.hook;

/** State shared by the A2DP host, app, and native controls. */
public final class BluetoothAudioWire {
    public static final String HOST = "com.android.bluetooth";
    public static final String READY = SpatialWire.APP + ".BLUETOOTH_AUDIO_READY";
    public static final String CHANGED = SpatialWire.APP + ".BLUETOOTH_AUDIO_CHANGED";
    public static final String QUERY = "codec";
    public static final String FIXED_PREFERENCE = "dolby_fixed";
    public static final String VENDOR_SPOOF_PREFERENCE = "vendor_id_spoof";
    public static final String LEGACY_SPATIAL_CLEARED = "spatial_migrated";
    public static final String SET_FIXED = SpatialWire.ACTION + ".SET_FIXED";

    private BluetoothAudioWire() {}
}
