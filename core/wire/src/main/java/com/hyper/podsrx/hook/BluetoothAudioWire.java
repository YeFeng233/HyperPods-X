package com.hyper.podsrx.hook;

/** State shared by the A2DP host, app, and native controls. */
public final class BluetoothAudioWire {
    public static final String HOST = "com.android.bluetooth";
    public static final String READY = SpatialWire.APP + ".BLUETOOTH_AUDIO_READY";
    public static final String CHANGED = SpatialWire.APP + ".BLUETOOTH_AUDIO_CHANGED";
    public static final String PLAYBACK_CHANGED = SpatialWire.APP + ".BLUETOOTH_AUDIO_PLAYBACK";
    public static final String EXTRA_PLAYBACK_ACTIVE = "playbackActive";
    public static final String QUERY = "codec";
    public static final String FIXED_PREFERENCE = "dolby_fixed";
    public static final String VENDOR_SPOOF_PREFERENCE = "vendor_id_spoof";
    public static final String LEGACY_SPATIAL_CLEARED = "spatial_migrated";
    public static final String SET_FIXED = SpatialWire.ACTION + ".SET_FIXED";

    public static final int PLAYER_STATE_STARTED = 2;
    public static final int MUTED_BY_MASTER = 1 << 0;
    public static final int MUTED_BY_STREAM_VOLUME = 1 << 1;
    public static final int MUTED_BY_STREAM_MUTED = 1 << 2;
    public static final int MUTED_BY_OP_PLAY_AUDIO = 1 << 3;
    public static final int MUTED_BY_CLIENT_VOLUME = 1 << 4;
    public static final int MUTED_BY_VOLUME_SHAPER = 1 << 5;
    public static final int MUTED_BY_PORT_VOLUME = 1 << 6;
    public static final int MUTED_BY_OP_CONTROL_AUDIO = 1 << 7;
    private static final int DISQUALIFYING_MUTE_MASK =
        MUTED_BY_OP_PLAY_AUDIO | MUTED_BY_CLIENT_VOLUME | MUTED_BY_VOLUME_SHAPER | MUTED_BY_OP_CONTROL_AUDIO;

    /**
     * Returns true only for genuine media, game, voice communication, or assistant playback usages
     * that should trigger Smart Routing takeover. Excludes system UI/lock/click sonification
     * (USAGE_ASSISTANCE_SONIFICATION=13), notifications (5..10), alarms (4), and unknown (0).
     */
    public static boolean isTakeoverAudioUsage(int usage) {
        return usage == 1   // AudioAttributes.USAGE_MEDIA
            || usage == 2   // AudioAttributes.USAGE_VOICE_COMMUNICATION
            || usage == 3   // AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING
            || usage == 14  // AudioAttributes.USAGE_GAME
            || usage == 16; // AudioAttributes.USAGE_ASSISTANT
    }

    /** Returns true if a playback client UID belongs to system_server or SystemUI. */
    public static boolean isExcludedAudioClientUid(int uid, int systemUiUid) {
        if (uid < 0) return false;
        int appId = uid % 100_000;
        if (appId == 1000) return true; // Process.SYSTEM_UID
        return systemUiUid > 0 && appId == (systemUiUid % 100_000);
    }

    /**
     * Evaluates whether a playback configuration should trigger Smart Routing takeover.
     * Android 17 marks players muted by zero stream/port volume as {@code isActive() == false},
     * so started players muted only by output volume/mute still qualify unless silenced by client
     * volume, VolumeShaper, or AppOps.
     */
    public static boolean isTakeoverPlaybackActive(
            boolean active,
            int playerState,
            int mutedBy,
            int clientUid,
            int systemUiUid,
            int usage,
            boolean musicActive) {
        if (isExcludedAudioClientUid(clientUid, systemUiUid)) return false;
        if (!isTakeoverAudioUsage(usage)) return false;
        if (active) return true;
        if (playerState == PLAYER_STATE_STARTED) {
            return mutedBy >= 0 ? (mutedBy & DISQUALIFYING_MUTE_MASK) == 0 : musicActive;
        }
        return false;
    }

    private BluetoothAudioWire() {}
}
