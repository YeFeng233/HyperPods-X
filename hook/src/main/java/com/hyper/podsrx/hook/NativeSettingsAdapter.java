package com.hyper.podsrx.hook;

import android.bluetooth.BluetoothDevice;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import io.github.libxposed.api.XposedModule;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.CompletableFuture;

/** Opens the module's settings from the bound headset's native More Settings action. */
final class NativeSettingsAdapter {
    private static final String TAG = "HyperPods-X";

    private NativeSettingsAdapter() {}

    static void install(XposedModule module, ClassLoader loader, SharedPreferences preferences) throws Exception {
        Class<?> profile = Class.forName("com.miui.headset.runtime.ProfileContext", false, loader);
        Method open = profile.getDeclaredMethod("switchToHeadsetActivity", BluetoothDevice.class);
        Method application = Class.forName("android.app.ActivityThread").getDeclaredMethod("currentApplication");
        module.hook(open).intercept(chain -> {
            try {
                BluetoothDevice device = (BluetoothDevice) chain.getArg(0);
                String target = device == null ? null : device.getAddress();
                if (openModuleSettings(resolveContext(application, null), preferences, target)) return null;
            } catch (ReflectiveOperationException | RuntimeException error) {
                DiagnosticLog.w(TAG, "Module headset settings unavailable", error);
            }
            return chain.proceed();
        });
        installControllerHook(module, loader, preferences, application);
    }

    private static void installControllerHook(XposedModule module, ClassLoader loader, SharedPreferences preferences,
            Method application) {
        try {
            Class<?> controllerType = Class.forName("com.miui.circulate.api.protocol.headset.HeadsetServiceController", false, loader);
            Class<?> serviceInfoType = Class.forName("com.miui.circulate.api.service.CirculateServiceInfo", false, loader);
            Method controllerOpen = controllerType.getDeclaredMethod("switchToHeadsetActivity", serviceInfoType);
            Field serviceDeviceId = serviceInfoType.getField("deviceId");
            Field controllerContext = declaredField(controllerType, "mContext");
            module.hook(controllerOpen).intercept(chain -> {
                try {
                    Object info = chain.getArg(0);
                    String target = info == null ? null : (String) serviceDeviceId.get(info);
                    Context context = resolveContext(application, controllerContext == null ? null : controllerContext.get(chain.getThisObject()));
                    if (openModuleSettings(context, preferences, target)) return CompletableFuture.completedFuture(100);
                } catch (ReflectiveOperationException | RuntimeException error) {
                    DiagnosticLog.w(TAG, "Module headset settings controller unavailable", error);
                }
                return chain.proceed();
            });
        } catch (ReflectiveOperationException | RuntimeException error) {
            DiagnosticLog.w(TAG, "Native settings controller hook unavailable", error);
        }
    }

    private static Field declaredField(Class<?> owner, String name) {
        try {
            Field field = owner.getDeclaredField(name);
            field.setAccessible(true);
            return field;
        } catch (NoSuchFieldException ignored) {
            return null;
        }
    }

    private static Context resolveContext(Method application, Object candidate) throws ReflectiveOperationException {
        if (candidate instanceof Context context) return context;
        Object resolved = application.invoke(null);
        return resolved instanceof Context context ? context : null;
    }

    private static boolean openModuleSettings(Context context, SharedPreferences preferences, String deviceAddress) {
        String address = target(deviceAddress, preferences);
        if (address == null || context == null) return false;
        context.startActivity(new Intent()
            .setClassName(NativeControlWire.APP, NativeControlWire.APP + ".DeviceSettingsActivity")
            .putExtra("device_address", address)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP));
        return true;
    }

    private static String target(String deviceAddress, SharedPreferences preferences) {
        if (!ReloadLifecycle.isActive() || preferences == null) return null;
        String address = preferences.getString("address", "");
        if (!NativeControlWire.isSettingsTarget(deviceAddress, address, preferences.getBoolean("enabled", false))) {
            return null;
        }
        return address;
    }
}
