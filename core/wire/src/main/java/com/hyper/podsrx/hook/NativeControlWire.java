package com.hyper.podsrx.hook;

/** Capability shared by the app and the scoped Bluetooth content provider. */
public final class NativeControlWire {
    private NativeControlWire() {}
    public static final String APP = "com.hyper.podsrx";
    public static final String HOST = "com.xiaomi.bluetooth";
    public static final String COMMAND = APP + ".NATIVE_CONTROL";
    public static final String PERMISSION = APP + ".permission.NATIVE_POPUP";

    public static boolean isCurrentTarget(String target, String bound, String model,
            boolean enabled, boolean connected, long heartbeat, long now) {
        return target != null && bound != null && !bound.isEmpty() &&
            target.equalsIgnoreCase(bound) && HeadsetModels.nativeControls(model) && enabled && connected &&
            heartbeat >= 0 && now >= heartbeat && now - heartbeat <= 30_000;
    }

    /** A bounded presentation lease while a known session reads back settings (including stealth L2CAP). */
    public static boolean isPresentationTarget(String target, String bound, String model,
            boolean enabled, boolean connected, boolean audioRoute, long readbackUntil, long heartbeat, long now) {
        boolean refreshing = now < readbackUntil && readbackUntil - now <= 5_000;
        return isCurrentTarget(target, bound, model, enabled, connected || refreshing, heartbeat, now);
    }

    /** True when the bound headset is disconnected and must show disabled controls instead of active ones. */
    public static boolean isDisconnectedPresentationTarget(String target, String bound, String model,
            boolean enabled, boolean connected, boolean audioRoute, long readbackUntil, long heartbeat, long now) {
        return target != null && bound != null && !bound.isEmpty() && enabled &&
            target.equalsIgnoreCase(bound) && !connected &&
            !isPresentationTarget(target, bound, model, enabled, false, audioRoute, readbackUntil, heartbeat, now);
    }

    /** True when the bound headset is dormant but Smart Routing allows waking ANC controls from panel. */
    public static boolean isSmartRoutingStandbyTarget(String target, String bound, boolean enabled,
            boolean connected, boolean smartRoutingAwake) {
        return target != null && bound != null && !bound.isEmpty() && enabled &&
            !connected && smartRoutingAwake && target.equalsIgnoreCase(bound);
    }

    /** True when the bound headset settings entry should open the module's page. */
    public static boolean isSettingsTarget(String target, String bound, boolean enabled) {
        return target != null && bound != null && !bound.isEmpty() && enabled &&
            target.equalsIgnoreCase(bound);
    }

    /** True when the bound headset has any valid battery reading (including BLE-only while docked). */
    public static boolean isBatteryTarget(String target, String bound, boolean enabled,
            int left, int right, int box) {
        return target != null && bound != null && !bound.isEmpty() && enabled &&
            target.equalsIgnoreCase(bound) && hasValidBattery(left, right, box);
    }

    public static boolean hasValidBattery(int left, int right, int box) {
        return (left >= 0 && left <= 100) || (right >= 0 && right <= 100) || (box >= 0 && box <= 100);
    }

    /** True when the ROM's AirPods connecting/failed island should be suppressed for the bound device. */
    public static boolean shouldSuppressConnectToast(String target, String bound, boolean popupEnabled,
            boolean vendorSpoof, boolean smartRouting) {
        if (target == null || target.isEmpty() || bound == null || !target.equalsIgnoreCase(bound)) {
            return false;
        }
        return popupEnabled || (vendorSpoof && smartRouting);
    }
}
