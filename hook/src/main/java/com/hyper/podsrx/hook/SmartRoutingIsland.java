package com.hyper.podsrx.hook;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.Icon;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Posts HyperOS's native Super Island focus notification when Smart Routing yields audio to
 * another Apple device, with an icon-only reverse action button to pull audio back.
 */
final class SmartRoutingIsland {
    private static final String TAG = "HyperPods-SmartIsland";
    private static final String CHANNEL_ID = "HYPERPODS_SMART_ROUTING";
    private static final String NOTIFICATION_TAG = "hyperpods_smart_routing";
    private static final int NOTIFICATION_ID = 1002;
    private static final String ACTION_REVERSE = HubWire.APP + ".HOST_SMART_ROUTING_REVERSE";
    private static final String EXTRA_TOKEN = "token";
    private static final String PIC_EARPHONE = "miui.focus.pic_earphone";
    private static final String PIC_REVERSE = "miui.focus.pic_reverse";
    private static final String ACTION_KEY = "miui.focus.action_reverse";
    private static final int ICON_SIZE_PX = 144;
    private static final int REVERSE_BG_COLOR = 0xFF1A3A68;
    private static final int REVERSE_FG_COLOR = 0xFF338EFF;

    private final Context context;
    private final NotificationManager manager;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable onReverse;
    private final AtomicLong tokens = new AtomicLong();
    private final Runnable autoDismiss = this::dismiss;

    private BroadcastReceiver receiver;
    private volatile long activeToken;
    private boolean channelCreated;
    private boolean closed;

    SmartRoutingIsland(Context context, Runnable onReverse) {
        this.context = context;
        this.manager = context.getSystemService(NotificationManager.class);
        this.onReverse = onReverse;
        this.receiver = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent intent) {
                if (closed || !ReloadLifecycle.isActive() || !ACTION_REVERSE.equals(intent.getAction())) return;
                long token = intent.getLongExtra(EXTRA_TOKEN, -1L);
                if (token <= 0 || token != activeToken) return;
                DiagnosticLog.i(TAG, "Smart Routing reverse button tapped");
                dismiss();
                onReverse.run();
            }
        };
        context.registerReceiver(receiver, new IntentFilter(ACTION_REVERSE), null, main, Context.RECEIVER_NOT_EXPORTED);
    }

    void show(String headsetName, String model, int product, String peerName, long timeoutMs, PendingIntent contentTarget) {
        main.post(() -> {
            if (closed || !ReloadLifecycle.isActive() || manager == null) return;
            try {
                ensureChannel();
                long clampedTimeoutMs = Math.max(3_000L, Math.min(timeoutMs, 15_000L));
                int timeoutSeconds = (int) Math.max(3L, (clampedTimeoutMs + 999L) / 1000L);
                long token = tokens.incrementAndGet();
                activeToken = token;

                String title = (headsetName == null || headsetName.isBlank()) ? "AirPods" : headsetName.trim();
                String trimmedPeer = peerName == null ? "" : peerName.trim();
                String subtitle = trimmedPeer.isEmpty()
                    ? HookStrings.get(context, R.string.hook_smart_routing_moved_other)
                    : HookStrings.get(context, R.string.hook_smart_routing_moved_to, trimmedPeer);
                String reverseLabel = HookStrings.get(context, R.string.hook_smart_routing_reverse);

                Icon earphoneIcon = buildEarphoneIcon(model, product);
                Icon reverseIcon = buildReverseIcon();
                PendingIntent reverseIntent = PendingIntent.getBroadcast(
                    context,
                    NOTIFICATION_ID,
                    new Intent(ACTION_REVERSE).setPackage(HubWire.HOST).putExtra(EXTRA_TOKEN, token),
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
                );

                Bundle actionsBundle = new Bundle();
                actionsBundle.putParcelable(
                    ACTION_KEY,
                    new Notification.Action.Builder(reverseIcon, reverseLabel, reverseIntent).build()
                );

                Bundle picsBundle = new Bundle();
                picsBundle.putParcelable(PIC_EARPHONE, earphoneIcon);
                picsBundle.putParcelable(PIC_REVERSE, reverseIcon);

                Bundle extras = new Bundle();
                extras.putBundle("miui.focus.actions", actionsBundle);
                extras.putBundle("miui.focus.pics", picsBundle);
                extras.putString("miui.focus.param", buildFocusParam(title, subtitle, reverseLabel, timeoutSeconds));

                Notification.Builder builder = new Notification.Builder(context, CHANNEL_ID)
                    .setSmallIcon(smallIcon())
                    .setContentTitle(title)
                    .setContentText(subtitle)
                    .setCategory(Notification.CATEGORY_STATUS)
                    .setAutoCancel(true)
                    .addExtras(extras);
                if (contentTarget != null) builder.setContentIntent(contentTarget);

                manager.notify(NOTIFICATION_TAG, NOTIFICATION_ID, builder.build());
                main.removeCallbacks(autoDismiss);
                main.postDelayed(autoDismiss, clampedTimeoutMs + 500L);
                DiagnosticLog.i(TAG, "Submitted Smart Routing Super Island (peer=" + (trimmedPeer.isEmpty() ? "other" : "named") + ", timeout=" + timeoutSeconds + "s)");
            } catch (Throwable error) {
                DiagnosticLog.w(TAG, "Smart Routing Super Island failed", error);
            }
        });
    }

    void dismiss() {
        main.post(() -> {
            main.removeCallbacks(autoDismiss);
            activeToken = 0L;
            if (manager == null) return;
            try {
                manager.cancel(NOTIFICATION_TAG, NOTIFICATION_ID);
            } catch (RuntimeException error) {
                DiagnosticLog.w(TAG, "Smart Routing Super Island cancel failed", error);
            }
        });
    }

    void close() {
        closed = true;
        activeToken = 0L;
        main.removeCallbacksAndMessages(null);
        if (receiver != null) {
            try { context.unregisterReceiver(receiver); }
            catch (IllegalArgumentException ignored) {}
            receiver = null;
        }
        if (manager != null) {
            try { manager.cancel(NOTIFICATION_TAG, NOTIFICATION_ID); }
            catch (RuntimeException ignored) {}
        }
    }

    private void ensureChannel() {
        if (channelCreated) return;
        String name = HookStrings.get(context, R.string.hook_smart_routing_channel);
        NotificationChannel channel = new NotificationChannel(CHANNEL_ID, name, NotificationManager.IMPORTANCE_DEFAULT);
        channel.setSound(null, null);
        channel.enableVibration(false);
        channel.enableLights(false);
        manager.createNotificationChannel(channel);
        channelCreated = true;
    }

    private static String buildFocusParam(String title, String subtitle, String reverseLabel, int timeoutSeconds) throws Exception {
        JSONObject picLeft = new JSONObject()
            .put("type", 1)
            .put("pic", PIC_EARPHONE);
        JSONObject imageTextLeft = new JSONObject()
            .put("type", 1)
            .put("picInfo", picLeft);
        JSONObject bigIsland = new JSONObject()
            .put("imageTextInfoLeft", imageTextLeft)
            .put("textInfo", new JSONObject().put("title", subtitle));
        JSONObject smallIsland = new JSONObject()
            .put("picInfo", new JSONObject().put("type", 1).put("pic", PIC_EARPHONE));
        JSONObject paramIsland = new JSONObject()
            .put("islandProperty", 1)
            .put("islandTimeout", timeoutSeconds)
            .put("expandedTime", timeoutSeconds)
            .put("bigIslandArea", bigIsland)
            .put("smallIslandArea", smallIsland);

        JSONObject animIcon = new JSONObject()
            .put("type", 0)
            .put("src", PIC_EARPHONE)
            .put("srcDark", PIC_EARPHONE);
        JSONObject iconTextInfo = new JSONObject()
            .put("type", 1)
            .put("title", title)
            .put("content", subtitle)
            .put("animIconInfo", animIcon);

        JSONObject reverseAction = new JSONObject()
            .put("action", ACTION_KEY)
            .put("type", 0)
            .put("actionIcon", PIC_REVERSE)
            .put("actionIconDark", PIC_REVERSE)
            .put("actionTitle", reverseLabel)
            .put("clickWithCollapse", true);

        JSONObject paramV2 = new JSONObject()
            .put("protocol", 1)
            .put("business", "btheadsetnotification")
            .put("updatable", true)
            .put("enableFloat", true)
            .put("islandFirstFloat", true)
            .put("isShowNotification", false)
            .put("reopen", "reopen")
            .put("timeout", 1)
            .put("ticker", subtitle)
            .put("tickerPic", PIC_EARPHONE)
            .put("tickerPicDark", PIC_EARPHONE)
            .put("param_island", paramIsland)
            .put("iconTextInfo", iconTextInfo)
            .put("actions", new JSONArray().put(reverseAction));

        return new JSONObject().put("param_v2", paramV2).toString();
    }

    private Icon buildEarphoneIcon(String model, int product) {
        try {
            HeadsetModels.Model headset = HeadsetModels.of(model, product);
            Context appContext = context.createPackageContext(HubWire.APP, 0);
            int id = appContext.getResources().getIdentifier(headset.artwork + "_pair", "drawable", HubWire.APP);
            if (id != 0) {
                Drawable drawable = appContext.getDrawable(id);
                if (drawable != null) {
                    Bitmap bitmap = Bitmap.createBitmap(ICON_SIZE_PX, ICON_SIZE_PX, Bitmap.Config.ARGB_8888);
                    Canvas canvas = new Canvas(bitmap);
                    int intrinsicW = Math.max(1, drawable.getIntrinsicWidth());
                    int intrinsicH = Math.max(1, drawable.getIntrinsicHeight());
                    float maxSpan = ICON_SIZE_PX * 0.88f;
                    float scale = Math.min(maxSpan / intrinsicW, maxSpan / intrinsicH);
                    int w = Math.max(1, Math.round(intrinsicW * scale));
                    int h = Math.max(1, Math.round(intrinsicH * scale));
                    int left = (ICON_SIZE_PX - w) / 2;
                    int top = (ICON_SIZE_PX - h) / 2;
                    drawable.setBounds(left, top, left + w, top + h);
                    drawable.draw(canvas);
                    return Icon.createWithBitmap(bitmap);
                }
            }
        } catch (Throwable error) {
            DiagnosticLog.w(TAG, "Earphone island artwork unavailable; falling back to small icon", error);
        }
        return smallIcon();
    }

    /** Renders a HyperOS-style circular dark-blue button with a crisp blue return arrow. */
    private static Icon buildReverseIcon() {
        Bitmap bitmap = Bitmap.createBitmap(ICON_SIZE_PX, ICON_SIZE_PX, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        float size = ICON_SIZE_PX;
        float center = size * 0.5f;

        Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        bg.setStyle(Paint.Style.FILL);
        bg.setColor(REVERSE_BG_COLOR);
        canvas.drawCircle(center, center, size * 0.48f, bg);

        Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setColor(REVERSE_FG_COLOR);
        stroke.setStrokeWidth(size * 0.068f);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);

        // U-turn return arrow pointing left on top, curving clockwise at right, tail at bottom-left.
        float tipX = size * 0.30f;
        float topY = size * 0.40f;
        float bottomY = size * 0.68f;
        float radius = (bottomY - topY) * 0.5f;
        float arcRight = size * 0.72f;
        float arcLeft = arcRight - radius * 2f;
        float arcCenterX = arcRight - radius;

        Path body = new Path();
        body.moveTo(tipX, topY);
        body.lineTo(arcCenterX, topY);
        body.arcTo(new RectF(arcLeft, topY, arcRight, bottomY), -90f, 180f, false);
        body.lineTo(size * 0.46f, bottomY);
        canvas.drawPath(body, stroke);

        float head = size * 0.13f;
        Path arrowHead = new Path();
        arrowHead.moveTo(tipX + head, topY - head);
        arrowHead.lineTo(tipX, topY);
        arrowHead.lineTo(tipX + head, topY + head);
        canvas.drawPath(arrowHead, stroke);

        return Icon.createWithBitmap(bitmap);
    }

    private Icon smallIcon() {
        try {
            int id = context.getPackageManager().getResourcesForApplication(HubWire.APP)
                .getIdentifier("ic_headphones", "drawable", HubWire.APP);
            if (id != 0) return Icon.createWithResource(HubWire.APP, id);
        } catch (Exception ignored) {}
        return Icon.createWithResource("android", android.R.drawable.stat_sys_data_bluetooth);
    }
}
