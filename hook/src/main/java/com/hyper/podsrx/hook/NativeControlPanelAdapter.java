package com.hyper.podsrx.hook;

import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.InsetDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.ImageView;
import android.widget.TextView;
import io.github.libxposed.api.XposedModule;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Collections;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Extends the existing native selector with acknowledged adaptive control. */
final class NativeControlPanelAdapter {
    private static final float DISABLED_ALPHA = 0.3f;
    private static volatile NativeControlPanelAdapter installedAdapter;
    private static final Uri REPOSITORY = Uri.parse("content://com.android.bluetooth.ble.app.headsetdata.provider/airpodsRepository");
    private final SharedPreferences preferences;
    private final Method deviceInfo;
    private final Field address;
    private final Method modeVisible;
    private final Method updateHeight;
    private final Method addItem;
    private final Method selectItem;
    private final Method updateMode;
    private final Method artwork;
    private final Field nativeItems;
    private final Class<?> detailType;
    private final Method updateState;
    private final Field headsetIcon;
    private final Method synergySetState;
    private final Object synergyDisableState;
    private String cardArtworkName;
    private Drawable.ConstantState cardArtwork;
    private final Field ancSection;
    private final Field sectionOwner;
    private final Field currentNativeMode;
    private final Class<?> cardType;
    private final Class<?> itemType;
    private final Set<View> details = Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    private final Map<ViewGroup, Panel> panels = Collections.synchronizedMap(new WeakHashMap<>());
    private final Map<View, Object> synergyStates = Collections.synchronizedMap(new WeakHashMap<>());
    private final ThreadLocal<Boolean> replayingSynergy = ThreadLocal.withInitial(() -> Boolean.FALSE);
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable synchronize = this::synchronizePanels;
    private SharedPreferences.OnSharedPreferenceChangeListener listener;
    private String lastTargetDiagnostic;
    private volatile long lastWakeRequestedAt;
    private volatile boolean closed;
    private final AtomicInteger pendingCommands = new AtomicInteger();
    private final ExecutorService commands = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "HyperPods-native-controls");
        thread.setDaemon(true);
        return thread;
    });

    private static final class Panel {
        final WeakReference<View> detail;
        final WeakReference<ViewGroup> card;
        final WeakReference<View> adaptive;
        final List<WeakReference<View>> nativeOrder = new ArrayList<>();
        String address;
        long lastRequest;
        int lastMode;
        int optimisticMode;
        long optimisticUntil;
        Panel(View detail, View adaptive, String address, ViewGroup card) {
            this.detail = new WeakReference<>(detail);
            this.card = new WeakReference<>(card);
            this.adaptive = new WeakReference<>(adaptive);
            this.address = address;
            for (int i = 0; i < card.getChildCount(); i++) nativeOrder.add(new WeakReference<>(card.getChildAt(i)));
        }

        void arrange(ViewGroup card, boolean boundDevice) {
            if (nativeOrder.size() != 4 || card.getChildCount() != 4) return;
            List<View> items = new ArrayList<>();
            for (WeakReference<View> reference : nativeOrder) {
                View item = reference.get();
                if (item == null || item.getParent() != card) return;
                items.add(item);
            }
            // The native selection API indexes its private item list, not the
            // child hierarchy. Keep that list and all original listeners intact.
            int[] order = boundDevice ? new int[] {2, 0, 3, 1} : new int[] {0, 1, 2, 3};
            for (int position = 0; position < order.length; position++) {
                View item = items.get(order[position]);
                if (card.getChildAt(position) == item) continue;
                card.removeView(item);
                card.addView(item, position);
            }
        }
    }

    private NativeControlPanelAdapter(ClassLoader loader, SharedPreferences preferences) throws Exception {
        this.preferences = preferences;
        detailType = Class.forName("com.miui.circulateplus.world.headset.HeadSetsDetail", false, loader);
        cardType = Class.forName("com.miui.circulate.world.headset.ui.HeadsetSelectCardView", false, loader);
        nativeItems = onlyField(cardType, List.class);
        itemType = Class.forName("com.miui.circulate.world.headset.ui.HeadsetSelectItemView", false, loader);
        deviceInfo = detailType.getMethod("getHeadsetDeviceInfo");
        address = deviceInfo.getReturnType().getField("mac");
        modeVisible = detailType.getMethod("setModeVisible", boolean.class);
        updateHeight = detailType.getMethod("W");
        addItem = cardType.getMethod("a", int.class, int.class);
        selectItem = cardType.getMethod("b", int.class);
        Class<?> sectionType = Class.forName("com.miui.circulateplus.world.headset.r", false, loader);
        ancSection = onlyField(detailType, sectionType);
        sectionOwner = onlyField(sectionType, detailType);
        // M(int) writes the mode to b. MiLink 18.2.5 also stores the headset type in a mutable int.
        currentNativeMode = sectionType.getDeclaredField("b");
        if (currentNativeMode.getType() != int.class ||
            (currentNativeMode.getModifiers() & (Modifier.STATIC | Modifier.FINAL)) != 0) {
            throw new NoSuchFieldException(sectionType.getName() + ": current ANC mode");
        }
        currentNativeMode.setAccessible(true);
        updateMode = sectionType.getDeclaredMethod("M", int.class);
        updateMode.setAccessible(true);
        artwork = detailType.getDeclaredMethod("C", deviceInfo.getReturnType());
        artwork.setAccessible(true);
        // a0() sets the card image from a single generic AirPods drawable on every state update.
        // Without it the card keeps that drawable; the controls do not depend on it.
        Method state = null;
        Field icon = null;
        try {
            state = detailType.getDeclaredMethod("a0");
            icon = onlyField(detailType, ImageView.class);
        } catch (ReflectiveOperationException error) {
            DiagnosticLog.w("HyperPods-X", "Native headset card artwork unavailable", error);
        }
        updateState = state;
        headsetIcon = icon;
        Method setState = null;
        Object disable = null;
        try {
            Class<?> synergy = Class.forName("com.miui.circulate.world.sticker.ui.SynergyView", false, loader);
            Method resolved = synergy.getMethod("setState", findSynergyStateType(synergy));
            @SuppressWarnings({"unchecked", "rawtypes"})
            Class<? extends Enum> enumType = (Class<? extends Enum>) resolved.getParameterTypes()[0];
            disable = Enum.valueOf(enumType, "DISABLE");
            setState = resolved;
        } catch (ReflectiveOperationException | RuntimeException error) {
            DiagnosticLog.w("HyperPods-X", "Native SynergyView state hook unavailable", error);
        }
        synergySetState = setState;
        synergyDisableState = disable;
    }

    private static Class<?> findSynergyStateType(Class<?> synergy) throws NoSuchMethodException {
        for (Method candidate : synergy.getMethods()) {
            if ("setState".equals(candidate.getName()) && candidate.getParameterCount() == 1 && candidate.getParameterTypes()[0].isEnum()) {
                return candidate.getParameterTypes()[0];
            }
        }
        throw new NoSuchMethodException(synergy.getName() + ".setState(Enum)");
    }

    private static Field onlyField(Class<?> owner, Class<?> type) throws ReflectiveOperationException {
        List<Field> fields = new ArrayList<>();
        for (Field field : owner.getDeclaredFields())
            if (field.getType() == type) fields.add(field);
        if (fields.size() != 1) throw new NoSuchFieldException(owner.getName() + ": ambiguous " + type.getName());
        Field result = fields.get(0);
        result.setAccessible(true);
        return result;
    }

    static void install(XposedModule module, ClassLoader loader, SharedPreferences preferences) throws Exception {
        NativeControlPanelAdapter adapter = new NativeControlPanelAdapter(loader, preferences);
        ReloadLifecycle.add(adapter::close);
        ReloadLifecycle.rejectWhile(() -> adapter.pendingCommands.get() != 0);
        module.hook(adapter.artwork).intercept(chain -> {
            if (!adapter.active()) return chain.proceed();
            try {
                Object info = chain.getArg(0);
                String target = info == null ? null : (String) adapter.address.get(info);
                if (adapter.artworkTarget(target)) {
                    View detail = (View) chain.getThisObject();
                    int icon = detail.getResources().getIdentifier("circulate_airpods_headset_icon", "drawable",
                        detail.getContext().getPackageName());
                    if (icon != 0) return icon;
                }
            } catch (ReflectiveOperationException | RuntimeException error) {
                DiagnosticLog.w("HyperPods-X", "Native AirPods artwork unavailable", error);
            }
            return chain.proceed();
        });
        if (adapter.updateState != null) module.hook(adapter.updateState).intercept(chain -> {
            Object result = chain.proceed();
            if (!adapter.active()) return result;
            View detail = (View) chain.getThisObject();
            try {
                adapter.refresh(detail);
            } catch (ReflectiveOperationException | RuntimeException error) {
                DiagnosticLog.w("HyperPods-X", "Native headset controls refresh unavailable", error);
            }
            try {
                Object info = adapter.deviceInfo.invoke(detail);
                String target = info == null ? null : (String) adapter.address.get(info);
                if (adapter.artworkTarget(target)) adapter.applyCardArtwork(detail);
            } catch (ReflectiveOperationException | PackageManager.NameNotFoundException | RuntimeException error) {
                DiagnosticLog.w("HyperPods-X", "Native headset card artwork unavailable", error);
            }
            return result;
        });
        Method attached = adapter.detailType.getDeclaredMethod("onAttachedToWindow");
        module.hook(attached).intercept(chain -> {
            Object result = chain.proceed();
            if (!adapter.active()) return result;
            try {
                adapter.refresh((View) chain.getThisObject());
            } catch (ReflectiveOperationException | RuntimeException error) {
                DiagnosticLog.w("HyperPods-X", "Native headset controls attachment unavailable", error);
            }
            return result;
        });
        module.hook(adapter.selectItem).intercept(chain -> {
            if (!adapter.active()) return chain.proceed();
            if (chain.getThisObject() instanceof View card) {
                View owner = adapter.enclosingDetail(card);
                if (owner != null && adapter.isDisconnectedDetail(owner) && !adapter.isSmartRoutingStandbyDetail(owner)) {
                    return null;
                }
            }
            Panel panel = adapter.panels.get(chain.getThisObject());
            if (panel != null) {
                try {
                    View detail = panel.detail.get();
                    int confirmed = detail == null ? 0 : adapter.confirmedMode(detail);
                    int mode = adapter.effectiveMode(panel, confirmed);
                    if (mode >= 1 && mode <= 4) {
                        if (panel.lastMode == mode) return null;
                        return chain.proceed(new Object[] {index(mode)});
                    }
                } catch (ReflectiveOperationException | RuntimeException error) {
                    DiagnosticLog.w("HyperPods-X", "Native headset selection unavailable", error);
                }
            }
            return chain.proceed();
        });
        module.hook(adapter.updateMode).intercept(chain -> {
            if (!adapter.active()) return chain.proceed();
            View detail = null;
            try {
                detail = (View) adapter.sectionOwner.get(chain.getThisObject());
                if (adapter.refresh(detail)) {
                    // Both provider updates and optimistic click callbacks enter here.
                    // Native unknown-mode handling hides and rebuilds the section for
                    // adaptive; update its state in place instead.
                    return null;
                }
            }
            catch (ReflectiveOperationException | RuntimeException error) {
                DiagnosticLog.w("HyperPods-X", "Native adaptive panel adapter unavailable", error);
            }
            Object result = chain.proceed();
            if (detail != null) {
                try { adapter.applyControlAvailability(detail); }
                catch (ReflectiveOperationException | RuntimeException error) {
                    DiagnosticLog.w("HyperPods-X", "Native disconnected controls update unavailable", error);
                }
            }
            return result;
        });
        if (adapter.synergySetState != null && adapter.synergyDisableState != null) {
            module.hook(adapter.synergySetState).intercept(chain -> {
                if (!adapter.active() || Boolean.TRUE.equals(adapter.replayingSynergy.get())) return chain.proceed();
                Object requested = chain.getArg(0);
                View view = (View) chain.getThisObject();
                if (requested != null && requested != adapter.synergyDisableState) adapter.synergyStates.put(view, requested);
                View detail = adapter.enclosingDetail(view);
                if (detail != null) {
                    try {
                        if (adapter.isDisconnectedDetail(detail)) {
                            view.setEnabled(false);
                            view.setClickable(false);
                            return chain.proceed(new Object[] {adapter.synergyDisableState});
                        }
                        if (adapter.isBoundConnectedDetail(detail)) {
                            view.setEnabled(true);
                            view.setClickable(true);
                        }
                    } catch (ReflectiveOperationException | RuntimeException ignored) {}
                }
                return chain.proceed();
            });
        }
        try {
            Method dispatchKey = adapter.detailType.getMethod("dispatchKeyEvent", KeyEvent.class);
            module.hook(dispatchKey).intercept(chain -> {
                if (adapter.active() && chain.getArg(0) instanceof KeyEvent event &&
                    (event.getKeyCode() == KeyEvent.KEYCODE_VOLUME_UP || event.getKeyCode() == KeyEvent.KEYCODE_VOLUME_DOWN)) {
                    try {
                        if (adapter.isDisconnectedDetail((View) chain.getThisObject())) return false;
                    } catch (ReflectiveOperationException | RuntimeException ignored) {}
                }
                return chain.proceed();
            });
        } catch (ReflectiveOperationException | RuntimeException error) {
            DiagnosticLog.w("HyperPods-X", "Native volume key guard unavailable", error);
        }
        adapter.listen();
        installedAdapter = adapter;
        // Package lifecycle callbacks are not replayed by libxposed after reload.
        // Reattach to an already visible headset detail after the old item is removed.
        adapter.main.post(adapter::refreshOpenWindows);
        DiagnosticLog.i("HyperPods-X", "Native adaptive headset panel adapter ready");
    }

    private void listen() {
        listener = (prefs, key) -> {
            if (!active()) return;
            if (key == null || "panel_anc".equals(key) || "panel_anc_pending".equals(key) ||
                "panel_anc_available".equals(key) || "native_connected".equals(key) ||
                "panel_readback_until".equals(key) || "panel_audio_route".equals(key) ||
                "panel_model".equals(key) || "address".equals(key) || "enabled".equals(key) ||
                "smart_routing_awake".equals(key)) {
                scheduleSynchronize();
            }
        };
        preferences.registerOnSharedPreferenceChangeListener(listener);
    }

    private synchronized void scheduleSynchronize() {
        if (!active()) return;
        main.removeCallbacks(synchronize);
        main.postDelayed(synchronize, 50);
    }

    private void synchronizePanels() {
        if (!active()) return;
        List<View> attached = new ArrayList<>();
        synchronized (details) {
            for (View detail : details) if (detail.isAttachedToWindow()) attached.add(detail);
        }
        for (View detail : attached) {
            try {
                refresh(detail);
            } catch (ReflectiveOperationException | RuntimeException error) {
                DiagnosticLog.w("HyperPods-X", "Native headset acknowledgment refresh unavailable", error);
            }
        }
    }

    private boolean fresh(String target) {
        return freshTarget(target) && preferences.getBoolean("panel_anc_available", false);
    }

    private boolean artworkTarget(String target) {
        return freshTarget(target) || (active() && NativeDeviceCenterAdapter.isBatteryTarget(preferences, target));
    }

    private boolean freshTarget(String target) {
        if (!active()) return false;
        boolean matches = NativeControlWire.isPresentationTarget(target, preferences.getString("address", ""),
            preferences.getString("panel_model", ""), preferences.getBoolean("enabled", false),
            preferences.getBoolean("native_connected", false), preferences.getBoolean("panel_audio_route", false),
            preferences.getLong("panel_readback_until", 0), preferences.getLong("panel_heartbeat", -1),
            SystemClock.elapsedRealtime());
        String state = "matched=" + matches + " targetPresent=" + (target != null)
            + " boundMatches=" + (target != null && target.equalsIgnoreCase(preferences.getString("address", "")))
            + " model=" + preferences.getString("panel_model", "")
            + " enabled=" + preferences.getBoolean("enabled", false)
            + " connected=" + preferences.getBoolean("native_connected", false)
            + " heartbeatFresh=" + (SystemClock.elapsedRealtime() - preferences.getLong("panel_heartbeat", -1) <= 30000);
        if (!state.equals(lastTargetDiagnostic)) {
            lastTargetDiagnostic = state;
            DiagnosticLog.i("HyperPods-X", "Native panel target: " + state);
        }
        return matches;
    }

    /**
     * The bound headset's own pair artwork, decoded once per product and shared across card updates.
     * The card sizes its image by height. The ROM's AirPods icon is a 560 px square whose earbuds span
     * 298 px across, so the edge-to-edge pair is centered in a square with the same proportion.
     */
    private Drawable cardArtwork(Context host) throws PackageManager.NameNotFoundException {
        String name = HeadsetModels.of(preferences.getString("panel_model", ""),
            preferences.getInt("panel_product", -1)).artwork + "_pair";
        if (!name.equals(cardArtworkName)) {
            Context module = host.createPackageContext(NativeControlWire.APP, 0);
            int id = module.getResources().getIdentifier(name, "drawable", NativeControlWire.APP);
            Drawable drawable = id == 0 ? null : module.getDrawable(id);
            cardArtwork = drawable == null ? null : drawable.getConstantState();
            cardArtworkName = name;
        }
        if (cardArtwork == null) return null;
        Drawable pair = cardArtwork.newDrawable(host.getResources());
        int width = pair.getIntrinsicWidth(), height = pair.getIntrinsicHeight();
        if (width <= 0 || height <= 0) return pair;
        int side = Math.max(Math.round(width * 560f / 298f), height);
        int horizontal = (side - width) / 2, vertical = (side - height) / 2;
        return new InsetDrawable(pair, horizontal, vertical, side - width - horizontal, side - height - vertical);
    }

    /** Returns false when the module artwork is unavailable and the card keeps the ROM's image. */
    private boolean applyCardArtwork(View detail) throws ReflectiveOperationException, PackageManager.NameNotFoundException {
        if (headsetIcon == null) return false;
        Drawable drawable = cardArtwork(detail.getContext());
        if (drawable == null || !(headsetIcon.get(detail) instanceof ImageView icon)) return false;
        icon.setImageDrawable(drawable);
        return true;
    }

    private int confirmedMode(View detail) throws ReflectiveOperationException {
        Object info = deviceInfo.invoke(detail);
        String target = info == null ? null : (String) address.get(info);
        boolean live = fresh(target);
        boolean standby = isSmartRoutingStandbyDetail(detail);
        boolean smartLive = freshTarget(target) && preferences.getBoolean("smart_routing_awake", false);
        if (!live && !standby && !smartLive) return 0;
        int mode = preferences.getInt("panel_anc", 0);
        if (mode >= 1 && mode <= 4) return mode;
        return (standby || smartLive) ? 2 : 0;
    }

    private int effectiveMode(Panel panel, int confirmed) {
        if (panel == null || panel.optimisticMode == 0) return confirmed;
        long now = SystemClock.elapsedRealtime();
        if (confirmed == panel.optimisticMode || now > panel.optimisticUntil) {
            panel.optimisticMode = 0;
            return confirmed;
        }
        return panel.optimisticMode;
    }

    private boolean refresh(View detail) throws ReflectiveOperationException {
        if (!active()) return false;
        // Track the card before the first AACP report. The hub may become ready
        // after attachment without another native mode callback.
        details.add(detail);
        Context context = detail.getContext();
        String pkg = context.getPackageName();
        maybeRequestStealthWake(detail);
        int cardId = detail.getResources().getIdentifier("anc_select_card", "id", pkg);
        int titleId = detail.getResources().getIdentifier("anc_card_text", "id", pkg);
        if (cardId == 0 || titleId == 0) return false;
        View view = detail.findViewById(cardId);
        View title = detail.findViewById(titleId);
        if (!(view instanceof ViewGroup card) || !cardType.isInstance(card) || title == null) return false;
        int mode = confirmedMode(detail);
        Panel panel = panels.get(card);
        if (mode == 0) {
            if (panel != null) panel.arrange(card, false);
            if (panel != null) panel.lastMode = 0;
            if (panel != null && panel.adaptive.get() != null) panel.adaptive.get().setVisibility(View.GONE);
            applyControlAvailability(detail);
            return false;
        }
        boolean layoutChanged = panel == null || card.getVisibility() != View.VISIBLE || title.getVisibility() != View.VISIBLE;
        String target = preferences.getString("address", "");
        if (panel == null) {
            if (card.getChildCount() != 3) return false;
            for (int i = 0; i < 3; i++) if (!itemType.isInstance(card.getChildAt(i))) return false;
            int iconId = detail.getResources().getIdentifier("headset_noise_cancel_selector", "drawable", pkg);
            int textId = detail.getResources().getIdentifier("circulate_headset_control_anc_noise_cancel", "string", pkg);
            int toolsTextId = detail.getResources().getIdentifier("tools_text", "id", pkg);
            if (iconId == 0 || textId == 0 || toolsTextId == 0) return false;
            // Add through the native API so its internal item list and index3 agree.
            // Keep the native backing-list indexes; only the visual child order changes.
            View adaptive = (View) addItem.invoke(card, iconId, textId);
            View labelView = adaptive.findViewById(toolsTextId);
            if (!(labelView instanceof TextView label)) {
                ((List<?>) nativeItems.get(card)).remove(adaptive);
                card.removeView(adaptive);
                return false;
            }
            label.setText(HookStrings.get(context, R.string.hook_adaptive));
            label.setContentDescription(HookStrings.get(context, R.string.hook_adaptive));
            panel = new Panel(detail, adaptive, target, card);
            panels.put(card, panel);
            Panel endpoint = panel;
            for (int i = 0; i < panel.nativeOrder.size(); i++) {
                View item = panel.nativeOrder.get(i).get();
                if (item == null) continue;
                int itemMode = modeForNativeIndex(i);
                item.setOnClickListener(clicked -> requestMode(endpoint, clicked, itemMode));
            }
            applyAdaptiveIcon(adaptive);
        }
        View adaptive = panel.adaptive.get();
        if (adaptive == null || card.getChildCount() != 4 || adaptive.getParent() != card) return false;
        panel.address = target;
        adaptive.setVisibility(View.VISIBLE);
        panel.arrange(card, true);
        int displayMode = effectiveMode(panel, mode);
        Object section = ancSection.get(detail);
        if (section != null) currentNativeMode.setInt(section, switch (displayMode) { case 1 -> 2; case 2 -> 0; case 3 -> 1; default -> -1; });
        if (panel.lastMode != displayMode) {
            selectItem.invoke(card, index(displayMode));
            panel.lastMode = displayMode;
        }
        boolean standby = isSmartRoutingStandbyDetail(detail);
        if (standby) {
            applyControlAvailability(detail, true, false);
            applySelectCardAvailability(detail, "anc_select_card", pkg, true, true, false);
        } else {
            boolean smartAwake = preferences.getBoolean("smart_routing_awake", false);
            boolean enabled = smartAwake || (preferences.getBoolean("native_connected", false) &&
                preferences.getLong("panel_readback_until", 0) == 0 && !preferences.getBoolean("panel_anc_pending", false));
            applyControlAvailability(detail, false, enabled);
        }
        if (layoutChanged) {
            card.setVisibility(View.VISIBLE);
            title.setVisibility(View.VISIBLE);
            modeVisible.invoke(detail, true);
            main.post(() -> {
                if (!active() || !detail.isAttachedToWindow()) return;
                try { updateHeight.invoke(detail); }
                catch (ReflectiveOperationException | RuntimeException error) {
                    DiagnosticLog.w("HyperPods-X", "Native adaptive panel height unavailable", error);
                }
            });
        }
        return true;
    }

    private void applyAdaptiveIcon(View adaptive) {
        try {
            Context host = adaptive.getContext();
            String pkg = host.getPackageName();
            int iconId = host.getResources().getIdentifier("tools_icon", "id", pkg);
            int selected = host.getResources().getIdentifier("headset_control_select_item_text_selected", "color", pkg);
            int unselected = host.getResources().getIdentifier("headset_control_select_item_text_unselected", "color", pkg);
            if (iconId == 0 || selected == 0 || unselected == 0 ||
                !(adaptive.findViewById(iconId) instanceof ImageView icon)) return;
            Context module = host.createPackageContext(NativeControlWire.APP, 0);
            int drawableId = module.getResources().getIdentifier("listening_adaptive", "drawable", NativeControlWire.APP);
            if (drawableId == 0) return;
            Drawable drawable = module.getDrawable(drawableId).mutate();
            drawable.setTintList(new ColorStateList(
                new int[][] {new int[] {android.R.attr.state_selected}, new int[0]},
                new int[] {host.getColor(selected), host.getColor(unselected)}));
            icon.setDuplicateParentStateEnabled(true);
            icon.setImageDrawable(drawable);
        } catch (PackageManager.NameNotFoundException | RuntimeException error) {
            DiagnosticLog.w("HyperPods-X", "Native adaptive icon unavailable", error);
        }
    }

    private void maybeRequestStealthWake(View detail) {
        try {
            if (!isSmartRoutingStandbyDetail(detail)) return;
            long now = SystemClock.elapsedRealtime();
            if (now - lastWakeRequestedAt < 8_000L) return;
            lastWakeRequestedAt = now;
            String target = detailAddress(detail);
            Context appContext = detail.getContext().getApplicationContext();
            commands.execute(() -> {
                try {
                    appContext.getContentResolver().call(
                        Uri.parse(HubWire.PROVIDER_URI), HubWire.WAKE_CONTROL_METHOD, target, null);
                } catch (RuntimeException error) {
                    DiagnosticLog.w("HyperPods-X", "Native panel stealth wake skipped", error);
                }
            });
        } catch (ReflectiveOperationException | RuntimeException ignored) {}
    }

    private void requestMode(Panel panel, View clicked, int targetMode) {
        if (!active() || targetMode < 1 || targetMode > 4) return;
        try {
            View detail = panel.detail.get();
            long now = SystemClock.elapsedRealtime();
            boolean standby = isSmartRoutingStandbyDetail(detail);
            boolean smartAwake = preferences.getBoolean("smart_routing_awake", false);
            if (detail == null || (!standby && !(smartAwake && freshTarget(panel.address)) && (confirmedMode(detail) == 0 || !fresh(panel.address))) ||
                now - panel.lastRequest < 250) return;
            if (!standby && !smartAwake && preferences.getBoolean("panel_anc_pending", false)) return;
            if (panel.optimisticMode == 0 && preferences.getInt("panel_anc", 0) == targetMode &&
                !preferences.getBoolean("panel_anc_pending", false)) return;
            panel.lastRequest = now;
            panel.optimisticMode = targetMode;
            panel.optimisticUntil = now + 8_000L;
            ViewGroup card = panel.card.get();
            if (card != null && panel.lastMode != targetMode) {
                selectItem.invoke(card, index(targetMode));
                panel.lastMode = targetMode;
            }
            main.postDelayed(synchronize, 8_200L);
            clicked.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
            String target = panel.address;
            String wireValue = String.format(Locale.ROOT, "%02X", targetMode);
            Context context = clicked.getContext().getApplicationContext();
            pendingCommands.incrementAndGet();
            try { commands.execute(() -> {
                try {
                    if (!fresh(target) && !standby && !preferences.getBoolean("smart_routing_awake", false)) return;
                    BluetoothManager manager = context.getSystemService(BluetoothManager.class);
                    if (manager == null || manager.getAdapter() == null) return;
                    Bundle request = new Bundle();
                    request.putString("extra_key", "air_anc");
                    request.putString("extra_value", wireValue);
                    request.putParcelable(BluetoothDevice.EXTRA_DEVICE, manager.getAdapter().getRemoteDevice(target));
                    Bundle result = context.getContentResolver().call(REPOSITORY, "airpodsRepository", "send_command", request);
                    if (result == null || result.getInt("extra_command_state", 0) != 1)
                        DiagnosticLog.w("HyperPods-X", "Native ANC request " + wireValue + " was not accepted");
                } catch (RuntimeException error) {
                    DiagnosticLog.w("HyperPods-X", "Native ANC request unavailable", error);
                } finally {
                    pendingCommands.decrementAndGet();
                }
            }); } catch (RuntimeException error) {
                pendingCommands.decrementAndGet();
                throw error;
            }
        } catch (ReflectiveOperationException | RuntimeException error) {
            DiagnosticLog.w("HyperPods-X", "Native listening control unavailable", error);
        }
    }

    private static int modeForNativeIndex(int nativeIndex) {
        return switch (nativeIndex) { case 0 -> 3; case 1 -> 2; case 2 -> 1; default -> 4; };
    }

    private static int index(int mode) {
        return switch (mode) { case 1 -> 2; case 2 -> 1; case 3 -> 0; default -> 3; };
    }

    private boolean active() { return !closed && ReloadLifecycle.isActive(); }

    private void refreshOpenWindows() {
        if (!active()) return;
        try {
            Class<?> manager = Class.forName("android.view.WindowManagerGlobal");
            Object instance = manager.getMethod("getInstance").invoke(null);
            Field views = manager.getDeclaredField("mViews");
            views.setAccessible(true);
            for (Object root : new ArrayList<>((List<?>) views.get(instance))) {
                if (root instanceof View view) refreshTree(view);
            }
        } catch (ReflectiveOperationException | RuntimeException error) {
            DiagnosticLog.w("HyperPods-X", "Existing headset panel refresh unavailable; reopen the card", error);
        }
    }

    private void refreshTree(View view) throws ReflectiveOperationException {
        if (!active()) return;
        if (detailType.isInstance(view)) {
            refresh(view);
            Object info = deviceInfo.invoke(view);
            boolean bound = info != null && artworkTarget((String) address.get(info));
            boolean applied = false;
            if (bound) {
                try { applied = applyCardArtwork(view); }
                catch (PackageManager.NameNotFoundException error) {
                    DiagnosticLog.w("HyperPods-X", "Native headset card artwork unavailable", error);
                }
            }
            if (bound && !applied) {
                int id = view.getResources().getIdentifier("device_item", "id", view.getContext().getPackageName());
                View icon = id == 0 ? null : view.findViewById(id);
                int drawable = (int) artwork.invoke(view, info);
                if (drawable != 0 && icon instanceof ImageView image) image.setImageResource(drawable);
            }
        }
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) refreshTree(group.getChildAt(i));
        }
    }

    static void refreshExisting(View root) {
        NativeControlPanelAdapter adapter = installedAdapter;
        if (adapter == null || !adapter.active()) return;
        try { adapter.refreshTree(root); }
        catch (ReflectiveOperationException | RuntimeException error) {
            DiagnosticLog.w("HyperPods-X", "Existing headset panel refresh unavailable", error);
        }
    }

    static void refreshExistingWindows() {
        NativeControlPanelAdapter adapter = installedAdapter;
        if (adapter != null) adapter.refreshOpenWindows();
    }

    private synchronized void close() {
        if (pendingCommands.get() != 0) throw new IllegalStateException("Native control request is still running");
        closed = true;
        if (installedAdapter == this) installedAdapter = null;
        if (listener != null) preferences.unregisterOnSharedPreferenceChangeListener(listener);
        listener = null;
        main.removeCallbacksAndMessages(null);
        commands.shutdownNow();
        try {
            if (!commands.awaitTermination(1000, TimeUnit.MILLISECONDS))
                throw new IllegalStateException("Native control worker did not stop");
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted stopping native control worker", error);
        }
        synchronized (panels) {
            for (Map.Entry<ViewGroup, Panel> entry : panels.entrySet()) {
                ViewGroup card = entry.getKey();
                Panel panel = entry.getValue();
                View adaptive = panel.adaptive.get();
                if (adaptive == null) continue;
                adaptive.setOnClickListener(null);
                panel.arrange(card, false);
                try {
                    // Removing only the child leaves index 3 in the host's private list,
                    // causing duplicate items and stale selection on the next generation.
                    ((List<?>) nativeItems.get(card)).remove(adaptive);
                    if (adaptive.getParent() == card) card.removeView(adaptive);
                } catch (IllegalAccessException error) {
                    throw new IllegalStateException("Could not remove old adaptive item", error);
                }
            }
            panels.clear();
        }
        synergyStates.clear();
        details.clear();
    }

    private View enclosingDetail(View view) {
        ViewParent parent = view == null ? null : view.getParent();
        for (int depth = 0; parent != null && depth < 8; depth++, parent = parent.getParent()) {
            if (detailType.isInstance(parent)) return (View) parent;
        }
        return null;
    }

    private String detailAddress(View detail) throws ReflectiveOperationException {
        Object info = detail == null ? null : deviceInfo.invoke(detail);
        return info == null ? null : (String) address.get(info);
    }

    private boolean isDisconnectedDetail(View detail) throws ReflectiveOperationException {
        if (!active()) return false;
        return NativeControlWire.isDisconnectedPresentationTarget(detailAddress(detail),
            preferences.getString("address", ""), preferences.getString("panel_model", ""),
            preferences.getBoolean("enabled", false), preferences.getBoolean("native_connected", false),
            preferences.getBoolean("panel_audio_route", false), preferences.getLong("panel_readback_until", 0),
            preferences.getLong("panel_heartbeat", -1), SystemClock.elapsedRealtime());
    }

    private boolean isSmartRoutingStandbyDetail(View detail) throws ReflectiveOperationException {
        if (!active() || detail == null) return false;
        return NativeControlWire.isSmartRoutingStandbyTarget(detailAddress(detail),
            preferences.getString("address", ""), preferences.getBoolean("enabled", false),
            preferences.getBoolean("native_connected", false),
            preferences.getBoolean("smart_routing_awake", false));
    }

    private boolean isBoundConnectedDetail(View detail) throws ReflectiveOperationException {
        if (!active()) return false;
        String target = detailAddress(detail);
        String bound = preferences.getString("address", "");
        return target != null && bound != null && !bound.isEmpty() && target.equalsIgnoreCase(bound) &&
            preferences.getBoolean("enabled", false) && preferences.getBoolean("native_connected", false);
    }

    private void applyControlAvailability(View detail) throws ReflectiveOperationException {
        if (isSmartRoutingStandbyDetail(detail)) {
            applyControlAvailability(detail, true, false);
            applySelectCardAvailability(detail, "anc_select_card", detail.getContext().getPackageName(), true, true, false);
        } else if (isDisconnectedDetail(detail)) {
            applyControlAvailability(detail, true, false);
        } else if (isBoundConnectedDetail(detail)) {
            applyControlAvailability(detail, false, true);
        }
    }

    private void applyControlAvailability(View detail, boolean disconnected, boolean ancEnabled) {
        Context context = detail.getContext();
        String pkg = context.getPackageName();
        applySelectCardAvailability(detail, "anc_select_card", pkg, !disconnected && ancEnabled, !disconnected, disconnected);
        applySelectCardAvailability(detail, "mi_audio_effect_select_card", pkg, !disconnected, !disconnected, disconnected);
        applySynergyAvailability(detail, "audio_effect_view", pkg, disconnected);
        applySynergyAvailability(detail, "mi_audio_ringing_view", pkg, disconnected);
        applyVolumeAvailability(detail, pkg, disconnected);
    }

    private void applySelectCardAvailability(View detail, String idName, String pkg, boolean enabled, boolean clickable, boolean disconnected) {
        int cardId = detail.getResources().getIdentifier(idName, "id", pkg);
        if (cardId == 0 || !(detail.findViewById(cardId) instanceof ViewGroup card)) return;
        float alpha = disconnected ? DISABLED_ALPHA : 1.0f;
        for (int i = 0; i < card.getChildCount(); i++) {
            View item = card.getChildAt(i);
            if (disconnected && item.isSelected()) item.setSelected(false);
            if (item.isEnabled() != enabled) item.setEnabled(enabled);
            if (item.isClickable() != clickable) item.setClickable(clickable);
            setItemAlpha(item, contextPkg(card), alpha);
        }
    }

    private static String contextPkg(View view) {
        return view.getContext().getPackageName();
    }

    private static void setItemAlpha(View item, String pkg, float alpha) {
        int iconId = item.getResources().getIdentifier("tools_icon", "id", pkg);
        int textId = item.getResources().getIdentifier("tools_text", "id", pkg);
        View icon = iconId == 0 ? null : item.findViewById(iconId);
        View text = textId == 0 ? null : item.findViewById(textId);
        if (icon != null || text != null) {
            if (icon != null && icon.getAlpha() != alpha) icon.setAlpha(alpha);
            if (text != null && text.getAlpha() != alpha) text.setAlpha(alpha);
            if (item.getAlpha() != 1.0f) item.setAlpha(1.0f);
        } else if (item.getAlpha() != alpha) {
            item.setAlpha(alpha);
        }
    }

    private void applySynergyAvailability(View detail, String idName, String pkg, boolean disconnected) {
        int id = detail.getResources().getIdentifier(idName, "id", pkg);
        View synergy = id == 0 ? null : detail.findViewById(id);
        if (synergy == null) return;
        synergy.setEnabled(!disconnected);
        synergy.setClickable(!disconnected);
        if (synergySetState == null || synergyDisableState == null) return;
        Object targetState = disconnected ? synergyDisableState : synergyStates.get(synergy);
        if (targetState == null) return;
        replayingSynergy.set(Boolean.TRUE);
        try { synergySetState.invoke(synergy, targetState); }
        catch (ReflectiveOperationException | RuntimeException error) {
            DiagnosticLog.w("HyperPods-X", "Native SynergyView availability update unavailable", error);
        } finally {
            replayingSynergy.set(Boolean.FALSE);
        }
    }

    private static void applyVolumeAvailability(View detail, String pkg, boolean disconnected) {
        int sliderId = detail.getResources().getIdentifier("volume_row_sliderr", "id", pkg);
        View slider = sliderId == 0 ? null : detail.findViewById(sliderId);
        float alpha = disconnected ? DISABLED_ALPHA : 1.0f;
        if (slider != null) {
            slider.setEnabled(!disconnected);
            slider.setClickable(!disconnected);
            if (slider.getAlpha() != alpha) slider.setAlpha(alpha);
        }
        for (String name : new String[] {"volume_icon", "volume_title"}) {
            int viewId = detail.getResources().getIdentifier(name, "id", pkg);
            View part = viewId == 0 ? null : detail.findViewById(viewId);
            if (part != null && part.getAlpha() != alpha) part.setAlpha(alpha);
        }
    }
}
