package com.hyper.podsrx.hook;

/**
 * Versioned Binder protocol between the app and the Bluetooth host's state hub. Payloads are
 * Bundles built and read by {@link HubBundles}; transactions carry one Bundle each way.
 */
public final class HubWire {
    private HubWire() {}
    public static final String APP = "com.hyper.podsrx";
    public static final String HOST = "com.xiaomi.bluetooth";
    public static final String SOUND_SETTINGS = "com.miui.misound";
    /** Ordered broadcast from the app; the hub answers with its binder in the result extras. */
    public static final String CONNECT = APP + ".HUB_CONNECT";
    /** Sent to the app once a hub is installed, so a running app reconnects at once. */
    public static final String READY = APP + ".HUB_READY";
    /** Sent to each consuming host on a content change; carries no data. */
    public static final String CHANGED = APP + ".HUB_CHANGED";
    /** Each scoped process reports which of its hooks installed; see GET_DIAGNOSTICS. */
    public static final String CAPABILITIES = APP + ".HUB_CAPABILITIES";
    public static final String PERMISSION = NativeControlWire.PERMISSION;
    public static final String DESCRIPTOR = APP + ".Hub.v1";
    public static final String CALLBACK_DESCRIPTOR = APP + ".HubCallback.v1";
    public static final int VERSION = 1;

    public static final String EXTRA_CREATED = "created";
    public static final String EXTRA_BINDER = "hub";
    /** A connect request older than this is ignored. */
    public static final long CONNECT_MAX_AGE_MS = 1000;

    /** Other hosts pull the snapshot through the ROM's headset data provider. */
    public static final String PROVIDER_URI = "content://com.android.bluetooth.ble.app.headsetdata.provider/AirpodsModel";
    public static final String STATE_METHOD = "hyperpods_state";
    public static final String SPATIAL_MODE_METHOD = "hyperpods_spatial_mode";
    public static final String WAKE_CONTROL_METHOD = "hyperpods_wake";

    /** HyperOS' protected headset battery broadcast also carries the selected earbud component. */
    public static final String HEADSET_BATTERY = "android.intent.action.BLUETOOTH_HANDSFREE_BATTERY_CHANGED";
    public static final String HEADSET_BATTERY_SHOW = "android.intent.extra.show_bluetooth_handsfree_battery";
    public static final String HEADSET_BATTERY_LEVEL = "android.intent.extra.bluetooth_handsfree_battery_level";
    public static final String HEADSET_BATTERY_COMPONENT = APP + ".HEADSET_BATTERY_COMPONENT";
    public static final String HEADSET_BATTERY_REFRESH = APP + ".HEADSET_BATTERY_REFRESH";

    /**
     * The app's channel for the battery alerts. The app makes {@link #HOST} its notification
     * delegate, so the hub posts them as the app even while it is not running.
     */
    public static final String ALERT_CHANNEL = "battery_alerts";

    // app -> hub (v1 legacy + v2 parasitic control)
    public static final int HELLO = 1, PUSH_CONTROL = 2, PUSH_KEYS = 3, REQUEST_POPUP = 4,
        GET_STATE = 5, GET_DIAGNOSTICS = 6, SET_ALIAS = 7, AACP_ROUTE = 8, WRITE_AACP = 9,
        RESTART_AACP = 10, SMART_ROUTING_ISLAND = 11, RETIRE_STANDBY = 12, WAKE_FOR_CONTROL = 13,
        SET_CONTROL = 14, SET_EQUALIZER = 15, SET_CALL_CONTROL = 16, RECONNECT = 17,
        SMART_ROUTING_TAKEOVER = 18, STEALTH_WAKE = 19, PREVIEW_SMART_ROUTING_ISLAND = 20,
        SPATIAL_SELECT_MODE = 21, SPATIAL_CALIBRATION_CMD = 22, SPATIAL_REFRESH = 23,
        SYNC_CONFIG = 24, UNBIND_DEVICE = 25;
    /** Only an explicit DIRECT reply permits an app-owned socket. */
    public static final int AACP_WAIT = 0, AACP_DIRECT = 1;
    public static final String EXTRA_ON_DEMAND = "onDemand";
    public static final String EXTRA_WAKE_TAKEOVER = "takeOver";
    public static final String EXTRA_COMMAND = "command";
    public static final String EXTRA_CONTROL_VALUE = "value";
    public static final String EXTRA_CONTROL_VALUES = "values";
    public static final int MAX_AACP_PACKET = 4096;
    // REQUEST_POPUP replies with "shown" once the popup is submitted.
    // SET_ALIAS replies with the BluetoothStatusCodes value when available.
    public static final String BLUETOOTH_STATUS = "bluetoothStatus";
    public static final int MAX_ALIAS_LENGTH = 100;

    // Spatial calibration commands (SPATIAL_CALIBRATION_CMD)
    public static final int CAL_START = 1, CAL_SAMPLE = 2, CAL_FINISH = 3,
        CAL_CANCEL = 4, CAL_RECENTER = 5, CAL_SELF_CHECK = 6;

    // hub -> app, oneway
    public static final int ON_STATE = 101, ON_LID = 102, ON_AACP = 103, ON_AUDIO_ACTIVITY = 104,
        ON_SMART_ROUTING_REVERSE = 105, ON_WAKE_REQUEST = 106, ON_MESSAGE = 107;

    // Structured host message codes (ON_MESSAGE)
    public static final int MSG_CONTROL_CONNECTED = 1, MSG_CONTROL_DISCONNECTED = 2,
        MSG_CONTROL_REJECTED = 3, MSG_CONTROL_TIMEOUT = 4,
        MSG_SPATIAL_CALIBRATED = 5, MSG_SPATIAL_RECENTERED = 6,
        MSG_SPATIAL_SELF_CHECK_OK = 7, MSG_SPATIAL_SELF_CHECK_FAILED = 8,
        MSG_SMART_ROUTING_YIELDED = 9, MSG_SMART_ROUTING_RECLAIMED = 10;

    // Reply status, written before the reply Bundle.
    public static final int OK = 0, VERSION_MISMATCH = 1, DENIED = 2, FAILED = 3;
}
