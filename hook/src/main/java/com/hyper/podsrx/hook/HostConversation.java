package com.hyper.podsrx.hook;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import com.hyper.podsrx.protocol.ConversationAction;
import com.hyper.podsrx.protocol.ConversationPolicy;
import com.hyper.podsrx.protocol.Event;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Host-resident Conversation Awareness controller inside {@code com.xiaomi.bluetooth}.
 * Evaluates {@link ConversationPolicy} directly in-process and drives {@link ConversationAudioHost}
 * without Binder round-trips through the app process.
 */
final class HostConversation {
    private static final String TAG = "HyperPods-X";

    static final int STATUS_WAITING_CONTROL = 0;
    static final int STATUS_DISABLED = 1;
    static final int STATUS_READY = 2;
    static final int STATUS_DUCKING = 3;
    static final int STATUS_UNAVAILABLE = 4;
    static final int STATUS_UNCONFIRMED = 5;

    private enum MediaPhase { IDLE, STARTING, ACTIVE, STOPPING, UNCONFIRMED }

    interface Listener {
        void onConversationStatusChanged(int statusCode);
    }

    private final SharedPreferences remotePrefs;
    private final AudioManager audio;
    private final Listener listener;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final AudioAttributes attributes = new AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .build();
    private final ConversationPolicy policy = new ConversationPolicy();
    private final IBinder localOwner = new Binder();
    private final AtomicLong sessionCounter = new AtomicLong();

    private String address = "";
    private boolean connected;
    private Integer conversationSetting;
    private boolean conversationPending;
    private boolean localOffRequested;
    private Event.Wearing wear;
    private boolean blockedUntilEnd;

    private MediaPhase mediaPhase = MediaPhase.IDLE;
    private long mediaGeneration;
    private long mediaSession;
    private boolean hostActive;
    private int statusCode = STATUS_WAITING_CONTROL;
    private volatile boolean closed;
    private boolean playbackRegistered;
    private boolean devicesRegistered;

    private final Runnable tickTask = this::tick;
    private final AudioManager.AudioPlaybackCallback playbackCallback = new AudioManager.AudioPlaybackCallback() {
        @Override public void onPlaybackConfigChanged(List<AudioPlaybackConfiguration> configs) {
            refresh();
        }
    };
    private final AudioDeviceCallback deviceCallback = new AudioDeviceCallback() {
        @Override public void onAudioDevicesAdded(AudioDeviceInfo[] added) { refresh(); }
        @Override public void onAudioDevicesRemoved(AudioDeviceInfo[] removed) { refresh(); }
    };

    HostConversation(Context context, SharedPreferences remotePrefs, Listener listener) {
        this.remotePrefs = remotePrefs;
        this.audio = context.getSystemService(AudioManager.class);
        this.listener = listener;
        this.localOffRequested = remotePrefs != null && remotePrefs.getBoolean("conversation_off_requested", false);
        if (audio != null) {
            try {
                audio.registerAudioPlaybackCallback(playbackCallback, handler);
                playbackRegistered = true;
            } catch (RuntimeException error) {
                DiagnosticLog.w(TAG, "Host conversation playback callback unavailable", error);
            }
            try {
                audio.registerAudioDeviceCallback(deviceCallback, handler);
                devicesRegistered = true;
            } catch (RuntimeException error) {
                DiagnosticLog.w(TAG, "Host conversation device callback unavailable", error);
            }
        }
        ReloadLifecycle.add(this::close);
    }

    int statusCode() {
        return statusCode;
    }

    void onConnectionChanged(String boundAddress, boolean isConnected) {
        String normalized = boundAddress == null ? "" : boundAddress;
        onMain(() -> {
            if (!isConnected) {
                connected = false;
                wear = null;
                blockedUntilEnd = false;
                conversationSetting = null;
                conversationPending = false;
                release("control disconnected");
                return;
            }
            address = normalized;
            connected = true;
            wear = null;
            blockedUntilEnd = false;
            refresh();
        });
    }

    void onConfigChanged() {
        onMain(() -> {
            localOffRequested = remotePrefs != null && remotePrefs.getBoolean("conversation_off_requested", false);
            refresh();
        });
    }

    void onControlSetting(int id, int[] values, boolean pending) {
        if (id != 0x28) return;
        Integer first = values != null && values.length > 0 ? values[0] : null;
        onMain(() -> {
            conversationSetting = first;
            conversationPending = pending;
            if (!pending && Integer.valueOf(1).equals(first)) {
                localOffRequested = false;
            }
            refresh();
        });
    }

    void onControlRequested(int id, int firstValue) {
        if (id != 0x28) return;
        onMain(() -> {
            localOffRequested = firstValue != 1;
            blockedUntilEnd = false;
            release("setting requested");
        });
    }

    void onWearing(Event.Wearing event) {
        if (event == null) return;
        onMain(() -> {
            if (!connected) return;
            boolean removed = wear != null && event.getInEarCount() < wear.getInEarCount();
            wear = event;
            if (removed && policy.getActive()) {
                blockedUntilEnd = true;
                release("earbud removed");
            }
            refresh();
        });
    }

    void onConversationEvent(Event.Conversation event) {
        if (event == null) return;
        onMain(() -> {
            if (!connected || event.getSubtype() != 1) return;
            int rawStatus = event.getStatus();
            boolean ended = rawStatus == 6 || rawStatus == 7 || rawStatus == 8 || rawStatus == 9;
            if (ended) blockedUntilEnd = false;
            boolean allowed = isAvailable() && !blockedUntilEnd;
            long now = SystemClock.elapsedRealtime();
            ConversationAction action = policy.status(rawStatus, allowed, now);
            if (action == ConversationAction.START) {
                acquire();
            } else if (action == ConversationAction.RELEASE) {
                if (!ended) blockedUntilEnd = true;
                release(ended ? "conversation ended" : "conversation stopped");
            } else if (!policy.getActive()) {
                updateStatusFromState();
            }
            scheduleTick();
        });
    }

    private void acquire() {
        if (mediaPhase != MediaPhase.IDLE) {
            policy.cancel();
            blockedUntilEnd = true;
            updateStatusFromState();
            return;
        }
        ConversationAudioHost audioHost = ConversationAudioHost.current();
        if (audioHost == null || !isAvailable()) {
            blockedUntilEnd = true;
            release("unavailable");
            return;
        }
        long generation = ++mediaGeneration;
        long requestedSession = sessionCounter.incrementAndGet();
        mediaPhase = MediaPhase.STARTING;
        mediaSession = requestedSession;
        hostActive = false;
        updateStatusFromState();

        audioHost.startLocal(address, requestedSession, localOwner, result -> onMain(() -> {
            if (generation != mediaGeneration
                || (mediaPhase != MediaPhase.STARTING && mediaPhase != MediaPhase.ACTIVE)) {
                return;
            }
            boolean ok = result != null && result.getBoolean("ok", false);
            boolean active = result != null && result.getBoolean("active", false);
            if (!ok || !active) {
                blockedUntilEnd = true;
                release("start failed");
                return;
            }
            hostActive = true;
            mediaPhase = MediaPhase.ACTIVE;
            if (!connected || !policy.getActive() || !isAvailable()) {
                blockedUntilEnd = true;
                release("condition lost");
            } else if (policy.check(true, SystemClock.elapsedRealtime()) == ConversationAction.RELEASE) {
                blockedUntilEnd = true;
                release("safety timeout");
            } else {
                updateStatusFromState();
                scheduleTick();
            }
        }));
    }

    private void refresh() {
        if (closed) return;
        boolean available = isAvailable();
        if (policy.check(available, SystemClock.elapsedRealtime()) == ConversationAction.RELEASE) {
            blockedUntilEnd = true;
            release("condition lost");
        } else if (!policy.getActive()) {
            updateStatusFromState();
        }
        scheduleTick();
    }

    private void tick() {
        if (closed) return;
        refresh();
        if (policy.getActive() && mediaPhase == MediaPhase.ACTIVE) {
            ConversationAudioHost audioHost = ConversationAudioHost.current();
            if (audioHost != null) {
                audioHost.keepaliveLocal(localOwner, mediaSession);
            }
        }
        scheduleTick();
    }

    private void release(String reason) {
        policy.cancel();
        handler.removeCallbacks(tickTask);
        if (mediaPhase == MediaPhase.IDLE) {
            updateStatusFromState();
            return;
        }
        if (mediaPhase == MediaPhase.STOPPING || mediaPhase == MediaPhase.UNCONFIRMED) {
            updateStatusFromState();
            return;
        }
        long generation = ++mediaGeneration;
        long sessionToStop = mediaSession;
        mediaPhase = MediaPhase.STOPPING;
        updateStatusFromState();

        ConversationAudioHost audioHost = ConversationAudioHost.current();
        if (audioHost == null) {
            mediaPhase = MediaPhase.IDLE;
            hostActive = false;
            updateStatusFromState();
            return;
        }
        audioHost.stopLocal(localOwner, sessionToStop, result -> onMain(() -> {
            if (generation != mediaGeneration || mediaPhase != MediaPhase.STOPPING) return;
            boolean ok = result != null && result.getBoolean("ok", false)
                && result.getBoolean("stopConfirmed", false);
            if (ok) {
                mediaPhase = MediaPhase.IDLE;
                hostActive = false;
                updateStatusFromState();
            } else {
                mediaPhase = MediaPhase.UNCONFIRMED;
                blockedUntilEnd = true;
                DiagnosticLog.w(TAG, "Host conversation stop unconfirmed (" + reason + ")", null);
                updateStatusFromState();
            }
        }));
    }

    private boolean isAvailable() {
        if (!connected || localOffRequested || conversationPending) return false;
        if (conversationSetting == null || conversationSetting != 1) return false;
        if (wear == null || wear.getInEarCount() == 0) return false;
        if (audio == null || audio.getMode() != AudioManager.MODE_NORMAL) return false;
        if (!audio.isMusicActive()) return false;
        return routeMatches(address);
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

    private void updateStatusFromState() {
        int next;
        if (mediaPhase == MediaPhase.UNCONFIRMED) next = STATUS_UNCONFIRMED;
        else if (policy.getActive() || mediaPhase == MediaPhase.ACTIVE || mediaPhase == MediaPhase.STARTING) next = STATUS_DUCKING;
        else if (!connected) next = STATUS_WAITING_CONTROL;
        else if (localOffRequested || conversationSetting == null || conversationSetting != 1) next = STATUS_DISABLED;
        else if (!isAvailable()) next = STATUS_UNAVAILABLE;
        else next = STATUS_READY;

        if (statusCode != next) {
            statusCode = next;
            listener.onConversationStatusChanged(next);
        }
    }

    private void scheduleTick() {
        handler.removeCallbacks(tickTask);
        if (!closed && policy.getActive()) {
            handler.postDelayed(tickTask, 250L);
        }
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
        policy.cancel();
        ConversationAudioHost audioHost = ConversationAudioHost.current();
        if (audioHost != null && (mediaPhase == MediaPhase.STARTING || mediaPhase == MediaPhase.ACTIVE)) {
            audioHost.stopLocal(localOwner, mediaSession, null);
        }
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
    }
}
