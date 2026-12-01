package com.hyper.podsrx.hook;

import android.app.Activity;
import android.app.BroadcastOptions;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.media.AudioManager;
import io.github.libxposed.api.XposedModule;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/** Routes the bound AirPods' MiSound toggle to the Bluetooth spatial effect. */
final class MiSoundSpatialAdapter {
    private static final String TAG = "HyperPods-X";
    private static final String ACTIVITY = HubWire.SOUND_SETTINGS + ".HeadsetSettingsActivity";
    private static final long SUPPORTED_VERSION = 260917;

    private final SharedPreferences preferences;
    private final HubReader hub = HubReader.remote();
    private long hostVersion = -1;

    private MiSoundSpatialAdapter(SharedPreferences preferences) {
        this.preferences = preferences;
    }

    static void install(XposedModule module, ClassLoader loader, SharedPreferences preferences) throws Exception {
        MiSoundSpatialAdapter adapter = new MiSoundSpatialAdapter(preferences);
        Class<?> fragment = Class.forName("h.r", false, loader);
        Method setSpatialEffect = fragment.getDeclaredMethod("Q0", boolean.class);
        Method getActivity = fragment.getMethod("getActivity");
        if (setSpatialEffect.getReturnType() != void.class || !Modifier.isPrivate(setSpatialEffect.getModifiers())) {
            throw new NoSuchMethodException("MiSound spatial click signature changed");
        }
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
        if (hostVersion < 0) {
            try {
                hostVersion = activity.getPackageManager().getPackageInfo(HubWire.SOUND_SETTINGS, 0).getLongVersionCode();
            } catch (PackageManager.NameNotFoundException error) {
                throw new IllegalStateException("MiSound package unavailable", error);
            }
            if (hostVersion != SUPPORTED_VERSION) {
                DiagnosticLog.w(TAG, "MiSound spatial click unsupported on version " + hostVersion);
            }
        }
        if (hostVersion != SUPPORTED_VERSION || !preferences.getBoolean("enabled", false)) return false;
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
