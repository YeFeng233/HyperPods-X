package com.hyper.podsrx.hook;

import android.app.BroadcastOptions;
import android.app.KeyguardManager;
import android.app.PendingIntent;
import android.bluetooth.BluetoothA2dp;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothStatusCodes;
import android.bluetooth.le.ScanResult;
import android.content.BroadcastReceiver;
import android.content.ContentProvider;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.Process;
import android.os.PowerManager;
import android.os.RemoteException;
import android.os.SystemClock;
import com.hyper.podsrx.protocol.Battery;
import com.hyper.podsrx.protocol.LidPresentation;
import com.hyper.podsrx.protocol.BatteryAlert;
import com.hyper.podsrx.protocol.BatteryAlerts;
import com.hyper.podsrx.protocol.BatteryLedger;
import com.hyper.podsrx.protocol.CaseThrottle;
import com.hyper.podsrx.protocol.Event;
import com.hyper.podsrx.protocol.OnDemandRoutingPolicy;
import com.hyper.podsrx.protocol.PreConnectDecision;
import com.hyper.podsrx.protocol.Proximity;
import com.hyper.podsrx.protocol.ProximityPreConnectPolicy;
import com.hyper.podsrx.protocol.Reading;
import com.hyper.podsrx.protocol.WakeIntent;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

/**
 * The one live state of the bound headset, kept in the persistent Bluetooth host so it outlives
 * the app. It scans, decodes and follows the lid itself and drives the popup, the island and the
 * widget and relays the ROM's AACP reports to the app. The app reaches it through a versioned Binder; other
 * hosts pull a snapshot through the ROM's headset data provider and hear a dataless broadcast when
 * it changes.
 */
final class HubHost extends Binder implements ScanEngine.Listener, AdvertisementParser.Sink, LidController.Actions {
    private static final String TAG = "HyperPods-X";
    /** Changes inside this window reach consumers as one. */
    private static final long NOTIFY_WINDOW_MS = 250;
    /** Out of range, nothing refreshes the readings; past this age they are hidden. */
    private static final long STALE_READING_MS = 60_000;
    private static final String[] CONSUMERS = {"com.xiaomi.bluetooth", "com.milink.service", "com.miui.securitycenter", "com.android.settings"};
    private static final int PER_USER_RANGE = 100000;

    /** The provider hook and the relay outlive nothing but this generation; null once it retires. */
    private static volatile HubHost instance;

    private final Context context;
    private final SharedPreferences preferences;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final int appUid;
    private final int milinkUid;
    private final int soundSettingsUid;
    private final int systemUiUid;
    private final KeyVault keys;
    private final ScanEngine scan;
    private final AdvertisementParser parser = new AdvertisementParser();
    private final LidController lid = new LidController(this);
    private final WidgetDriver widget;
    private final BatteryNotifier notifier;
    private final SmartRoutingIsland smartRoutingIsland;
    private final CaseThrottle caseThrottle = new CaseThrottle(CaseThrottle.REFRESH_MS);
    private final OnDemandRoutingPolicy wakePolicy = new OnDemandRoutingPolicy();
    private final long started = SystemClock.elapsedRealtime();
    /** Hook results by process, from {@link Compatibility}. */
    private final java.util.concurrent.ConcurrentHashMap<String, Bundle> capabilities = new java.util.concurrent.ConcurrentHashMap<>();
    private BroadcastReceiver capabilityReceiver;
    /** The hub's own view for the adapters in this process. */
    final HubReader reader = HubReader.local(() -> this.state);
    private BroadcastReceiver receiver;
    private NativeAacpHost nativeAacp;
    private SpatialBridgeClient spatialClient;
    private HostControlSession controlSession;
    private HostEarDetection earDetection;
    private HostConversation conversation;
    private HostSmartRouting smartRouting;
    private HostSpatialTracker spatialTracker;
    private Object airCoreManager;
    private Method airCoreRetry;

    // Guarded by this.
    private final BatteryLedger ledger = new BatteryLedger();
    private BatteryAlerts alerts;
    private HubBundles.Control control = HubBundles.Control.DISCONNECTED;
    /** Written under the lock, read anywhere. */
    private volatile String address;
    private int product = -1;
    private IBinder callback;
    private IBinder.DeathRecipient death;
    private PendingIntent popupCredential;
    private long controlLostAt;
    private long lastHeardAt;
    private long lastPanelWakeAt;
    private boolean closed;

    /** Rebuilt on every change and never mutated; binder threads read it without a lock. */
    private volatile HubBundles.State state = HubBundles.State.EMPTY;
    // Main thread only.
    private HubBundles.State announced = HubBundles.State.EMPTY;
    private boolean notifyPending;
    private volatile Proximity latestProximity;
    private boolean lidPreConnectAttempted;
    private boolean lidStealthPreWarm;
    private long lastAutoPreConnectAt = Long.MIN_VALUE / 2;
    private AudioManager audio;
    private AudioManager.AudioPlaybackCallback audioPlaybackCallback;
    private AudioManager.OnModeChangedListener audioModeListener;
    private boolean lastMusicActive;
    private int lastAudioMode = AudioManager.MODE_NORMAL;
    private Method audioConfigIsActive;
    private Method audioConfigClientUid;

    static HubHost install(HyperPodsModule module, Context context, SharedPreferences preferences) throws Exception {
        HubHost host = new HubHost(context, preferences);
        ReloadLifecycle.add(host::close);
        host.receiver = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent intent) {
                if (host.closed || !ReloadLifecycle.isActive() || !HubWire.CONNECT.equals(intent.getAction())) return;
                long age = SystemClock.elapsedRealtime() - intent.getLongExtra(HubWire.EXTRA_CREATED, 0);
                if (age < 0 || age > HubWire.CONNECT_MAX_AGE_MS) return;
                Bundle result = new Bundle();
                result.putBinder(HubWire.EXTRA_BINDER, host);
                setResultExtras(result);
                setResultCode(1);
            }
        };
        context.registerReceiver(host.receiver, new IntentFilter(HubWire.CONNECT), HubWire.PERMISSION, host.main, Context.RECEIVER_EXPORTED);
        host.capabilityReceiver = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent intent) {
                if (host.closed || !ReloadLifecycle.isActive() || !HubWire.CAPABILITIES.equals(intent.getAction())) return;
                // Only the scoped hosts may report; any app could send this broadcast.
                String process = intent.getStringExtra("process");
                int sender = getSentFromUid();
                boolean soundSettings = sender >= 0 && sender == host.soundSettingsUid && HubWire.SOUND_SETTINGS.equals(process);
                if (!host.mayRead(sender) && !soundSettings &&
                    !(BluetoothAudioWire.HOST.equals(process) && BluetoothAudioWire.HOST.equals(getSentFromPackage()))) return;
                Bundle results = intent.getBundleExtra("results");
                if (process != null && !process.isEmpty() && results != null) host.capabilities.put(process, results);
            }
        };
        context.registerReceiver(host.capabilityReceiver, new IntentFilter(HubWire.CAPABILITIES), null, host.main, Context.RECEIVER_EXPORTED);
        hookProvider(module, context.getClassLoader());
        try {
            host.nativeAacp = NativeAacpHost.install(module, context, host.address, preferences);
            try { host.hookAirCoreRetry(module, context.getClassLoader()); }
            catch (Exception | LinkageError error) { DiagnosticLog.w(TAG, "AirCore retry hook unavailable", error); }
            try {
                host.hookWearPlayback(module, context.getClassLoader());
                Compatibility.installed("AirCore wear playback");
            } catch (Exception | LinkageError error) {
                Compatibility.failed("AirCore wear playback", error);
                DiagnosticLog.w(TAG, "AirCore wear playback hook unavailable", error);
            }
            Compatibility.installed("Native AACP");
        }
        catch (Exception | LinkageError error) {
            Compatibility.failed("Native AACP", error);
            DiagnosticLog.w(TAG, "Native AACP bridge unavailable", error);
        }
        host.spatialClient = SpatialBridgeClient.install(context);
        host.earDetection = new HostEarDetection(context, preferences, ignored -> host.publish());
        host.conversation = new HostConversation(context, preferences, ignored -> host.publish());
        host.controlSession = new HostControlSession(context, preferences, host.address, host.nativeAacp,
            host.spatialClient, host.wakePolicy,
            new HostControlSession.Listener() {
                @Override public void onStateChanged() {
                    host.refreshControlFromSession();
                }

                @Override public void onBatteries(List<Battery> batteries) {
                    synchronized (host) {
                        host.ledger.apply(batteries, true, true, SystemClock.elapsedRealtime());
                    }
                    host.sight();
                    host.alert();
                    host.publish();
                    host.scan.refresh();
                }

                @Override public void onProximityKeys(String addr, byte[] irk, byte[] enc) {
                    synchronized (host) {
                        if (host.closed || !addr.equalsIgnoreCase(host.address)) return;
                        try {
                            if (irk != null) host.keys.put(addr, KeyVault.IRK, irk);
                            if (enc != null) host.keys.put(addr, KeyVault.ENC, enc);
                        } catch (Exception error) {
                            DiagnosticLog.w(TAG, "Host KeyVault store failed", error);
                        }
                    }
                    host.publish();
                    host.scan.refresh();
                }

                @Override public void onHostMessage(int code, String arg) {
                    host.callApp(HubWire.ON_MESSAGE, new HubBundles.HostMessage(code, arg).toBundle());
                }

                @Override public void onRawPacket(long session, String addr, byte[] packet) {
                    if (host.spatialTracker != null && packet != null && packet.length > 4 && (packet[4] & 0xff) == 0x17) {
                        host.spatialTracker.onRawPacket(packet);
                    }
                }

                @Override public void onConnectionChanged(boolean connected, boolean forReadback) {
                    synchronized (host) {
                        if (!connected && !forReadback) {
                            host.controlLostAt = SystemClock.elapsedRealtime();
                        }
                    }
                    if (connected && host.nativeAacp != null) {
                        String model = host.controlSession.currentModel();
                        if (!model.isEmpty() && host.nativeAacp.rememberModel(model)) {
                            host.retryAirCore();
                        }
                    }
                    if (host.earDetection != null) host.earDetection.onConnectionChanged(host.address, connected);
                    if (host.conversation != null) host.conversation.onConnectionChanged(host.address, connected);
                    if (host.smartRouting != null) host.smartRouting.onConnectionChanged(connected, forReadback);
                    if (host.spatialTracker != null) host.spatialTracker.onConnectionChanged(connected, forReadback);
                    host.sight();
                    host.refreshControlFromSession();
                }

                @Override public void onWearing(String addr, Event.Wearing wearing) {
                    if (host.earDetection != null) host.earDetection.onWearing(addr, wearing);
                    if (host.conversation != null) host.conversation.onWearing(wearing);
                    if (host.smartRouting != null) host.smartRouting.onWearing(wearing);
                    if (host.spatialTracker != null) host.spatialTracker.onWearing(wearing);
                    if (wearing != null && wearing.getInEarCount() > 0 && !host.isSmartRoutingEnabled()) {
                        host.main.post(host::promoteLidStealthIfReady);
                    }
                }

                @Override public void onConversationEvent(Event.Conversation conv) {
                    if (host.conversation != null) host.conversation.onConversationEvent(conv);
                }

                @Override public void onControlSetting(int id, int[] values, boolean pending) {
                    if (host.conversation != null && id == 0x28) {
                        if (pending && values != null && values.length > 0) {
                            host.conversation.onControlRequested(id, values[0]);
                        }
                        host.conversation.onControlSetting(id, values, pending);
                    }
                }

                @Override public void onControlEvent(Event.Control ctrl) {
                    if (host.smartRouting != null) host.smartRouting.onControl(ctrl);
                }

                @Override public void onConnectedDevices(Event.ConnectedDevices devices) {
                    if (host.smartRouting != null) host.smartRouting.onConnectedDevices(devices);
                }

                @Override public void onAudioSource(Event.AudioSource source) {
                    if (host.smartRouting != null) host.smartRouting.onAudioSource(source);
                }

                @Override public void onSmartRouting(Event.SmartRouting routing) {
                    if (host.smartRouting != null) host.smartRouting.onSmartRouting(routing);
                }

                @Override public void onPageFailed() {
                    if (host.smartRouting != null) host.smartRouting.onPageFailed();
                }

                @Override public boolean isSmartRoutingYielded() {
                    return host.smartRouting != null && host.smartRouting.isYieldedToPeer();
                }

                @Override public boolean isSmartRoutingStandby() {
                    return host.smartRouting != null && host.smartRouting.isStandby();
                }

                @Override public void onStealthActivity() {
                    if (host.smartRouting != null) host.smartRouting.onStealthActivity();
                }
            });
        host.smartRouting = new HostSmartRouting(context, preferences, host.spatialClient, host.wakePolicy, new HostSmartRouting.HostBridge() {
            @Override public String boundAddress() { return host.address; }
            @Override public boolean isControlConnected() { return host.controlSession != null && host.controlSession.isConnected(); }
            @Override public boolean isReadingBack() { return host.controlSession != null && host.controlSession.isReadingBack(); }
            @Override public boolean hasPendingControlWork() { return host.controlSession != null && host.controlSession.hasPendingWork(); }
            @Override public Boolean lidOpen() { return host.lid.open(); }
            @Override public Map<Integer, Reading> readings() {
                synchronized (host) { return host.ledger.getReadings(); }
            }
            @Override public long lastHeardAt() {
                synchronized (host) { return host.lastHeardAt; }
            }
            @Override public boolean writeAacp(byte[] packet) {
                return host.controlSession != null && host.controlSession.writeRawPacket(packet);
            }
            @Override public boolean enqueueAnc(int mode) {
                return host.controlSession != null && host.controlSession.enqueuePanelCommand("anc", mode);
            }
            @Override public String spatialLocalMac() {
                return host.spatialTracker != null ? host.spatialTracker.localBluetoothMac() : "";
            }
            @Override public boolean requestWake(WakeIntent intent, boolean manual, boolean reverse) {
                return host.controlSession != null && host.controlSession.requestWake(intent, manual, reverse);
            }
            @Override public boolean retireStandby() {
                return host.controlSession != null && host.controlSession.retireStandby();
            }
            @Override public void touchStealthActivity() {
                if (host.controlSession != null) host.controlSession.touchStealthActivity();
            }
            @Override public void showYieldIsland(String peerName) {
                HubBundles.State s = host.state;
                PendingIntent target;
                synchronized (host) { target = host.popupCredential; }
                host.smartRoutingIsland.show(host.headsetName(s), s.control.model, s.product, peerName,
                    HubBundles.SmartRoutingIsland.DEFAULT_TIMEOUT_MS, target);
            }
            @Override public void dismissYieldIsland() {
                host.smartRoutingIsland.dismiss();
            }
            @Override public void onSmartRoutingStateChanged() {
                host.publish();
            }
        });
        host.spatialTracker = new HostSpatialTracker(context, host.spatialClient, new HostSpatialTracker.HostBridge() {
            @Override public String boundAddress() { return host.address; }
            @Override public String currentModel() { return host.controlSession != null ? host.controlSession.currentModel() : ""; }
            @Override public String currentFirmware() { return host.controlSession != null ? host.controlSession.currentFirmware() : ""; }
            @Override public boolean isControlConnected() { return host.controlSession != null && host.controlSession.isConnected(); }
            @Override public boolean usesNativeSocket() { return host.controlSession != null && host.controlSession.usesNativeSocket(); }
            @Override public Integer controlValue(int id) { return host.controlSession != null ? host.controlSession.controlValue(id) : null; }
            @Override public boolean writeAacp(byte[] packet) { return host.controlSession != null && host.controlSession.writeRawPacket(packet); }
            @Override public void reconnectControl() { if (host.controlSession != null) host.controlSession.reconnectNow(); }
            @Override public void onSpatialStateChanged() { host.refreshControlFromSession(); }
            @Override public void onHostMessage(int code, String arg) {
                host.callApp(HubWire.ON_MESSAGE, new HubBundles.HostMessage(code, arg).toBundle());
            }
        });
        if (host.nativeAacp != null) {
            host.nativeAacp.setHostListener(new NativeAacpHost.HostListener() {
                @Override public void onConnected(long session, String addr) {
                    host.controlSession.onNativeConnected(session, addr);
                }

                @Override public void onPacket(long session, String addr, byte[] packet) {
                    host.controlSession.onNativePacket(session, addr, packet);
                }

                @Override public void onDisconnected(long session, String addr) {
                    host.controlSession.onNativeDisconnected(session, addr);
                }
            });
        }
        instance = host;
        host.startAudioMonitor();
        host.widget.start();
        host.scan.start();
        host.sight();
        host.publish();
        host.announceReady();
        DiagnosticLog.i(TAG, "State hub ready");
        return host;
    }

    private HubHost(Context context, SharedPreferences preferences) throws PackageManager.NameNotFoundException {
        this.context = context;
        this.preferences = preferences;
        appUid = context.getPackageManager().getPackageUid(HubWire.APP, 0);
        int milink;
        try { milink = context.getPackageManager().getPackageUid("com.milink.service", 0); }
        catch (PackageManager.NameNotFoundException absent) { milink = -1; }
        milinkUid = milink;
        int soundSettings;
        try { soundSettings = context.getPackageManager().getPackageUid(HubWire.SOUND_SETTINGS, 0); }
        catch (PackageManager.NameNotFoundException absent) { soundSettings = -1; }
        soundSettingsUid = soundSettings;
        int systemUi;
        try { systemUi = context.getPackageManager().getPackageUid("com.android.systemui", 0); }
        catch (PackageManager.NameNotFoundException absent) { systemUi = -1; }
        systemUiUid = systemUi;
        keys = new KeyVault(context);
        address = preferences.getString("address", "");
        if (address.isEmpty()) address = keys.address();
        scan = new ScanEngine(context, this);
        widget = new WidgetDriver(context);
        notifier = new BatteryNotifier(context);
        smartRoutingIsland = new SmartRoutingIsland(context, () -> {
            if (smartRouting != null) smartRouting.takeOver(true, true);
        });
        alerts = notifier.restore(address);
        attachInterface(null, HubWire.DESCRIPTOR);
    }

    /** The current generation's hub, or null. */
    static HubHost current() { return instance; }

    /** Relayed from the ROM's Apple scan path on a binder thread. */
    static void relay(ScanResult result) {
        HubHost hub = instance;
        if (hub != null) hub.main.post(() -> hub.onResult(result, HookStrings.get(hub.context, R.string.hook_system_channel)));
    }

    /** Whether advertisements can be attributed: bound, with the identity key. */
    @Override public boolean bound() {
        String bound = address;
        return !bound.isEmpty() && keys.get(bound, KeyVault.IRK) != null;
    }

    @Override public synchronized boolean controlConnected() {
        return control.connected;
    }

    @Override public boolean smartRoutingStandby() {
        return !controlConnected() && isSmartRoutingEnabled();
    }

    @Override public String address() { return address; }

    private void refreshControlFromSession() {
        if (controlSession == null) return;
        boolean audioRoute = spatialTracker != null && spatialTracker.audioRoute();
        int sMode = spatialTracker != null ? spatialTracker.spatialMode() : SpatialWire.MODE_UNKNOWN;
        boolean sAvail = spatialTracker != null && spatialTracker.spatialAvailable();
        boolean sPend = spatialTracker != null && spatialTracker.spatialPending();
        boolean sCal = spatialTracker != null && spatialTracker.spatialCalibrated();
        synchronized (this) {
            if (closed) return;
            control = controlSession.buildControlSnapshot(audioRoute, sMode, sAvail, sPend, sCal);
        }
        sight();
        publish();
        scan.refresh();
    }

    boolean handleNativeControlCommand(String target, String command, int value) {
        if (closed || !ReloadLifecycle.canStartOperation() || address.isEmpty() || !address.equalsIgnoreCase(target)) {
            return false;
        }
        if ("spatial".equals(command)) {
            return requestSpatialMode(target, value);
        }
        return controlSession != null && controlSession.enqueuePanelCommand(command, value);
    }

    boolean requestSpatialMode(String target, int mode) {
        synchronized (this) {
            if (closed || !ReloadLifecycle.canStartOperation() || address.isEmpty() ||
                    !address.equalsIgnoreCase(target) || !control.canRequestSpatialMode(mode)) return false;
        }
        if (spatialTracker == null) return false;
        spatialTracker.selectMode(mode);
        return true;
    }

    boolean hasNativeAacp(String target) {
        return nativeAacp != null && nativeAacp.hasSocket(target);
    }

    private void hookWearPlayback(HyperPodsModule module, ClassLoader loader) throws ReflectiveOperationException {
        // AirCore also sends play/pause for wear reports. EarDetectionController applies the
        // user's preference while the app is receiving these reports on the shared socket.
        Class<?> wearManager = Class.forName("d2.a", false, loader);
        Method playback = wearManager.getDeclaredMethod("t", Context.class, BluetoothDevice.class,
            int.class, BluetoothA2dp.class);
        module.hook(playback).intercept(chain -> {
            BluetoothDevice device = (BluetoothDevice) chain.getArg(1);
            if (ReloadLifecycle.isActive() && device != null && controlConnected() && hasNativeAacp(device.getAddress())) {
                return false;
            }
            return chain.proceed();
        });
    }

    private void hookAirCoreRetry(HyperPodsModule module, ClassLoader loader) throws Exception {
        Class<?> manager = Class.forName("a2.a", false, loader);
        Method retry = manager.getDeclaredMethod("l");
        retry.setAccessible(true);
        airCoreRetry = retry;
        module.hook(retry).intercept(chain -> {
            synchronized (this) { airCoreManager = chain.getThisObject(); }
            return chain.proceed();
        });
    }

    private void retryAirCore() {
        Object manager;
        Method retry;
        synchronized (this) {
            manager = airCoreManager;
            retry = airCoreRetry;
        }
        if (manager == null || retry == null) return;
        try { retry.invoke(manager); }
        catch (ReflectiveOperationException | RuntimeException error) {
            DiagnosticLog.w(TAG, "AirCore native channel retry failed", error);
        }
    }

    /** Other hosts read the snapshot here. Settings also forwards verified spatial commands. */
    private static void hookProvider(HyperPodsModule module, ClassLoader loader) throws Exception {
        Class<?> provider = Class.forName(LidRelayHost.PROVIDER, false, loader);
        Method call = provider.getDeclaredMethod("call", String.class, String.class, Bundle.class);
        module.hook(call).intercept(chain -> {
            Object method = chain.getArg(0);
            if (!ReloadLifecycle.isActive() ||
                    (!HubWire.STATE_METHOD.equals(method) && !HubWire.SPATIAL_MODE_METHOD.equals(method)
                        && !HubWire.WAKE_CONTROL_METHOD.equals(method))) {
                return chain.proceed();
            }
            try {
                HubHost hub = instance;
                int uid = Binder.getCallingUid();
                if (hub == null || !hub.mayRead(uid)) return null;
                if (HubWire.STATE_METHOD.equals(method)) return hub.state.toBundle();
                if (HubWire.WAKE_CONTROL_METHOD.equals(method)) {
                    Bundle response = new Bundle();
                    response.putBoolean("accepted", hub.requestPanelStealthWake((String) chain.getArg(1)));
                    return response;
                }
                ContentProvider endpoint = (ContentProvider) chain.getThisObject();
                Bundle request = (Bundle) chain.getArg(2);
                if (uid % PER_USER_RANGE != Process.SYSTEM_UID || request == null ||
                        !"com.android.settings".equals(endpoint.getCallingPackage())) return null;
                Bundle response = new Bundle();
                response.putBoolean("accepted", hub.requestSpatialMode((String) chain.getArg(1),
                    request.getInt("mode", SpatialWire.MODE_UNKNOWN)));
                return response;
            } catch (Throwable error) {
                DiagnosticLog.w(TAG, "Hub provider request failed", error);
            }
            return null;
        });
    }

    private boolean mayRead(int uid) {
        int app = uid % PER_USER_RANGE;
        return app == Process.SYSTEM_UID || app == Process.BLUETOOTH_UID
            || (milinkUid >= 0 && uid == milinkUid) || (appUid >= 0 && uid == appUid);
    }

    private synchronized void close() {
        if (closed) return;
        closed = true;
        if (instance == this) instance = null;
        for (BroadcastReceiver registered : new BroadcastReceiver[] {receiver, capabilityReceiver}) {
            if (registered == null) continue;
            try { context.unregisterReceiver(registered); } catch (IllegalArgumentException ignored) {}
        }
        receiver = null;
        capabilityReceiver = null;
        if (nativeAacp != null) nativeAacp.close();
        stopAudioMonitor();
        unlinkCallback();
        scan.close();
        lid.close();
        widget.close();
        smartRoutingIsland.close();
        main.removeCallbacksAndMessages(null);
    }

    /** A running app reconnects at once instead of waiting out its backoff. */
    private void announceReady() {
        try {
            Intent ready = new Intent(HubWire.READY).setPackage(HubWire.APP).addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
            context.sendBroadcast(ready, null, shareIdentity());
        } catch (RuntimeException error) {
            DiagnosticLog.w(TAG, "Hub ready announcement failed", error);
        }
    }

    private static Bundle shareIdentity() {
        BroadcastOptions options = BroadcastOptions.makeBasic();
        options.setShareIdentityEnabled(true);
        return options.toBundle();
    }

    // Advertisements and the lid (main thread)

    @Override public void onResult(ScanResult result, String source) {
        if (closed) return;
        String bound = address;
        parser.parse(result, bound, keys.get(bound, KeyVault.IRK), keys.get(bound, KeyVault.ENC), source, this);
        publish();
    }

    @Override public void proximity(Proximity status, long capturedAt, String source) {
        scan.heard();
        long now = SystemClock.elapsedRealtime();
        synchronized (this) {
            product = status.getModelId();
            lastHeardAt = now;
        }
        if (!lid.observe(status.getLidOpen(), capturedAt, source)) return;
        latestProximity = status;
        synchronized (this) { ledger.apply(status.getBatteries(), status.getPrecise(), false, now); }
        alert();
        if (smartRouting != null) smartRouting.onProximityStatus(status);
        if (lidStealthPreWarm && status.getInEar() && !status.getRemoteAudioActive() && !isSmartRoutingEnabled()) {
            promoteLidStealthIfReady();
        }
    }

    @Override public void caseStatus(List<Battery> values, String source) {
        scan.heard();
        long now = SystemClock.elapsedRealtime();
        synchronized (this) { lastHeardAt = now; }
        if (!caseThrottle.admit(values, now)) return;
        DiagnosticLog.i(TAG, "Case status " + source + ": " + describe(values));
        synchronized (this) { ledger.apply(values, true, false, now); }
        alert();
        if (smartRouting != null) smartRouting.onProximityHeard();
    }

    /** Such as "L100+ R98 C89", a plus marking a charging part. */
    private static String describe(List<Battery> values) {
        StringBuilder out = new StringBuilder();
        for (Battery value : values) {
            if (out.length() > 0) out.append(' ');
            out.append(value.getComponent() == 4 ? "L" : value.getComponent() == 2 ? "R" : value.getComponent() == 8 ? "C" : "#" + value.getComponent())
                .append(value.getLevel()).append(value.getCharging() ? "+" : "");
        }
        return out.length() == 0 ? "no levels" : out.toString();
    }

    @Override public void opened() {
        boolean locked = context.getSystemService(KeyguardManager.class).isKeyguardLocked();
        boolean interactive = context.getSystemService(PowerManager.class).isInteractive();
        int popup = showLidPopup(interactive, locked);
        callApp(HubWire.ON_LID, HubBundles.lid(HubBundles.LID_EVENT_OPENED, popup));
        publish();
        maybeAutoPreConnect(latestProximity, "opened");
    }

    @Override public void baselineOpen() {
        maybeAutoPreConnect(latestProximity, "baseline");
    }

    @Override public void onUserUnlocked() {
        if (Boolean.TRUE.equals(lid.open())) {
            maybeAutoPreConnect(latestProximity, "unlock");
        }
    }

    private void maybeAutoPreConnect(Proximity status, String trigger) {
        if (closed || address.isEmpty()) return;
        long now = SystemClock.elapsedRealtime();
        boolean realOpen = "opened".equals(trigger);
        if (realOpen) {
            if (now - lastAutoPreConnectAt < 3_000L) return;
        } else {
            if (lidPreConnectAttempted || now - lastAutoPreConnectAt < 30_000L) return;
        }
        boolean autoConnect = preferences.getBoolean("auto_connect", true);
        boolean locked = context.getSystemService(KeyguardManager.class).isKeyguardLocked();
        boolean interactive = context.getSystemService(PowerManager.class).isInteractive();
        boolean interactiveUnlocked = interactive && !locked;
        boolean competing = interactiveUnlocked && PopupDriver.hasCompetingBluetoothOutput(context, address);
        AudioManager manager = audio != null ? audio : context.getSystemService(AudioManager.class);
        boolean audioConnected = isAudioRouteConnected(manager);
        boolean phoneAudioActive = manager != null && (manager.isMusicActive() || manager.getMode() != AudioManager.MODE_NORMAL);
        String localMac = smartRouting != null ? smartRouting.localBluetoothMac() : "";
        PreConnectDecision decision = ProximityPreConnectPolicy.evaluate(
            status,
            localMac,
            autoConnect,
            interactiveUnlocked,
            competing,
            controlConnected(),
            audioConnected,
            phoneAudioActive,
            spatialClient != null
        );
        if (decision == PreConnectDecision.NONE) {
            if (realOpen && autoConnect && interactiveUnlocked && !competing && !audioConnected && status != null) {
                DiagnosticLog.i(TAG, "Skipped auto pre-connect (" + trigger + "): sources="
                    + status.getSourceCount() + " audioState=" + status.getAudioState() + " inEar=" + status.getInEar());
            } else if (realOpen && autoConnect && !interactiveUnlocked) {
                DiagnosticLog.i(TAG, "Skipped automatic profile reconnect while the phone is locked/asleep");
            }
            return;
        }
        lidPreConnectAttempted = true;
        lastAutoPreConnectAt = now;
        if (decision == PreConnectDecision.STEALTH_PREWARM) {
            DiagnosticLog.i(TAG, "Starting Mac-like stealth pre-warm (" + trigger + ")");
            if (isSmartRoutingEnabled() && smartRouting != null) {
                lidStealthPreWarm = false;
                smartRouting.startLidStealthPreWarm();
            } else if (controlSession != null) {
                lidStealthPreWarm = true;
                controlSession.requestStealthPreWarm(address);
            }
            return;
        }
        lidStealthPreWarm = false;
        DiagnosticLog.i(TAG, "Starting immediate audio+control pre-connect (" + trigger + ")");
        if (smartRouting != null) smartRouting.prepareDirectAudioConnect();
        if (controlSession != null) {
            controlSession.connectAudioAndControl(address);
        } else {
            try { PopupDriver.reconnectProfiles(context, address); }
            catch (RuntimeException error) { DiagnosticLog.w(TAG, "Automatic profile reconnect failed", error); }
        }
    }

    private void promoteLidStealthIfReady() {
        if (closed || !lidStealthPreWarm || address.isEmpty()) return;
        boolean locked = context.getSystemService(KeyguardManager.class).isKeyguardLocked();
        boolean interactive = context.getSystemService(PowerManager.class).isInteractive();
        if (!interactive || locked || PopupDriver.hasCompetingBluetoothOutput(context, address)) return;
        AudioManager manager = audio != null ? audio : context.getSystemService(AudioManager.class);
        if (isAudioRouteConnected(manager)) {
            lidStealthPreWarm = false;
            return;
        }
        lidStealthPreWarm = false;
        DiagnosticLog.i(TAG, "Promoting lid stealth pre-warm on wearing");
        if (controlSession != null) {
            controlSession.connectAudioAndControl(address);
        } else {
            try { PopupDriver.reconnectProfiles(context, address); }
            catch (RuntimeException error) { DiagnosticLog.w(TAG, "Stealth promotion reconnect failed", error); }
        }
    }

    private boolean isAudioRouteConnected(AudioManager manager) {
        if (spatialTracker != null && spatialTracker.audioRoute()) return true;
        if (manager == null || address.isEmpty()) return false;
        try {
            for (AudioDeviceInfo info : manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                if (info.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP && address.equalsIgnoreCase(info.getAddress())) {
                    return true;
                }
            }
        } catch (RuntimeException ignored) {}
        return false;
    }

    private int showLidPopup(boolean interactive, boolean locked) {
        boolean enabled = preferences.getBoolean("popup_enabled", true);
        PopupDriver.Foreground foreground = enabled && interactive && !locked
            ? PopupDriver.foreground(context) : PopupDriver.Foreground.UNKNOWN;
        LidPresentation presentation = LidPresentation.select(enabled, interactive, locked,
            true, foreground.desktop());
        return switch (presentation) {
            case SILENT -> HubBundles.LID_POPUP_SILENT;
            case NOTIFICATION -> HubBundles.LID_POPUP_NOTIFICATION;
            case COMPATIBILITY_CARD -> HubBundles.LID_POPUP_NOTIFICATION;
            case NATIVE_DIALOG, NATIVE_ISLAND -> showNativeLidPopup(foreground);
        };
    }

    private int showNativeLidPopup(PopupDriver.Foreground foreground) {
        if (foreground.desktop() && foreground.dialogOnTop()) {
            DiagnosticLog.i(TAG, "Reused the AirPods fast-connect dialog on the desktop");
            return HubBundles.LID_POPUP_NATIVE;
        }
        try {
            PopupDriver.Request request = popupRequest(false, !foreground.desktop());
            boolean submitted = foreground.desktop() ? PopupDriver.showDialog(context, request)
                : PopupDriver.showIsland(context, request);
            if (submitted) return HubBundles.LID_POPUP_NATIVE;
            DiagnosticLog.w(TAG, "Native headset popup rejected");
        } catch (Throwable error) {
            DiagnosticLog.w(TAG, "Native headset popup unavailable", error);
        }
        return foreground.desktop() ? HubBundles.LID_POPUP_NOTIFICATION : HubBundles.LID_POPUP_SILENT;
    }

    @Override public void confirmed() {
        if (controlSession != null) controlSession.reconnectIfClosed();
        callApp(HubWire.ON_LID, HubBundles.lid(HubBundles.LID_EVENT_CONFIRMED, HubBundles.LID_POPUP_SILENT));
    }

    @Override public void closed(boolean changed, boolean repeat) {
        if (changed) {
            PopupDriver.close(context);
            lidPreConnectAttempted = false;
            lidStealthPreWarm = false;
            if (smartRouting != null) smartRouting.onLidClosed();
        }
        if (changed && !repeat) {
            callApp(HubWire.ON_LID, HubBundles.lid(HubBundles.LID_EVENT_CLOSED, HubBundles.LID_POPUP_SILENT));
            publish();
        }
    }

    // Scan engine (main thread)

    @Override public void onScreen(boolean on) {
        lid.screen(on);
        if (!on) {
            lidPreConnectAttempted = false;
            lidStealthPreWarm = false;
            if (smartRouting != null) smartRouting.onLidClosed();
        }
        // Nothing was heard with the scans off; the readings age again from now.
        if (on) synchronized (this) { ledger.touch(SystemClock.elapsedRealtime()); }
        sight();
        publish();
    }

    @Override public void onTick() {
        long now = SystemClock.elapsedRealtime();
        boolean expired;
        synchronized (this) {
            // The control channel reports batteries only when they change, so its readings age only
            // once it drops, counted from that moment.
            long controlFreshAt = controlConnected() ? now : controlLostAt;
            expired = ledger.expire(STALE_READING_MS, controlFreshAt, now);
        }
        if (expired) DiagnosticLog.i(TAG, "Hub hid readings unheard for " + STALE_READING_MS / 1000 + " s; case status heard "
            + parser.caseMessages + ", decoded " + parser.caseDecoded + "; scan " + scan.mode() + ", screen " + (scan.screenOn() ? "on" : "off")
            + ", control " + (controlConnected() ? "up" : "down"));
        publish();
        // The widget forgets the grip on a launcher restart; this repeats it slowly.
        widget.update(state);
    }

    @Override public void onModeChanged(int mode) {
        DiagnosticLog.i(TAG, "Hub live scan " + (mode == HubBundles.SCAN_LIVE ? "live" : mode == HubBundles.SCAN_IDLE ? "idle" : "off"));
        publish();
    }

    @Override public void onLinked() {
        synchronized (this) { lastHeardAt = SystemClock.elapsedRealtime(); }
        publish();
    }

    // Popups

    private PopupDriver.Request popupRequest(boolean preview, boolean island) {
        HubBundles.State s = state;
        PendingIntent target;
        synchronized (this) { target = popupCredential; }
        // A host restart forgets the app's credential; the settings page opens the same way.
        if (target == null) target = PendingIntent.getActivity(context, 0, new Intent()
            .setClassName(HubWire.APP, HubWire.APP + ".DeviceSettingsActivity").putExtra("device_address", s.address),
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Map<Integer, Reading> r = s.readings;
        int charging = (charging(r, 4) ? 1 : 0) | (charging(r, 2) ? 2 : 0) | (charging(r, 8) ? 4 : 0);
        return new PopupDriver.Request(s.address, headsetName(s), s.control.model, s.product,
            preview, island, s.controlAlive(), preferences.getBoolean("auto_connect", true),
            level(r, 4), level(r, 2), level(r, 8), charging, target);
    }

    /** The system alias, with the control channel's name as a fallback. */
    private String headsetName(HubBundles.State s) {
        String name;
        try { name = context.getSystemService(BluetoothManager.class).getAdapter().getRemoteDevice(s.address).getAlias(); }
        catch (RuntimeException unavailable) { name = null; }
        if (name == null || name.isEmpty()) name = s.control.name;
        return name == null || name.isEmpty() ? "AirPods" : name;
    }

    // Battery alerts

    /** Runs the alerts on the merged readings after a report; any thread. */
    private void alert() {
        List<BatteryAlert> fired;
        String bound;
        synchronized (this) {
            if (closed) return;
            boolean low = alerts.getLowArmed(), full = alerts.getFullArmed();
            fired = alerts.observe(ledger.getReadings(), SystemClock.elapsedRealtime());
            bound = address;
            if (low != alerts.getLowArmed() || full != alerts.getFullArmed()) notifier.save(bound, alerts.getLowArmed(), alerts.getFullArmed());
        }
        if (fired.isEmpty()) return;
        main.post(() -> {
            if (closed || !bound.equals(address)) return;
            HubBundles.State s = state;
            notifier.show(fired, headsetName(s), s.control.model, s.product, preferences.getBoolean("battery_alerts", true));
        });
    }

    /** With the screen off and no control channel nothing refreshes the readings. Main thread. */
    private void sight() {
        if (Looper.myLooper() != Looper.getMainLooper()) { main.post(this::sight); return; }
        boolean live = scan.screenOn() || controlConnected();
        synchronized (this) { alerts.sight(live, SystemClock.elapsedRealtime()); }
    }

    private static int level(Map<Integer, Reading> readings, int component) {
        Reading reading = readings.get(component);
        return reading == null || reading.getLevel() == null ? -1 : reading.getLevel();
    }

    private static boolean charging(Map<Integer, Reading> readings, int component) {
        Reading reading = readings.get(component);
        return reading != null && reading.getLevel() != null && reading.getCharging();
    }

    // State

    private void publish() {
        HubBundles.State next;
        synchronized (this) {
            if (closed) return;
            boolean bound = !address.isEmpty();
            boolean replace = bound && preferences.getBoolean("popup_enabled", true);
            Boolean open = lid.open();
            int lidState = open == null ? HubBundles.LID_UNKNOWN : open ? HubBundles.LID_OPEN : HubBundles.LID_CLOSED;
            int model = product >= 0 ? product : preferences.getInt("panel_product", -1);
            int earCode = earDetection == null ? 0 : earDetection.statusCode();
            int convCode = conversation == null ? 0 : conversation.statusCode();
            String localMac = smartRouting == null ? "" : smartRouting.localBluetoothMac();
            int srCode = smartRouting == null ? 0 : smartRouting.statusCode();
            boolean srAwake = smartRouting != null && smartRouting.isStealthAwake();
            int spCode = spatialTracker == null ? 0 : spatialTracker.statusCode();
            boolean spTracking = spatialTracker != null && spatialTracker.isTrackingActive();
            int spCalProgress = spatialTracker == null ? 0 : spatialTracker.calibrationProgress();
            boolean spoofInstalled = spatialTracker != null && spatialTracker.vendorSpoofInstalled();
            boolean spCollecting = spatialTracker != null && spatialTracker.isCollecting();
            boolean spCalPreparing = spatialTracker != null && spatialTracker.isCalibrationPreparing();
            next = new HubBundles.State(address, ledger.getReadings(), lidState, model, control, callback != null, replace,
                scan.mode(), parser.broadcasts, parser.trusted, parser.candidates, parser.matches,
                started, lastHeardAt, isSmartRoutingEnabled(), localMac, earCode, convCode, srCode, srAwake,
                spCode, spTracking, spCalProgress, spoofInstalled, spCollecting, spCalPreparing);
            state = next;
        }
        if (Looper.myLooper() == Looper.getMainLooper()) scheduleNotify();
        else main.post(this::scheduleNotify);
    }

    private void scheduleNotify() {
        if (notifyPending || closed) return;
        notifyPending = true;
        main.postDelayed(() -> {
            notifyPending = false;
            HubBundles.State current = state;
            if (closed || current.sameContent(announced)) return;
            announced = current;
            notifyConsumers(current);
        }, NOTIFY_WINDOW_MS);
    }

    private void notifyConsumers(HubBundles.State current) {
        Bundle options = shareIdentity();
        for (String consumer : CONSUMERS) {
            try {
                context.sendBroadcast(new Intent(HubWire.CHANGED).setPackage(consumer).addFlags(Intent.FLAG_RECEIVER_FOREGROUND), null, options);
            } catch (RuntimeException error) {
                DiagnosticLog.w(TAG, "Hub change notice failed: " + consumer, error);
            }
        }
        reader.changed();
        widget.update(current);
        callApp(HubWire.ON_STATE, current.toBundle());
    }

    private void startAudioMonitor() {
        AudioManager manager = context.getSystemService(AudioManager.class);
        if (manager == null) return;
        audio = manager;
        try { audioConfigIsActive = AudioPlaybackConfiguration.class.getMethod("isActive"); }
        catch (ReflectiveOperationException ignored) { audioConfigIsActive = null; }
        try { audioConfigClientUid = AudioPlaybackConfiguration.class.getMethod("getClientUid"); }
        catch (ReflectiveOperationException ignored) { audioConfigClientUid = null; }
        lastMusicActive = hasTakeoverPlayback(manager.getActivePlaybackConfigurations(), manager);
        lastAudioMode = manager.getMode();
        AudioManager.AudioPlaybackCallback playback = new AudioManager.AudioPlaybackCallback() {
            @Override public void onPlaybackConfigChanged(List<AudioPlaybackConfiguration> configs) {
                if (closed || !ReloadLifecycle.isActive()) return;
                boolean nowActive = hasTakeoverPlayback(configs, manager);
                if (nowActive == lastMusicActive) return;
                lastMusicActive = nowActive;
                if (!isSmartRoutingEnabled()) return;
                notifyAudioActivity(nowActive, false);
            }
        };
        AudioManager.OnModeChangedListener mode = nextMode -> main.post(() -> {
            if (closed || !ReloadLifecycle.isActive()) return;
            boolean enteringCall = nextMode != AudioManager.MODE_NORMAL && lastAudioMode == AudioManager.MODE_NORMAL;
            lastAudioMode = nextMode;
            if (!enteringCall || !isSmartRoutingEnabled()) return;
            notifyAudioActivity(hasTakeoverPlayback(manager.getActivePlaybackConfigurations(), manager), true);
        });
        try {
            manager.registerAudioPlaybackCallback(playback, main);
            audioPlaybackCallback = playback;
        } catch (RuntimeException error) {
            DiagnosticLog.w(TAG, "Host audio playback monitor unavailable", error);
        }
        try {
            manager.addOnModeChangedListener(context.getMainExecutor(), mode);
            audioModeListener = mode;
        } catch (RuntimeException error) {
            DiagnosticLog.w(TAG, "Host audio mode monitor unavailable", error);
        }
    }

    private boolean hasTakeoverPlayback(List<AudioPlaybackConfiguration> configs, AudioManager manager) {
        if (configs == null || configs.isEmpty()) return false;
        boolean sawActiveGate = audioConfigIsActive != null;
        for (AudioPlaybackConfiguration config : configs) {
            if (config == null) continue;
            if (sawActiveGate) {
                try {
                    if (!Boolean.TRUE.equals(audioConfigIsActive.invoke(config))) continue;
                } catch (ReflectiveOperationException | RuntimeException ignored) {
                    sawActiveGate = false;
                }
            }
            if (audioConfigClientUid != null) {
                try {
                    Object uid = audioConfigClientUid.invoke(config);
                    if (uid instanceof Integer value && BluetoothAudioWire.isExcludedAudioClientUid(value, systemUiUid)) {
                        continue;
                    }
                } catch (ReflectiveOperationException | RuntimeException ignored) {}
            }
            AudioAttributes attrs = config.getAudioAttributes();
            if (attrs == null || !BluetoothAudioWire.isTakeoverAudioUsage(attrs.getUsage())) continue;
            if (sawActiveGate || manager.isMusicActive()) return true;
        }
        return false;
    }

    private void stopAudioMonitor() {
        AudioManager manager = audio;
        audio = null;
        if (manager == null) return;
        if (audioPlaybackCallback != null) {
            try { manager.unregisterAudioPlaybackCallback(audioPlaybackCallback); }
            catch (RuntimeException ignored) {}
            audioPlaybackCallback = null;
        }
        if (audioModeListener != null) {
            try { manager.removeOnModeChangedListener(audioModeListener); }
            catch (RuntimeException ignored) {}
            audioModeListener = null;
        }
    }

    private boolean isSmartRoutingEnabled() {
        return !closed && ReloadLifecycle.isActive()
            && preferences.getBoolean(BluetoothAudioWire.VENDOR_SPOOF_PREFERENCE, false)
            && preferences.getBoolean("smart_routing", false);
    }

    synchronized boolean requestPanelStealthWake(String target) {
        if (closed || !ReloadLifecycle.isActive() || !isSmartRoutingEnabled() || controlConnected()) {
            return false;
        }
        if (target != null && !target.isEmpty() && !target.equalsIgnoreCase(address)) return false;
        long now = SystemClock.elapsedRealtime();
        if (now - lastPanelWakeAt < 8_000L) return false;
        lastPanelWakeAt = now;
        requestWakeFromHost(false, null, 0);
        return true;
    }

    boolean requestAncFromHost(String target, int value) {
        if (closed || !ReloadLifecycle.isActive() || !isSmartRoutingEnabled() || value < 1 || value > 4) return false;
        if (target == null || !target.equalsIgnoreCase(address)) return false;
        return controlSession != null && controlSession.enqueuePanelCommand("anc", value);
    }

    void requestWakeFromHost(boolean takeOver) {
        requestWakeFromHost(takeOver, null, 0);
    }

    void requestWakeFromHost(boolean takeOver, String command, int value) {
        if (!isSmartRoutingEnabled() || smartRouting == null) return;
        smartRouting.onWakeRequest(takeOver, command, value);
    }

    private void notifyAudioActivity(boolean musicActive, boolean enteringCall) {
        if (smartRouting != null) smartRouting.onHostAudioActivity(musicActive, enteringCall);
    }

    private void callApp(int code, Bundle payload) {
        IBinder target;
        synchronized (this) { target = callback; }
        if (target != null) send(target, code, payload);
    }

    /** Oneway, so a stuck app never holds the host's main thread. */
    static void send(IBinder target, int code, Bundle payload) {
        Parcel data = Parcel.obtain();
        try {
            data.writeInterfaceToken(HubWire.CALLBACK_DESCRIPTOR);
            data.writeBundle(payload);
            target.transact(code, data, null, IBinder.FLAG_ONEWAY);
        } catch (RemoteException | RuntimeException error) {
            DiagnosticLog.w(TAG, "Hub callback failed", error);
        } finally {
            data.recycle();
        }
    }

    // App link

    private void unlinkCallback() {
        if (callback != null && death != null) {
            try { callback.unlinkToDeath(death, 0); } catch (RuntimeException ignored) {}
        }
        callback = null;
        death = null;
    }

    private void appDied(IBinder dead) {
        synchronized (this) {
            if (closed || callback != dead) return;
            unlinkCallback();
        }
        DiagnosticLog.i(TAG, "App left the hub (host session remains active)");
        sight();
        publish();
        scan.refresh();
    }

    /** The control channel's readings start to age from now; its live fields no longer hold. */
    private void loseControl() {
        if (control.connected) controlLostAt = SystemClock.elapsedRealtime();
        control = HubBundles.Control.DISCONNECTED;
    }

    private void bind(String next) {
        if (next == null || next.isEmpty() || next.equalsIgnoreCase(address)) return;
        address = next;
        if (nativeAacp != null) nativeAacp.bind(next);
        if (controlSession != null) controlSession.bind(next);
        keys.forgetUnless(next);
        ledger.clear();
        alerts = notifier.restore(next);
        product = -1;
        latestProximity = null;
        main.post(() -> {
            lidPreConnectAttempted = false;
            lidStealthPreWarm = false;
            lastAutoPreConnectAt = Long.MIN_VALUE / 2;
        });
        DiagnosticLog.i(TAG, "Hub bound to a new headset");
    }

    private void unbindDevice() {
        synchronized (this) {
            address = "";
            loseControl();
            if (nativeAacp != null) nativeAacp.bind("");
            if (controlSession != null) controlSession.bind("");
            keys.forgetUnless("");
            ledger.clear();
            product = -1;
            latestProximity = null;
        }
        main.post(() -> {
            lidPreConnectAttempted = false;
            lidStealthPreWarm = false;
            lastAutoPreConnectAt = Long.MIN_VALUE / 2;
        });
        publish();
        scan.refresh();
    }

    @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
        if (code == INTERFACE_TRANSACTION) { if (reply != null) reply.writeString(HubWire.DESCRIPTOR); return true; }
        if (Binder.getCallingUid() != appUid) throw new SecurityException("Unsupported caller");
        data.enforceInterface(HubWire.DESCRIPTOR);
        Bundle request = data.readBundle(getClass().getClassLoader());
        Bundle response = new Bundle();
        int status;
        long identity = Binder.clearCallingIdentity();
        try {
            status = execute(code, request == null ? new Bundle() : request, response);
        } catch (Throwable error) {
            status = HubWire.FAILED;
            response.putString("status", error.getClass().getSimpleName());
            DiagnosticLog.w(TAG, "Hub request " + code + " failed", error);
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
        if (reply != null) { reply.writeNoException(); reply.writeInt(status); reply.writeBundle(response); }
        return true;
    }

    private int execute(int code, Bundle request, Bundle response) throws Exception {
        synchronized (this) {
            // A retired generation guarantees nothing ran; the app reconnects to the new one.
            if (closed || !ReloadLifecycle.isActive()) { response.putBoolean("retired", true); return HubWire.FAILED; }
        }
        switch (code) {
            case HubWire.HELLO: return hello(HubBundles.Hello.from(request), response);
            case HubWire.SET_CONTROL: {
                HubBundles.SetControl req = HubBundles.SetControl.from(request);
                return controlSession != null && controlSession.enqueueControl(req.id(), req.values())
                    ? HubWire.OK : HubWire.FAILED;
            }
            case HubWire.SET_EQUALIZER: {
                HubBundles.SetControl req = HubBundles.SetControl.from(request);
                return controlSession != null && controlSession.enqueueEqualizer(req.values())
                    ? HubWire.OK : HubWire.FAILED;
            }
            case HubWire.SET_CALL_CONTROL: {
                HubBundles.SetControl req = HubBundles.SetControl.from(request);
                return controlSession != null && controlSession.enqueueCallControl(req.values())
                    ? HubWire.OK : HubWire.FAILED;
            }
            case HubWire.RECONNECT:
                if (controlSession != null) controlSession.reconnectNow();
                return HubWire.OK;
            case HubWire.SYNC_CONFIG:
                if (controlSession != null) controlSession.syncConfig();
                if (earDetection != null) earDetection.onConfigChanged();
                if (conversation != null) conversation.onConfigChanged();
                publish();
                return HubWire.OK;
            case HubWire.UNBIND_DEVICE:
                unbindDevice();
                return HubWire.OK;
            case HubWire.PUSH_KEYS: {
                HubBundles.Keys pushed = HubBundles.Keys.from(request);
                synchronized (this) {
                    if (callback == null) return HubWire.DENIED;
                    bind(pushed.address);
                    if (pushed.irk != null) keys.put(address, KeyVault.IRK, pushed.irk);
                    if (pushed.enc != null) keys.put(address, KeyVault.ENC, pushed.enc);
                }
                publish();
                scan.refresh();
                return HubWire.OK;
            }
            case HubWire.GET_STATE:
                response.putAll(state.toBundle());
                return HubWire.OK;
            case HubWire.GET_DIAGNOSTICS:
                response.putInt("scanMode", state.scanMode);
                response.putInt("scanStarts", scan.starts());
                Bundle reports = new Bundle();
                for (java.util.Map.Entry<String, Bundle> entry : capabilities.entrySet()) reports.putBundle(entry.getKey(), entry.getValue());
                response.putBundle("capabilities", reports);
                return HubWire.OK;
            case HubWire.REQUEST_POPUP: {
                if (state.address.isEmpty()) return HubWire.FAILED;
                PopupDriver.Request popup = popupRequest(request.getBoolean("preview"), request.getBoolean("island"));
                response.putBoolean("shown", PopupDriver.show(context, popup));
                return HubWire.OK;
            }
            case HubWire.SET_ALIAS:
                return setAlias(HubBundles.Alias.from(request), response);
            case HubWire.SPATIAL_SELECT_MODE:
                if (spatialTracker != null) spatialTracker.selectMode(request.getInt("mode", SpatialWire.MODE_OFF));
                return HubWire.OK;
            case HubWire.SPATIAL_CALIBRATION_CMD: {
                if (spatialTracker != null) {
                    HubBundles.SpatialCalibrationCmd cmd = HubBundles.SpatialCalibrationCmd.from(request);
                    spatialTracker.handleCalibrationCommand(cmd.action(), cmd.matrix());
                }
                return HubWire.OK;
            }
            case HubWire.SPATIAL_REFRESH:
                if (spatialTracker != null) spatialTracker.refresh();
                return HubWire.OK;
            case HubWire.SMART_ROUTING_TAKEOVER:
                if (smartRouting != null) smartRouting.takeOver(true, request.getBoolean("reverse", false));
                return HubWire.OK;
            case HubWire.STEALTH_WAKE:
                if (smartRouting != null) smartRouting.onWakeRequest(false, null, 0);
                return HubWire.OK;
            case HubWire.PREVIEW_SMART_ROUTING_ISLAND: {
                HubBundles.SmartRoutingIsland island = HubBundles.SmartRoutingIsland.from(request);
                if (island.show()) {
                    HubBundles.State s = state;
                    PendingIntent target;
                    synchronized (this) { target = popupCredential; }
                    smartRoutingIsland.show(headsetName(s), s.control.model, s.product, island.peerName(), island.timeoutMs(), target);
                } else {
                    smartRoutingIsland.dismiss();
                }
                return HubWire.OK;
            }
            default:
                return HubWire.FAILED;
        }
    }

    private synchronized int setAlias(HubBundles.Alias alias, Bundle response) {
        if (closed || callback == null || alias.address.isEmpty() || !address.equalsIgnoreCase(alias.address)) {
            return HubWire.DENIED;
        }
        if (alias.name.isBlank() || alias.name.length() > HubWire.MAX_ALIAS_LENGTH) return HubWire.FAILED;

        BluetoothManager manager = context.getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        int result;
        if (adapter == null || !adapter.isEnabled()) {
            result = BluetoothStatusCodes.ERROR_BLUETOOTH_NOT_ENABLED;
        } else {
            BluetoothDevice device = adapter.getRemoteDevice(address);
            result = device.getBondState() == BluetoothDevice.BOND_BONDED
                ? device.setAlias(alias.name) : BluetoothStatusCodes.ERROR_DEVICE_NOT_BONDED;
        }
        response.putInt(HubWire.BLUETOOTH_STATUS, result);
        return result == BluetoothStatusCodes.SUCCESS ? HubWire.OK : HubWire.FAILED;
    }

    private int hello(HubBundles.Hello hello, Bundle response) throws RemoteException {
        response.putInt("version", HubWire.VERSION);
        if (hello.version != HubWire.VERSION) {
            DiagnosticLog.w(TAG, "Hub version mismatch: app " + hello.version + ", host " + HubWire.VERSION);
            return HubWire.VERSION_MISMATCH;
        }
        if (hello.callback == null) return HubWire.FAILED;
        synchronized (this) {
            unlinkCallback();
            IBinder link = hello.callback;
            IBinder.DeathRecipient recipient = () -> appDied(link);
            link.linkToDeath(recipient, 0);
            callback = link;
            death = recipient;
            popupCredential = hello.popupCredential;
            bind(hello.address);
        }
        sight();
        publish();
        scan.refresh();
        response.putAll(state.toBundle());
        DiagnosticLog.i(TAG, "App joined the hub");
        return HubWire.OK;
    }
}
