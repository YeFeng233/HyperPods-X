package com.hyper.podsrx.hook;

import android.app.PendingIntent;
import android.bluetooth.BluetoothDevice;
import android.content.ContentProvider;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import io.github.libxposed.api.XposedModule;
import java.util.Locale;
import java.lang.reflect.Method;

/** Projects live hub state into HyperOS headset cards on either AACP transport. */
final class NativeControlHost {
    private static final String AUTHORITY = "com.android.bluetooth.ble.app.headsetdata.provider";
    private static final Uri STATE = Uri.parse("content://" + AUTHORITY + "/airpodsstate");
    // Device Center's AirPods presentation template.
    private static final String TEMPLATE = "1B20";
    private final Context context;
    private final SharedPreferences preferences;
    private final Handler main = new Handler(Looper.getMainLooper());
    private String lastTargetDiagnostic;
    private SharedPreferences.OnSharedPreferenceChangeListener listener;
    private final Runnable notify = this::notifyState;

    private NativeControlHost(Context context, SharedPreferences preferences) {
        this.context = context;
        this.preferences = preferences;
    }

    static void install(XposedModule module, Context context, SharedPreferences preferences) throws Exception {
        NativeControlHost host = new NativeControlHost(context, preferences);
        ReloadLifecycle.add(host::close);
        ClassLoader loader = context.getClassLoader();
        Class<?> state = Class.forName("com.android.bluetooth.ble.app.offlinefind.OfflineFindProvider", false, loader);
        Class<?> provider = Class.forName("com.android.bluetooth.ble.app.headset.miuibluetoothprovider.MiuiBluetoothContentProvider", false, loader);
        Method identity = state.getDeclaredMethod("isAppleHeadset", String.class, Context.class);
        Method stateRead = state.getDeclaredMethod("getAirPodsState", String.class, Context.class);
        Method providerCall = provider.getDeclaredMethod("call", String.class, String.class, Bundle.class);
        // AirCore's AACP reports and the headset card's state record have independent sources.
        // The hub can report valid identity and batteries while the ROM's card record is empty.
        module.hook(identity).intercept(chain ->
            host.matchesBattery((String) chain.getArg(0)) ? true : chain.proceed());
        module.hook(stateRead).intercept(chain ->
            host.matchesBattery((String) chain.getArg(0)) ? host.state() : chain.proceed());
        module.hook(providerCall).intercept(chain -> {
            if ("getAirpodsState".equals(chain.getArg(0))) {
                Object original = chain.proceed();
                if (!(original instanceof Bundle result) || !host.matchesBattery((String) chain.getArg(1))) return original;
                String[] values = host.state();
                result.putString("modelName", TEMPLATE);
                result.putString("connectState", "2");
                String[] keys = {"isLeftWearing", "leftBattery", "isRightWearing", "rightBattery", "boxBattery",
                    "isLeftCharging", "isRightCharging", "isBoxCharging"};
                for (int i = 0; i < keys.length; i++) result.putString(keys[i], values[i]);
                return result;
            }
            if (!"airpodsRepository".equals(chain.getArg(0))) return chain.proceed();
            Bundle request = (Bundle) chain.getArg(2);
            if (request == null) return chain.proceed();
            String action = (String) chain.getArg(1);
            String key = request.getString("extra_key", "");
            if ("check_feature_support".equals(action) && !"NoiseControl".equals(key)) return chain.proceed();
            BluetoothDevice device;
            try { device = request.getParcelable(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice.class); }
            catch (RuntimeException malformed) { return chain.proceed(); }
            if (device == null) return chain.proceed();
            if (!host.matches(device.getAddress())) {
                if (host.isSmartRoutingStandby(device.getAddress())) {
                    Object authorized = chain.proceed(new Object[] {"airpodsRepository", "get_state", new Bundle(request)});
                    if (!(authorized instanceof Bundle)) return authorized;
                    Bundle answer = host.standbyRepository(action, request, device.getAddress());
                    if (answer != null) return answer;
                }
                if ("send_command".equals(action) && host.disconnectedTarget(device.getAddress())) {
                    HubHost hub = HubHost.current();
                    if (hub != null && "air_anc".equals(key)) {
                        int val;
                        try { val = Integer.parseInt(request.getString("extra_value", ""), 16); }
                        catch (NumberFormatException ignored) { val = 0; }
                        if (val >= 1 && val <= 4) hub.requestAncFromHost(device.getAddress(), val);
                        else hub.requestWakeFromHost(false);
                    }
                    Bundle rejected = new Bundle(request);
                    rejected.putInt("extra_command_state", 0);
                    return rejected;
                }
                return chain.proceed();
            }
            if (host.usesNative(device.getAddress()) && !"hyperpods_spatial".equals(key)) {
                // The extra MiLink button uses HyperPods' command encoding on the shared socket.
                boolean adaptive = "send_command".equals(action) && "air_anc".equals(key)
                    && "04".equals(request.getString("extra_value", ""));
                ContentProvider endpoint = (ContentProvider) chain.getThisObject();
                if (!adaptive || !"com.milink.service".equals(endpoint.getCallingPackage())) return chain.proceed();
            }
            // Probe through the original read path, preserving BOTH its provider
            // permission and repository package/signature policy.
            Object authorized = chain.proceed(new Object[] {"airpodsRepository", "get_state", new Bundle(request)});
            if (!(authorized instanceof Bundle)) return authorized;
            Bundle answer = host.repository(action, request, device.getAddress());
            return answer != null ? answer : chain.proceed();
        });
        host.register();
        DiagnosticLog.i("HyperPods-X", "Native fusion headset control bridge ready");
    }

    private void close() {
        if (listener != null) { preferences.unregisterOnSharedPreferenceChangeListener(listener); listener = null; }
        main.removeCallbacksAndMessages(null);
    }

    /** [preferences] is the hub's view; it reports every hub change with a null key. */
    private void register() {
        listener = (prefs, key) -> {
            if (key == null || key.startsWith("panel_") || key.startsWith("native_") || "address".equals(key)) scheduleNotify();
        };
        preferences.registerOnSharedPreferenceChangeListener(listener);
    }

    private boolean matchesBattery(String address) {
        if (!ReloadLifecycle.isActive()) return false;
        if (matches(address)) return true;
        return NativeControlWire.isBatteryTarget(address, preferences.getString("address", ""),
            preferences.getBoolean("enabled", false), preferences.getInt("native_left", -1),
            preferences.getInt("native_right", -1), preferences.getInt("native_box", -1));
    }

    private boolean matches(String address) {
        if (!ReloadLifecycle.isActive()) return false;
        boolean matches = NativeControlWire.isPresentationTarget(address, preferences.getString("address", ""),
            preferences.getString("panel_model", ""), preferences.getBoolean("enabled", false),
            preferences.getBoolean("native_connected", false), preferences.getBoolean("panel_audio_route", false),
            preferences.getLong("panel_readback_until", 0), preferences.getLong("panel_heartbeat", -1),
            SystemClock.elapsedRealtime());
        String state = "matched=" + matches + " targetPresent=" + (address != null)
            + " boundMatches=" + (address != null && address.equalsIgnoreCase(preferences.getString("address", "")))
            + " model=" + preferences.getString("panel_model", "")
            + " enabled=" + preferences.getBoolean("enabled", false)
            + " connected=" + preferences.getBoolean("native_connected", false)
            + " heartbeatFresh=" + (SystemClock.elapsedRealtime() - preferences.getLong("panel_heartbeat", -1) <= 30000);
        if (!state.equals(lastTargetDiagnostic)) {
            lastTargetDiagnostic = state;
            DiagnosticLog.i("HyperPods-X", "Native fusion target: " + state);
        }
        return matches;
    }

    private boolean disconnectedTarget(String address) {
        return ReloadLifecycle.isActive() && NativeControlWire.isDisconnectedPresentationTarget(address,
            preferences.getString("address", ""), preferences.getString("panel_model", ""),
            preferences.getBoolean("enabled", false), preferences.getBoolean("native_connected", false),
            preferences.getBoolean("panel_audio_route", false), preferences.getLong("panel_readback_until", 0),
            preferences.getLong("panel_heartbeat", -1), SystemClock.elapsedRealtime());
    }

    private boolean isSmartRoutingStandby(String address) {
        HubReader reader = HubHost.current() == null ? null : HubHost.current().reader;
        boolean awake = reader != null && reader.getBoolean("smart_routing_awake", false);
        return ReloadLifecycle.isActive() && NativeControlWire.isSmartRoutingStandbyTarget(address,
            preferences.getString("address", ""), preferences.getBoolean("enabled", false),
            preferences.getBoolean("native_connected", false), awake);
    }

    private Bundle standbyRepository(String action, Bundle request, String address) {
        String key = request.getString("extra_key", "");
        Bundle result = new Bundle(request);
        if ("check_feature_support".equals(action)) {
            result.putBoolean("extra_feature_support", "NoiseControl".equals(key));
            return result;
        }
        if ("get_state".equals(action)) {
            if ("type".equals(key)) {
                result.putString("extra_value", TEMPLATE);
                return result;
            }
            if ("air_anc".equals(key)) {
                int cached = preferences.getInt("panel_anc", 0);
                result.putString("extra_value", cached >= 1 && cached <= 4
                    ? String.format(Locale.ROOT, "%02X", cached) : "02");
                return result;
            }
            String value = read(key);
            if (value != null) {
                result.putString("extra_value", value);
                return result;
            }
            return null;
        }
        if ("send_command".equals(action) && "air_anc".equals(key)) {
            int value;
            try { value = Integer.parseInt(request.getString("extra_value", ""), 16); }
            catch (NumberFormatException ignored) { value = 0; }
            HubHost hub = HubHost.current();
            boolean accepted = hub != null && hub.requestAncFromHost(address, value);
            result.putInt("extra_command_state", accepted ? 1 : 0);
            return result;
        }
        if ("set_state".equals(action)) return result;
        if ("send_command".equals(action)) {
            result.putInt("extra_command_state", 0);
            return result;
        }
        return null;
    }

    private boolean usesNative(String address) {
        HubHost hub = HubHost.current();
        return hub != null && hub.hasNativeAacp(address);
    }

    private String[] state() {
        int charging = preferences.getInt("native_charging", 0);
        return new String[] {
            Boolean.toString(preferences.getInt("panel_left_wearing", -1) == 1), battery("left"),
            Boolean.toString(preferences.getInt("panel_right_wearing", -1) == 1), battery("right"), battery("box"),
            Boolean.toString((charging & 1) != 0), Boolean.toString((charging & 2) != 0),
            Boolean.toString((charging & 4) != 0), TEMPLATE, "true"
        };
    }

    private String battery(String component) {
        int value = preferences.getInt("native_" + component, -1);
        return value >= 0 && value <= 100 ? Integer.toString(value) : "-";
    }

    private Bundle repository(String action, Bundle request, String address) {
        String key = request.getString("extra_key", "");
        Bundle result = new Bundle(request);
        if ("check_feature_support".equals(action)) {
            result.putBoolean("extra_feature_support", "NoiseControl".equals(key) && preferences.getBoolean("panel_anc_available", false));
            return result;
        }
        if ("get_state".equals(action)) {
            String value = read(key);
            if (value == null) return null;
            result.putString("extra_value", value);
            return result;
        }
        if ("send_command".equals(action) && "air_anc".equals(key)) {
            int value;
            try { value = Integer.parseInt(request.getString("extra_value", ""), 16); }
            catch (NumberFormatException error) { value = 0; }
            boolean accepted = false;
            if (value >= 1 && value <= 4) {
                if (preferences.getBoolean("panel_anc_available", false) &&
                    !preferences.getBoolean("panel_anc_pending", false) && send("anc", value)) {
                    accepted = true;
                } else if (preferences.getBoolean("smart_routing_awake", false)) {
                    HubHost hub = HubHost.current();
                    accepted = hub != null && hub.requestAncFromHost(address, value);
                }
            }
            result.putInt("extra_command_state", accepted ? 1 : 0);
            return result;
        }
        if ("send_command".equals(action) && "hyperpods_spatial".equals(key)) {
            String value = request.getString("extra_value", "");
            HubHost hub = HubHost.current();
            boolean accepted = hub != null && ("00".equals(value) || "01".equals(value)) &&
                hub.requestSpatialMode(address, "01".equals(value) ? SpatialWire.MODE_FIXED : SpatialWire.MODE_OFF);
            result.putInt("extra_command_state", accepted ? 1 : 0);
            return result;
        }
        // Never persist a client-side guess of an acknowledged headset setting.
        if ("set_state".equals(action)) return result;
        // A command that this bridge cannot handle must never fall through to
        // the native repository and create a competing headset connection.
        if ("send_command".equals(action)) {
            result.putInt("extra_command_state", 0);
            return result;
        }
        return null;
    }

    private String read(String key) {
        if ("type".equals(key)) return TEMPLATE;
        if ("hyperpods_spatial".equals(key)) return preferences.getBoolean("panel_spatial_enabled", false) ? "01" : "00";
        if ("air_anc".equals(key)) {
            int value = preferences.getInt("panel_anc", 0);
            return value >= 1 && value <= 4 ? String.format(Locale.ROOT, "%02X", value) : "";
        }
        if ("air_wear_state_format".equals(key)) {
            int count = preferences.getInt("panel_wear_count", -1);
            return count == 2 ? "02" : count == 1 ? "01" : count == 0 ? "00" : "";
        }
        String preference = switch (key) {
            case "air_ear_detection" -> "panel_ear_detection";
            case "air_one_bud_anc_mode" -> "panel_one_bud_anc";
            case "air_off_option_listening_mode" -> "panel_off_mode";
            default -> null;
        };
        if (preference != null) {
            int value = preferences.getInt(preference, 0);
            return value == 1 || value == 2 ? String.format(Locale.ROOT, "%02X", value) : "";
        }
        return null;
    }

    private boolean send(String command, int value) {
        HubHost hub = HubHost.current();
        // The app hands this over when it joins the hub; it outlives the app's process.
        PendingIntent callback = hub == null ? null : hub.controlTarget();
        String registeredAddress = preferences.getString("address", "");
        if (callback == null || !matches(registeredAddress) || !preferences.getBoolean("native_connected", false) ||
            preferences.getLong("panel_readback_until", 0) != 0) return false;
        try {
            callback.send(context, 0, new Intent().putExtra("address", registeredAddress)
                .putExtra("created", SystemClock.elapsedRealtime()).putExtra("command", command).putExtra("value", value));
            DiagnosticLog.i("HyperPods-X", "Forwarded native panel " + command + " request: " + value);
            return true;
        } catch (PendingIntent.CanceledException error) {
            scheduleNotify();
            return false;
        }
    }

    private void scheduleNotify() {
        if (!ReloadLifecycle.isActive()) return;
        main.removeCallbacks(notify);
        main.postDelayed(notify, 100);
    }

    private void notifyState() {
        if (!ReloadLifecycle.isActive()) return;
        try {
            context.getContentResolver().notifyChange(STATE, null, false);
            String address = preferences.getString("address", "");
            if (usesNative(address) || !matches(address)) return;
            for (String key : new String[] {"air_anc", "air_wear_state_format"}) {
                String value = read(key);
                if (value == null || value.isEmpty()) continue;
                // The platform repository observer consumes the first parameter as
                // its state key, so it must precede the address parameter.
                Uri uri = new Uri.Builder().scheme("content").authority(AUTHORITY).appendPath("airpodsRepository")
                    .appendQueryParameter(key, value).appendQueryParameter("address", address).build();
                context.getContentResolver().notifyChange(uri, null, false);
            }
        } catch (RuntimeException error) {
            DiagnosticLog.w("HyperPods-X", "Native headset state notification failed", error);
        }
    }
}
