package com.hyper.podsrx.hook;

import android.app.Application;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Handler;
import io.github.libxposed.api.XposedModule;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/** Exposes the bound AirPods in HyperOS Device Center while Hub holds live battery readings. */
final class NativeDeviceCenterAdapter {
    private static final String TAG = "HyperPods-X";
    private static final String PROFILE_CONTEXT = "com.miui.headset.runtime.ProfileContext";
    private static final String DISCOVERY_IMPL = "com.miui.headset.runtime.DiscoveryImpl";
    private static final String DISCOVERY_KT = "com.miui.headset.runtime.DiscoveryKt";
    private static final String DEVICE_OBSERVER = "com.miui.circulate.device.service.search.impl.BluetoothDeviceObserver";
    private static final String DEVICE_OBSERVER_RECEIVER = DEVICE_OBSERVER + "$startObserver$1";
    private static final String DEVICE_TOOL = "com.miui.circulate.device.service.tool.v";

    private NativeDeviceCenterAdapter() {}

    static void installCore(XposedModule module, ClassLoader loader, SharedPreferences preferences) throws Exception {
        Class<?> profileType = Class.forName(PROFILE_CONTEXT, false, loader);
        Method getActiveDevice = profileType.getDeclaredMethod("getActiveDevice");
        Class<?> discoveryType = Class.forName(DISCOVERY_IMPL, false, loader);
        Method onInitialize = discoveryType.getDeclaredMethod("onInitialize");
        Method startDiscovery = discoveryType.getDeclaredMethod("startDiscovery", String.class);
        Method onActiveChanged = discoveryType.getDeclaredMethod("onActiveDeviceChanged");
        onActiveChanged.setAccessible(true);
        Field activeHeadsetField = discoveryType.getDeclaredField("activeHeadset");
        activeHeadsetField.setAccessible(true);
        Class<?> discoveryKt = Class.forName(DISCOVERY_KT, false, loader);
        Method broadcastHandler = discoveryKt.getDeclaredMethod("getSYSTEM_BROADCAST_HANDLER");
        Handler handler = (Handler) broadcastHandler.invoke(null);
        Method currentApp = Class.forName("android.app.ActivityThread").getDeclaredMethod("currentApplication");

        CoreState state = new CoreState(preferences, handler, onActiveChanged, activeHeadsetField, currentApp);
        ReloadLifecycle.add(state::close);

        module.hook(getActiveDevice).intercept(chain -> {
            Object active = chain.proceed();
            if (active != null || !state.isActive()) return active;
            return state.fallbackDevice();
        });
        for (Method lifecycle : new Method[] {onInitialize, startDiscovery, onActiveChanged}) {
            module.hook(lifecycle).intercept(chain -> {
                if (state.isActive()) state.rememberDiscovery(chain.getThisObject());
                return chain.proceed();
            });
        }
        state.start();
        DiagnosticLog.i(TAG, "Native Device Center core fallback ready");
    }

    static void installUi(XposedModule module, ClassLoader loader, SharedPreferences preferences) throws Exception {
        Class<?> observerType = Class.forName(DEVICE_OBSERVER, false, loader);
        Method hasHeadsetConnection = observerType.getDeclaredMethod("K", String.class);
        hasHeadsetConnection.setAccessible(true);
        Class<?> toolType = Class.forName(DEVICE_TOOL, false, loader);
        Method isBtConnected = toolType.getDeclaredMethod("f", BluetoothDevice.class);
        isBtConnected.setAccessible(true);
        Class<?> receiverType = Class.forName(DEVICE_OBSERVER_RECEIVER, false, loader);
        Method onReceive = receiverType.getDeclaredMethod("onReceive", Context.class, Intent.class);

        module.hook(hasHeadsetConnection).intercept(chain -> {
            if (ReloadLifecycle.isActive() && isBatteryTarget(preferences, (String) chain.getArg(0))) return true;
            return chain.proceed();
        });
        module.hook(isBtConnected).intercept(chain -> {
            Object arg = chain.getArg(0);
            if (ReloadLifecycle.isActive() && arg instanceof BluetoothDevice device
                && isBatteryTarget(preferences, device.getAddress())) return true;
            return chain.proceed();
        });
        module.hook(onReceive).intercept(chain -> {
            if (ReloadLifecycle.isActive() && chain.getArg(1) instanceof Intent intent) {
                int profileState = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1);
                BluetoothDevice device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice.class);
                if (profileState == BluetoothProfile.STATE_DISCONNECTED && device != null
                    && isBatteryTarget(preferences, device.getAddress())) {
                    return null;
                }
            }
            return chain.proceed();
        });
        DiagnosticLog.i(TAG, "Native Device Center UI battery bridge ready");
    }

    static boolean isBatteryTarget(SharedPreferences preferences, String address) {
        if (preferences == null || address == null || address.isEmpty()) return false;
        return NativeControlWire.isBatteryTarget(address, preferences.getString("address", ""),
            preferences.getBoolean("enabled", false), preferences.getInt("native_left", -1),
            preferences.getInt("native_right", -1), preferences.getInt("native_box", -1));
    }

    private static final class CoreState {
        private final SharedPreferences preferences;
        private final Handler handler;
        private final Method onActiveChanged;
        private final Field activeHeadsetField;
        private final Method currentApp;
        private final Runnable refreshTask = this::refreshDiscovery;
        private WeakReference<Object> discovery = new WeakReference<>(null);
        private SharedPreferences.OnSharedPreferenceChangeListener listener;
        private String lastAddress = "";
        private boolean lastFallbackActive;
        private volatile boolean closed;

        CoreState(SharedPreferences preferences, Handler handler, Method onActiveChanged,
                  Field activeHeadsetField, Method currentApp) {
            this.preferences = preferences;
            this.handler = handler;
            this.onActiveChanged = onActiveChanged;
            this.activeHeadsetField = activeHeadsetField;
            this.currentApp = currentApp;
        }

        void start() {
            listener = (prefs, key) -> {
                if (!isActive()) return;
                if (key == null || "address".equals(key) || "enabled".equals(key)
                    || key.startsWith("native_")) {
                    scheduleRefresh();
                }
            };
            preferences.registerOnSharedPreferenceChangeListener(listener);
            if (preferences instanceof HubReader reader) {
                handler.post(() -> {
                    if (!isActive()) return;
                    reader.pull();
                    scheduleRefresh();
                });
            }
        }

        boolean isActive() {
            return !closed && ReloadLifecycle.isActive();
        }

        void rememberDiscovery(Object instance) {
            if (instance != null && discovery.get() != instance) {
                discovery = new WeakReference<>(instance);
            }
        }

        BluetoothDevice fallbackDevice() {
            String address = preferences.getString("address", "");
            if (!isBatteryTarget(preferences, address)) return null;
            try {
                Application app = (Application) currentApp.invoke(null);
                if (app == null) return null;
                BluetoothManager manager = app.getSystemService(BluetoothManager.class);
                BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
                if (adapter == null || !adapter.isEnabled()) return null;
                return adapter.getRemoteDevice(address);
            } catch (ReflectiveOperationException | RuntimeException error) {
                DiagnosticLog.w(TAG, "Device Center fallback device unavailable", error);
                return null;
            }
        }

        private void scheduleRefresh() {
            if (!isActive()) return;
            handler.removeCallbacks(refreshTask);
            handler.postDelayed(refreshTask, 100);
        }

        private void refreshDiscovery() {
            if (!isActive()) return;
            String address = preferences.getString("address", "");
            boolean fallbackActive = isBatteryTarget(preferences, address);
            Object instance = discovery.get();
            boolean missingActive = false;
            if (instance != null && fallbackActive) {
                try { missingActive = activeHeadsetField.get(instance) == null; }
                catch (IllegalAccessException | RuntimeException ignored) {}
            }
            if (!missingActive && fallbackActive == lastFallbackActive && address.equalsIgnoreCase(lastAddress)) return;
            lastFallbackActive = fallbackActive;
            lastAddress = address;
            if (instance == null) return;
            try {
                onActiveChanged.invoke(instance);
            } catch (ReflectiveOperationException | RuntimeException error) {
                DiagnosticLog.w(TAG, "Device Center discovery refresh skipped", error);
            }
        }

        void close() {
            closed = true;
            if (listener != null) {
                preferences.unregisterOnSharedPreferenceChangeListener(listener);
                listener = null;
            }
            handler.removeCallbacks(refreshTask);
            discovery.clear();
        }
    }
}
