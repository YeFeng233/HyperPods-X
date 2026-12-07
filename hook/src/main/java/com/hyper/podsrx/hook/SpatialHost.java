package com.hyper.podsrx.hook;

import android.bluetooth.BluetoothA2dp;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothCodecConfig;
import android.bluetooth.BluetoothCodecStatus;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.app.BroadcastOptions;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.AudioAttributes;
import android.media.Spatializer;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.SystemClock;
import java.lang.reflect.Method;

/** Connects the app's spatial controls and pose stream to the A2DP encoder. */
final class SpatialHost extends Binder {
    private static final String TAG = "HyperPods-Audio";
    private static final String ACTIVE_DEVICE_CHANGED = "android.bluetooth.a2dp.profile.action.ACTIVE_DEVICE_CHANGED";
    private static final String CODEC_CHANGED = "android.bluetooth.a2dp.profile.action.CODEC_CONFIG_CHANGED";
    private static final long POSE_TIMEOUT_MS = 800;

    private final Context context;
    private final SharedPreferences config;
    private final SharedPreferences preferences;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final AudioManager audio;
    private final Spatializer system;
    private final SpatialOutputPreference legacy;
    private final BluetoothAdapter adapter;
    private final int appUid;
    private final Method getActiveDevice;
    private final Method getCodecStatus;
    private final Method setCodecConfigPreference;
    private Object routingListener;
    private Method removeRoutingListener;
    private BluetoothProfile profile;
    private BluetoothProfile headsetProfile;
    private String address = "";
    private String attempted = "";
    private boolean fixed;
    private boolean route;
    private boolean codec;
    private boolean available;
    private IBinder client;
    private IBinder.DeathRecipient death;
    private long sequence = -1;
    private long lastPose;
    private volatile boolean closed;
    private final Runnable announceChange = this::announceChange;

    static SpatialHost install(Context context, SharedPreferences config)
            throws ReflectiveOperationException, PackageManager.NameNotFoundException {
        SpatialHost host = new SpatialHost(context, config);
        try {
            host.start();
            return host;
        } catch (RuntimeException error) {
            host.close();
            throw error;
        }
    }

    private SpatialHost(Context context, SharedPreferences config)
            throws ReflectiveOperationException, PackageManager.NameNotFoundException {
        this.context = context;
        this.config = config;
        preferences = context.createDeviceProtectedStorageContext().getSharedPreferences("hyperpods_audio", 0);
        audio = context.getSystemService(AudioManager.class);
        system = audio.getSpatializer();
        legacy = new SpatialOutputPreference();
        adapter = context.getSystemService(BluetoothManager.class).getAdapter();
        appUid = context.getPackageManager().getPackageUid(SpatialWire.APP, 0);
        getActiveDevice = BluetoothA2dp.class.getMethod("getActiveDevice");
        getCodecStatus = BluetoothA2dp.class.getMethod("getCodecStatus", BluetoothDevice.class);
        setCodecConfigPreference = BluetoothA2dp.class.getMethod(
            "setCodecConfigPreference", BluetoothDevice.class, BluetoothCodecConfig.class);
        attachInterface(null, SpatialWire.DESCRIPTOR);
    }

    private final BroadcastReceiver bridge = new BroadcastReceiver() {
        @Override public void onReceive(Context receiverContext, Intent intent) {
            if (closed || !ReloadLifecycle.isActive()) return;
            long age = SystemClock.elapsedRealtime() - intent.getLongExtra("created", 0);
            if (age < 0 || age > 1000 || getSentFromUid() != appUid) return;
            Bundle result = new Bundle();
            result.putBinder("bridge", SpatialHost.this);
            setResultExtras(result);
            setResultCode(1);
        }
    };
    private final BroadcastReceiver routes = new BroadcastReceiver() {
        @Override public void onReceive(Context receiverContext, Intent intent) { refresh(); }
    };
    private final BroadcastReceiver renderPreference = new BroadcastReceiver() {
        @Override public void onReceive(Context receiverContext, Intent intent) {
            if (!closed && ReloadLifecycle.isActive() &&
                    (HubWire.SOUND_SETTINGS.equals(getSentFromPackage()) ||
                        HubWire.HOST.equals(getSentFromPackage()) ||
                        "com.xiaomi.bluetooth".equals(getSentFromPackage()))) {
                setFixedFromSystem(intent.getStringExtra("address"), intent.getBooleanExtra("enabled", false));
            }
        }
    };
    private final SharedPreferences.OnSharedPreferenceChangeListener configListener = (prefs, key) -> {
        if (key == null || BluetoothAudioWire.VENDOR_SPOOF_PREFERENCE.equals(key)) {
            BluetoothAudioNative.setVendorSpoofEnabled(
                prefs.getBoolean(BluetoothAudioWire.VENDOR_SPOOF_PREFERENCE, false));
        }
        if (key == null || "address".equals(key) || "enabled".equals(key)) main.post(this::refresh);
    };
    private final AudioManager.OnModeChangedListener modeListener = ignored -> refresh();
    private final AudioDeviceCallback devices = new AudioDeviceCallback() {
        @Override public void onAudioDevicesAdded(AudioDeviceInfo[] outputs) { refresh(); }
        @Override public void onAudioDevicesRemoved(AudioDeviceInfo[] outputs) { refresh(); }
    };
    private final BluetoothProfile.ServiceListener profileListener = new BluetoothProfile.ServiceListener() {
        @Override public void onServiceConnected(int type, BluetoothProfile connected) {
            synchronized (SpatialHost.this) {
                if (closed) {
                    adapter.closeProfileProxy(type, connected);
                    return;
                }
                if (type == BluetoothProfile.HEADSET) {
                    headsetProfile = connected;
                } else {
                    profile = connected;
                    refresh();
                }
            }
        }
        @Override public void onServiceDisconnected(int type) {
            synchronized (SpatialHost.this) {
                if (type == BluetoothProfile.HEADSET) {
                    headsetProfile = null;
                } else {
                    profile = null;
                    refresh();
                }
            }
        }
    };
    private final Runnable watchdog = new Runnable() {
        @Override public void run() {
            synchronized (SpatialHost.this) {
                if (client == null) return;
                if (SystemClock.elapsedRealtime() - lastPose > POSE_TIMEOUT_MS) {
                    stopTracking();
                } else {
                    refresh();
                    if (client != null) main.postDelayed(this, 250);
                }
            }
        }
    };

    private void start() {
        context.registerReceiver(bridge, new IntentFilter(SpatialWire.ACTION), SpatialWire.PERMISSION,
            main, Context.RECEIVER_EXPORTED);
        context.registerReceiver(renderPreference, new IntentFilter(BluetoothAudioWire.SET_FIXED), null,
            main, Context.RECEIVER_EXPORTED);
        IntentFilter routeFilter = new IntentFilter(ACTIVE_DEVICE_CHANGED);
        routeFilter.addAction(CODEC_CHANGED);
        routeFilter.addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED);
        context.registerReceiver(routes, routeFilter, android.Manifest.permission.BLUETOOTH_PRIVILEGED,
            main, Context.RECEIVER_EXPORTED);
        config.registerOnSharedPreferenceChangeListener(configListener);
        BluetoothAudioNative.setVendorSpoofEnabled(
            config.getBoolean(BluetoothAudioWire.VENDOR_SPOOF_PREFERENCE, false));
        audio.addOnModeChangedListener(context.getMainExecutor(), modeListener);
        audio.registerAudioDeviceCallback(devices, main);
        observeMediaRoute();
        refresh();
        adapter.getProfileProxy(context, profileListener, BluetoothProfile.A2DP);
        adapter.getProfileProxy(context, profileListener, BluetoothProfile.HEADSET);
        context.sendBroadcast(new Intent(BluetoothAudioWire.READY).setPackage(SpatialWire.APP));
        DiagnosticLog.i(TAG, "Bluetooth audio bridge ready");
    }

    private void observeMediaRoute() {
        try {
            Class<?> listener = Class.forName("android.media.AudioManager$OnDevicesForAttributesChangedListener");
            Method add = AudioManager.class.getMethod("addOnDevicesForAttributesChangedListener",
                AudioAttributes.class, java.util.concurrent.Executor.class, listener);
            removeRoutingListener = AudioManager.class.getMethod("removeOnDevicesForAttributesChangedListener", listener);
            Object callback = java.lang.reflect.Proxy.newProxyInstance(listener.getClassLoader(), new Class<?>[]{listener},
                (proxy, method, args) -> switch (method.getName()) {
                    case "onDevicesForAttributesChanged" -> { refresh(); yield null; }
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "toString" -> "HyperPods-X media route listener";
                    default -> null;
                });
            add.invoke(audio, SpatialOutputPreference.MEDIA, context.getMainExecutor(), callback);
            routingListener = callback;
        } catch (ReflectiveOperationException | RuntimeException error) {
            DiagnosticLog.w(TAG, "Media route listener unavailable", error);
        }
    }

    synchronized void refresh() {
        if (closed || !ReloadLifecycle.isActive()) return;
        String previousAddress = address;
        boolean previousRoute = route;
        boolean previousCodec = codec;
        boolean previousAvailable = available;
        boolean previousFixed = fixed;
        String target = config.getBoolean("enabled", false) ? config.getString("address", "") : "";
        if (!BluetoothAdapter.checkBluetoothAddress(target)) target = "";
        if (!address.equals(target)) {
            BluetoothAudioNative.setEnabled(false);
            stopTracking();
            address = target;
            attempted = "";
            fixed = preferences.getBoolean(BluetoothAudioWire.FIXED_PREFERENCE + ":" + address, false);
            BluetoothAudioNative.setTarget(address.isEmpty() ? 0 : Long.parseLong(address.replace(":", ""), 16));
        }
        route = false;
        codec = false;
        available = false;
        try {
            BluetoothDevice active = profile == null ? null : (BluetoothDevice) getActiveDevice.invoke(profile);
            if (active == null || !address.equalsIgnoreCase(active.getAddress())) {
                attempted = "";
                return;
            }
            route = audio.getMode() == AudioManager.MODE_NORMAL &&
                SpatialOutputPreference.isBoundMediaOutput(audio, address);
            BluetoothCodecStatus status = (BluetoothCodecStatus) getCodecStatus.invoke(profile, active);
            if (status == null) return;
            codec = BluetoothAudioCodecTypes.isAacEld(status.getCodecConfig());
            if (!codec) {
                BluetoothAudioNative.setEnabled(false);
                if (route && !attempted.equals(address) && BluetoothAudioNative.installed()) {
                    selectEld(active, status);
                }
                return;
            }
            int result = BluetoothAudioNative.status();
            available = (result & BluetoothAudioNative.ENCODER_READY) != 0 &&
                (result & BluetoothAudioNative.DOLBY_READY) != 0 && route && clearLegacyPreference();
        } catch (ReflectiveOperationException | RuntimeException error) {
            DiagnosticLog.w(TAG, "Bluetooth audio route unavailable", error);
        } finally {
            if (!available || !fixed) {
                if (client != null) stopTracking();
                BluetoothAudioNative.setEnabled(false);
            } else {
                BluetoothAudioNative.setEnabled(true);
            }
            if (!address.equals(previousAddress) || route != previousRoute || codec != previousCodec ||
                    available != previousAvailable || fixed != previousFixed) scheduleChangeNotice();
        }
    }

    private void selectEld(BluetoothDevice active, BluetoothCodecStatus status) throws ReflectiveOperationException {
        for (BluetoothCodecConfig candidate : status.getCodecsSelectableCapabilities()) {
            if (!BluetoothAudioCodecTypes.isAacEld(candidate)) continue;
            attempted = address;
            BluetoothCodecConfig preferred = new BluetoothCodecConfig.Builder()
                .setExtendedCodecType(candidate.getExtendedCodecType())
                .setCodecPriority(1_000_001)
                .setSampleRate(BluetoothCodecConfig.SAMPLE_RATE_48000)
                .setBitsPerSample(BluetoothCodecConfig.BITS_PER_SAMPLE_16)
                .setChannelMode(BluetoothCodecConfig.CHANNEL_MODE_STEREO)
                .build();
            setCodecConfigPreference.invoke(profile, active, preferred);
            DiagnosticLog.i(TAG, "Requested AAC-ELD for the bound AirPods");
            break;
        }
    }

    /** Migrates the per-device preference once and suppresses duplicate system rendering. */
    private boolean clearLegacyPreference() throws ReflectiveOperationException {
        Object device = legacy.a2dpDevice(address);
        boolean systemEnabled = legacy.isEnabled(system, device);
        String migrated = BluetoothAudioWire.LEGACY_SPATIAL_CLEARED + ":" + address;
        if (!preferences.getBoolean(migrated, false)) {
            if (!preferences.edit().putBoolean(migrated, true)
                    .putBoolean(BluetoothAudioWire.FIXED_PREFERENCE + ":" + address, systemEnabled).commit()) {
                return false;
            }
            fixed = systemEnabled;
        }
        if (!systemEnabled) return true;
        legacy.setEnabled(system, device, false);
        return !legacy.isEnabled(system, device);
    }

    private synchronized void setFixedFromSystem(String target, boolean enabled) {
        refresh();
        if (target != null && target.equalsIgnoreCase(address) && available) setFixed(enabled);
    }

    private boolean setFixed(boolean enabled) {
        if (!preferences.edit().putBoolean(BluetoothAudioWire.FIXED_PREFERENCE + ":" + address, enabled).commit()) {
            return false;
        }
        boolean changed = fixed != enabled;
        fixed = enabled;
        stopTracking();
        BluetoothAudioNative.setEnabled(enabled && available);
        if (changed) scheduleChangeNotice();
        return true;
    }

    private void scheduleChangeNotice() {
        main.removeCallbacks(announceChange);
        main.post(announceChange);
    }

    private void announceChange() {
        if (closed || !ReloadLifecycle.isActive()) return;
        try {
            BroadcastOptions options = BroadcastOptions.makeBasic();
            options.setShareIdentityEnabled(true);
            context.sendBroadcast(new Intent(BluetoothAudioWire.CHANGED).setPackage(SpatialWire.APP),
                null, options.toBundle());
        } catch (RuntimeException error) {
            DiagnosticLog.w(TAG, "Spatial state notice failed", error);
        }
    }

    private void startTracking(IBinder token) throws RemoteException {
        stopTracking();
        IBinder.DeathRecipient recipient = () -> main.post(() -> {
            synchronized (SpatialHost.this) {
                if (client == token) stopTracking();
            }
        });
        token.linkToDeath(recipient, 0);
        death = recipient;
        client = token;
        lastPose = SystemClock.elapsedRealtime();
        sequence = -1;
        main.postDelayed(watchdog, 250);
    }

    private void stopTracking() {
        if (client != null) {
            client.unlinkToDeath(death, 0);
            scheduleChangeNotice();
        }
        client = null;
        death = null;
        main.removeCallbacks(watchdog);
        BluetoothAudioNative.resetPose();
    }

    private boolean pose(Bundle request) {
        if (client == null || !client.equals(request.getBinder("client"))) return false;
        long captured = request.getLong("captured", 0);
        long age = SystemClock.elapsedRealtime() - captured;
        long next = request.getLong("sequence", -1);
        float[] vector = request.getFloatArray("vector");
        if (age < 0 || age > 250 || next <= sequence || vector == null || vector.length != 3) return false;
        double norm = 0;
        for (float angle : vector) {
            if (!Float.isFinite(angle)) return false;
            norm += angle * angle;
        }
        if (norm > 10.0) return false;
        BluetoothAudioNative.setPose(vector[0], vector[1], vector[2], captured);
        sequence = next;
        lastPose = SystemClock.elapsedRealtime();
        return true;
    }

    private synchronized Bundle execute(int operation, Bundle request) throws RemoteException {
        if (closed || !ReloadLifecycle.isActive()) return status(false, R.string.hook_motion_bridge_updated);
        if (operation != SpatialWire.POSE) refresh();
        String target = request.getString("address", "");
        if (address.isEmpty() || !address.equalsIgnoreCase(target)) {
            return status(false, R.string.hook_bound_earbuds_only);
        }
        if (operation == SpatialWire.POSE) {
            return pose(request) ? status(true, 0) : status(false, R.string.hook_pose_stale_invalid);
        }
        if (operation == SpatialWire.STOP) {
            if (client != null && client.equals(request.getBinder("client"))) stopTracking();
            return status(true, 0);
        }
        if (operation == SpatialWire.FIXED) {
            boolean enabled = request.getBoolean("enabled");
            if (enabled && !available) return status(false, unavailableStatus());
            return setFixed(enabled) ? status(true, 0) : status(false, R.string.hook_audio_preference_failed);
        }
        if (operation == SpatialWire.START) {
            IBinder token = request.getBinder("client");
            if (!available) return status(false, unavailableStatus());
            if (!fixed) return status(false, R.string.hook_enable_fixed_spatial_first);
            if (token == null) return status(false, R.string.hook_session_owner_missing);
            startTracking(token);
            return status(true, 0);
        }
        if (operation == SpatialWire.AUDIO_ROUTE) {
            boolean connect = request.getBoolean("connect", true);
            boolean ok = setAudioRoute(target, connect);
            return status(ok, ok ? 0 : R.string.hook_audio_request_failed);
        }
        if (operation != SpatialWire.QUERY) return status(false, R.string.hook_unknown_bridge_command);
        int nativeStatus = BluetoothAudioNative.status();
        Bundle response = status(true, available ? 0 : unavailableStatus());
        response.putBoolean("route", route);
        response.putBoolean("available", available);
        response.putBoolean("compatible", fixed);
        response.putBoolean("enabled", fixed && available);
        response.putBoolean("rendering", fixed && available && (nativeStatus & BluetoothAudioNative.RENDERING) != 0);
        response.putBoolean("nativeActive", client != null);
        response.putBoolean("headAvailable", client != null && (nativeStatus & BluetoothAudioNative.TRACKING) != 0);
        response.putString(BluetoothAudioWire.QUERY, codec ? "AAC-ELD" : "");
        response.putString("localMac", localBluetoothAddress());
        response.putBoolean("vendorSpoofInstalled", BluetoothAudioNative.vendorSpoofInstalled());
        return response;
    }

    private int unavailableStatus() {
        if (!BluetoothAudioNative.installed()) return R.string.hook_audio_stack_unavailable;
        if (!route) return R.string.hook_connect_and_select_output;
        return codec ? R.string.hook_dolby_not_ready : R.string.hook_aac_eld_not_ready;
    }

    private Bundle status(boolean ok, int resource) {
        Bundle response = new Bundle();
        response.putBoolean("ok", ok);
        if (resource != 0) response.putString("status", HookStrings.get(context, resource));
        return response;
    }

    private String localBluetoothAddress() {
        try {
            String local = adapter == null ? null : adapter.getAddress();
            return local != null && !local.equals("02:00:00:00:00:00") ? local : "";
        } catch (RuntimeException error) {
            return "";
        }
    }

    private boolean setAudioRoute(String deviceAddress, boolean connect) {
        if (adapter == null || deviceAddress == null || deviceAddress.isEmpty()) return false;
        BluetoothDevice device;
        try {
            device = adapter.getRemoteDevice(deviceAddress);
        } catch (IllegalArgumentException error) {
            return false;
        }
        boolean a2dpOk = applyProfileRoute(profile, device, connect, "A2DP");
        boolean hfpOk = applyProfileRoute(headsetProfile, device, connect, "HFP");
        if (connect) {
            try {
                // ACTIVE_DEVICE_ALL = 2 on Android BluetoothAdapter (@SystemApi).
                Method setActive = BluetoothAdapter.class.getMethod("setActiveDevice", BluetoothDevice.class, int.class);
                setActive.invoke(adapter, device, 2);
            } catch (ReflectiveOperationException | RuntimeException ignored) {}
        }
        return a2dpOk || hfpOk;
    }

    private boolean applyProfileRoute(BluetoothProfile proxy, BluetoothDevice device, boolean connect, String label) {
        if (proxy == null) return false;
        try {
            Method setPolicy = proxy.getClass().getMethod("setConnectionPolicy", BluetoothDevice.class, int.class);
            setPolicy.invoke(proxy, device, connect ? 100 : 0);
            if (connect) {
                Method connectMethod = proxy.getClass().getMethod("connect", BluetoothDevice.class);
                connectMethod.invoke(proxy, device);
            } else if (proxy.getConnectionState(device) != BluetoothProfile.STATE_DISCONNECTED) {
                try {
                    Method disconnectMethod = proxy.getClass().getMethod("disconnect", BluetoothDevice.class);
                    disconnectMethod.invoke(proxy, device);
                } catch (NoSuchMethodException ignored) {
                    // setConnectionPolicy(device, 0) already initiates disconnect on modern AOSP.
                }
            }
            return true;
        } catch (ReflectiveOperationException | RuntimeException error) {
            DiagnosticLog.w(TAG, "Audio route update failed for " + label, error);
            return false;
        }
    }

    private synchronized void close() {
        closed = true;
        BluetoothAudioNative.setEnabled(false);
        BluetoothAudioNative.setTarget(0);
        stopTracking();
        config.unregisterOnSharedPreferenceChangeListener(configListener);
        try { context.unregisterReceiver(bridge); } catch (IllegalArgumentException ignored) {}
        try { context.unregisterReceiver(renderPreference); } catch (IllegalArgumentException ignored) {}
        try { context.unregisterReceiver(routes); } catch (IllegalArgumentException ignored) {}
        audio.removeOnModeChangedListener(modeListener);
        audio.unregisterAudioDeviceCallback(devices);
        if (routingListener != null) {
            try { removeRoutingListener.invoke(audio, routingListener); }
            catch (ReflectiveOperationException | RuntimeException error) {
                DiagnosticLog.w(TAG, "Media route listener removal failed", error);
            }
        }
        if (profile != null) adapter.closeProfileProxy(BluetoothProfile.A2DP, profile);
        if (headsetProfile != null) adapter.closeProfileProxy(BluetoothProfile.HEADSET, headsetProfile);
        profile = null;
        headsetProfile = null;
        main.removeCallbacksAndMessages(null);
    }

    @Override protected boolean onTransact(int operation, Parcel data, Parcel reply, int flags) throws RemoteException {
        if (operation == INTERFACE_TRANSACTION) return super.onTransact(operation, data, reply, flags);
        if (Binder.getCallingUid() != appUid) throw new SecurityException("Unsupported caller");
        data.enforceInterface(SpatialWire.DESCRIPTOR);
        Bundle request = data.readBundle(getClass().getClassLoader());
        data.enforceNoDataAvail();
        long identity = Binder.clearCallingIdentity();
        Bundle response;
        try {
            response = execute(operation, request == null ? Bundle.EMPTY : request);
        } catch (RuntimeException | RemoteException error) {
            DiagnosticLog.w(TAG, "Bluetooth audio bridge request failed", error);
            response = status(false, R.string.hook_audio_request_failed);
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
        if (reply != null) {
            reply.writeNoException();
            reply.writeBundle(response);
        }
        return true;
    }
}
