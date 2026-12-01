package com.hyper.podsrx.hook;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import io.github.libxposed.api.XposedModule;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/** Projects the bound AirPods' Dolby mode onto the stock Bluetooth detail switches. */
final class BluetoothSettingsSpatialAdapter {
    private static final String TAG = "HyperPods-X";
    private static final String SPATIAL = "spatial_audio";
    private static final String HEAD_TRACKING = "head_tracking";
    private static final Uri PROVIDER = Uri.parse(HubWire.PROVIDER_URI);

    private final HubReader hub;
    private final Class<?> type;
    private final Field cachedDevice;
    private final Field profiles;
    private final Method address;
    private final Method refresh;
    private final Method context;
    private final Method findPreference;
    private final Method addPreference;
    private final Method createSpatial;
    private final Method createTracking;
    private final Method key;
    private final Method setChecked;
    private final Method setVisible;
    private final Method setEnabled;
    private WeakReference<Object> resumed = new WeakReference<>(null);
    private WeakReference<Object> managed = new WeakReference<>(null);

    private BluetoothSettingsSpatialAdapter(ClassLoader loader, HubReader hub) throws ReflectiveOperationException {
        this.hub = hub;
        type = Class.forName("com.android.settings.bluetooth.BluetoothDetailsSpatialAudioController", false, loader);
        cachedDevice = type.getSuperclass().getDeclaredField("mCachedDevice");
        cachedDevice.setAccessible(true);
        profiles = type.getDeclaredField("mProfilesContainer");
        profiles.setAccessible(true);
        address = cachedDevice.getType().getMethod("getAddress");
        refresh = type.getDeclaredMethod("refresh");
        refresh.setAccessible(true);
        createSpatial = type.getDeclaredMethod("createSpatialAudioPreference", Context.class);
        createTracking = type.getDeclaredMethod("createHeadTrackingPreference", Context.class);
        createSpatial.setAccessible(true);
        createTracking.setAccessible(true);
        Class<?> preference = Class.forName("androidx.preference.Preference", false, loader);
        Class<?> group = profiles.getType();
        context = group.getMethod("getContext");
        findPreference = group.getMethod("findPreference", CharSequence.class);
        addPreference = group.getMethod("addPreference", preference);
        key = preference.getMethod("getKey");
        setVisible = preference.getMethod("setVisible", boolean.class);
        setEnabled = preference.getMethod("setEnabled", boolean.class);
        setChecked = createSpatial.getReturnType().getMethod("setChecked", boolean.class);
    }

    static void install(XposedModule module, ClassLoader loader, HubReader hub) throws ReflectiveOperationException {
        BluetoothSettingsSpatialAdapter adapter = new BluetoothSettingsSpatialAdapter(loader, hub);
        Class<?> type = adapter.type;
        Method refreshUi = type.getDeclaredMethod("refreshUi");
        Method available = type.getDeclaredMethod("isAvailable");
        Method change = type.getDeclaredMethod("onPreferenceChange", adapter.key.getDeclaringClass(), Object.class);
        Method resume = type.getSuperclass().getDeclaredMethod("onResume");
        Method pause = type.getSuperclass().getDeclaredMethod("onPause");

        module.hook(available).intercept(chain -> {
            if (adapter.manages(chain.getThisObject(), hub.state())) return true;
            return chain.proceed();
        });
        module.hook(refreshUi).intercept(chain -> {
            Object controller = chain.getThisObject();
            if (adapter.render(controller, hub.state())) return null;
            adapter.release(controller);
            return chain.proceed();
        });
        module.hook(change).intercept(chain -> {
            Object controller = chain.getThisObject();
            HubBundles.State snapshot = hub.state();
            if (!adapter.manages(controller, snapshot) || !(chain.getArg(1) instanceof Boolean enabled)) {
                return chain.proceed();
            }
            String key = (String) adapter.key.invoke(chain.getArg(0));
            switch (key) {
                case SPATIAL -> adapter.request(controller, snapshot, enabled ? SpatialWire.MODE_FIXED : SpatialWire.MODE_OFF);
                case HEAD_TRACKING -> adapter.request(controller, snapshot, enabled ? SpatialWire.MODE_HEAD_TRACKING : SpatialWire.MODE_FIXED);
                default -> { return chain.proceed(); }
            }
            // The hub's next confirmed snapshot updates the checkmarks.
            return false;
        });
        module.hook(resume).intercept(chain -> {
            Object controller = chain.getThisObject();
            if (type.isInstance(controller)) adapter.resumed = new WeakReference<>(controller);
            return chain.proceed();
        });
        module.hook(pause).intercept(chain -> {
            if (adapter.resumed.get() == chain.getThisObject()) adapter.resumed.clear();
            return chain.proceed();
        });
        SharedPreferences.OnSharedPreferenceChangeListener listener = (ignored, key) -> adapter.refreshFromHub();
        hub.registerOnSharedPreferenceChangeListener(listener);
        ReloadLifecycle.add(() -> {
            hub.unregisterOnSharedPreferenceChangeListener(listener);
            adapter.resumed.clear();
            adapter.managed.clear();
        });
    }

    private boolean manages(Object controller, HubBundles.State snapshot) throws ReflectiveOperationException {
        if (!ReloadLifecycle.isActive() || !snapshot.controlAlive() || snapshot.control.spatialMode == SpatialWire.MODE_UNKNOWN ||
                (!snapshot.control.spatialAvailable && managed.get() != controller) || snapshot.address.isEmpty()) return false;
        return snapshot.address.equalsIgnoreCase((String) address.invoke(cachedDevice.get(controller)));
    }

    private boolean render(Object controller, HubBundles.State snapshot) throws ReflectiveOperationException {
        if (!manages(controller, snapshot)) return false;
        Object group = profiles.get(controller);
        if (group == null) return false;
        HubBundles.Control control = snapshot.control;
        boolean spatialOn = control.spatialEnabled();
        boolean trackingOn = control.spatialMode == SpatialWire.MODE_HEAD_TRACKING;
        Object spatial = preference(controller, group, SPATIAL, createSpatial);
        setChecked.invoke(spatial, spatialOn);
        setEnabled.invoke(spatial, control.canRequestSpatialMode(spatialOn ? SpatialWire.MODE_OFF : SpatialWire.MODE_FIXED));
        Object tracking = preference(controller, group, HEAD_TRACKING, createTracking);
        setChecked.invoke(tracking, trackingOn);
        setVisible.invoke(tracking, spatialOn);
        setEnabled.invoke(tracking, spatialOn &&
            control.canRequestSpatialMode(trackingOn ? SpatialWire.MODE_FIXED : SpatialWire.MODE_HEAD_TRACKING));
        if (managed.get() != controller) managed = new WeakReference<>(controller);
        return true;
    }

    private Object preference(Object controller, Object group, String name, Method create) throws ReflectiveOperationException {
        Object preference = findPreference.invoke(group, name);
        if (preference != null) return preference;
        preference = create.invoke(controller, context.invoke(group));
        addPreference.invoke(group, preference);
        return preference;
    }

    private void release(Object controller) throws ReflectiveOperationException {
        if (managed.get() != controller) return;
        managed.clear();
        Object group = profiles.get(controller);
        if (group == null) return;
        for (String name : new String[] {SPATIAL, HEAD_TRACKING}) {
            Object preference = findPreference.invoke(group, name);
            if (preference != null) setEnabled.invoke(preference, true);
        }
    }

    private void refreshFromHub() {
        Object controller = resumed.get();
        if (controller == null || !ReloadLifecycle.isActive()) return;
        try {
            if (!render(controller, hub.state()) && managed.get() == controller) refresh.invoke(controller);
        } catch (ReflectiveOperationException | RuntimeException error) {
            DiagnosticLog.w(TAG, "Bluetooth Settings spatial state unavailable", error);
        }
    }

    private void request(Object controller, HubBundles.State snapshot, int mode) throws ReflectiveOperationException {
        if (!ReloadLifecycle.canStartOperation() || !snapshot.control.canRequestSpatialMode(mode)) return;
        Context host = (Context) context.invoke(profiles.get(controller));
        Bundle request = new Bundle();
        request.putInt("mode", mode);
        try {
            host.getContentResolver().call(PROVIDER, HubWire.SPATIAL_MODE_METHOD, snapshot.address, request);
        } catch (RuntimeException error) {
            DiagnosticLog.w(TAG, "Bluetooth Settings spatial command unavailable", error);
        }
    }
}
