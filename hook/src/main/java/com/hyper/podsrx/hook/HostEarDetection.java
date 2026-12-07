package com.hyper.podsrx.hook;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.KeyEvent;
import com.hyper.podsrx.protocol.EarPlaybackAction;
import com.hyper.podsrx.protocol.EarPlaybackPolicy;
import com.hyper.podsrx.protocol.Event;
import java.util.List;

/**
 * Host-resident automatic ear detection playback controller inside {@code com.xiaomi.bluetooth}.
 * Serializes wearing reports, playback callbacks, and output route checks on the host main handler.
 */
final class HostEarDetection {
    private static final String TAG = "HyperPods-X";

    static final int STATUS_DISABLED = 0;
    static final int STATUS_WAITING_CONTROL = 1;
    static final int STATUS_WAITING_WEARING = 2;
    static final int STATUS_IN_CALL = 3;
    static final int STATUS_ROUTE_MISMATCH = 4;
    static final int STATUS_READY = 5;

    interface Listener {
        void onEarStatusChanged(int statusCode);
    }

    private final SharedPreferences remotePrefs;
    private final AudioManager audio;
    private final Listener listener;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final AudioAttributes attributes = new AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .build();
    private final EarPlaybackPolicy policy = new EarPlaybackPolicy();

    private String address = "";
    private boolean connected;
    private Event.Wearing latest;
    private volatile int statusCode = STATUS_DISABLED;
    private volatile boolean closed;
    private boolean playbackRegistered;
    private boolean devicesRegistered;

    private final Runnable checkTask = this::checkPlayback;
    private final AudioManager.AudioPlaybackCallback playbackCallback = new AudioManager.AudioPlaybackCallback() {
        @Override public void onPlaybackConfigChanged(List<AudioPlaybackConfiguration> configs) {
            checkPlayback();
        }
    };
    private final AudioDeviceCallback deviceCallback = new AudioDeviceCallback() {
        @Override public void onAudioDevicesAdded(AudioDeviceInfo[] added) { checkPlayback(); }
        @Override public void onAudioDevicesRemoved(AudioDeviceInfo[] removed) { checkPlayback(); }
    };

    HostEarDetection(Context context, SharedPreferences remotePrefs, Listener listener) {
        this.remotePrefs = remotePrefs;
        this.audio = context.getSystemService(AudioManager.class);
        this.listener = listener;
        if (audio != null) {
            try {
                audio.registerAudioPlaybackCallback(playbackCallback, handler);
                playbackRegistered = true;
            } catch (RuntimeException error) {
                DiagnosticLog.w(TAG, "Host ear playback callback unavailable", error);
            }
            try {
                audio.registerAudioDeviceCallback(deviceCallback, handler);
                devicesRegistered = true;
            } catch (RuntimeException error) {
                DiagnosticLog.w(TAG, "Host ear device callback unavailable", error);
            }
        }
        ReloadLifecycle.add(this::close);
        handler.post(this::refreshStatusOnly);
    }

    int statusCode() {
        return statusCode;
    }

    void onConnectionChanged(String boundAddress, boolean isConnected) {
        String normalized = boundAddress == null ? "" : boundAddress;
        onMain(() -> {
            if (!isConnected) {
                connected = false;
                latest = null;
                policy.reset();
                handler.removeCallbacks(checkTask);
                updateStatus(isEnabled() ? STATUS_WAITING_CONTROL : STATUS_DISABLED);
                return;
            }
            if (!address.equalsIgnoreCase(normalized)) {
                policy.reset();
                address = normalized;
            }
            connected = true;
            refreshStatusOnly();
        });
    }

    void onWearing(String deviceAddress, Event.Wearing event) {
        if (event == null) return;
        onMain(() -> {
            if (!connected || deviceAddress == null || !deviceAddress.equalsIgnoreCase(address)) return;
            latest = event;
            boolean eligible = evaluateEligibility();
            EarPlaybackAction action = policy.wearing(
                event.getInEarCount(),
                audio != null && audio.isMusicActive(),
                eligible,
                SystemClock.elapsedRealtime()
            );
            dispatch(action);
            scheduleCheck();
        });
    }

    void onConfigChanged() {
        onMain(() -> {
            policy.reset();
            handler.removeCallbacks(checkTask);
            checkPlayback();
        });
    }

    private void checkPlayback() {
        if (closed) return;
        boolean eligible = evaluateEligibility();
        EarPlaybackAction action;
        if (policy.getInEarCount() == null && latest != null) {
            action = policy.wearing(
                latest.getInEarCount(),
                audio != null && audio.isMusicActive(),
                eligible,
                SystemClock.elapsedRealtime()
            );
        } else {
            action = policy.playback(
                audio != null && audio.isMusicActive(),
                eligible,
                SystemClock.elapsedRealtime()
            );
        }
        dispatch(action);
        scheduleCheck();
    }

    private void refreshStatusOnly() {
        if (closed) return;
        evaluateEligibility();
    }

    private boolean evaluateEligibility() {
        boolean enabled = isEnabled();
        boolean normalMode = audio != null && audio.getMode() == AudioManager.MODE_NORMAL;
        boolean routed = enabled && connected && latest != null && normalMode && routeMatches(address);
        int nextStatus;
        if (!enabled) nextStatus = STATUS_DISABLED;
        else if (!connected) nextStatus = STATUS_WAITING_CONTROL;
        else if (latest == null) nextStatus = STATUS_WAITING_WEARING;
        else if (!normalMode) nextStatus = STATUS_IN_CALL;
        else if (!routed) nextStatus = STATUS_ROUTE_MISMATCH;
        else nextStatus = STATUS_READY;
        updateStatus(nextStatus);
        return routed;
    }

    private void updateStatus(int next) {
        if (statusCode == next) return;
        statusCode = next;
        listener.onEarStatusChanged(next);
    }

    private boolean routeMatches(String target) {
        if (audio == null || target == null || target.isEmpty()) return false;
        try {
            for (AudioDeviceInfo info : audio.getAudioDevicesForAttributes(attributes)) {
                int type = info.getType();
                if ((type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || type == AudioDeviceInfo.TYPE_BLE_HEADSET)
                    && target.equalsIgnoreCase(info.getAddress())) {
                    return true;
                }
            }
        } catch (RuntimeException ignored) {}
        return false;
    }

    private void dispatch(EarPlaybackAction action) {
        if (action == EarPlaybackAction.NONE || audio == null) return;
        int key = action == EarPlaybackAction.PAUSE ? KeyEvent.KEYCODE_MEDIA_PAUSE : KeyEvent.KEYCODE_MEDIA_PLAY;
        try {
            long time = SystemClock.uptimeMillis();
            audio.dispatchMediaKeyEvent(new KeyEvent(time, time, KeyEvent.ACTION_DOWN, key, 0));
            audio.dispatchMediaKeyEvent(new KeyEvent(time, time, KeyEvent.ACTION_UP, key, 0));
        } catch (RuntimeException error) {
            policy.reset();
            DiagnosticLog.w(TAG, "Host media key dispatch failed", error);
        }
    }

    private void scheduleCheck() {
        handler.removeCallbacks(checkTask);
        if (policy.getOwnsPause()) handler.postDelayed(checkTask, 200L);
    }

    private boolean isEnabled() {
        return remotePrefs != null && remotePrefs.getBoolean("ear_automation", false);
    }

    private void onMain(Runnable action) {
        if (closed) return;
        if (Looper.myLooper() == handler.getLooper()) action.run();
        else handler.post(() -> {
            if (!closed) action.run();
        });
    }

    private void close() {
        closed = true;
        handler.removeCallbacksAndMessages(null);
        if (audio != null) {
            if (playbackRegistered) {
                try { audio.unregisterAudioPlaybackCallback(playbackCallback); }
                catch (RuntimeException ignored) {}
            }
            if (devicesRegistered) {
                try { audio.unregisterAudioDeviceCallback(deviceCallback); }
                catch (RuntimeException ignored) {}
            }
        }
        policy.reset();
    }
}
