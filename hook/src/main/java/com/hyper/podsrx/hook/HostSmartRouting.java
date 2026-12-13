package com.hyper.podsrx.hook;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothA2dp;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.view.KeyEvent;
import com.hyper.podsrx.protocol.AudioGateMode;
import com.hyper.podsrx.protocol.Battery;
import com.hyper.podsrx.protocol.ControlCommands;
import com.hyper.podsrx.protocol.Event;
import com.hyper.podsrx.protocol.HeadsetPresence;
import com.hyper.podsrx.protocol.OnDemandRoutingPolicy;
import com.hyper.podsrx.protocol.PlaybackWakeDecision;
import com.hyper.podsrx.protocol.Proximity;
import com.hyper.podsrx.protocol.Reading;
import com.hyper.podsrx.protocol.SmartRoutingAction;
import com.hyper.podsrx.protocol.SmartRoutingBannerEffect;
import com.hyper.podsrx.protocol.SmartRoutingCodec;
import com.hyper.podsrx.protocol.SmartRoutingPolicy;
import com.hyper.podsrx.protocol.SmartRoutingSnapshot;
import com.hyper.podsrx.protocol.SmartRoutingYieldBanner;
import com.hyper.podsrx.protocol.WakeIntent;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Host-resident Smart Routing coordinator inside {@code com.xiaomi.bluetooth}.
 * Owns multipoint takeover/yield decisions, stealth AACP-first wakes, standby retirement
 * when out of ear, screen-on pre-warm, and Super Island yield banners without app IPC.
 */
@SuppressLint("MissingPermission")
final class HostSmartRouting {
    private static final String TAG = "HyperPods-X";
    private static final String ACTIVE_DEVICE_CHANGED = "android.bluetooth.a2dp.profile.action.ACTIVE_DEVICE_CHANGED";

    private static final long YIELD_COOLDOWN_MS = 1_200L;
    private static final long COOLDOWN_RETRY_MARGIN_MS = 50L;
    private static final long DISCONNECT_PENDING_MS = 1_500L;
    private static final long TAKEOVER_AUDIO_SOURCE_GRACE_MS = 1_500L;
    private static final long CONNECT_AFTER_HIJACK_MS = 30L;
    private static final long UNMUTE_SETTLE_MS = 60L;
    private static final long TAKEOVER_MUTE_TIMEOUT_MS = 2_500L;
    private static final long WAKE_SETTLE_MS = 180L;
    private static final long ON_DEMAND_WAKE_EXPIRE_MS = 12_500L;
    private static final long PROXIMITY_FRESH_MS = 15_000L;
    private static final long SCREEN_ON_PREWARM_WINDOW_MS = 10_000L;

    interface HostBridge {
        String boundAddress();
        boolean isControlConnected();
        boolean isReadingBack();
        boolean hasPendingControlWork();
        Boolean lidOpen();
        Map<Integer, Reading> readings();
        long lastHeardAt();
        boolean writeAacp(byte[] packet);
        void beginVolumeClaim();
        void confirmVolumeSource();
        boolean enqueueAnc(int mode);
        String spatialLocalMac();
        boolean requestWake(WakeIntent intent, boolean manual, boolean reverse);
        boolean retireStandby();
        void touchStealthActivity();
        void showYieldIsland(String peerName);
        void dismissYieldIsland();
        void onSmartRoutingStateChanged();
    }

    private record PendingWake(boolean manual, boolean reverse, long requestedAtMs) {}

    private final Context context;
    private final SharedPreferences remotePrefs;
    private final AudioManager audio;
    private final SpatialBridgeClient spatialClient;
    private final HostBridge bridge;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final HandlerThread ioThread;
    private final Handler ioHandler;

    private final SmartRoutingPolicy policy = new SmartRoutingPolicy();
    private final OnDemandRoutingPolicy wakePolicy;
    private final SmartRoutingYieldBanner yieldBanner = new SmartRoutingYieldBanner();

    private volatile boolean closed;
    private boolean audioStateKnown;
    private boolean audioReady;
    private int wearCount = -1;
    private boolean lastKnownOutOfEar;
    private long screenOnPreWarmUntil;
    private long yieldCooldownUntil;
    private long takeOverGraceUntil;
    private long disconnectPendingUntil;
    private boolean mutedForTakeOver;
    private boolean hostMusicActive;
    private PendingWake pendingWake;
    private Proximity latestProximity;
    private long latestProximityAt;
    private boolean lidStealthPreWarm;
    private boolean ownsSeen;
    private boolean peersSeen;
    private boolean receiverRegistered;

    private final Runnable unmuteTimeout = this::unmuteAfterTakeOver;
    private final Runnable retryPlaybackAfterCooldown = this::retryPendingPlayback;
    private final Runnable playbackDebounceRunnable = this::evaluateDebouncedPlayback;
    private final Runnable settleWakeRunnable = this::executePendingTakeOver;
    private final Runnable expireWakeRunnable = this::expirePendingWake;
    private final Runnable standbyRetireRunnable = this::maybeRetireStandby;

    private final BroadcastReceiver systemReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent intent) {
            if (closed || !ReloadLifecycle.isActive() || intent == null) return;
            String action = intent.getAction();
            if (action == null) return;
            if (BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED.equals(action)) {
                BluetoothDevice device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice.class);
                if (device == null || !device.getAddress().equalsIgnoreCase(bridge.boundAddress())) return;
                int state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, BluetoothProfile.STATE_DISCONNECTED);
                if (state == BluetoothProfile.STATE_CONNECTED) {
                    audioStateKnown = true;
                    audioReady = true;
                    onAudioRouteConnected();
                } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                    audioStateKnown = true;
                    audioReady = false;
                    onAudioRouteDisconnected();
                }
            } else if (ACTIVE_DEVICE_CHANGED.equals(action)) {
                BluetoothDevice device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice.class);
                if (device != null && device.getAddress().equalsIgnoreCase(bridge.boundAddress())) {
                    onAudioRouteActive();
                }
            } else if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                onScreenOff();
            } else if (Intent.ACTION_SCREEN_ON.equals(action)) {
                onScreenOn();
            }
        }
    };

    HostSmartRouting(Context context, SharedPreferences remotePrefs, SpatialBridgeClient spatialClient,
            OnDemandRoutingPolicy wakePolicy, HostBridge bridge) {
        this.context = context.getApplicationContext();
        this.remotePrefs = remotePrefs;
        this.audio = this.context.getSystemService(AudioManager.class);
        this.spatialClient = spatialClient;
        this.wakePolicy = wakePolicy;
        this.bridge = bridge;
        this.ioThread = new HandlerThread("hyperpods-smart-routing-io");
        this.ioThread.start();
        this.ioHandler = new Handler(ioThread.getLooper());

        IntentFilter filter = new IntentFilter();
        filter.addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED);
        filter.addAction(ACTIVE_DEVICE_CHANGED);
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        this.context.registerReceiver(systemReceiver, filter, null, main, Context.RECEIVER_EXPORTED);
        this.receiverRegistered = true;

        ReloadLifecycle.add(this::close);
    }

    String localBluetoothMac() {
        BluetoothManager manager = context.getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        if (adapter != null) {
            try {
                String mac = adapter.getAddress();
                if (SmartRoutingCodec.INSTANCE.isValidMac(mac == null ? "" : mac)) return mac;
            } catch (RuntimeException ignored) {}
        }
        String fallback = bridge.spatialLocalMac();
        return SmartRoutingCodec.INSTANCE.isValidMac(fallback == null ? "" : fallback) ? fallback : "";
    }

    boolean isYieldedToPeer() {
        return policy.snapshot(localBluetoothMac()).getYieldedToPeer();
    }

    boolean isStandby() {
        SmartRoutingSnapshot snap = policy.snapshot(localBluetoothMac());
        return snap.getYieldedToPeer() || snap.getAudioSourceIsRemote();
    }

    void onStealthActivity() {
        onMain(this::scheduleStandbyRetirementCheck);
    }

    int statusCode() {
        SmartRoutingSnapshot snap = policy.snapshot(localBluetoothMac());
        if (snap.getYieldedToPeer()) return 2;
        if (snap.getOwnsConnection() != null && snap.getOwnsConnection()) return 1;
        return 0;
    }

    boolean isStealthAwake() {
        return !bridge.boundAddress().isEmpty() && isSmartRoutingEnabled();
    }

    void onConnectionChanged(boolean connected, boolean forReadback) {
        onMain(() -> {
            if (!connected) {
                if (forReadback) return;
                lidStealthPreWarm = false;
                unmuteAfterTakeOver();
                main.removeCallbacks(retryPlaybackAfterCooldown);
                main.removeCallbacks(standbyRetireRunnable);
                main.removeCallbacks(settleWakeRunnable);
                policy.reset();
                ownsSeen = false;
                peersSeen = false;
                lastKnownOutOfEar = (wearCount == 0);
                wearCount = -1;
                applyBanner(yieldBanner.onReclaimedOrDisconnected());
                yieldCooldownUntil = 0L;
                takeOverGraceUntil = 0L;
                disconnectPendingUntil = 0L;
                bridge.onSmartRoutingStateChanged();
                return;
            }
            if (!forReadback) {
                ownsSeen = false;
                peersSeen = false;
            }
            lastKnownOutOfEar = false;
            screenOnPreWarmUntil = 0L;
            if (pendingWake != null) {
                main.removeCallbacks(settleWakeRunnable);
                main.postDelayed(settleWakeRunnable, WAKE_SETTLE_MS);
            }
            scheduleStandbyRetirementCheck();
        });
    }

    void onPageFailed() {
        onMain(() -> {
            lidStealthPreWarm = false;
            clearPendingWake();
        });
    }

    void onLidClosed() {
        onMain(() -> lidStealthPreWarm = false);
    }

    void prepareDirectAudioConnect() {
        onMain(() -> {
            lidStealthPreWarm = false;
            screenOnPreWarmUntil = 0L;
            synchronized (wakePolicy) {
                wakePolicy.onReclaimedOrAudioConnected();
            }
        });
    }

    void startLidStealthPreWarm() {
        onMain(() -> {
            if (!canOperate() || bridge.isControlConnected() || isAudioConnected()) return;
            lidStealthPreWarm = true;
            screenOnPreWarmUntil = 0L;
            String addr = bridge.boundAddress();
            ioHandler.post(() -> {
                if (spatialClient != null) spatialClient.setAudioGate(addr, AudioGateMode.BLOCK_STEALTH_CONTROL);
                bridge.requestWake(WakeIntent.STEALTH_CONTROL, false, false);
            });
            scheduleStandbyRetirementCheck();
        });
    }

    void onWearing(Event.Wearing event) {
        if (event == null) return;
        onMain(() -> {
            int previous = wearCount;
            wearCount = event.getInEarCount();
            if (wearCount > 0) {
                lastKnownOutOfEar = false;
                if (lidStealthPreWarm && canOperate() && !isAudioConnected() && !isYieldedToPeer()
                        && !policy.isRemoteCallActive(localBluetoothMac())
                        && !PopupDriver.hasCompetingBluetoothOutput(context, bridge.boundAddress())) {
                    lidStealthPreWarm = false;
                    DiagnosticLog.i(TAG, "Promoting SmartRouting lid stealth pre-warm on wearing");
                    takeOver(false, false);
                    return;
                }
            } else if (previous > 0) {
                synchronized (wakePolicy) {
                    wakePolicy.touchStandbyGrace(SystemClock.elapsedRealtime());
                }
            }
            scheduleStandbyRetirementCheck();
        });
    }

    void onProximityStatus(Proximity status) {
        onMain(() -> {
            if (closed || status == null) return;
            latestProximity = status;
            latestProximityAt = SystemClock.elapsedRealtime();
            if (Boolean.TRUE.equals(bridge.lidOpen())) {
                lastKnownOutOfEar = false;
            }
            if (lidStealthPreWarm && status.getInEar() && !status.getRemoteAudioActive()
                    && canOperate() && !isAudioConnected() && !isYieldedToPeer()
                    && !PopupDriver.hasCompetingBluetoothOutput(context, bridge.boundAddress())) {
                lidStealthPreWarm = false;
                DiagnosticLog.i(TAG, "Promoting SmartRouting lid stealth pre-warm on BLE in-ear");
                takeOver(false, false);
                return;
            }
            if (screenOnPreWarmUntil > SystemClock.elapsedRealtime()) {
                maybePreWarmOnScreenOn();
            }
        });
    }

    void onProximityHeard() {
        onMain(() -> {
            if (closed) return;
            if (Boolean.TRUE.equals(bridge.lidOpen())) {
                lastKnownOutOfEar = false;
            }
            if (screenOnPreWarmUntil > SystemClock.elapsedRealtime()) {
                maybePreWarmOnScreenOn();
            }
        });
    }

    void onConnectedDevices(Event.ConnectedDevices event) {
        if (event == null) return;
        onMain(() -> {
            if (!isActive()) return;
            String selfMac = localBluetoothMac();
            List<SmartRoutingAction> actions = policy.onConnectedDevices(selfMac, event);
            peersSeen = true;
            bridge.onSmartRoutingStateChanged();
            dispatch(actions);
            if (pendingWake != null && (ownsSeen || peersSeen)) {
                main.removeCallbacks(settleWakeRunnable);
                executePendingTakeOver();
            }
        });
    }

    void onControl(Event.Control event) {
        if (event == null || event.getId() != SmartRoutingCodec.OWNS_CONNECTION_ID) return;
        onMain(() -> {
            if (!isActive()) return;
            String selfMac = localBluetoothMac();
            List<SmartRoutingAction> actions = policy.onControl(event);
            SmartRoutingSnapshot snap = policy.snapshot(selfMac);
            ownsSeen = true;
            long now = SystemClock.elapsedRealtime();
            if (Boolean.TRUE.equals(snap.getOwnsConnection())) {
                synchronized (wakePolicy) { wakePolicy.onReclaimedOrAudioConnected(); }
                applyBanner(yieldBanner.onReclaimedOrDisconnected());
            } else if (snap.getYieldedToPeer()) {
                synchronized (wakePolicy) { wakePolicy.onYielded(now); }
            }
            bridge.onSmartRoutingStateChanged();
            dispatch(actions);
            if (pendingWake != null && peersSeen) {
                main.removeCallbacks(settleWakeRunnable);
                executePendingTakeOver();
            }
            scheduleStandbyRetirementCheck();
        });
    }

    void onAudioSource(Event.AudioSource event) {
        if (event == null) return;
        onMain(() -> {
            if (!isActive()) return;
            String selfMac = localBluetoothMac();
            boolean remoteEvent = event.getState() != 0 && !event.getMac().isEmpty()
                && !selfMac.isEmpty() && !event.getMac().equalsIgnoreCase(selfMac);
            if (!remoteEvent) takeOverGraceUntil = 0L;
            if (event.getState() != 0 && !selfMac.isEmpty() && selfMac.equalsIgnoreCase(event.getMac())) {
                bridge.confirmVolumeSource();
            }
            boolean suppressYield = remoteEvent && SystemClock.elapsedRealtime() < takeOverGraceUntil;
            boolean localAudio = isAudioConnected() && SystemClock.elapsedRealtime() >= disconnectPendingUntil;
            List<SmartRoutingAction> actions = policy.onAudioSource(selfMac, event, localAudio, suppressYield);
            SmartRoutingSnapshot snap = policy.snapshot(selfMac);
            if (snap.getYieldedToPeer()) {
                synchronized (wakePolicy) { wakePolicy.onYielded(SystemClock.elapsedRealtime()); }
            }
            bridge.onSmartRoutingStateChanged();
            dispatch(actions);
            scheduleStandbyRetirementCheck();
        });
    }

    void onSmartRouting(Event.SmartRouting event) {
        if (event == null) return;
        onMain(() -> {
            if (!isActive()) return;
            String selfMac = localBluetoothMac();
            List<SmartRoutingAction> actions = policy.onSmartRouting(event);
            SmartRoutingSnapshot snap = policy.snapshot(selfMac);
            if (snap.getYieldedToPeer()) {
                synchronized (wakePolicy) { wakePolicy.onYielded(SystemClock.elapsedRealtime()); }
            }
            bridge.onSmartRoutingStateChanged();
            dispatch(actions);
            scheduleStandbyRetirementCheck();
        });
    }

    void onWakeRequest(boolean takeOver, String command, int value) {
        onMain(() -> {
            if (!canOperate()) return;
            if (takeOver) {
                takeOver(true, false);
                return;
            }
            if ("anc".equals(command) && value >= 1 && value <= 4) {
                bridge.enqueueAnc(value);
                scheduleStandbyRetirementCheck();
                return;
            }
            if (bridge.isControlConnected() || bridge.isReadingBack()) {
                bridge.touchStealthActivity();
                scheduleStandbyRetirementCheck();
                return;
            }
            String addr = bridge.boundAddress();
            ioHandler.post(() -> {
                if (spatialClient != null) spatialClient.setAudioGate(addr, AudioGateMode.BLOCK_STEALTH_CONTROL);
                bridge.requestWake(WakeIntent.STEALTH_CONTROL, true, false);
            });
            scheduleStandbyRetirementCheck();
        });
    }

    void takeOver(boolean manual, boolean reverse) {
        onMain(() -> {
            if (!canOperate()) return;
            String selfMac = localBluetoothMac();
            if (!SmartRoutingCodec.INSTANCE.isValidMac(selfMac)) return;
            boolean localAudio = isAudioConnected();
            if (!bridge.isControlConnected()) {
                if (bridge.isReadingBack()) {
                    if (localAudio && !manual && !reverse) return;
                    long now = SystemClock.elapsedRealtime();
                    pendingWake = new PendingWake(manual, reverse, now);
                    main.removeCallbacks(expireWakeRunnable);
                    main.postDelayed(expireWakeRunnable, ON_DEMAND_WAKE_EXPIRE_MS);
                    return;
                }
                beginOnDemandTakeOver(manual, reverse);
                return;
            }
            if (!manual && !reverse && !isReadyForAutoTakeOver()) return;
            List<SmartRoutingAction> actions = policy.requestTakeOver(selfMac, manual, reverse, localAudio);
            bridge.onSmartRoutingStateChanged();
            if (!actions.isEmpty()) {
                synchronized (wakePolicy) { wakePolicy.onReclaimedOrAudioConnected(); }
                takeOverGraceUntil = SystemClock.elapsedRealtime() + TAKEOVER_AUDIO_SOURCE_GRACE_MS;
                boolean connectsAudio = actions.stream().anyMatch(a -> a instanceof SmartRoutingAction.ConnectAudio);
                if (!localAudio && connectsAudio) {
                    muteDuringTakeOver();
                }
            }
            dispatch(actions);
            scheduleStandbyRetirementCheck();
        });
    }

    void onHostAudioActivity(boolean musicActive, boolean enteringCall) {
        onMain(() -> {
            hostMusicActive = musicActive;
            if (!canOperate()) return;
            long now = SystemClock.elapsedRealtime();
            HeadsetPresence presence = currentPresence(now);
            PlaybackWakeDecision decision;
            synchronized (wakePolicy) {
                decision = wakePolicy.evaluatePlaybackActivity(
                    musicActive, enteringCall, presence, bridge.isControlConnected(), now);
            }
            if (decision instanceof PlaybackWakeDecision.None) {
                if (!musicActive) main.removeCallbacks(playbackDebounceRunnable);
            } else if (decision instanceof PlaybackWakeDecision.DebounceWait wait) {
                main.removeCallbacks(playbackDebounceRunnable);
                main.postDelayed(playbackDebounceRunnable, wait.getDelayMs());
            } else if (decision instanceof PlaybackWakeDecision.WakeTakeOver) {
                triggerAutoTakeOver(enteringCall);
            }
        });
    }

    private void onAudioRouteConnected() {
        disconnectPendingUntil = 0L;
        synchronized (wakePolicy) { wakePolicy.onReclaimedOrAudioConnected(); }
        scheduleStandbyRetirementCheck();
        if (!isActive()) return;
        if (SystemClock.elapsedRealtime() < takeOverGraceUntil) return;
        String selfMac = localBluetoothMac();
        List<SmartRoutingAction> actions = policy.onLocalAudioConnected(selfMac);
        if (actions.isEmpty()) return;
        bridge.onSmartRoutingStateChanged();
        dispatch(actions);
        scheduleStandbyRetirementCheck();
    }

    private void onAudioRouteDisconnected() {
        disconnectPendingUntil = 0L;
        if (policy.snapshot(localBluetoothMac()).getYieldedToPeer()) {
            synchronized (wakePolicy) { wakePolicy.onYielded(SystemClock.elapsedRealtime()); }
        }
        scheduleStandbyRetirementCheck();
    }

    private void onScreenOff() {
        screenOnPreWarmUntil = 0L;
        if (!canOperate()) return;
        main.removeCallbacks(playbackDebounceRunnable);
    }

    private void onScreenOn() {
        if (!canOperate()) return;
        if (bridge.isControlConnected() || isAudioConnected() || pendingWake != null) return;
        screenOnPreWarmUntil = SystemClock.elapsedRealtime() + SCREEN_ON_PREWARM_WINDOW_MS;
        maybePreWarmOnScreenOn();
    }

    private void maybePreWarmOnScreenOn() {
        if (!canOperate() || bridge.isControlConnected() || isAudioConnected() || pendingWake != null) {
            screenOnPreWarmUntil = 0L;
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (now > screenOnPreWarmUntil || lastKnownOutOfEar) return;
        HeadsetPresence presence = currentPresence(now);
        if (presence.getAllInCase() || !presence.allowsAutoAudioTakeOver(now, false, HeadsetPresence.PRESENCE_FRESH_MS)) {
            return;
        }
        screenOnPreWarmUntil = 0L;
        String addr = bridge.boundAddress();
        ioHandler.post(() -> {
            if (spatialClient != null) spatialClient.setAudioGate(addr, AudioGateMode.BLOCK_STEALTH_CONTROL);
            bridge.requestWake(WakeIntent.STEALTH_CONTROL, false, false);
        });
        scheduleStandbyRetirementCheck();
    }

    private void onAudioRouteActive() {
        if (!mutedForTakeOver) return;
        main.removeCallbacks(unmuteTimeout);
        main.postDelayed(unmuteTimeout, UNMUTE_SETTLE_MS);
    }

    private void evaluateDebouncedPlayback() {
        if (closed || !hostMusicActive || !canOperate()) return;
        long now = SystemClock.elapsedRealtime();
        HeadsetPresence presence = currentPresence(now);
        PlaybackWakeDecision decision;
        synchronized (wakePolicy) {
            decision = wakePolicy.evaluatePlaybackActivity(true, false, presence, bridge.isControlConnected(), now);
        }
        if (decision instanceof PlaybackWakeDecision.WakeTakeOver) {
            triggerAutoTakeOver(false);
        }
    }

    private void triggerAutoTakeOver(boolean enteringCall) {
        long remainingCooldown = yieldCooldownUntil - SystemClock.elapsedRealtime();
        boolean ready = enteringCall || isReadyForAutoTakeOver();
        if (!ready) return;
        if (!enteringCall && remainingCooldown > 0) {
            main.removeCallbacks(retryPlaybackAfterCooldown);
            main.postDelayed(retryPlaybackAfterCooldown, remainingCooldown + COOLDOWN_RETRY_MARGIN_MS);
            return;
        }
        takeOver(false, false);
    }

    private void retryPendingPlayback() {
        if (closed || !hostMusicActive || !canOperate()) return;
        if (SystemClock.elapsedRealtime() < yieldCooldownUntil) return;
        long now = SystemClock.elapsedRealtime();
        HeadsetPresence presence = currentPresence(now);
        PlaybackWakeDecision decision;
        synchronized (wakePolicy) {
            decision = wakePolicy.evaluatePlaybackActivity(true, false, presence, bridge.isControlConnected(), now);
        }
        if (decision instanceof PlaybackWakeDecision.WakeTakeOver) {
            takeOver(false, false);
        }
    }

    private void beginOnDemandTakeOver(boolean manual, boolean reverse) {
        long now = SystemClock.elapsedRealtime();
        pendingWake = new PendingWake(manual, reverse, now);
        main.removeCallbacks(expireWakeRunnable);
        main.postDelayed(expireWakeRunnable, ON_DEMAND_WAKE_EXPIRE_MS);
        String addr = bridge.boundAddress();
        boolean idleNoRemotePeers = latestProximity != null
            && (now - latestProximityAt) < PROXIMITY_FRESH_MS
            && latestProximity.getSourceCount() == 0
            && !latestProximity.getRemoteAudioActive();
        ioHandler.post(() -> {
            if (spatialClient != null) {
                spatialClient.setAudioGate(
                    addr,
                    idleNoRemotePeers ? AudioGateMode.ALLOW : AudioGateMode.BLOCK_STEALTH_CONTROL
                );
            }
            if (idleNoRemotePeers) {
                PopupDriver.reconnectProfiles(context, addr);
            }
            if (!bridge.requestWake(WakeIntent.AUDIO_TAKEOVER, manual, reverse)) {
                onMain(this::clearPendingWake);
            }
        });
    }

    private void executePendingTakeOver() {
        PendingWake pending = pendingWake;
        if (pending == null) return;
        clearPendingWake();
        if (!bridge.isControlConnected() || !canOperate()) return;
        String selfMac = localBluetoothMac();
        if (!pending.manual() && !pending.reverse() && policy.isRemoteCallActive(selfMac)) {
            synchronized (wakePolicy) { wakePolicy.onYielded(SystemClock.elapsedRealtime()); }
            String addr = bridge.boundAddress();
            ioHandler.post(() -> {
                if (spatialClient != null) spatialClient.setAudioGate(addr, AudioGateMode.BLOCK_YIELDED);
            });
            scheduleStandbyRetirementCheck();
            return;
        }
        takeOver(pending.manual(), pending.reverse());
    }

    private void expirePendingWake() {
        PendingWake pending = pendingWake;
        if (pending == null) return;
        if (SystemClock.elapsedRealtime() - pending.requestedAtMs() >= ON_DEMAND_WAKE_EXPIRE_MS) {
            clearPendingWake();
        }
    }

    private void clearPendingWake() {
        pendingWake = null;
        main.removeCallbacks(settleWakeRunnable);
        main.removeCallbacks(expireWakeRunnable);
    }

    private void scheduleStandbyRetirementCheck() {
        main.removeCallbacks(standbyRetireRunnable);
        Long delayMs;
        synchronized (wakePolicy) {
            delayMs = wakePolicy.standbyRetireDelayMs(
                bridge.isControlConnected(),
                isAudioConnected(),
                pendingWake != null || bridge.hasPendingControlWork(),
                SystemClock.elapsedRealtime(),
                wearCount > 0
            );
        }
        if (delayMs != null) {
            main.postDelayed(standbyRetireRunnable, delayMs);
        }
    }

    private void maybeRetireStandby() {
        if (closed || !canOperate()) return;
        Long delayMs;
        synchronized (wakePolicy) {
            delayMs = wakePolicy.standbyRetireDelayMs(
                bridge.isControlConnected(),
                isAudioConnected(),
                pendingWake != null || bridge.hasPendingControlWork(),
                SystemClock.elapsedRealtime(),
                wearCount > 0
            );
        }
        if (delayMs == null) return;
        if (delayMs > 0L) {
            main.postDelayed(standbyRetireRunnable, delayMs);
            return;
        }
        String addr = bridge.boundAddress();
        ioHandler.post(() -> {
            if (spatialClient != null) spatialClient.setAudioGate(addr, AudioGateMode.ALLOW);
            bridge.retireStandby();
        });
    }

    private void dispatch(List<SmartRoutingAction> actions) {
        if (actions == null || actions.isEmpty()) return;
        List<SmartRoutingAction> async = new ArrayList<>();
        for (SmartRoutingAction action : actions) {
            if (action instanceof SmartRoutingAction.Send) {
                async.add(action);
            } else if (action instanceof SmartRoutingAction.PauseLocalMedia) {
                main.removeCallbacks(retryPlaybackAfterCooldown);
                if (pauseLocalMedia()) {
                    yieldCooldownUntil = SystemClock.elapsedRealtime() + YIELD_COOLDOWN_MS;
                }
            } else if (action instanceof SmartRoutingAction.DisconnectAudio) {
                unmuteAfterTakeOver();
                takeOverGraceUntil = 0L;
                disconnectPendingUntil = SystemClock.elapsedRealtime() + DISCONNECT_PENDING_MS;
                async.add(action);
            } else if (action instanceof SmartRoutingAction.ConnectAudio) {
                disconnectPendingUntil = 0L;
                async.add(action);
            } else if (action instanceof SmartRoutingAction.YieldedToPeer yielded) {
                applyBanner(yieldBanner.onYield(yielded.getPeerHint(), yielded.getReversed(), SystemClock.elapsedRealtime()));
            } else if (action instanceof SmartRoutingAction.ClaimedAudio) {
                bridge.beginVolumeClaim();
                applyBanner(yieldBanner.onReclaimedOrDisconnected());
            }
        }
        if (async.isEmpty()) return;
        String addr = bridge.boundAddress();
        ioHandler.post(() -> {
            boolean sentPackets = false;
            for (SmartRoutingAction action : async) {
                if (action instanceof SmartRoutingAction.Send send) {
                    for (byte[] packet : send.getPackets()) {
                        bridge.writeAacp(packet);
                    }
                    sentPackets = true;
                } else if (action instanceof SmartRoutingAction.DisconnectAudio) {
                    if (spatialClient != null) spatialClient.setAudioRoute(addr, false);
                } else if (action instanceof SmartRoutingAction.ConnectAudio) {
                    if (sentPackets) {
                        try { Thread.sleep(CONNECT_AFTER_HIJACK_MS); } catch (InterruptedException ignored) {}
                    }
                    if (spatialClient != null) {
                        spatialClient.setAudioRoute(addr, true);
                    }
                }
            }
        });
    }

    private boolean pauseLocalMedia() {
        if (audio == null || !audio.isMusicActive()) return false;
        long now = SystemClock.uptimeMillis();
        try {
            audio.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE, 0));
            audio.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE, 0));
            return true;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private void muteDuringTakeOver() {
        if (mutedForTakeOver || audio == null || audio.isStreamMute(AudioManager.STREAM_MUSIC)) return;
        try {
            audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0);
            mutedForTakeOver = true;
            main.removeCallbacks(unmuteTimeout);
            main.postDelayed(unmuteTimeout, TAKEOVER_MUTE_TIMEOUT_MS);
        } catch (RuntimeException ignored) {}
    }

    private void unmuteAfterTakeOver() {
        main.removeCallbacks(unmuteTimeout);
        if (!mutedForTakeOver || audio == null) return;
        mutedForTakeOver = false;
        try {
            audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0);
        } catch (RuntimeException ignored) {}
    }

    private void applyBanner(SmartRoutingBannerEffect effect) {
        if (effect instanceof SmartRoutingBannerEffect.Show show) {
            bridge.showYieldIsland(show.getPeerHint());
        } else if (effect instanceof SmartRoutingBannerEffect.Dismiss) {
            bridge.dismissYieldIsland();
        }
    }

    private boolean isAudioConnected() {
        if (audioStateKnown) return audioReady;
        String addr = bridge.boundAddress();
        if (addr.isEmpty() || audio == null) return false;
        try {
            for (AudioDeviceInfo info : audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                if (info.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP && addr.equalsIgnoreCase(info.getAddress())) {
                    return true;
                }
            }
        } catch (RuntimeException ignored) {}
        return false;
    }

    private HeadsetPresence currentPresence(long nowMs) {
        Map<Integer, Reading> readings = bridge.readings();
        Reading left = readings.get(4);
        Reading right = readings.get(2);
        return HeadsetPresence.Companion.fromReadings(
            bridge.lidOpen(),
            left != null ? left.getCharging() : null,
            right != null ? right.getCharging() : null,
            wearCount >= 0 ? wearCount : null,
            bridge.isControlConnected() ? nowMs : bridge.lastHeardAt()
        );
    }

    private boolean canOperate() {
        return !closed && isSmartRoutingEnabled() && !bridge.boundAddress().isEmpty();
    }

    private boolean isActive() {
        return !closed && bridge.isControlConnected() && isSmartRoutingEnabled();
    }

    private boolean isReadyForAutoTakeOver() {
        return wearCount < 0 || wearCount > 0;
    }

    private boolean isSmartRoutingEnabled() {
        return remotePrefs != null
            && remotePrefs.getBoolean(BluetoothAudioWire.VENDOR_SPOOF_PREFERENCE, false)
            && remotePrefs.getBoolean("smart_routing", false);
    }

    private void onMain(Runnable action) {
        if (closed) return;
        if (Looper.myLooper() == main.getLooper()) action.run();
        else main.post(() -> {
            if (!closed) action.run();
        });
    }

    private void close() {
        closed = true;
        unmuteAfterTakeOver();
        clearPendingWake();
        yieldBanner.reset();
        bridge.dismissYieldIsland();
        main.removeCallbacksAndMessages(null);
        if (receiverRegistered) {
            try { context.unregisterReceiver(systemReceiver); }
            catch (RuntimeException ignored) {}
            receiverRegistered = false;
        }
        ioThread.quitSafely();
    }
}
