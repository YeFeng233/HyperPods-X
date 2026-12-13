package com.hyper.podsrx.hook;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothA2dp;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothHeadset;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothSocket;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.media.AudioManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelUuid;
import android.os.SystemClock;
import com.hyper.podsrx.protocol.Aacp;
import com.hyper.podsrx.protocol.AacpFramer;
import com.hyper.podsrx.protocol.AudioGateMode;
import com.hyper.podsrx.protocol.Battery;
import com.hyper.podsrx.protocol.ControlCommands;
import com.hyper.podsrx.protocol.Event;
import com.hyper.podsrx.protocol.OnDemandRoutingPolicy;
import com.hyper.podsrx.protocol.SmartRoutingCodec;
import com.hyper.podsrx.protocol.WakeIntent;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Host-resident AACP control session running inside {@code com.xiaomi.bluetooth}.
 * Consumes either {@link NativeAacpHost} or a direct BR/EDR L2CAP PSM 0x1001 socket,
 * owns the {@link ControlCommands} queue/readback state machine, and persists device metadata
 * into Device-Protected Storage so the session survives app termination and device reboot.
 */
@SuppressLint("MissingPermission")
final class HostControlSession {
    private static final String TAG = "HyperPods-X";
    private static final UUID AACP_UUID = UUID.fromString("74ec2172-0bad-4d01-8f77-997b2be0722a");
    private static final long HANDSHAKE_INTERVAL_MS = 30L;
    private static final long KEY_REQUEST_DELAY_MS = 100L;
    private static final long NATIVE_SETTING_READBACK_MS = 500L;
    private static final long SILENT_HANDSHAKE_MS = 5000L;
    private static final long AUDIO_WAIT_MS = 1500L;
    private static final long PHONE_RECHECK_MS = 1500L;
    private static final long ON_DEMAND_PAGE_TIMEOUT_MS = 8000L;
    private static final long NORMAL_PAGE_TIMEOUT_MS = 12000L;
    private static final long DEFERRED_CONTROL_TTL_MS = 30000L;
    private static final int SILENT_RETRIES = 3;

    interface Listener {
        void onStateChanged();
        void onBatteries(List<Battery> batteries);
        void onProximityKeys(String address, byte[] irk, byte[] enc);
        void onHostMessage(int code, String arg);
        void onRawPacket(long session, String address, byte[] packet);
        void onConnectionChanged(boolean connected, boolean forReadback);
        void onWearing(String address, Event.Wearing wearing);
        void onConversationEvent(Event.Conversation conversation);
        void onControlSetting(int id, int[] values, boolean pending);
        void onControlEvent(Event.Control control);
        void onConnectedDevices(Event.ConnectedDevices devices);
        void onAudioSource(Event.AudioSource source);
        void onSmartRouting(Event.SmartRouting routing);
        void onPageFailed();
        boolean isSmartRoutingYielded();
        boolean isSmartRoutingStandby();
        void onStealthActivity();
    }

    private final Context context;
    private final SharedPreferences remotePrefs;
    private final SharedPreferences hostStorage;
    private final NativeAacpHost nativeAacp;
    private final SpatialBridgeClient spatialClient;
    private final Listener listener;
    private final OnDemandRoutingPolicy wakePolicy;

    private final HandlerThread ioThread;
    private final Handler ioHandler;
    private final AtomicLong sessionSequence = new AtomicLong();
    private final Object stateLock = new Object();

    private final Map<Integer, int[]> controls = new LinkedHashMap<>();
    private final Set<Integer> pendingIds = new LinkedHashSet<>();
    private int[] equalizer;
    private List<Battery> batteries = Collections.emptyList();
    private String address = "";
    private String model = "";
    private String name = "";
    private String firmware = "";
    private int wearCount = -1;
    private boolean connected;
    private long refreshUntil;

    private volatile boolean closed;
    private volatile boolean linked;
    private volatile Boolean audioConnected;
    private volatile long linkedAt;

    private volatile HostAdaptiveVolume volume;
    private volatile boolean nativeAttached;
    private volatile long nativeSession;
    private volatile long directSession;
    private volatile BluetoothSocket directSocket;
    private volatile Thread directReadThread;
    private volatile boolean directSettingsReady;
    private volatile boolean nativeReopening;
    private volatile boolean activePageAttempt;
    private volatile int silentRetries;
    private volatile int connectAttempts;
    private volatile boolean connectLoopScheduled;

    private int deferredControlId;
    private int[] deferredControlValues;
    private long deferredControlExpiresAt;

    private Method isConnectedMethod;

    private final ControlCommands commands = new ControlCommands(
        (id, values) -> ControlCommands.allowed(id, values),
        new ControlCommands.Effects() {
            @Override public void accepted(ControlCommands.Command command) {
                synchronized (stateLock) {
                    pendingIds.add(command.getId());
                }
                listener.onStateChanged();
            }

            @Override public void completed(ControlCommands.Command command) {
                synchronized (stateLock) {
                    pendingIds.remove(command.getId());
                }
                listener.onStateChanged();
            }

            @Override public void adaptiveSent() {
                synchronized (stateLock) {
                    pendingIds.remove(ControlCommands.ADAPTIVE);
                }
                listener.onStateChanged();
            }

            @Override public void adaptiveRevoked() {
                synchronized (stateLock) {
                    pendingIds.remove(ControlCommands.ADAPTIVE);
                }
                listener.onStateChanged();
            }
        }
    );

    private final BroadcastReceiver btReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent intent) {
            if (closed || !ReloadLifecycle.isActive() || intent == null) return;
            String action = intent.getAction();
            if (action == null) return;
            if (HostAdaptiveVolume.CHANGED.equals(action)) {
                HostAdaptiveVolume current = volume;
                if (current != null) current.changed(intent);
                return;
            }
            if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(action)) {
                int btState = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
                if (btState == BluetoothAdapter.STATE_ON) {
                    scheduleConnect(0);
                } else if (btState == BluetoothAdapter.STATE_OFF || btState == BluetoothAdapter.STATE_TURNING_OFF) {
                    closeDirectSocket();
                }
                return;
            }
            BluetoothDevice device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice.class);
            if (device == null || !matchesBound(device.getAddress())) return;
            if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(action)) {
                linked = true;
                audioConnected = false;
                linkedAt = SystemClock.elapsedRealtime();
                scheduleConnect(0);
                scheduleConnect(AUDIO_WAIT_MS);
            } else if (BluetoothDevice.ACTION_ACL_DISCONNECTED.equals(action)) {
                linked = false;
                audioConnected = false;
            } else if (BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED.equals(action)
                || BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED.equals(action)) {
                int state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, BluetoothProfile.STATE_DISCONNECTED);
                if (state == BluetoothProfile.STATE_CONNECTED) {
                    audioConnected = true;
                    scheduleConnect(0);
                } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                    audioConnected = false;
                    scheduleConnect(0);
                }
            }
        }
    };

    HostControlSession(Context context, SharedPreferences remotePrefs, String initialAddress,
            NativeAacpHost nativeAacp, SpatialBridgeClient spatialClient,
            OnDemandRoutingPolicy wakePolicy, Listener listener) {
        this.context = context.getApplicationContext();
        this.remotePrefs = remotePrefs;
        this.hostStorage = this.context.createDeviceProtectedStorageContext()
            .getSharedPreferences("hyperpods_hub", Context.MODE_PRIVATE);
        this.nativeAacp = nativeAacp;
        this.spatialClient = spatialClient;
        this.wakePolicy = wakePolicy;
        this.listener = listener;
        try {
            isConnectedMethod = BluetoothDevice.class.getMethod("isConnected");
        } catch (NoSuchMethodException ignored) {}

        this.ioThread = new HandlerThread("hyperpods-aacp-io");
        this.ioThread.start();
        this.ioHandler = new Handler(ioThread.getLooper());

        String resolved = initialAddress != null && !initialAddress.isEmpty()
            ? initialAddress
            : (remotePrefs != null ? remotePrefs.getString("address", "") : "");
        this.address = resolved == null ? "" : resolved;
        restoreCachedMetadata();

        IntentFilter filter = new IntentFilter();
        filter.addAction(HostAdaptiveVolume.CHANGED);
        filter.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
        filter.addAction(BluetoothDevice.ACTION_ACL_CONNECTED);
        filter.addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED);
        filter.addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED);
        filter.addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED);
        this.context.registerReceiver(btReceiver, filter, null, ioHandler, Context.RECEIVER_EXPORTED);

        ReloadLifecycle.rejectWhile(this::isReadingBack);
        ReloadLifecycle.add(this::close);
        if (!this.address.isEmpty()) {
            scheduleConnect(500L);
        }
    }

    void bind(String newAddress) {
        String normalized = newAddress == null ? "" : newAddress;
        boolean changed;
        synchronized (stateLock) {
            changed = !address.equalsIgnoreCase(normalized);
            if (!changed) return;
            volume = null;
            address = normalized;
            connected = false;
            controls.clear();
            pendingIds.clear();
            equalizer = null;
            batteries = Collections.emptyList();
            wearCount = -1;
            refreshUntil = 0L;
            deferredControlId = 0;
            deferredControlValues = null;
            restoreCachedMetadataLocked();
        }
        ioHandler.post(() -> {
            closeDirectSocket();
            nativeAttached = false;
            scheduleConnect(0);
        });
        listener.onStateChanged();
    }

    void syncConfig() {
        String latestAddress = remotePrefs != null ? remotePrefs.getString("address", "") : "";
        if (!latestAddress.isEmpty() && !latestAddress.equalsIgnoreCase(address)) {
            bind(latestAddress);
        }
        scheduleConnect(0);
    }

    boolean isConnected() {
        synchronized (stateLock) {
            return connected;
        }
    }

    boolean hasPendingWork() {
        synchronized (stateLock) {
            return deferredControlId != 0 || !pendingIds.isEmpty();
        }
    }

    void touchStealthActivity() {
        synchronized (wakePolicy) {
            wakePolicy.touchStealthActivity(SystemClock.elapsedRealtime());
        }
    }

    boolean isReadingBack() {
        synchronized (stateLock) {
            return refreshUntil > SystemClock.elapsedRealtime();
        }
    }

    boolean usesNativeSocket() {
        return nativeAttached;
    }

    String currentModel() {
        synchronized (stateLock) {
            return model;
        }
    }

    String currentFirmware() {
        synchronized (stateLock) {
            return firmware;
        }
    }

    Integer controlValue(int id) {
        synchronized (stateLock) {
            int[] values = controls.get(id);
            return values != null && values.length > 0 ? values[0] : null;
        }
    }

    int[] currentEqualizer() {
        synchronized (stateLock) {
            return equalizer == null ? null : equalizer.clone();
        }
    }

    // NativeAacpHost callbacks (same-process)

    void onNativeConnected(long session, String targetAddress) {
        if (closed || !matchesBound(targetAddress)) return;
        ioHandler.post(() -> {
            if (closed || !matchesBound(targetAddress)) return;
            closeDirectSocket();
            nativeAttached = true;
            nativeSession = session;
            nativeReopening = false;
            boolean wasReadback = markOpened();
            initializeNativeReports();
            if (!wasReadback) {
                ioHandler.postDelayed(() -> {
                    if (closed || !nativeAttached || nativeSession != session) return;
                    if (!hasNonModeControls()) restartNativeSettings(session);
                }, ControlCommands.READBACK_AFTER_MS);
            }
        });
    }

    void onNativePacket(long session, String targetAddress, byte[] packet) {
        if (closed || packet == null || !matchesBound(targetAddress)) return;
        ioHandler.post(() -> {
            if (closed || !matchesBound(targetAddress)) return;
            if (!nativeAttached || nativeSession != session) {
                onNativeConnected(session, targetAddress);
            }
            handlePacket(packet, session);
        });
    }

    void onNativeDisconnected(long session, String targetAddress) {
        if (closed || !matchesBound(targetAddress)) return;
        ioHandler.post(() -> {
            if (!nativeAttached || nativeSession != session) return;
            nativeAttached = false;
            nativeReopening = false;
            handleDisconnected("Native AACP closed");
            scheduleConnect(500L);
        });
    }

    // Control commands

    boolean enqueuePanelCommand(String command, int value) {
        int id = switch (command == null ? "" : command) {
            case "anc" -> 0x0d;
            case "ear_detection" -> 0x0a;
            case "one_bud_anc" -> 0x1b;
            case "off_mode" -> 0x34;
            default -> 0;
        };
        if (id == 0) return false;
        List<Integer> current;
        synchronized (stateLock) {
            int[] existing = controls.get(id);
            current = toList(existing);
        }
        List<Integer> values = ControlCommands.valuesForWrite(id, value, current);
        return enqueueControl(id, toArray(values));
    }

    boolean enqueueControl(int id, int[] rawValues) {
        if (closed || rawValues == null || rawValues.length == 0) return false;
        List<Integer> values = toList(rawValues);
        synchronized (wakePolicy) {
            wakePolicy.touchStealthActivity(SystemClock.elapsedRealtime());
        }

        boolean isConnectedNow;
        boolean readingBackNow;
        Map<Integer, List<Integer>> snapshotMap;
        Set<Integer> pendingSnapshot;
        List<Integer> eqSnapshot;
        synchronized (stateLock) {
            isConnectedNow = connected;
            readingBackNow = refreshUntil > SystemClock.elapsedRealtime();
            snapshotMap = copyControlsAsListMapLocked();
            pendingSnapshot = new LinkedHashSet<>(pendingIds);
            eqSnapshot = equalizer == null ? null : toList(equalizer);
        }

        boolean settingsReady = nativeAttached || (directSocket != null && directSettingsReady);
        boolean smartRoutingEnabled = isSmartRoutingEnabled();
        boolean allowDirectModeWrite = isConnectedNow && id == ControlCommands.MODE
            && !snapshotMap.containsKey(id) && !address.isEmpty() && smartRoutingEnabled && settingsReady;
        boolean awaitWakeOrReadback = !isConnectedNow || (!snapshotMap.containsKey(id) && !allowDirectModeWrite);

        if (awaitWakeOrReadback && !address.isEmpty() && smartRoutingEnabled
            && (id == ControlCommands.MODE || id == ControlCommands.ADAPTIVE)) {
            synchronized (stateLock) {
                deferredControlId = id;
                deferredControlValues = rawValues.clone();
                deferredControlExpiresAt = SystemClock.elapsedRealtime() + DEFERRED_CONTROL_TTL_MS;
            }
            if (!isConnectedNow) requestWake(WakeIntent.STEALTH_CONTROL, true, false);
            listener.onStealthActivity();
            return true;
        }

        if (allowDirectModeWrite) {
            snapshotMap.put(id, Collections.singletonList(0));
        }

        ControlCommands.View view = new ControlCommands.View(
            isConnectedNow, readingBackNow, snapshotMap, pendingSnapshot, eqSnapshot);
        ControlCommands.Admission admission = commands.enqueue(id, values, view);
        if (admission instanceof ControlCommands.Admission.Accepted accepted) {
            ControlCommands.Command cmd = accepted.getCommand();
            if (cmd.getId() == 0x28 && rawValues.length > 0) {
                listener.onControlSetting(0x28, rawValues, true);
            }
            ioHandler.post(() -> sendCommand(cmd));
            return true;
        }
        if (admission instanceof ControlCommands.Admission.Unchanged) {
            return true;
        }
        if (admission instanceof ControlCommands.Admission.Rejected rejected) {
            listener.onHostMessage(HubWire.MSG_CONTROL_REJECTED, rejected.getReason().name());
        }
        return false;
    }

    boolean enqueueEqualizer(int[] rawValues) {
        return enqueueControl(ControlCommands.EQUALIZER, rawValues);
    }

    boolean enqueueCallControl(int[] rawValues) {
        return enqueueControl(ControlCommands.CALL, rawValues);
    }

    void reconnectIfClosed() {
        ioHandler.post(() -> {
            if (!nativeAttached && directSocket == null) {
                scheduleConnect(0);
            }
        });
    }

    void reconnectNow() {
        ioHandler.post(() -> {
            if (nativeAttached && nativeAacp != null) {
                restartNativeSettings(nativeSession);
            } else {
                closeDirectSocket();
                scheduleConnect(0);
            }
        });
    }

    void beginVolumeClaim() {
        HostAdaptiveVolume current = volume;
        if (current != null) current.beginClaim();
    }

    void confirmVolumeSource() {
        HostAdaptiveVolume current = volume;
        if (current != null) current.confirmSource();
    }

    boolean volumeSettingPending() {
        synchronized (stateLock) { return pendingIds.contains(HostAdaptiveVolume.PERSONALIZED); }
    }

    boolean isVolumeSession(HostAdaptiveVolume expected, String target) {
        synchronized (stateLock) {
            return !closed && ReloadLifecycle.isActive() && connected && volume == expected && matchesBound(target);
        }
    }

    boolean writeRawPacket(byte[] packet) {
        if (closed || packet == null || packet.length == 0) return false;
        try {
            writePacket(packet);
            return true;
        } catch (IOException error) {
            return false;
        }
    }

    boolean requestWake(WakeIntent intent, boolean manual, boolean reverse) {
        long now = SystemClock.elapsedRealtime();
        boolean accepted;
        synchronized (wakePolicy) {
            accepted = wakePolicy.requestWake(intent, now, manual, reverse);
        }
        if (accepted) {
            DiagnosticLog.i(TAG, "Host OnDemand wake requested: intent=" + intent + " manual=" + manual + " reverse=" + reverse);
            scheduleConnect(0);
        }
        return accepted;
    }

    /** Clears audio gates on ioHandler before triggering OS A2DP/HFP profile connection. */
    void connectAudioAndControl(String targetAddress) {
        if (closed || targetAddress == null || targetAddress.isEmpty()) return;
        synchronized (wakePolicy) {
            wakePolicy.onReclaimedOrAudioConnected();
        }
        ioHandler.post(() -> {
            if (closed || !matchesBound(targetAddress)) return;
            if (spatialClient != null) {
                spatialClient.setAudioGate(targetAddress, AudioGateMode.ALLOW);
            }
            PopupDriver.reconnectProfiles(context, targetAddress);
            if (!nativeAttached && directSocket == null) {
                scheduleConnect(0);
            }
        });
    }

    /** Arms stealth ACL+AACP pre-warm while keeping speaker audio unhijacked until wearing. */
    void requestStealthPreWarm(String targetAddress) {
        if (closed || targetAddress == null || targetAddress.isEmpty()) return;
        ioHandler.post(() -> {
            if (closed || !matchesBound(targetAddress)) return;
            if (spatialClient != null) {
                spatialClient.setAudioGate(targetAddress, AudioGateMode.BLOCK_STEALTH_CONTROL);
            }
            requestWake(WakeIntent.STEALTH_CONTROL, false, false);
        });
    }

    boolean retireStandby() {
        synchronized (wakePolicy) {
            wakePolicy.onStandbyRetired();
        }
        synchronized (stateLock) {
            deferredControlId = 0;
            deferredControlValues = null;
        }
        boolean nativeRetired = nativeAacp == null || nativeAacp.retireStandby();
        closeDirectSocket();
        return nativeRetired;
    }

    HubBundles.Control buildControlSnapshot(boolean audioRoute, int spatialMode, boolean spatialAvailable,
            boolean spatialPending, boolean spatialCalibrated) {
        synchronized (stateLock) {
            int[] pend = new int[pendingIds.size()];
            int i = 0;
            for (Integer id : pendingIds) pend[i++] = id;
            boolean ancPending = pendingIds.contains(ControlCommands.MODE) || pendingIds.contains(ControlCommands.ADAPTIVE);
            long activeRefreshUntil = refreshUntil > SystemClock.elapsedRealtime() ? refreshUntil : 0L;
            return new HubBundles.Control(
                connected, model, name, firmware, batteries, controls, ancPending, activeRefreshUntil,
                audioRoute, spatialMode, spatialAvailable, spatialPending, spatialCalibrated,
                wearCount, equalizer, pend
            );
        }
    }

    // Internal command execution & readback

    private void sendCommand(ControlCommands.Command command) {
        if (closed) return;
        Map<Integer, List<Integer>> snapshot;
        synchronized (stateLock) {
            snapshot = copyControlsAsListMapLocked();
        }
        ControlCommands.Send decision = commands.beforeSend(command, snapshot);
        if (decision != ControlCommands.Send.SEND) return;

        int id = command.getId();
        try {
            byte[] packet = id == ControlCommands.EQUALIZER
                ? Aacp.INSTANCE.equalizer(command.getValues())
                : Aacp.INSTANCE.control(id, command.getValues());
            writePacket(packet);
            if (!commands.sent(command)) return;

            long readbackDelay = nativeAttached
                ? (id == ControlCommands.MODE ? ControlCommands.READBACK_AFTER_MS : NATIVE_SETTING_READBACK_MS)
                : ControlCommands.READBACK_AFTER_MS;

            ioHandler.postDelayed(() -> {
                if (closed || !commands.isCurrent(command)) return;
                if (nativeAttached) {
                    restartNativeSettings(nativeSession);
                } else if (directSocket != null) {
                    if (isInSmartRoutingStandby()) {
                        try {
                            writePacket(Aacp.INSTANCE.notifications());
                            byte[] retryPacket = id == ControlCommands.EQUALIZER
                                ? Aacp.INSTANCE.equalizer(command.getValues())
                                : Aacp.INSTANCE.control(id, command.getValues());
                            writePacket(retryPacket);
                        } catch (IOException ignored) {}
                        return;
                    }
                    if (!commands.claimReadback(command)) return;
                    try {
                        prepareReadback(directSession);
                        closeDirectSocket();
                        scheduleConnect(0);
                    } finally {
                        commands.releaseReadback();
                    }
                }
            }, readbackDelay);

            ioHandler.postDelayed(() -> {
                if (!closed && commands.complete(command)) {
                    listener.onHostMessage(HubWire.MSG_CONTROL_TIMEOUT, "0x" + Integer.toHexString(id));
                }
            }, ControlCommands.CONFIRM_TIMEOUT_MS);
        } catch (IOException | RuntimeException error) {
            commands.complete(command);
            DiagnosticLog.w(TAG, "Host control send failed for 0x" + Integer.toHexString(id), error);
        }
    }

    private void writePacket(byte[] packet) throws IOException {
        if (nativeAttached && nativeAacp != null) {
            if (!nativeAacp.writePacket(address, nativeSession, packet)) {
                throw new IOException("Native AACP write failed");
            }
            return;
        }
        BluetoothSocket sock = directSocket;
        if (sock == null || !sock.isConnected()) {
            throw new IOException("Direct AACP socket not connected");
        }
        OutputStream out = sock.getOutputStream();
        synchronized (sock) {
            out.write(packet);
            out.flush();
        }
    }

    private void initializeNativeReports() {
        try {
            writePacket(Aacp.INSTANCE.features());
            writePacket(Aacp.INSTANCE.notifications());
            writePacket(Aacp.INSTANCE.keyRequest(1));
            writePacket(Aacp.INSTANCE.keyRequest(4));
        } catch (IOException ignored) {}
    }

    private void restartNativeSettings(long expectedSession) {
        if (!nativeAttached || nativeSession != expectedSession || nativeAacp == null) return;
        if (isInSmartRoutingStandby()) {
            DiagnosticLog.i(TAG, "Skipped native AACP readback restart during Smart Routing standby");
            return;
        }
        if (nativeReopening) return;
        nativeReopening = true;
        long deadline = prepareReadback(expectedSession);
        if (!nativeAacp.restartSession(address, expectedSession)) {
            commands.cancelReadback(expectedSession);
            synchronized (stateLock) {
                if (refreshUntil == deadline) refreshUntil = 0L;
            }
            nativeReopening = false;
            listener.onStateChanged();
        }
    }

    private long prepareReadback(long session) {
        commands.prepareReadback(session);
        long until = SystemClock.elapsedRealtime() + ControlCommands.READBACK_WINDOW_MS;
        synchronized (stateLock) {
            refreshUntil = until;
        }
        listener.onStateChanged();
        ioHandler.postDelayed(() -> {
            boolean cleared = false;
            synchronized (stateLock) {
                if (refreshUntil == until) {
                    refreshUntil = 0L;
                    if (!connected) {
                        controls.clear();
                        equalizer = null;
                    }
                    cleared = true;
                }
            }
            if (cleared) {
                commands.cancelReadback(session);
                nativeReopening = false;
                listener.onStateChanged();
            }
        }, ControlCommands.READBACK_WINDOW_MS);
        return until;
    }

    // Direct L2CAP connection loop (runs on ioHandler + directReadThread)

    private void scheduleConnect(long delayMs) {
        if (closed || !ReloadLifecycle.isActive()) return;
        ioHandler.postDelayed(() -> {
            if (closed || !ReloadLifecycle.isActive()) return;
            if (connectLoopScheduled) return;
            connectLoopScheduled = true;
            try {
                tryConnectDirect();
            } finally {
                connectLoopScheduled = false;
            }
        }, delayMs);
    }

    private void tryConnectDirect() {
        if (closed || nativeAttached || directSocket != null) return;
        String targetAddr;
        synchronized (stateLock) {
            targetAddr = address;
        }
        if (targetAddr.isEmpty()) return;

        BluetoothManager manager = context.getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        if (adapter == null || !adapter.isEnabled()) return;

        BluetoothDevice device;
        try {
            device = adapter.getRemoteDevice(targetAddr);
        } catch (IllegalArgumentException error) {
            return;
        }

        long now = SystemClock.elapsedRealtime();
        boolean currentlyLinked = isDeviceConnected(device);
        boolean allowPage;
        WakeIntent currentIntent;
        synchronized (wakePolicy) {
            allowPage = wakePolicy.shouldAllowPage(currentlyLinked, now);
            currentIntent = wakePolicy.getIntent();
        }
        if (!allowPage) {
            activePageAttempt = false;
            return;
        }

        boolean isOnDemandWake = currentIntent != WakeIntent.PASSIVE;
        boolean isOnDemandPage = !currentlyLinked && isOnDemandWake;
        if (currentlyLinked && !isOnDemandWake) {
            long audioWait = linkedAt + AUDIO_WAIT_MS - now;
            if (Boolean.FALSE.equals(audioConnected) && audioWait > 0) {
                scheduleConnect(audioWait);
                return;
            }
            if (!isSmartRoutingEnabled() && Boolean.FALSE.equals(audioConnected)) {
                scheduleConnect(PHONE_RECHECK_MS);
                return;
            }
        }

        if (nativeAacp != null) {
            try {
                int route = nativeAacp.route(targetAddr, isOnDemandWake);
                if (route != HubWire.AACP_DIRECT) {
                    scheduleConnect(PHONE_RECHECK_MS);
                    return;
                }
            } catch (ReflectiveOperationException error) {
                scheduleConnect(PHONE_RECHECK_MS);
                return;
            }
        }

        activePageAttempt = isOnDemandPage;
        if (currentIntent == WakeIntent.STEALTH_CONTROL && spatialClient != null) {
            spatialClient.setAudioGate(targetAddr, AudioGateMode.BLOCK_STEALTH_CONTROL);
        }

        BluetoothSocket opened;
        try {
            opened = createDirectL2capSocket(adapter, device);
        } catch (IOException error) {
            DiagnosticLog.w(TAG, "Direct L2CAP socket creation failed", error);
            return;
        }

        long session = sessionSequence.incrementAndGet();
        directSocket = opened;
        directSession = session;
        directSettingsReady = false;

        Thread reader = new Thread(() -> runDirectSocketLoop(opened, session, targetAddr, isOnDemandWake, isOnDemandPage),
            "hyperpods-aacp-rx-" + session);
        directReadThread = reader;
        reader.start();
    }

    private void runDirectSocketLoop(BluetoothSocket socket, long session, String targetAddr,
            boolean isOnDemandWake, boolean isOnDemandPage) {
        long pageTimeoutMs = isOnDemandPage ? ON_DEMAND_PAGE_TIMEOUT_MS : NORMAL_PAGE_TIMEOUT_MS;
        Runnable pageTimeoutTask = () -> {
            if (!socket.isConnected()) closeQuietly(socket);
        };
        ioHandler.postDelayed(pageTimeoutTask, pageTimeoutMs);

        AtomicBoolean received = new AtomicBoolean(false);
        AtomicBoolean settled = new AtomicBoolean(false);
        AtomicBoolean silent = new AtomicBoolean(false);
        boolean opened = false;
        Runnable watchdogTask = null;

        try {
            socket.connect();
            ioHandler.removeCallbacks(pageTimeoutTask);
            if (closed || nativeAttached) return;

            synchronized (wakePolicy) {
                wakePolicy.onPageSucceeded(SystemClock.elapsedRealtime());
            }
            activePageAttempt = false;

            List<byte[]> setup = Aacp.INSTANCE.settingsRequest();
            for (int i = 0; i < setup.size(); i++) {
                if (i > 0) Thread.sleep(HANDSHAKE_INTERVAL_MS);
                writePacket(setup.get(i));
            }
            directSettingsReady = true;
            opened = true;
            markOpened();
            ioHandler.postDelayed(() -> {
                if (closed || nativeAttached || directSocket != socket) return;
                try {
                    writePacket(Aacp.INSTANCE.keyRequest(1));
                    writePacket(Aacp.INSTANCE.keyRequest(4));
                } catch (IOException ignored) {}
            }, KEY_REQUEST_DELAY_MS);
            ioHandler.postDelayed(this::flushDeferredControlIfReady, 120L);

            watchdogTask = () -> {
                if (closed || directSocket != socket || settled.get()) return;
                if (!received.get()) {
                    silent.set(true);
                    closeQuietly(socket);
                }
            };
            ioHandler.postDelayed(watchdogTask, SILENT_HANDSHAKE_MS);

            InputStream in = socket.getInputStream();
            AacpFramer framer = new AacpFramer();
            byte[] buffer = new byte[65536];
            while (!closed && !nativeAttached && directSocket == socket) {
                int count = in.read(buffer);
                if (count <= 0) throw new IOException("Direct AACP stream EOF");
                received.set(true);
                List<byte[]> frames = framer.feed(Arrays.copyOf(buffer, count));
                for (byte[] frame : frames) {
                    if (handlePacket(frame, session) && !settled.getAndSet(true)) {
                        ioHandler.removeCallbacks(watchdogTask);
                        silentRetries = 0;
                        connectAttempts = 0;
                    }
                }
            }
        } catch (Exception error) {
            if (closed) return;
            if (activePageAttempt) {
                activePageAttempt = false;
                synchronized (wakePolicy) {
                    wakePolicy.onPageFailed(SystemClock.elapsedRealtime());
                }
                if (spatialClient != null) {
                    AudioGateMode fallbackGate = listener.isSmartRoutingYielded()
                        ? AudioGateMode.BLOCK_YIELDED : AudioGateMode.ALLOW;
                    spatialClient.setAudioGate(targetAddr, fallbackGate);
                }
                listener.onPageFailed();
            } else if (!opened && isOnDemandWake && connectAttempts >= 1) {
                if (spatialClient != null) {
                    AudioGateMode fallbackGate = listener.isSmartRoutingYielded()
                        ? AudioGateMode.BLOCK_YIELDED : AudioGateMode.ALLOW;
                    spatialClient.setAudioGate(targetAddr, fallbackGate);
                }
                listener.onPageFailed();
            }
            handleDisconnected(error.getMessage());
        } finally {
            ioHandler.removeCallbacks(pageTimeoutTask);
            if (watchdogTask != null) ioHandler.removeCallbacks(watchdogTask);
            closeQuietly(socket);
            if (directSocket == socket) {
                directSocket = null;
                directSettingsReady = false;
            }
            if (!closed && !nativeAttached) {
                if (silent.get() && silentRetries < SILENT_RETRIES) {
                    long backoff = 2000L << silentRetries++;
                    scheduleConnect(backoff);
                } else {
                    connectAttempts++;
                    if (connectAttempts < 2) {
                        long retryDelay = (!received.get() && isOnDemandWake && !isOnDemandPage) ? 250L : 2000L;
                        scheduleConnect(retryDelay);
                    }
                }
            }
        }
    }

    private boolean markOpened() {
        synchronized (wakePolicy) {
            wakePolicy.onPageSucceeded(SystemClock.elapsedRealtime());
        }
        boolean wasReadback = commands.opened();
        synchronized (stateLock) {
            connected = true;
            if (spatialClient != null) {
                volume = new HostAdaptiveVolume(this, address, ioHandler, context.getSystemService(AudioManager.class), spatialClient);
            }
        }
        listener.onConnectionChanged(true, wasReadback);
        listener.onStateChanged();
        return wasReadback;
    }

    private void handleDisconnected(String reason) {
        final boolean[] preserved = new boolean[1];
        commands.disconnected(preserve -> {
            preserved[0] = preserve;
            synchronized (stateLock) {
                volume = null;
                connected = false;
                boolean keepRefresh = preserve && refreshUntil > SystemClock.elapsedRealtime();
                if (!keepRefresh) {
                    controls.clear();
                    equalizer = null;
                    refreshUntil = 0L;
                    pendingIds.clear();
                } else {
                    pendingIds.remove(ControlCommands.ADAPTIVE);
                }
            }
            return kotlin.Unit.INSTANCE;
        });
        listener.onConnectionChanged(false, preserved[0]);
        listener.onStateChanged();
        if (!preserved[0]) {
            DiagnosticLog.i(TAG, "Host AACP disconnected: " + (reason == null ? "closed" : reason));
        }
    }

    /** Returns true once the headset reports settings or identity. */
    private boolean handlePacket(byte[] packet, long session) {
        listener.onRawPacket(session, address, packet);
        if (packet.length > 4 && (packet[4] & 0xff) == 0x17) {
            return false;
        }
        Event event = Aacp.INSTANCE.decode(packet);
        if (event == null) return false;

        if (event instanceof Event.AdaptiveVolume target) {
            HostAdaptiveVolume current = volume;
            if (current != null) current.event(target);
            return false;
        }
        if (event instanceof Event.VolumeDrc drc) {
            DiagnosticLog.i("HyperPods-Audio", "Volume DRC version=" + drc.getVersion() + " mode=" + drc.getMode());
            return false;
        }

        if (event instanceof Event.Information info) {
            synchronized (stateLock) {
                if (!info.getName().isEmpty()) name = info.getName();
                if (!info.getModel().isEmpty()) model = info.getModel();
                if (!info.getFirmware().isEmpty()) firmware = info.getFirmware();
                persistMetadataLocked();
            }
            if (nativeAacp != null && !info.getModel().isEmpty()) {
                nativeAacp.rememberModel(info.getModel());
            }
            listener.onStateChanged();
            return true;
        }

        if (event instanceof Event.Control ctrl) {
            int id = ctrl.getId();
            int[] values = toArray(ctrl.getValue());
            synchronized (stateLock) {
                controls.put(id, values);
                if (commands.endsReadback(id, session)) refreshUntil = 0L;
                if (id == 0x0d && values.length > 0 && values[0] >= 1 && values[0] <= 4 && !address.isEmpty()) {
                    hostStorage.edit().putInt("cached_anc_" + address, values[0]).apply();
                } else if (id == 0x34 && values.length > 0 && values[0] >= 1 && values[0] <= 2 && !address.isEmpty()) {
                    hostStorage.edit().putInt("cached_off_" + address, values[0]).apply();
                }
            }
            commands.onControl(id, ctrl.getValue());
            boolean pendingNow;
            synchronized (stateLock) {
                pendingNow = pendingIds.contains(id);
            }
            HostAdaptiveVolume current = volume;
            if (current != null && (id == HostAdaptiveVolume.PERSONALIZED || id == SmartRoutingCodec.OWNS_CONNECTION_ID)) current.event(ctrl);
            listener.onControlSetting(id, values, pendingNow);
            listener.onControlEvent(ctrl);
            flushDeferredControlIfReady();
            listener.onStateChanged();
            return true;
        }

        if (event instanceof Event.Equalizer eq) {
            int[] values = new int[]{eq.getState(), eq.getLow(), eq.getMid(), eq.getHigh()};
            synchronized (stateLock) {
                equalizer = values;
            }
            commands.onEqualizer(toList(values));
            listener.onStateChanged();
            return false;
        }

        if (event instanceof Event.Batteries bat) {
            synchronized (stateLock) {
                batteries = new ArrayList<>(bat.getValues());
            }
            listener.onBatteries(bat.getValues());
            listener.onStateChanged();
            return true;
        }

        if (event instanceof Event.Wearing wear) {
            synchronized (stateLock) {
                wearCount = wear.getInEarCount();
            }
            listener.onWearing(address, wear);
            listener.onStateChanged();
            return false;
        }

        if (event instanceof Event.Conversation conv) {
            listener.onConversationEvent(conv);
            return false;
        }

        if (event instanceof Event.Keys keys) {
            byte[] irk = keys.getValues().get(1);
            byte[] enc = keys.getValues().get(4);
            if (!address.isEmpty() && (irk != null || enc != null)) {
                listener.onProximityKeys(address, irk, enc);
            }
            return false;
        }

        if (event instanceof Event.ConnectedDevices devices) {
            listener.onConnectedDevices(devices);
            return true;
        }

        if (event instanceof Event.AudioSource source) {
            listener.onAudioSource(source);
            return true;
        }

        if (event instanceof Event.SmartRouting routing) {
            listener.onSmartRouting(routing);
            return true;
        }

        return false;
    }

    private void flushDeferredControlIfReady() {
        int id;
        int[] values;
        synchronized (stateLock) {
            if (deferredControlId == 0 || deferredControlValues == null) return;
            if (SystemClock.elapsedRealtime() > deferredControlExpiresAt) {
                deferredControlId = 0;
                deferredControlValues = null;
                return;
            }
            if (!connected || refreshUntil > SystemClock.elapsedRealtime()) return;
            if (deferredControlId != ControlCommands.MODE && !controls.containsKey(deferredControlId)) return;
            id = deferredControlId;
            values = deferredControlValues;
            deferredControlId = 0;
            deferredControlValues = null;
        }
        enqueueControl(id, values);
    }

    private static BluetoothSocket createDirectL2capSocket(BluetoothAdapter adapter, BluetoothDevice device)
            throws IOException {
        ParcelUuid uuid = new ParcelUuid(AACP_UUID);
        Object[][] candidates = {
            {adapter, device, 3, true, true, Aacp.PSM, uuid},
            {device, 3, true, true, Aacp.PSM, uuid},
            {device, 3, 1, true, true, Aacp.PSM, uuid},
            {3, 1, true, true, device, Aacp.PSM, uuid},
            {3, true, true, device, Aacp.PSM, uuid}
        };
        Throwable last = null;
        for (Object[] args : candidates) {
            try {
                Class<?>[] types = new Class<?>[args.length];
                for (int i = 0; i < args.length; i++) {
                    Object arg = args[i];
                    if (arg instanceof Integer) types[i] = int.class;
                    else if (arg instanceof Boolean) types[i] = boolean.class;
                    else types[i] = arg.getClass();
                }
                Constructor<BluetoothSocket> ctor = BluetoothSocket.class.getDeclaredConstructor(types);
                ctor.setAccessible(true);
                return ctor.newInstance(args);
            } catch (Throwable error) {
                last = error;
            }
        }
        throw new IOException("L2CAP BluetoothSocket constructor unavailable", last);
    }

    private void closeDirectSocket() {
        BluetoothSocket sock = directSocket;
        directSocket = null;
        directSettingsReady = false;
        closeQuietly(sock);
    }

    private static void closeQuietly(BluetoothSocket socket) {
        if (socket == null) return;
        try {
            socket.close();
        } catch (IOException ignored) {}
    }

    private boolean isDeviceConnected(BluetoothDevice device) {
        if (device == null) return linked;
        if (isConnectedMethod != null) {
            try {
                Object result = isConnectedMethod.invoke(device);
                if (result instanceof Boolean b) return b;
            } catch (ReflectiveOperationException | RuntimeException ignored) {}
        }
        return linked;
    }

    private boolean isSmartRoutingEnabled() {
        return remotePrefs != null
            && remotePrefs.getBoolean(BluetoothAudioWire.VENDOR_SPOOF_PREFERENCE, false)
            && remotePrefs.getBoolean("smart_routing", false);
    }

    private boolean isInSmartRoutingStandby() {
        return isSmartRoutingEnabled()
            && (Boolean.FALSE.equals(audioConnected) || listener.isSmartRoutingStandby());
    }

    private boolean hasNonModeControls() {
        synchronized (stateLock) {
            for (Integer id : controls.keySet()) {
                if (id != ControlCommands.MODE) return true;
            }
            return false;
        }
    }

    private boolean matchesBound(String candidate) {
        return candidate != null && !address.isEmpty() && address.equalsIgnoreCase(candidate);
    }

    private void restoreCachedMetadata() {
        synchronized (stateLock) {
            restoreCachedMetadataLocked();
        }
    }

    private void restoreCachedMetadataLocked() {
        if (address.isEmpty()) {
            model = "";
            name = "";
            firmware = "";
            return;
        }
        model = hostStorage.getString("model_" + address,
            remotePrefs != null ? remotePrefs.getString("model", "") : "");
        name = hostStorage.getString("name_" + address,
            remotePrefs != null ? remotePrefs.getString("name", "") : "");
        firmware = hostStorage.getString("firmware_" + address,
            remotePrefs != null ? remotePrefs.getString("firmware", "") : "");
    }

    private void persistMetadataLocked() {
        if (address.isEmpty()) return;
        SharedPreferences.Editor editor = hostStorage.edit();
        if (!model.isEmpty()) editor.putString("model_" + address, model);
        if (!name.isEmpty()) editor.putString("name_" + address, name);
        if (!firmware.isEmpty()) editor.putString("firmware_" + address, firmware);
        editor.apply();
    }

    private Map<Integer, List<Integer>> copyControlsAsListMapLocked() {
        Map<Integer, List<Integer>> copy = new LinkedHashMap<>();
        for (Map.Entry<Integer, int[]> entry : controls.entrySet()) {
            copy.put(entry.getKey(), toList(entry.getValue()));
        }
        return copy;
    }

    private static List<Integer> toList(int[] arr) {
        if (arr == null || arr.length == 0) return Collections.emptyList();
        List<Integer> list = new ArrayList<>(arr.length);
        for (int v : arr) list.add(v);
        return list;
    }

    private static int[] toArray(List<Integer> list) {
        if (list == null || list.isEmpty()) return new int[0];
        int[] arr = new int[list.size()];
        for (int i = 0; i < list.size(); i++) arr[i] = list.get(i);
        return arr;
    }

    private void close() {
        closed = true;
        try {
            context.unregisterReceiver(btReceiver);
        } catch (RuntimeException ignored) {}
        closeDirectSocket();
        Thread rx = directReadThread;
        if (rx != null) rx.interrupt();
        ioThread.quitSafely();
    }
}
