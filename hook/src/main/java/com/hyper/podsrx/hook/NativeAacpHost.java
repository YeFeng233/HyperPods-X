package com.hyper.podsrx.hook;

import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.IBinder;
import com.hyper.podsrx.protocol.Aacp;
import com.hyper.podsrx.protocol.AacpReports;
import com.hyper.podsrx.protocol.MotionCodec;
import java.io.InputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;

/** Observes bytes after the ROM reads them and writes app commands to that same socket. */
final class NativeAacpHost {
    private static final String TAG = "HyperPods-X";
    private static final List<byte[]> MOTION_SETUP = MotionCodec.INSTANCE.rtBuddySetup();
    interface HostListener {
        void onConnected(long session, String address);
        void onPacket(long session, String address, byte[] packet);
        void onDisconnected(long session, String address);
    }

    private final Context context;
    private final SharedPreferences preferences;
    private final Method port;
    private final Method isConnected;
    private final Method supportsL2cap;
    private Method disconnectDevice;
    private Method connectDevice;
    private String address;
    private IBinder subscriber;
    private HostListener hostListener;
    private Link link;
    private long sequence;
    private volatile boolean closed;
    private volatile boolean allowInternalDisconnect;
    private volatile boolean standbyAllowed = true;

    private static final class Link {
        final BluetoothSocket socket;
        final long id;
        final AacpReports reports = new AacpReports();
        InputStream source;
        InputStream wrapper;
        Handler owner;
        boolean restartQueued;
        boolean confirmed;

        Link(BluetoothSocket socket, long id) {
            this.socket = socket;
            this.id = id;
        }
    }

    private NativeAacpHost(Context context, String address, SharedPreferences preferences) throws ReflectiveOperationException {
        this.context = context;
        this.preferences = preferences;
        this.address = address;
        port = BluetoothSocket.class.getDeclaredMethod("getPort");
        port.setAccessible(true);
        Method connected = null;
        try {
            connected = BluetoothDevice.class.getMethod("isConnected");
        } catch (NoSuchMethodException ignored) {}
        isConnected = connected;
        Class<?> storage = Class.forName("com.xiaomi.bluetooth.modules.airlibrary.db.AirLocalStorage",
            false, context.getClassLoader());
        supportsL2cap = storage.getDeclaredMethod("isFeatureSupport", Context.class, BluetoothDevice.class, String.class);
    }

    static NativeAacpHost install(HyperPodsModule module, Context context, String address, SharedPreferences preferences) throws ReflectiveOperationException {
        NativeAacpHost host = new NativeAacpHost(context, address, preferences);
        try {
            host.installAirCoreReader(module, context.getClassLoader());
            Compatibility.installed("Native AACP readback");
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            Compatibility.failed("Native AACP readback", error);
            DiagnosticLog.w(TAG, "AirCore reader unavailable; observing socket streams", error);
            module.hook(BluetoothSocket.class.getMethod("getInputStream")).intercept(chain -> {
                InputStream source = (InputStream) chain.proceed();
                BluetoothSocket socket = (BluetoothSocket) chain.getThisObject();
                host.observe(socket, false);
                return host.wrap(socket, source);
            });
        }
        module.hook(BluetoothSocket.class.getMethod("close")).intercept(chain -> {
            BluetoothSocket socket = (BluetoothSocket) chain.getThisObject();
            if (host.shouldKeepStandbySocket(socket)) {
                DiagnosticLog.i(TAG, "Blocked BluetoothSocket.close() for Smart Routing standby");
                return null;
            }
            try {
                return chain.proceed();
            } finally {
                host.forget(socket);
            }
        });
        return host;
    }

    private void installAirCoreReader(HyperPodsModule module, ClassLoader loader) throws ReflectiveOperationException {
        Class<?> airCore = Class.forName("a2.a", false, loader);
        Method onDeviceDisconnected = airCore.getDeclaredMethod("k", BluetoothDevice.class);
        Class<?> transport = Class.forName("a2.b", false, loader);
        disconnectDevice = transport.getDeclaredMethod("c", BluetoothDevice.class);
        connectDevice = transport.getDeclaredMethod("b", BluetoothDevice.class, int.class);
        Method dispatch = transport.getDeclaredMethod("f", BluetoothDevice.class, byte[].class);
        Class<?> info = Class.forName("c2.e", false, loader);
        Method socketFor = info.getDeclaredMethod("h");
        Method received = info.getDeclaredMethod("r", BluetoothDevice.class, byte[].class);
        module.hook(onDeviceDisconnected).intercept(chain -> {
            BluetoothDevice device = (BluetoothDevice) chain.getArg(0);
            if (shouldKeepStandbyL2cap(device)) {
                DiagnosticLog.i(TAG, "Kept AirCore AACP session alive for Smart Routing standby");
                return null;
            }
            return chain.proceed();
        });
        module.hook(disconnectDevice).intercept(chain -> {
            BluetoothDevice device = (BluetoothDevice) chain.getArg(0);
            if (shouldKeepStandbyL2cap(device)) {
                DiagnosticLog.i(TAG, "Kept native AACP L2CAP open for Smart Routing standby");
                return null;
            }
            return chain.proceed();
        });
        module.hook(dispatch).intercept(chain -> {
            synchronized (this) {
                BluetoothDevice device = (BluetoothDevice) chain.getArg(0);
                if (link != null && link.owner == null && link.socket.getRemoteDevice().equals(device)) {
                    link.owner = (Handler) chain.getThisObject();
                }
            }
            return chain.proceed();
        });
        // This callback carries the exact SDU and socket, including when the ROM reader predates a module reload.
        module.hook(received).intercept(chain -> {
            if (!closed && ReloadLifecycle.isActive()) {
                BluetoothSocket socket = (BluetoothSocket) socketFor.invoke(chain.getThisObject());
                byte[] bytes = (byte[]) chain.getArg(1);
                if (socket != null && bytes != null && bytes.length > 0) received(socket, bytes, 0, bytes.length);
            }
            return chain.proceed();
        });
    }

    synchronized void bind(String target) {
        if (address.equalsIgnoreCase(target)) return;
        forgetLink();
        address = target;
    }

    synchronized void subscribe(IBinder callback) {
        subscriber = callback;
        if (callback == null || link == null) return;
        send(true, null);
        for (byte[] report : link.reports.snapshot()) send(true, report);
    }

    synchronized void setHostListener(HostListener listener) {
        this.hostListener = listener;
        if (listener == null || link == null) return;
        listener.onConnected(link.id, address);
        for (byte[] report : link.reports.snapshot()) listener.onPacket(link.id, address, report);
    }

    int route(String target) throws ReflectiveOperationException {
        return route(target, false);
    }

    int route(String target, boolean allowOnDemand) throws ReflectiveOperationException {
        if (!canConsiderDirect(target)) return HubWire.AACP_WAIT;
        BluetoothManager manager = context.getSystemService(BluetoothManager.class);
        if (manager == null || manager.getAdapter() == null) return HubWire.AACP_WAIT;
        BluetoothDevice device = manager.getAdapter().getRemoteDevice(target);
        if (device.getBondState() != BluetoothDevice.BOND_BONDED) return HubWire.AACP_WAIT;
        if (allowOnDemand) return HubWire.AACP_DIRECT;
        // Retain the ROM's original model and cloud configuration decision.
        boolean supported = (boolean) supportsL2cap.invoke(null, context, device, "ConnectL2cap");
        return !supported && canConsiderDirect(target) ? HubWire.AACP_DIRECT : HubWire.AACP_WAIT;
    }

    synchronized boolean retireStandby() {
        standbyAllowed = false;
        if (closed || link == null || !link.socket.isConnected()) return true;
        if (link.owner == null || disconnectDevice == null) return false;
        Link expected = link;
        BluetoothDevice device = expected.socket.getRemoteDevice();
        return expected.owner.post(() -> {
            synchronized (this) {
                if (closed || link != expected) return;
            }
            try {
                allowInternalDisconnect = true;
                disconnectDevice.invoke(expected.owner, device);
                DiagnosticLog.i(TAG, "Gracefully retired native AACP standby L2CAP");
            } catch (ReflectiveOperationException | RuntimeException error) {
                DiagnosticLog.w(TAG, "Retire native AACP standby failed", error);
            } finally {
                allowInternalDisconnect = false;
            }
        });
    }

    private synchronized boolean canConsiderDirect(String target) {
        if (link != null && !link.socket.isConnected()) forgetLink();
        return !closed && !target.isEmpty() && address.equalsIgnoreCase(target)
            && (subscriber != null || hostListener != null) && link == null;
    }

    synchronized boolean hasSocket(String target) {
        return !closed && address.equalsIgnoreCase(target) && link != null && link.socket.isConnected();
    }

    synchronized boolean rememberModel(String model) {
        String type = switch (model == null ? "" : model) {
            case "A3531", "A3532", "A3533", "A3439", "A3440", "A3441" -> "1B20";
            case "A3063", "A3064", "A3065" -> "2720";
            default -> null;
        };
        if (type == null || address.isEmpty()) return false;
        String key = address + "-type";
        SharedPreferences models = context.getSharedPreferences("AirpodsModel", Context.MODE_PRIVATE | 4);
        if (!type.equals(models.getString(key, ""))) {
            models.edit().putString(key, type).apply();
            DiagnosticLog.i(TAG, "Stored ROM AirPods model " + type);
        }
        return true;
    }

    boolean writePacket(String target, long expectedSession, byte[] packet) throws IOException {
        if (packet == null || packet.length > HubWire.MAX_AACP_PACKET ||
            (!Aacp.INSTANCE.hasDataHeader(packet) && MOTION_SETUP.stream().noneMatch(setup -> Arrays.equals(setup, packet)))) {
            return false;
        }
        BluetoothSocket socket;
        synchronized (this) {
            if (!hasSocket(target) || link.id != expectedSession) return false;
            socket = link.socket;
        }
        OutputStream output = socket.getOutputStream();
        synchronized (output) {
            output.write(packet);
            output.flush();
        }
        return true;
    }

    boolean write(HubBundles.AacpPacket request) throws IOException {
        synchronized (this) {
            if (subscriber == null) return false;
        }
        return writePacket(request.address(), request.session(), request.packet());
    }

    synchronized boolean restartSession(String target, long expectedSession) {
        if (!hasSocket(target) || link.id != expectedSession || link.owner == null) return false;
        Link expected = link;
        if (expected.restartQueued) return true;
        expected.restartQueued = expected.owner.post(() -> {
            synchronized (this) {
                if (closed || link != expected || !expected.socket.isConnected()) {
                    expected.restartQueued = false;
                    return;
                }
            }
            BluetoothDevice device = expected.socket.getRemoteDevice();
            try {
                // Execute both operations on AirCore's transport looper and keep A2DP/HFP on their existing links.
                allowInternalDisconnect = true;
                try {
                    disconnectDevice.invoke(expected.owner, device);
                } finally {
                    allowInternalDisconnect = false;
                }
                connectDevice.invoke(expected.owner, device, Aacp.PSM);
            } catch (ReflectiveOperationException | RuntimeException error) {
                DiagnosticLog.w(TAG, "AirCore AACP readback failed", error);
            } finally {
                synchronized (this) { expected.restartQueued = false; }
            }
        });
        return expected.restartQueued;
    }

    synchronized boolean restart(HubBundles.AacpPacket request) {
        if (subscriber == null) return false;
        return restartSession(request.address(), request.session());
    }

    private synchronized boolean shouldKeepStandbySocket(BluetoothSocket socket) {
        if (socket == null || link == null || link.socket != socket) return false;
        return shouldKeepStandbyL2cap(socket.getRemoteDevice());
    }

    private synchronized boolean shouldKeepStandbyL2cap(BluetoothDevice device) {
        if (closed || !ReloadLifecycle.isActive() || allowInternalDisconnect || !standbyAllowed || device == null) return false;
        if (preferences == null
            || !preferences.getBoolean(BluetoothAudioWire.VENDOR_SPOOF_PREFERENCE, false)
            || !preferences.getBoolean("smart_routing", false)) {
            return false;
        }
        if (address.isEmpty() || !address.equalsIgnoreCase(device.getAddress())) return false;
        if (link == null || !link.socket.isConnected()) return false;
        if (isConnected == null) return false;
        try {
            return Boolean.TRUE.equals(isConnected.invoke(device));
        } catch (ReflectiveOperationException | RuntimeException error) {
            return false;
        }
    }

    private synchronized void observe(BluetoothSocket socket, boolean connecting) {
        if (link != null && link.socket == socket) return;
        if (closed || !ReloadLifecycle.isActive() || address.isEmpty() || (!connecting && !socket.isConnected())) return;
        try {
            if (socket.getConnectionType() != BluetoothSocket.TYPE_L2CAP || socket.getRemoteDevice() == null
                || !address.equalsIgnoreCase(socket.getRemoteDevice().getAddress()) || (int) port.invoke(socket) != Aacp.PSM) return;
            forgetLink();
            standbyAllowed = true;
            link = new Link(socket, ++sequence);
            send(true, null);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            DiagnosticLog.w(TAG, "Native AACP socket unavailable", error);
        }
    }

    private synchronized void received(BluetoothSocket socket, byte[] buffer, int offset, int count) {
        // Also discover a socket whose stream was obtained before a module reload.
        if (link == null || link.socket != socket) observe(socket, false);
        if (link == null || link.socket != socket || count > HubWire.MAX_AACP_PACKET) return;
        List<byte[]> reports = link.reports.feed(Arrays.copyOfRange(buffer, offset, offset + count));
        if (reports.isEmpty()) return;
        if (!link.confirmed) {
            link.confirmed = true;
            DiagnosticLog.i(TAG, "Attached to HyperOS native AACP");
        }
        for (byte[] report : reports) send(true, report);
    }

    private synchronized InputStream wrap(BluetoothSocket socket, InputStream source) {
        if (link == null || link.socket != socket) return source;
        if (link.source == source && link.wrapper != null) return link.wrapper;
        link.source = source;
        link.wrapper = new AacpInputStream(source, socket, this);
        return link.wrapper;
    }

    private synchronized void forget(BluetoothSocket socket) {
        if (link != null && link.socket == socket) forgetLink();
    }

    private void forgetLink() {
        if (link == null) return;
        send(false, null);
        link = null;
    }

    private void send(boolean connected, byte[] packet) {
        HostListener host = hostListener;
        if (host != null && link != null) {
            if (!connected) host.onDisconnected(link.id, address);
            else if (packet == null) host.onConnected(link.id, address);
            else host.onPacket(link.id, address, packet);
        }
        if (subscriber == null) return;
        try {
            HubHost.send(subscriber, HubWire.ON_AACP,
                new HubBundles.AacpPacket(link.id, address, connected, packet).toBundle());
        } catch (RuntimeException | LinkageError error) {
            DiagnosticLog.w(TAG, "Native AACP relay unavailable", error);
        }
    }

    synchronized void close() {
        closed = true;
        forgetLink();
        subscriber = null;
    }

    private static final class AacpInputStream extends InputStream {
        private final InputStream source;
        private final BluetoothSocket socket;
        private final NativeAacpHost owner;

        AacpInputStream(InputStream source, BluetoothSocket socket, NativeAacpHost owner) {
            this.source = source;
            this.socket = socket;
            this.owner = owner;
        }

        @Override public int read() throws IOException {
            byte[] one = new byte[1];
            int count = read(one, 0, 1);
            return count < 0 ? -1 : one[0] & 0xff;
        }

        @Override public int read(byte[] buffer, int offset, int length) throws IOException {
            try {
                int count = source.read(buffer, offset, length);
                if (count > 0) owner.received(socket, buffer, offset, count);
                else if (count < 0) owner.forget(socket);
                return count;
            } catch (IOException error) {
                owner.forget(socket);
                throw error;
            }
        }

        @Override public void close() throws IOException {
            try { source.close(); }
            finally { owner.forget(socket); }
        }

        @Override public int available() throws IOException { return source.available(); }
    }
}
