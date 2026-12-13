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
import android.media.AudioPlaybackConfiguration;
import android.media.Spatializer;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.Process;
import android.os.RemoteException;
import android.os.SystemClock;
import com.hyper.podsrx.protocol.AdaptiveVolumePolicy;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Optional;

/** Connects the app's spatial controls and pose stream to the A2DP encoder. */
final class SpatialHost extends Binder {
    private static final String TAG = "HyperPods-Audio";
    private static final String ACTIVE_DEVICE_CHANGED = "android.bluetooth.a2dp.profile.action.ACTIVE_DEVICE_CHANGED";
    private static final String CODEC_CHANGED = "android.bluetooth.a2dp.profile.action.CODEC_CONFIG_CHANGED";
    private static final long POSE_TIMEOUT_MS = 800;
    private static final int ACTIVE_DEVICE_ALL = 2;
    private static final int CONNECTION_POLICY_UNAVAILABLE = Integer.MIN_VALUE;
    private static final int CONNECTION_POLICY_UNKNOWN = -1;
    private static final int CONNECTION_POLICY_FORBIDDEN = 0;
    private static final int CONNECTION_POLICY_ALLOWED = 100;
    private static final long AVRCP_SYNC_DELAY_MS = 350;
    private static final long PLAYING_SYNC_DELAY_MS = 200;
    private static final long AVRCP_MUTE_RETRY_MS = 250;
    private static final int AVRCP_MUTE_MAX_RETRIES = 6;

    private final Context context;
    private final SharedPreferences config;
    private final SharedPreferences preferences;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final AudioManager audio;
    private final Spatializer system;
    private final SpatialOutputPreference legacy;
    private final BluetoothAdapter adapter;
    private final int appUid;
    private final int systemUiUid;
    private final TakeoverPlaybackEvaluator playbackEvaluator = new TakeoverPlaybackEvaluator();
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
    private volatile Object avrcpService;
    private boolean avrcpReady;
    private boolean volumeRelinquished;
    private int lastAvrcpRequest = -1;
    private long lastAvrcpSent;
    private boolean pendingVolumeSync;
    private int volumeSyncEpoch;
    private volatile int audioGateMode = SpatialWire.GATE_ALLOW;
    private boolean playbackActive;
    private AudioManager.AudioPlaybackCallback playbackCallback;
    private final ThreadLocal<Boolean> internalProfileAction = ThreadLocal.withInitial(() -> Boolean.FALSE);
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
        systemUiUid = TakeoverPlaybackEvaluator.resolveSystemUiUid(context);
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
            int callerUid = getSentFromUid();
            boolean isBluetoothHub = callerUid == Process.BLUETOOTH_UID && HubWire.HOST.equals(getSentFromPackage());
            if (age < 0 || age > 1000 || !isBluetoothHub) return;
            Bundle result = new Bundle();
            result.putBinder("bridge", SpatialHost.this);
            setResultExtras(result);
            setResultCode(1);
        }
    };
    private final BroadcastReceiver routes = new BroadcastReceiver() {
        @Override public void onReceive(Context receiverContext, Intent intent) {
            onRouteBroadcast(intent);
        }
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
    private final BroadcastReceiver hubReadyReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context receiverContext, Intent intent) {
            if (closed || !ReloadLifecycle.isActive()) return;
            if (HubWire.READY.equals(intent.getAction())) {
                Compatibility.hubStarted(SystemClock.elapsedRealtime());
                if (playbackActive) announcePlaybackChange(true);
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
        context.registerReceiver(bridge, new IntentFilter(SpatialWire.ACTION), null,
            main, Context.RECEIVER_EXPORTED);
        context.registerReceiver(renderPreference, new IntentFilter(BluetoothAudioWire.SET_FIXED), null,
            main, Context.RECEIVER_EXPORTED);
        context.registerReceiver(hubReadyReceiver, new IntentFilter(HubWire.READY), null,
            main, Context.RECEIVER_EXPORTED);
        IntentFilter routeFilter = new IntentFilter(ACTIVE_DEVICE_CHANGED);
        routeFilter.addAction(CODEC_CHANGED);
        routeFilter.addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED);
        routeFilter.addAction(BluetoothA2dp.ACTION_PLAYING_STATE_CHANGED);
        routeFilter.addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED);
        context.registerReceiver(routes, routeFilter, android.Manifest.permission.BLUETOOTH_PRIVILEGED,
            main, Context.RECEIVER_EXPORTED);
        config.registerOnSharedPreferenceChangeListener(configListener);
        BluetoothAudioNative.setVendorSpoofEnabled(
            config.getBoolean(BluetoothAudioWire.VENDOR_SPOOF_PREFERENCE, false));
        audio.addOnModeChangedListener(context.getMainExecutor(), modeListener);
        audio.registerAudioDeviceCallback(devices, main);
        playbackActive = playbackEvaluator.hasTakeoverPlayback(
            audio.getActivePlaybackConfigurations(), audio, systemUiUid);
        AudioManager.AudioPlaybackCallback playback = new AudioManager.AudioPlaybackCallback() {
            @Override public void onPlaybackConfigChanged(List<AudioPlaybackConfiguration> configs) {
                if (closed || !ReloadLifecycle.isActive()) return;
                boolean next = playbackEvaluator.hasTakeoverPlayback(configs, audio, systemUiUid);
                if (next == playbackActive) return;
                playbackActive = next;
                announcePlaybackChange(next);
            }
        };
        try {
            audio.registerAudioPlaybackCallback(playback, main);
            playbackCallback = playback;
        } catch (RuntimeException error) {
            DiagnosticLog.w(TAG, "Bluetooth audio playback monitor unavailable", error);
        }
        observeMediaRoute();
        refresh();
        adapter.getProfileProxy(context, profileListener, BluetoothProfile.A2DP);
        adapter.getProfileProxy(context, profileListener, BluetoothProfile.HEADSET);
        sendAudioNotice(
            new Intent(BluetoothAudioWire.READY)
                .putExtra(BluetoothAudioWire.EXTRA_PLAYBACK_ACTIVE, playbackActive),
            "Bluetooth audio ready notice failed");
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
            audioGateMode = SpatialWire.GATE_ALLOW;
            cancelAvrcpVolumeSync();
            volumeRelinquished = false;
            avrcpReady = pendingVolumeSync = false;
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
        sendAudioNotice(new Intent(BluetoothAudioWire.CHANGED), "Spatial state notice failed");
    }

    private void announcePlaybackChange(boolean active) {
        if (closed || !ReloadLifecycle.isActive()) return;
        sendAudioNotice(
            new Intent(BluetoothAudioWire.PLAYBACK_CHANGED)
                .putExtra(BluetoothAudioWire.EXTRA_PLAYBACK_ACTIVE, active),
            "Bluetooth playback notice failed");
    }

    private void sendAudioNotice(Intent intent, String failureLog) {
        try {
            BroadcastOptions options = BroadcastOptions.makeBasic();
            options.setShareIdentityEnabled(true);
            context.sendBroadcast(
                intent.setPackage(HubWire.HOST).addFlags(Intent.FLAG_RECEIVER_FOREGROUND),
                null,
                options.toBundle());
        } catch (RuntimeException error) {
            DiagnosticLog.w(TAG, failureLog, error);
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
        if (operation == SpatialWire.PLAYBACK_QUERY) {
            Bundle response = status(true, 0);
            response.putBoolean(BluetoothAudioWire.EXTRA_PLAYBACK_ACTIVE, playbackActive);
            return response;
        }
        if (operation != SpatialWire.POSE && operation != SpatialWire.VOLUME) refresh();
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
        if (operation == SpatialWire.VOLUME) return onVolumeRequest(request);
        if (operation == SpatialWire.AUDIO_ROUTE) {
            boolean connect = request.getBoolean("connect", true);
            boolean ok = setAudioRoute(target, connect);
            return status(ok, ok ? 0 : R.string.hook_audio_request_failed);
        }
        if (operation == SpatialWire.AUDIO_GATE) {
            int mode = request.getInt("mode", SpatialWire.GATE_ALLOW);
            audioGateMode = (mode >= SpatialWire.GATE_ALLOW && mode <= SpatialWire.GATE_BLOCK_STEALTH_CONTROL)
                ? mode : SpatialWire.GATE_ALLOW;
            DiagnosticLog.i(TAG, "Updated Smart Routing audio gate mode=" + audioGateMode);
            return status(true, 0);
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
        if (connect) {
            audioGateMode = SpatialWire.GATE_ALLOW;
        } else {
            audioGateMode = SpatialWire.GATE_BLOCK_YIELDED;
        }
        boolean a2dpOk;
        boolean hfpOk;
        internalProfileAction.set(Boolean.TRUE);
        try {
            a2dpOk = applyProfileRoute(profile, BluetoothProfile.A2DP, device, connect, "A2DP");
            hfpOk = applyProfileRoute(headsetProfile, BluetoothProfile.HEADSET, device, connect, "HFP");
        } finally {
            internalProfileAction.set(Boolean.FALSE);
        }
        if (connect && (a2dpOk || hfpOk)) {
            pendingVolumeSync = true;
            try {
                // ACTIVE_DEVICE_ALL = 2 on Android BluetoothAdapter (@SystemApi).
                Method setActive = BluetoothAdapter.class.getMethod("setActiveDevice", BluetoothDevice.class, int.class);
                setActive.invoke(adapter, device, ACTIVE_DEVICE_ALL);
            } catch (ReflectiveOperationException | RuntimeException ignored) {}
        } else if (!connect) {
            pendingVolumeSync = false;
            avrcpReady = false;
            cancelAvrcpVolumeSync();
        }
        return a2dpOk || hfpOk;
    }

    synchronized boolean shouldBlockIncomingAudioProfile(BluetoothDevice device, boolean outgoing) {
        if (closed || !ReloadLifecycle.isActive() || device == null || address.isEmpty()) return false;
        if (!address.equalsIgnoreCase(device.getAddress())) return false;
        if (Boolean.TRUE.equals(internalProfileAction.get())) return false;
        int gate = audioGateMode;
        if (gate == SpatialWire.GATE_BLOCK_STEALTH_CONTROL) {
            DiagnosticLog.i(TAG, "Blocked profile admission during stealth AACP control (outgoing=" + outgoing + ")");
            return true;
        }
        if (outgoing) {
            if (gate == SpatialWire.GATE_BLOCK_YIELDED) {
                audioGateMode = SpatialWire.GATE_ALLOW;
                DiagnosticLog.i(TAG, "Cleared Smart Routing yield guard for outgoing profile connect");
            }
            return false;
        }
        if (gate != SpatialWire.GATE_BLOCK_YIELDED) return false;
        DiagnosticLog.i(TAG, "Blocked AirPods standby incoming audio profile reconnect while yielded");
        return true;
    }

    synchronized boolean shouldBlockExplicitProfileConnect(BluetoothDevice device) {
        if (closed || !ReloadLifecycle.isActive() || device == null || address.isEmpty()) return false;
        if (!address.equalsIgnoreCase(device.getAddress())) return false;
        if (Boolean.TRUE.equals(internalProfileAction.get())) return false;
        if (audioGateMode == SpatialWire.GATE_BLOCK_STEALTH_CONTROL) {
            DiagnosticLog.i(TAG, "Blocked explicit profile connect during stealth AACP control");
            return true;
        }
        return false;
    }

    synchronized void onAvrcpConnected(Object service, BluetoothDevice device) {
        if (closed || !ReloadLifecycle.isActive()) return;
        if (service != null) avrcpService = service;
        if (device == null || address.isEmpty() || !address.equalsIgnoreCase(device.getAddress())) return;
        avrcpReady = true;
        boolean playing = profile instanceof BluetoothA2dp a2dp && a2dp.isA2dpPlaying(device);
        pendingVolumeSync = !playing;
        scheduleAvrcpVolumeSync(device, AVRCP_SYNC_DELAY_MS);
    }

    synchronized void onAvrcpReported(Object service, int raw) {
        if (closed || !ReloadLifecycle.isActive() || service != avrcpService || raw < 0 || raw > 127
                || volumeRelinquished || !hasMediaRoute() || lastAvrcpRequest < 0) return;
        long age = SystemClock.elapsedRealtime() - lastAvrcpSent;
        if (age <= 1000) {
            DiagnosticLog.i(TAG, "AVRCP report=" + raw + " requested=" + lastAvrcpRequest + " ageMs=" + age);
        }
        lastAvrcpRequest = -1;
    }

    private synchronized void onRouteBroadcast(Intent intent) {
        refresh();
        if (closed || !ReloadLifecycle.isActive() || intent == null || address.isEmpty()) return;
        String action = intent.getAction();
        BluetoothDevice device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice.class);
        boolean matches = device != null && address.equalsIgnoreCase(device.getAddress());
        if (ACTIVE_DEVICE_CHANGED.equals(action)) {
            if (matches) {
                pendingVolumeSync = true;
                if (avrcpReady) scheduleAvrcpVolumeSync(device, AVRCP_SYNC_DELAY_MS);
            } else {
                pendingVolumeSync = false;
                cancelAvrcpVolumeSync();
            }
        } else if (BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED.equals(action) && matches) {
            int state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1);
            if (state == BluetoothProfile.STATE_CONNECTED) {
                pendingVolumeSync = true;
            } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                pendingVolumeSync = false;
                avrcpReady = false;
                cancelAvrcpVolumeSync();
            }
        } else if (BluetoothA2dp.ACTION_PLAYING_STATE_CHANGED.equals(action) && matches) {
            int state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1);
            if (state == BluetoothA2dp.STATE_PLAYING && pendingVolumeSync && avrcpReady) {
                pendingVolumeSync = false;
                scheduleAvrcpVolumeSync(device, PLAYING_SYNC_DELAY_MS);
            }
        } else if (BluetoothDevice.ACTION_ACL_DISCONNECTED.equals(action) && matches) {
            volumeRelinquished = false;
            audioGateMode = SpatialWire.GATE_ALLOW;
            pendingVolumeSync = false;
            avrcpReady = false;
            cancelAvrcpVolumeSync();
        }
    }

    private synchronized void cancelAvrcpVolumeSync() {
        lastAvrcpRequest = -1;
        volumeSyncEpoch++;
    }

    private synchronized void scheduleAvrcpVolumeSync(BluetoothDevice device, long delayMs) {
        int epoch = ++volumeSyncEpoch;
        int scheduledVolume = audio.isStreamMute(AudioManager.STREAM_MUSIC)
            ? -1 : audio.getStreamVolume(AudioManager.STREAM_MUSIC);
        main.postDelayed(() -> performAvrcpVolumeSync(device, epoch, scheduledVolume, AVRCP_MUTE_MAX_RETRIES), delayMs);
    }

    private synchronized void performAvrcpVolumeSync(
            BluetoothDevice device, int epoch, int scheduledVolume, int retriesLeft) {
        if (closed || !ReloadLifecycle.isActive() || epoch != volumeSyncEpoch) return;
        if (volumeRelinquished || audioGateMode != SpatialWire.GATE_ALLOW || !isBoundDeviceActive(device)) return;
        if (!hasMediaRoute() || audio.isStreamMute(AudioManager.STREAM_MUSIC)) {
            if (retriesLeft > 0) {
                main.postDelayed(
                    () -> performAvrcpVolumeSync(device, epoch, scheduledVolume, retriesLeft - 1),
                    AVRCP_MUTE_RETRY_MS);
            }
            return;
        }
        int current = audio.getStreamVolume(AudioManager.STREAM_MUSIC);
        if (scheduledVolume >= 0 && current != scheduledVolume) return;
        int max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        if (max <= 0) return;
        if (current > 0 && sendAvrcpVolume(device, current, Math.round(current * 127f / max))) {
            DiagnosticLog.i(TAG, "Resynced AVRCP absolute volume index=" + current + "/" + max);
        }
    }

    private boolean hasMediaRoute() {
        try {
            return audio.getMode() == AudioManager.MODE_NORMAL && SpatialOutputPreference.isBoundMediaOutput(audio, address);
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private Bundle onVolumeRequest(Bundle request) {
        BluetoothDevice device = adapter.getRemoteDevice(address);
        if (!config.getBoolean("enabled", false) || !address.equalsIgnoreCase(config.getString("address", ""))) {
            return status(false, 0);
        }
        if (request.containsKey("owned")) {
            volumeRelinquished = !request.getBoolean("owned");
            cancelAvrcpVolumeSync();
            pendingVolumeSync = !volumeRelinquished;
            if (pendingVolumeSync && avrcpReady) scheduleAvrcpVolumeSync(device, PLAYING_SYNC_DELAY_MS);
            return status(true, 0);
        }
        long age = SystemClock.elapsedRealtime() - request.getLong("received");
        int media = request.getInt("media", -1), call = request.getInt("call", -1);
        if (volumeRelinquished || age < 0 || age >= AdaptiveVolumePolicy.TARGET_TTL_MS
                || media < 0 || media > 100 || call < 0 || call > 100 || audio.isVolumeFixed()) return status(false, 0);
        boolean phone = HostAdaptiveVolume.isCallOutput(audio, address);
        if (audioGateMode != SpatialWire.GATE_ALLOW || (!phone && (!isBoundDeviceActive(device) || !hasMediaRoute()))) {
            return retryVolume();
        }
        int stream = phone ? AudioManager.STREAM_VOICE_CALL : AudioManager.STREAM_MUSIC;
        int max = audio.getStreamMaxVolume(stream);
        int before = audio.getStreamVolume(stream);
        if (max <= 0 || before == 0 || audio.isStreamMute(stream)) return retryVolume();
        int index;
        if (phone) {
            index = Math.max(audio.getStreamMinVolume(stream), Math.round(call * max / 100f));
            if (before != index) audio.setStreamVolume(stream, index, 0);
        } else {
            Object service = avrcpService != null ? avrcpService : resolveAvrcpTargetService();
            if (!supportsAbsolute(service, device)) return retryVolume();
            int raw = AdaptiveVolumePolicy.absolute(media);
            index = AdaptiveVolumePolicy.mediaIndex(raw, max);
            if (before != index) {
                try {
                    // Use the same per-device path as an accessory change. This also updates
                    // Android's per-headset cache and prevents a second outgoing AVRCP write.
                    Object manager = findField(service.getClass(), "mVolumeManager").get(service);
                    findMethod(manager.getClass(), "setVolume", BluetoothDevice.class, int.class)
                        .invoke(manager, device, raw);
                } catch (ReflectiveOperationException | RuntimeException error) {
                    DiagnosticLog.w(TAG, "Adaptive volume unavailable", error);
                    return status(false, 0);
                }
            }
            // Only echo an accepted index. AudioService may clamp or refuse a change.
            if (audio.getStreamVolume(stream) == index && isBoundDeviceActive(device) && hasMediaRoute()
                    && (index == 0 ? raw == 0 : !audio.isStreamMute(stream))) {
                cancelAvrcpVolumeSync();
                pendingVolumeSync = false;
                if (!sendAvrcpVolume(device, index, raw)) {
                    DiagnosticLog.w(TAG, "AVRCP target not delivered to service", null);
                }
            }
        }
        int after = audio.getStreamVolume(stream);
        Bundle reply = status(true, 0);
        reply.putInt("category", phone ? AdaptiveVolumePolicy.CALL : AdaptiveVolumePolicy.MEDIA);
        reply.putInt("before", before);
        reply.putInt("after", after);
        reply.putBoolean("accepted", index == after);
        DiagnosticLog.i(TAG, "Adaptive volume stream=" + stream + " index=" + before + "->" + after + "/" + max);
        return reply;
    }

    private Bundle retryVolume() {
        Bundle reply = status(false, 0);
        reply.putBoolean("retry", true);
        return reply;
    }

    private boolean isBoundDeviceActive(BluetoothDevice device) {
        if (device == null || address.isEmpty() || !address.equalsIgnoreCase(device.getAddress())) return false;
        if (profile == null) return false;
        try {
            BluetoothDevice active = (BluetoothDevice) getActiveDevice.invoke(profile);
            return active != null && address.equalsIgnoreCase(active.getAddress());
        } catch (ReflectiveOperationException | RuntimeException error) {
            return false;
        }
    }

    private boolean supportsAbsolute(Object service, BluetoothDevice device) {
        if (service == null) return false;
        try {
            return Boolean.TRUE.equals(findMethod(service.getClass(), "getAbsoluteVolumeSupported", BluetoothDevice.class)
                .invoke(service, device));
        } catch (NoSuchMethodException unavailable) {
            return avrcpReady;
        } catch (ReflectiveOperationException | RuntimeException error) {
            return false;
        }
    }

    private boolean sendAvrcpVolume(BluetoothDevice device, int index, int raw) {
        Object service = avrcpService != null ? avrcpService : resolveAvrcpTargetService();
        if (!supportsAbsolute(service, device)) return false;
        try {
            boolean exact = dispatchAvrcpVolume(service, device, index, raw);
            lastAvrcpRequest = exact ? raw : -1;
            lastAvrcpSent = SystemClock.elapsedRealtime();
            return true;
        } catch (ReflectiveOperationException | RuntimeException error) {
            DiagnosticLog.w(TAG, "AVRCP volume resync failed", error);
            return false;
        }
    }

    /** Returns true for a raw AVRCP write, false for a system-index fallback. */
    static boolean dispatchAvrcpVolume(Object service, BluetoothDevice device, int index, int raw)
            throws ReflectiveOperationException {
        try {
            // The manager deduplicates by cached index, even after a source switch.
            Object sender = findField(service.getClass(), "mNativeInterface").get(service);
            findMethod(sender.getClass(), "sendVolumeChanged", BluetoothDevice.class, int.class)
                .invoke(sender, device, raw);
            return true;
        } catch (NoSuchFieldException | NoSuchMethodException | IllegalAccessException ignored) {}
        try {
            findMethod(service.getClass(), "sendVolumeChangedNotStoreVolume", BluetoothDevice.class, int.class)
                .invoke(service, device, index);
        } catch (NoSuchMethodException | IllegalAccessException unavailable) {
            Object manager = findField(service.getClass(), "mVolumeManager").get(service);
            findMethod(manager.getClass(), "sendVolumeChanged", BluetoothDevice.class, int.class)
                .invoke(manager, device, index);
        }
        return false;
    }

    private Object resolveAvrcpTargetService() {
        ClassLoader loader = context.getClassLoader();
        try {
            Class<?> serviceClass = Class.forName("com.android.bluetooth.avrcp.AvrcpTargetService", false, loader);
            Object instance = unwrapOptional(findMethod(serviceClass, "get").invoke(null));
            if (instance != null) return instance;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {}
        try {
            Class<?> adapterClass = Class.forName("com.android.bluetooth.btservice.AdapterService", false, loader);
            Object adapterService = findMethod(adapterClass, "getAdapterService").invoke(null);
            if (adapterService != null) {
                return unwrapOptional(findMethod(adapterService.getClass(), "getAvrcpTargetService").invoke(adapterService));
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {}
        return null;
    }

    private boolean applyProfileRoute(
            BluetoothProfile proxy, int profileType, BluetoothDevice device, boolean connect, String label) {
        Object service = resolveProfileService(profileType);
        if (proxy == null && service == null) return false;
        try {
            if (connect) {
                int policy = getConnectionPolicy(proxy, service, device);
                if (policy == CONNECTION_POLICY_FORBIDDEN) {
                    DiagnosticLog.w(TAG, "Skipping " + label + " connect because connection policy is forbidden");
                    return false;
                }
                if (policy == CONNECTION_POLICY_UNKNOWN) {
                    setConnectionPolicy(proxy, service, device, CONNECTION_POLICY_ALLOWED);
                }
                int state = getConnectionState(proxy, service, device);
                if (state == BluetoothProfile.STATE_CONNECTED || state == BluetoothProfile.STATE_CONNECTING) {
                    return true;
                }
                return invokeProfileAction(proxy, service, "connect", device, label);
            }
            int state = getConnectionState(proxy, service, device);
            if (state == BluetoothProfile.STATE_DISCONNECTED) return true;
            // Never set CONNECTION_POLICY_FORBIDDEN here: it persists in Bluetooth settings and disables
            // the system "Phone calls" / "Media audio" toggles, blocking subsequent reconnections.
            if (invokeProfileAction(proxy, service, "disconnect", device, label)) return true;
            int after = getConnectionState(proxy, service, device);
            return after == BluetoothProfile.STATE_DISCONNECTED || after == BluetoothProfile.STATE_DISCONNECTING;
        } catch (RuntimeException error) {
            DiagnosticLog.w(TAG, "Audio route update failed for " + label, error);
            return false;
        }
    }

    private boolean invokeProfileAction(
            BluetoothProfile proxy, Object service, String action, BluetoothDevice device, String label) {
        Throwable lastError = null;
        for (Object target : new Object[]{proxy, service}) {
            if (target == null) continue;
            try {
                Method method = findMethod(target.getClass(), action, BluetoothDevice.class);
                Object result = method.invoke(target, device);
                if (!(result instanceof Boolean) || (Boolean) result) return true;
            } catch (ReflectiveOperationException | RuntimeException error) {
                lastError = error;
            }
        }
        if (lastError != null) {
            DiagnosticLog.w(TAG, "Audio route " + action + " failed for " + label, lastError);
        }
        return false;
    }

    private int getConnectionPolicy(BluetoothProfile proxy, Object service, BluetoothDevice device) {
        for (Object target : new Object[]{proxy, service}) {
            if (target == null) continue;
            try {
                Method method = findMethod(target.getClass(), "getConnectionPolicy", BluetoothDevice.class);
                Object result = method.invoke(target, device);
                if (result instanceof Integer policy) return policy;
            } catch (ReflectiveOperationException | RuntimeException ignored) {}
        }
        return CONNECTION_POLICY_UNAVAILABLE;
    }

    private void setConnectionPolicy(BluetoothProfile proxy, Object service, BluetoothDevice device, int policy) {
        for (Object target : new Object[]{proxy, service}) {
            if (target == null) continue;
            try {
                Method method = findMethod(target.getClass(), "setConnectionPolicy", BluetoothDevice.class, int.class);
                method.invoke(target, device, policy);
                return;
            } catch (ReflectiveOperationException | RuntimeException ignored) {}
        }
    }

    private int getConnectionState(BluetoothProfile proxy, Object service, BluetoothDevice device) {
        if (proxy != null) {
            try {
                return proxy.getConnectionState(device);
            } catch (RuntimeException ignored) {}
        }
        if (service != null) {
            try {
                Method method = findMethod(service.getClass(), "getConnectionState", BluetoothDevice.class);
                Object result = method.invoke(service, device);
                if (result instanceof Integer state) return state;
            } catch (ReflectiveOperationException | RuntimeException ignored) {}
        }
        return -1;
    }

    private Object resolveProfileService(int profileType) {
        String className;
        String getter;
        if (profileType == BluetoothProfile.A2DP) {
            className = "com.android.bluetooth.a2dp.A2dpService";
            getter = "getA2dpService";
        } else if (profileType == BluetoothProfile.HEADSET) {
            className = "com.android.bluetooth.hfp.HeadsetService";
            getter = "getHeadsetService";
        } else {
            return null;
        }
        ClassLoader loader = context.getClassLoader();
        try {
            Class<?> serviceClass = Class.forName(className, false, loader);
            Object instance = unwrapOptional(findMethod(serviceClass, getter).invoke(null));
            if (instance != null) return instance;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {}
        try {
            Class<?> adapterClass = Class.forName("com.android.bluetooth.btservice.AdapterService", false, loader);
            Object adapterService = findMethod(adapterClass, "getAdapterService").invoke(null);
            if (adapterService != null) {
                return unwrapOptional(findMethod(adapterService.getClass(), getter).invoke(adapterService));
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {}
        return null;
    }

    private static Method findMethod(Class<?> type, String name, Class<?>... params) throws NoSuchMethodException {
        try {
            return type.getMethod(name, params);
        } catch (NoSuchMethodException ignored) {
            for (Class<?> current = type; current != null; current = current.getSuperclass()) {
                try {
                    Method method = current.getDeclaredMethod(name, params);
                    method.setAccessible(true);
                    return method;
                } catch (NoSuchMethodException ignoredInner) {}
            }
            throw new NoSuchMethodException(type.getName() + "." + name);
        }
    }

    private static Field findField(Class<?> type, String name) throws NoSuchFieldException {
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            try {
                Field field = current.getDeclaredField(name);
                field.setAccessible(true);
                return field;
            } catch (NoSuchFieldException ignored) {}
        }
        throw new NoSuchFieldException(type.getName() + "." + name);
    }

    private static Object unwrapOptional(Object value) {
        return value instanceof Optional<?> optional ? optional.orElse(null) : value;
    }

    private synchronized void close() {
        closed = true;
        cancelAvrcpVolumeSync();
        avrcpReady = false;
        pendingVolumeSync = false;
        avrcpService = null;
        BluetoothAudioNative.setEnabled(false);
        BluetoothAudioNative.setTarget(0);
        stopTracking();
        config.unregisterOnSharedPreferenceChangeListener(configListener);
        try { context.unregisterReceiver(bridge); } catch (IllegalArgumentException ignored) {}
        try { context.unregisterReceiver(renderPreference); } catch (IllegalArgumentException ignored) {}
        try { context.unregisterReceiver(hubReadyReceiver); } catch (IllegalArgumentException ignored) {}
        try { context.unregisterReceiver(routes); } catch (IllegalArgumentException ignored) {}
        audio.removeOnModeChangedListener(modeListener);
        audio.unregisterAudioDeviceCallback(devices);
        if (playbackCallback != null) {
            try { audio.unregisterAudioPlaybackCallback(playbackCallback); }
            catch (RuntimeException ignored) {}
            playbackCallback = null;
        }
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
        if (Binder.getCallingUid() != Process.BLUETOOTH_UID) throw new SecurityException("Unsupported caller");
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
