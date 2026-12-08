package com.hyper.podsrx.hook;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import com.hyper.podsrx.protocol.Aacp;
import com.hyper.podsrx.protocol.Event;
import com.hyper.podsrx.protocol.MotionCalibration;
import com.hyper.podsrx.protocol.MotionCodec;
import com.hyper.podsrx.protocol.Quaternion;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Host-resident Spatial Audio & Head Tracking coordinator inside {@code com.xiaomi.bluetooth}.
 * Subscribes directly to {@code 0x17} motion frames, computes calibrated head-to-stage rotation
 * vectors, pushes poses straight to {@link SpatialBridgeClient} in {@code com.android.bluetooth},
 * and persists the 3x3 calibration matrix in Device-Protected Storage.
 */
final class HostSpatialTracker {
    private static final String TAG = "HyperPods-X";
    private static final long MOTION_WATCHDOG_MS = 1_000L;
    private static final long MOTION_STALE_MS = 2_500L;
    private static final long DIAGNOSTIC_MAX_MS = 300_000L;

    static final int STATUS_IDLE = 0;
    static final int STATUS_TRACKING = 1;
    static final int STATUS_CALIBRATING = 2;
    static final int STATUS_STOPPING = 3;

    interface HostBridge {
        String boundAddress();
        String currentModel();
        String currentFirmware();
        boolean isControlConnected();
        boolean usesNativeSocket();
        Integer controlValue(int id);
        boolean writeAacp(byte[] packet);
        void reconnectControl();
        void onSpatialStateChanged();
        void onHostMessage(int code, String arg);
    }

    private record PoseSample(long captured, long generation, float x, float y, float z) {}

    private final Context context;
    private final SharedPreferences hostStorage;
    private final AudioManager audio;
    private final SpatialBridgeClient spatialClient;
    private final HostBridge bridge;
    private final HandlerThread trackerThread;
    private final Handler handler;
    private final HandlerThread poseThread;
    private final Handler poseHandler;

    private final Object motionLock = new Object();
    private final Map<Integer, MotionCodec.SensorService> services = new ConcurrentHashMap<>();
    private final AtomicReference<PoseSample> pendingPose = new AtomicReference<>();
    private final AtomicLong poseSequence = new AtomicLong();

    private volatile boolean closed;
    private volatile boolean active;
    private volatile boolean forwarding;
    private volatile boolean trackingRequested;
    private volatile boolean modeChanging;
    private volatile boolean calibrationMode;
    private volatile boolean calibrationPreparing;
    private volatile boolean collecting;
    private volatile boolean stopping;
    private volatile Thread setupWorker;

    private volatile boolean audioRoute;
    private volatile boolean spatialAvailable;
    private volatile boolean spatialCompatible;
    private volatile boolean spatialNativeActive;
    private volatile boolean vendorSpoofInstalled;
    private volatile String spatialLocalMac = "";
    private volatile int spatialMode = SpatialWire.MODE_UNKNOWN;
    private volatile int statusCode = STATUS_IDLE;

    private MotionCalibration calibration = new MotionCalibration();
    private volatile List<Double> matrix;
    private Quaternion neutral;
    private volatile Quaternion latest;
    private volatile long latestAt;
    private volatile long motionStartedAt;
    private volatile long session;
    private volatile long operation;
    private int requestSequence;
    private volatile int profileService = -1;
    private volatile int poses;
    private boolean ownershipTouched;
    private Integer ownershipBefore;
    private boolean resumeTrackingAfterReadback;

    private final Runnable motionWatchdog = new Runnable() {
        @Override public void run() {
            if (closed || !active) return;
            long now = SystemClock.elapsedRealtime();
            if (latestAt > 0 && now - latestAt > MOTION_STALE_MS) {
                stopMotion("Motion stream interrupted");
                return;
            }
            if (!forwarding && motionStartedAt > 0 && now - motionStartedAt > DIAGNOSTIC_MAX_MS) {
                stopMotion("Motion session finished");
                return;
            }
            handler.postDelayed(this, MOTION_WATCHDOG_MS);
        }
    };

    HostSpatialTracker(Context context, SpatialBridgeClient spatialClient, HostBridge bridge) {
        this.context = context.getApplicationContext();
        this.hostStorage = this.context.createDeviceProtectedStorageContext()
            .getSharedPreferences("hyperpods_hub", Context.MODE_PRIVATE);
        this.audio = this.context.getSystemService(AudioManager.class);
        this.spatialClient = spatialClient;
        this.bridge = bridge;

        this.trackerThread = new HandlerThread("hyperpods-spatial-tracker");
        this.trackerThread.start();
        this.handler = new Handler(trackerThread.getLooper());

        this.poseThread = new HandlerThread("hyperpods-spatial-pose");
        this.poseThread.start();
        this.poseHandler = new Handler(poseThread.getLooper());

        if (spatialClient != null) {
            spatialClient.setListener(new SpatialBridgeClient.Listener() {
                @Override public void onSpatialHostReady() {
                    refresh();
                }

                @Override public void onSpatialHostChanged() {
                    refresh();
                }

                @Override public void onSpatialHostLost() {
                    handler.post(() -> {
                        if (forwarding || active || trackingRequested || calibrationMode) {
                            stopMotion("SpatialHost lost");
                        }
                        refreshInternal();
                    });
                }
            });
        }

        ReloadLifecycle.rejectWhile(() -> active || forwarding || calibrationMode);
        ReloadLifecycle.add(this::close);
        handler.post(this::refreshInternal);
    }

    boolean audioRoute() { return audioRoute; }
    int spatialMode() { return spatialMode; }
    boolean spatialAvailable() { return spatialAvailable; }
    boolean spatialPending() { return modeChanging || trackingRequested || stopping || calibrationMode; }
    boolean spatialCalibrated() { return matrix != null; }
    boolean vendorSpoofInstalled() { return vendorSpoofInstalled; }
    String localBluetoothMac() { return spatialLocalMac; }
    int statusCode() { return statusCode; }
    boolean isTrackingActive() { return forwarding; }
    boolean isCollecting() { return collecting; }
    boolean isCalibrationPreparing() { return calibrationPreparing; }
    int calibrationProgress() {
        synchronized (motionLock) {
            return matrix != null && !calibrationMode ? 3 : calibration.getProgress();
        }
    }

    void refresh() {
        if (closed) return;
        handler.post(this::refreshInternal);
    }

    void onConnectionChanged(boolean connected, boolean forReadback) {
        if (closed) return;
        handler.post(() -> {
            if (!connected) {
                resumeTrackingAfterReadback = forReadback && (resumeTrackingAfterReadback || trackingRequested || forwarding);
                if (!forReadback) ownershipTouched = false;
                if (active || forwarding || trackingRequested || calibrationMode) {
                    stopMotion(forReadback ? "Reading settings" : "Control disconnected");
                }
                refreshInternal();
                return;
            }
            if (!forReadback) resumeTrackingAfterReadback = false;
            loadCalibration();
            refreshInternal();
        });
    }

    void onWearing(Event.Wearing event) {
        if (closed || event == null) return;
        handler.post(() -> {
            if (event.getInEarCount() == 0) {
                resumeTrackingAfterReadback = false;
                if (active || forwarding || trackingRequested || calibrationMode) {
                    stopMotion("Earbuds removed");
                }
            } else if (resumeTrackingAfterReadback && bridge.isControlConnected()) {
                resumeTrackingAfterReadback = false;
                startTracking();
            }
        });
    }

    void selectMode(int mode) {
        if (closed) return;
        handler.post(() -> {
            resumeTrackingAfterReadback = false;
            if (modeChanging || stopping || calibrationMode) return;
            if (mode == SpatialWire.MODE_HEAD_TRACKING) {
                startTracking();
                return;
            }
            if (mode != SpatialWire.MODE_OFF && mode != SpatialWire.MODE_FIXED) return;
            boolean canStop = mode == SpatialWire.MODE_OFF && (active || trackingRequested || forwarding);
            if (!audioRoute && !canStop) return;
            if (active || trackingRequested || forwarding) {
                stopMotion("Switching spatial mode");
            }
            modeChanging = true;
            notifyChanged();
            try {
                boolean enabled = mode == SpatialWire.MODE_FIXED;
                String addr = bridge.boundAddress();
                if (!addr.isEmpty() && spatialClient != null) {
                    spatialClient.setFixed(addr, enabled);
                }
                refreshInternal();
            } finally {
                modeChanging = false;
                notifyChanged();
            }
        });
    }

    void handleCalibrationCommand(int action, float[] submittedMatrix) {
        if (closed) return;
        handler.post(() -> {
            switch (action) {
                case HubWire.CAL_START -> beginCalibration();
                case HubWire.CAL_SAMPLE -> sampleCalibrationStep();
                case HubWire.CAL_FINISH -> {
                    if (submittedMatrix != null && submittedMatrix.length == 9) {
                        List<Double> list = new ArrayList<>(9);
                        boolean valid = true;
                        for (float f : submittedMatrix) {
                            if (!Float.isFinite(f)) { valid = false; break; }
                            list.add((double) f);
                        }
                        if (valid) {
                            matrix = list;
                            persistCalibration(list);
                            notifyChanged();
                        }
                    } else {
                        sampleCalibrationStep();
                    }
                }
                case HubWire.CAL_CANCEL -> cancelCalibration();
                case HubWire.CAL_RECENTER -> recenter();
                case HubWire.CAL_SELF_CHECK -> {
                    refreshInternal();
                    boolean ok = matrix != null && audioRoute && spatialAvailable;
                    bridge.onHostMessage(ok ? HubWire.MSG_SPATIAL_SELF_CHECK_OK : HubWire.MSG_SPATIAL_SELF_CHECK_FAILED, "");
                }
            }
        });
    }

    /**
     * Processes 0x17 motion packets inline under {@link #motionLock} so high-frequency pose frames
     * never queue behind blocking setup steps on {@link #trackerThread}.
     */
    void onRawPacket(byte[] packet) {
        if (closed || !active || packet == null || packet.length < 6 || (packet[4] & 0xff) != 0x17) return;
        List<MotionCodec.SensorService> descriptors = MotionCodec.INSTANCE.services(packet);
        for (MotionCodec.SensorService s : descriptors) {
            services.put(s.getId(), s);
        }
        Event.Motion motion = MotionCodec.INSTANCE.decode(packet, profileService);
        if (motion == null) return;

        long now = SystemClock.elapsedRealtime();
        PoseSample nextPose = null;
        synchronized (motionLock) {
            if (!active) return;
            poses++;
            latest = motion.getOrientation();
            latestAt = now;
            if (neutral == null) neutral = motion.getOrientation();
            if (collecting) calibration.sample(motion.getOrientation());

            List<Double> calMatrix = matrix;
            if (forwarding && calMatrix != null && neutral != null) {
                List<Double> raw = neutral.inverse().times(motion.getOrientation()).rotationVector();
                List<Double> calibrated = MotionCalibration.Companion.apply(calMatrix, raw);
                List<Double> headToStage = MotionCalibration.Companion.toHeadToStage(calibrated);
                nextPose = new PoseSample(
                    now,
                    session,
                    headToStage.get(0).floatValue(),
                    headToStage.get(1).floatValue(),
                    headToStage.get(2).floatValue()
                );
            }
        }
        if (nextPose != null) {
            pendingPose.set(nextPose);
            poseHandler.post(this::sendLatestPose);
        }
    }

    private void sendLatestPose() {
        PoseSample sample = pendingPose.getAndSet(null);
        if (sample == null || closed || !forwarding || sample.generation() != session) return;
        if (SystemClock.elapsedRealtime() - sample.captured() > 250L) return;
        String addr = bridge.boundAddress();
        if (addr.isEmpty() || spatialClient == null) return;
        Bundle reply = spatialClient.sendPose(
            addr,
            sample.captured(),
            poseSequence.incrementAndGet(),
            new float[]{sample.x(), sample.y(), sample.z()}
        );
        if (!reply.getBoolean("ok", false) && forwarding && sample.generation() == session) {
            handler.post(() -> {
                if (forwarding && sample.generation() == session) {
                    stopMotion("Tracking interrupted");
                }
            });
        }
    }

    // Internal state machine (runs on handler, with blocking motion setup offloaded to setupWorker)

    private void refreshInternal() {
        String addr = bridge.boundAddress();
        if (addr.isEmpty() || spatialClient == null) {
            audioRoute = false;
            spatialAvailable = false;
            spatialMode = SpatialWire.MODE_UNKNOWN;
            notifyChanged();
            return;
        }
        loadCalibration();
        Bundle b = spatialClient.query(addr);
        boolean ok = b.getBoolean("ok", false);
        audioRoute = b.getBoolean("route", false);
        spatialAvailable = b.getBoolean("available", false);
        spatialCompatible = b.getBoolean("compatible", false);
        spatialNativeActive = b.getBoolean("nativeActive", false);
        if (ok) {
            vendorSpoofInstalled = b.getBoolean("vendorSpoofInstalled", false);
            String mac = b.getString("localMac", "");
            if (mac != null && !mac.isEmpty()) spatialLocalMac = mac;
        }
        boolean enabled = b.getBoolean("enabled", false);

        if (ok && !spatialCompatible && (forwarding || (trackingRequested && !calibrationMode))) {
            stopMotion("System spatial disabled");
        } else if (forwarding && !spatialNativeActive) {
            stopMotion("Spatial tracking stopped");
        }

        if (!ok) {
            spatialMode = SpatialWire.MODE_UNKNOWN;
        } else if (forwarding && spatialNativeActive) {
            spatialMode = SpatialWire.MODE_HEAD_TRACKING;
        } else if (spatialCompatible && enabled) {
            spatialMode = SpatialWire.MODE_FIXED;
        } else {
            spatialMode = SpatialWire.MODE_OFF;
        }
        notifyChanged();
    }

    private void startTracking() {
        if (trackingRequested || stopping || modeChanging || calibrationMode) return;
        loadCalibration();
        if (matrix == null || !bridge.isControlConnected()) return;
        refreshInternal();
        if (!spatialAvailable || !audioRoute) return;

        trackingRequested = true;
        long opGen = ++operation;
        notifyChanged();

        launchSetupWorker(opGen, true);
    }

    private void beginCalibration() {
        resumeTrackingAfterReadback = false;
        if (stopping || trackingRequested || forwarding || modeChanging || calibrationMode) return;
        if (!bridge.isControlConnected()) return;
        refreshInternal();
        synchronized (motionLock) {
            calibration = new MotionCalibration();
        }
        calibrationMode = true;
        calibrationPreparing = true;
        collecting = false;
        statusCode = STATUS_CALIBRATING;
        long opGen = ++operation;
        notifyChanged();

        launchSetupWorker(opGen, false);
    }

    private void launchSetupWorker(long opGen, boolean startForwarding) {
        interruptSetupWorker();
        Thread worker = new Thread(() -> runSetupWorkflow(opGen, startForwarding),
            "hyperpods-spatial-setup-" + opGen);
        worker.setDaemon(true);
        setupWorker = worker;
        worker.start();
    }

    private void runSetupWorkflow(long opGen, boolean startForwarding) {
        boolean ready = prepareMotion(opGen);
        if (closed || operation != opGen) return;
        if (!ready) {
            handler.post(() -> {
                if (operation == opGen) {
                    stopMotion(startForwarding ? "Motion unavailable" : "Calibration prepare failed");
                }
            });
            return;
        }
        if (!startForwarding) {
            handler.post(() -> {
                if (operation != opGen || !active || !calibrationMode) return;
                calibrationPreparing = false;
                scheduleWatchdog();
                notifyChanged();
            });
            return;
        }

        String addr = bridge.boundAddress();
        Bundle fixed = spatialClient != null ? spatialClient.setFixed(addr, true) : new Bundle();
        if (closed || operation != opGen || !active || !trackingRequested || !fixed.getBoolean("ok", false)) {
            handler.post(() -> {
                if (operation == opGen) stopMotion("Spatial enable failed");
            });
            return;
        }

        synchronized (motionLock) {
            neutral = latest;
        }
        Bundle start = spatialClient != null ? spatialClient.startTracking(addr) : new Bundle();
        if (closed || operation != opGen || !active || !trackingRequested || !start.getBoolean("ok", false)) {
            handler.post(() -> {
                if (operation == opGen) stopMotion("Tracking start failed");
            });
            return;
        }

        handler.post(() -> {
            if (closed || operation != opGen || !active || !trackingRequested) return;
            forwarding = true;
            trackingRequested = false;
            statusCode = STATUS_TRACKING;
            scheduleWatchdog();
            refreshInternal();
        });
    }

    private void sampleCalibrationStep() {
        if (!calibrationMode || calibrationPreparing || forwarding) return;
        Quaternion sample;
        synchronized (motionLock) {
            sample = latest;
            if (!active || sample == null || SystemClock.elapsedRealtime() - latestAt > 250L) return;
            if (!collecting) {
                calibration.begin(sample);
                collecting = true;
                notifyChanged();
                return;
            }
            if (!calibration.finish()) {
                collecting = false;
                notifyChanged();
                return;
            }
            collecting = false;
            List<Double> replacement = calibration.matrix();
            if (replacement != null) {
                matrix = replacement;
                persistCalibration(replacement);
            } else if (calibration.getProgress() >= 3) {
                calibration = new MotionCalibration();
                notifyChanged();
                return;
            } else {
                notifyChanged();
                return;
            }
        }
        stopMotion("Calibration saved");
        bridge.onHostMessage(HubWire.MSG_SPATIAL_CALIBRATED, "");
    }

    private void cancelCalibration() {
        if (!calibrationMode) return;
        stopMotion("Calibration cancelled");
        synchronized (motionLock) {
            calibration = new MotionCalibration();
        }
        loadCalibration();
        notifyChanged();
    }

    private void recenter() {
        synchronized (motionLock) {
            if (!forwarding || latest == null || SystemClock.elapsedRealtime() - latestAt > 250L) return;
            neutral = latest;
        }
        bridge.onHostMessage(HubWire.MSG_SPATIAL_RECENTERED, "");
    }

    private boolean prepareMotion(long opGen) {
        if (active || !bridge.isControlConnected()) return false;
        if (audio == null || audio.getMode() != AudioManager.MODE_NORMAL || !audioRoute) return false;

        long gen;
        synchronized (motionLock) {
            active = true;
            gen = ++session;
            neutral = null;
            latest = null;
            latestAt = 0L;
            motionStartedAt = SystemClock.elapsedRealtime();
            poses = 0;
            profileService = -1;
            services.clear();
        }

        try {
            for (byte[] setup : MotionCodec.INSTANCE.rtBuddySetup()) {
                if (closed || !active || session != gen || operation != opGen) return false;
                bridge.writeAacp(setup);
                Thread.sleep(150L);
            }
            Thread.sleep(800L);
            if (!bridge.writeAacp(MotionCodec.INSTANCE.descriptorRequest(++requestSequence))) return false;
            Thread.sleep(1500L);

            Integer owns = bridge.controlValue(6);
            ownershipBefore = (owns != null && (owns == 0 || owns == 1)) ? owns : null;
            if ((ownershipBefore == null || ownershipBefore != 1) && (Integer.valueOf(0).equals(ownershipBefore) || !bridge.usesNativeSocket())) {
                ownershipTouched = bridge.writeAacp(Aacp.INSTANCE.control(6, Collections.singletonList(1)));
                Thread.sleep(1000L);
                bridge.writeAacp(MotionCodec.INSTANCE.descriptorRequest(++requestSequence));
                Thread.sleep(1200L);
            }

            List<Integer> discovered = new ArrayList<>();
            for (MotionCodec.SensorService s : services.values()) {
                if ("devmotion6".equalsIgnoreCase(s.getName())) discovered.add(s.getId());
            }
            if (discovered.isEmpty()) {
                Collections.addAll(discovered, 15, 16, 14, 6);
            }

            for (int candidate : discovered) {
                if (closed || !active || session != gen || operation != opGen) return false;
                profileService = candidate;
                if (!bridge.writeAacp(MotionCodec.INSTANCE.subscription(candidate, 20000, ++requestSequence))) {
                    return false;
                }
                long waitStart = SystemClock.elapsedRealtime();
                while (!closed && active && session == gen && operation == opGen
                        && poses == 0 && SystemClock.elapsedRealtime() - waitStart < 3500L) {
                    Thread.sleep(100L);
                }
                if (poses > 0) break;
                bridge.writeAacp(MotionCodec.INSTANCE.subscription(candidate, 0, ++requestSequence));
            }
            return !closed && active && session == gen && operation == opGen && poses > 0 && latest != null;
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void scheduleWatchdog() {
        handler.removeCallbacks(motionWatchdog);
        if (!closed && active) {
            handler.postDelayed(motionWatchdog, MOTION_WATCHDOG_MS);
        }
    }

    private void stopMotion(String reason) {
        if (stopping) return;
        stopping = true;
        operation++;
        interruptSetupWorker();
        handler.removeCallbacks(motionWatchdog);
        trackingRequested = false;
        int subService = profileService;
        if (active && subService >= 0) {
            bridge.writeAacp(MotionCodec.INSTANCE.subscription(subService, 0, ++requestSequence));
        }
        synchronized (motionLock) {
            active = false;
            forwarding = false;
            session++;
            calibrationMode = false;
            calibrationPreparing = false;
            collecting = false;
        }
        pendingPose.set(null);

        boolean restore = ownershipTouched;
        Integer previous = ownershipBefore;
        ownershipTouched = false;
        ownershipBefore = null;
        statusCode = STATUS_STOPPING;
        notifyChanged();

        String addr = bridge.boundAddress();
        if (!addr.isEmpty() && spatialClient != null) {
            spatialClient.stopTracking(addr);
        }
        if (restore && bridge.isControlConnected()) {
            if (Integer.valueOf(0).equals(previous)) {
                bridge.writeAacp(Aacp.INSTANCE.control(6, Collections.singletonList(0)));
            } else {
                bridge.reconnectControl();
            }
        }
        stopping = false;
        statusCode = STATUS_IDLE;
        DiagnosticLog.i(TAG, "Host spatial tracker stopped: " + reason);
        notifyChanged();
    }

    private void interruptSetupWorker() {
        Thread worker = setupWorker;
        setupWorker = null;
        if (worker != null && worker != Thread.currentThread()) {
            worker.interrupt();
        }
    }

    private void loadCalibration() {
        if (calibrationMode) return;
        String addr = bridge.boundAddress();
        String model = bridge.currentModel();
        String fw = bridge.currentFirmware();
        if (addr.isEmpty() || model.isEmpty() || fw.isEmpty()) return;
        if (!addr.equalsIgnoreCase(hostStorage.getString("spatial_cal_addr", ""))
            || !model.equals(hostStorage.getString("spatial_cal_model", ""))
            || !fw.equals(hostStorage.getString("spatial_cal_firmware", ""))) {
            matrix = null;
            return;
        }
        String raw = hostStorage.getString("spatial_cal_matrix", null);
        if (raw == null || raw.isEmpty()) {
            matrix = null;
            return;
        }
        String[] parts = raw.split(",");
        if (parts.length != 9) {
            matrix = null;
            return;
        }
        List<Double> parsed = new ArrayList<>(9);
        for (String part : parts) {
            try {
                double val = Double.parseDouble(part.trim());
                if (!Double.isFinite(val)) { matrix = null; return; }
                parsed.add(val);
            } catch (NumberFormatException ignored) {
                matrix = null;
                return;
            }
        }
        matrix = parsed;
    }

    private void persistCalibration(List<Double> values) {
        String addr = bridge.boundAddress();
        String model = bridge.currentModel();
        String fw = bridge.currentFirmware();
        if (addr.isEmpty() || values == null || values.size() != 9) return;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 9; i++) {
            if (i > 0) sb.append(',');
            sb.append(values.get(i));
        }
        hostStorage.edit()
            .putString("spatial_cal_addr", addr)
            .putString("spatial_cal_model", model)
            .putString("spatial_cal_firmware", fw)
            .putString("spatial_cal_matrix", sb.toString())
            .apply();
    }

    private void notifyChanged() {
        bridge.onSpatialStateChanged();
    }

    private void close() {
        closed = true;
        operation++;
        interruptSetupWorker();
        pendingPose.set(null);
        handler.removeCallbacksAndMessages(null);
        poseHandler.removeCallbacksAndMessages(null);
        if (active || forwarding) {
            String addr = bridge.boundAddress();
            if (!addr.isEmpty() && spatialClient != null) {
                CountDownLatch done = new CountDownLatch(1);
                if (poseHandler.post(() -> {
                    try {
                        spatialClient.stopTrackingOnShutdown(addr);
                    } finally {
                        done.countDown();
                    }
                })) {
                    try { done.await(500L, TimeUnit.MILLISECONDS); }
                    catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
                }
            }
        }
        active = false;
        forwarding = false;
        calibrationMode = false;
        calibrationPreparing = false;
        collecting = false;
        poseThread.quitSafely();
        trackerThread.quitSafely();
    }
}
