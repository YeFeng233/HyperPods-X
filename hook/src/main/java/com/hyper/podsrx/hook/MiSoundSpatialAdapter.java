package com.hyper.podsrx.hook;

import android.app.Activity;
import android.app.BroadcastOptions;
import android.content.Intent;
import android.content.SharedPreferences;
import android.media.AudioManager;
import io.github.libxposed.api.XposedModule;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/** Routes the bound AirPods' MiSound toggle to the Bluetooth spatial effect. */
final class MiSoundSpatialAdapter {
    private static final String TAG = "HyperPods-X";
    private static final String ACTIVITY = HubWire.SOUND_SETTINGS + ".HeadsetSettingsActivity";
    private final SharedPreferences preferences;
    private final HubReader hub = HubReader.remote();

    private MiSoundSpatialAdapter(SharedPreferences preferences) {
        this.preferences = preferences;
    }

    static Method resolveSpatialEffect(Class<?> fragment, long hostVersion) throws NoSuchMethodException {
        // Obfuscated names are reused across releases; never try another version's method.
        String name;
        if (hostVersion == 260917) name = "Q0";
        else if (hostVersion == 261013) name = "T0";
        else throw new UnsupportedOperationException("Unsupported MiSound version " + hostVersion);

        Method method = fragment.getDeclaredMethod(name, boolean.class);
        int modifiers = method.getModifiers();
        if (method.getReturnType() != void.class || !Modifier.isPrivate(modifiers) || Modifier.isStatic(modifiers)) {
            throw new NoSuchMethodException("MiSound spatial click signature changed: " + hostVersion + " " + name);
        }
        return method;
    }

    static void install(XposedModule module, ClassLoader loader, SharedPreferences preferences, long hostVersion)
            throws ReflectiveOperationException {
        Class<?> fragment = Class.forName("h.r", false, loader);
        Method setSpatialEffect = resolveSpatialEffect(fragment, hostVersion);
        Method getActivity = fragment.getMethod("getActivity");
        MiSoundSpatialAdapter adapter = new MiSoundSpatialAdapter(preferences);
        module.hook(setSpatialEffect).intercept(chain -> {
            if (ReloadLifecycle.canStartOperation()) {
                try {
                    if (getActivity.invoke(chain.getThisObject()) instanceof Activity activity &&
                            ACTIVITY.equals(activity.getClass().getName())) {
                        if (adapter.applyOutputPreference(activity, (boolean) chain.getArg(0))) return null;
                    }
                } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
                    DiagnosticLog.w(TAG, "MiSound AirPods spatial preference unavailable", error);
                }
            }
            return chain.proceed();
        });
    }

    private boolean applyOutputPreference(Activity activity, boolean enabled) {
        if (!preferences.getBoolean("enabled", false)) return false;
        String address = preferences.getString("address", "");
        if (address.isEmpty()) return false;

        AudioManager audio = activity.getSystemService(AudioManager.class);
        if (audio == null || !SpatialOutputPreference.isBoundMediaOutput(audio, address)) {
            DiagnosticLog.i(TAG, "MiSound spatial toggle skipped: bound AirPods are not the sole A2DP media output");
            return false;
        }
        if (!hub.getBoolean("panel_spatial_available", false)) return false;
        BroadcastOptions options = BroadcastOptions.makeBasic();
        options.setShareIdentityEnabled(true);
        activity.sendBroadcast(new Intent(BluetoothAudioWire.SET_FIXED).setPackage(BluetoothAudioWire.HOST)
            .putExtra("address", address).putExtra("enabled", enabled), null, options.toBundle());
        return true;
    }

}
