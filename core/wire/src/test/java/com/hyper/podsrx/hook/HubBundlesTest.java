package com.hyper.podsrx.hook;

import static org.junit.Assert.*;

import android.os.Binder;
import android.os.Bundle;
import android.os.Parcel;
import com.hyper.podsrx.protocol.Battery;
import com.hyper.podsrx.protocol.Reading;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Collections;
import java.util.Map;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class HubBundlesTest {
    /** Crosses a real parcel, as a transaction does. */
    private static Bundle parcel(Bundle in) {
        Parcel parcel = Parcel.obtain();
        try {
            parcel.writeBundle(in);
            parcel.setDataPosition(0);
            Bundle out = parcel.readBundle(HubBundlesTest.class.getClassLoader());
            assertNotNull(out);
            return out;
        } finally {
            parcel.recycle();
        }
    }

    private static Map<Integer, Reading> readings() {
        Map<Integer, Reading> readings = new LinkedHashMap<>();
        readings.put(4, new Reading(83, true, true, 1234L, true));
        readings.put(8, new Reading(null, false, false, 99L, false));
        return readings;
    }

    @Test public void readingsSurviveTheTrip() {
        assertEquals(readings(), HubBundles.readings(parcel(HubBundles.readings(readings()))));
    }

    @Test public void aliasRequestCarriesTheTargetAndUnicodeName() {
        HubBundles.Alias alias = new HubBundles.Alias("AA:BB:CC:DD:EE:FF", "测试 AirPods");
        HubBundles.Alias read = HubBundles.Alias.from(parcel(alias.toBundle()));
        assertEquals(alias.address, read.address);
        assertEquals(alias.name, read.name);

        HubBundles.Alias missing = HubBundles.Alias.from(new Bundle());
        assertEquals("", missing.address);
        assertEquals("", missing.name);
    }

    @Test public void batteriesKeepUnknownLevelsAndDisconnects() {
        List<Battery> batteries = List.of(new Battery(4, 90, false, true), new Battery(8, null, false, false));
        assertEquals(batteries, HubBundles.batteries(parcel(HubBundles.batteries(batteries))));
    }

    @Test public void nativeAacpUpdatePreservesSocketIdentityAndBytes() {
        String address = "AA:BB:CC:DD:EE:FF";
        byte[] packet = {4, 0, 4, 0, 9, 0, 13, 4, 0, 0, 0};
        var update = HubBundles.AacpPacket.from(parcel(new HubBundles.AacpPacket(7, address, true, packet).toBundle()));
        assertEquals(7, update.session());
        assertEquals(address, update.address());
        assertTrue(update.connected());
        assertArrayEquals(packet, update.packet());

        var closed = HubBundles.AacpPacket.from(parcel(new HubBundles.AacpPacket(7, address, false, null).toBundle()));
        assertEquals(update.session(), closed.session());
        assertFalse(closed.connected());
        assertNull(closed.packet());
    }

    @Test public void controlSurvivesTheTrip() {
        Map<Integer, int[]> controls = new LinkedHashMap<>();
        controls.put(0x0d, new int[] {2});
        controls.put(0x34, new int[] {1, 0});
        HubBundles.Control control = new HubBundles.Control(true, "A3064", "AirPods", "8A356",
            List.of(new Battery(2, 70, true, true)), controls, true, 5000L, true,
            SpatialWire.MODE_HEAD_TRACKING, false, true, true, 2);
        HubBundles.Control read = HubBundles.Control.from(parcel(control.toBundle()));
        assertTrue(read.connected);
        assertEquals("A3064", read.model);
        assertEquals("8A356", read.firmware);
        assertEquals(control.batteries, read.batteries);
        assertEquals(2, read.control(0x0d, 0));
        assertArrayEquals(new int[] {1, 0}, read.controls.get(0x34));
        assertEquals(7, read.control(0x0a, 7));
        assertTrue(read.ancPending);
        assertEquals(5000L, read.refreshUntil);
        assertEquals(SpatialWire.MODE_HEAD_TRACKING, read.spatialMode);
        assertTrue(read.spatialEnabled());
        assertFalse(read.spatialAvailable);
        assertTrue(read.spatialPending);
        assertTrue(read.spatialCalibrated);
        assertEquals(2, read.wearCount);
    }

    @Test public void nativeSpatialModeFollowsConfirmedTrackingAndCalibration() {
        Bundle snapshot = new Bundle();
        snapshot.putBoolean("connected", true);
        snapshot.putBoolean("audioRoute", true);
        snapshot.putBoolean("spatialAvailable", true);
        snapshot.putInt("spatialMode", SpatialWire.MODE_FIXED);
        HubBundles.Control fixed = HubBundles.Control.from(snapshot);
        assertTrue(fixed.canRequestSpatialMode(SpatialWire.MODE_OFF));
        assertFalse(fixed.canRequestSpatialMode(SpatialWire.MODE_HEAD_TRACKING));

        snapshot.putBoolean("spatialCalibrated", true);
        HubBundles.Control calibrated = HubBundles.Control.from(snapshot);
        assertFalse(fixed.sameContent(calibrated));
        assertTrue(calibrated.canRequestSpatialMode(SpatialWire.MODE_HEAD_TRACKING));
        snapshot.putInt("spatialMode", SpatialWire.MODE_HEAD_TRACKING);
        assertFalse(calibrated.sameContent(HubBundles.Control.from(snapshot)));

        snapshot.putBoolean("spatialPending", true);
        assertFalse(HubBundles.Control.from(snapshot).canRequestSpatialMode(SpatialWire.MODE_FIXED));
    }

    @Test public void legacySpatialStatePreservesOnAndOff() {
        Bundle legacy = new Bundle();
        legacy.putBoolean("spatialAvailable", true);
        assertEquals(SpatialWire.MODE_OFF, HubBundles.Control.from(legacy).spatialMode);
        legacy.putBoolean("spatialEnabled", true);
        assertEquals(SpatialWire.MODE_FIXED, HubBundles.Control.from(legacy).spatialMode);
    }

    @Test public void stateSurvivesTheTrip() {
        HubBundles.State state = new HubBundles.State("AA:BB:CC:DD:EE:FF", readings(), HubBundles.LID_OPEN,
            0x2720, HubBundles.Control.DISCONNECTED, true, true, HubBundles.SCAN_IDLE, 10, 8, 6, 4, 777L);
        HubBundles.State read = HubBundles.State.from(parcel(state.toBundle()));
        assertEquals(state.address, read.address);
        assertEquals(readings(), read.readings);
        assertEquals(HubBundles.LID_OPEN, read.lid);
        assertEquals(0x2720, read.product);
        assertTrue(read.appAlive);
        assertFalse(read.controlAlive());
        assertTrue(read.replaceSystemPopup);
        assertEquals(HubBundles.SCAN_IDLE, read.scanMode);
        assertEquals(10, read.broadcasts);
        assertEquals(4, read.matches);
        assertEquals(777L, read.started);
    }

    @Test public void helloCarriesTheCallbackBinder() {
        Binder callback = new Binder();
        HubBundles.Hello read = HubBundles.Hello.from(parcel(
            new HubBundles.Hello(HubWire.VERSION, callback, "AA:BB:CC:DD:EE:FF", null, null).toBundle()));
        assertEquals(HubWire.VERSION, read.version);
        assertSame(callback, read.callback);
        assertEquals("AA:BB:CC:DD:EE:FF", read.address);
    }

    @Test public void lidPopupResultsSurviveTheTrip() {
        for (int popup : new int[] {HubBundles.LID_POPUP_SILENT, HubBundles.LID_POPUP_NATIVE,
                HubBundles.LID_POPUP_DESKTOP_CARD, HubBundles.LID_POPUP_NOTIFICATION}) {
            Bundle read = parcel(HubBundles.lid(HubBundles.LID_EVENT_OPENED, popup));
            assertEquals(HubBundles.LID_EVENT_OPENED, read.getInt("event"));
            assertEquals(popup, HubBundles.lidPopup(read));
            assertEquals(popup == HubBundles.LID_POPUP_NATIVE, read.getBoolean("nativeShown"));
        }
    }

    @Test public void oldLidCallbackCannotAuthorizeADesktopCard() {
        Bundle legacy = new Bundle();
        legacy.putInt("event", HubBundles.LID_EVENT_OPENED);
        assertEquals(HubBundles.LID_POPUP_SILENT, HubBundles.lidPopup(parcel(legacy)));
        legacy.putBoolean("nativeShown", true);
        assertEquals(HubBundles.LID_POPUP_NATIVE, HubBundles.lidPopup(parcel(legacy)));
        legacy.putInt("popup", -1);
        assertEquals(HubBundles.LID_POPUP_SILENT, HubBundles.lidPopup(parcel(legacy)));
    }

    @Test public void keysSurviveTheTrip() {
        byte[] irk = new byte[16], enc = new byte[16];
        irk[0] = 1; enc[15] = 2;
        HubBundles.Keys read = HubBundles.Keys.from(parcel(new HubBundles.Keys("AA", irk, enc).toBundle()));
        assertArrayEquals(irk, read.irk);
        assertArrayEquals(enc, read.enc);
    }

    @Test public void refreshTimesAreNotAChange() {
        Map<Integer, Reading> later = new LinkedHashMap<>();
        later.put(4, new Reading(83, true, true, 9999L, true));
        later.put(8, new Reading(null, false, false, 5L, false));
        HubBundles.State one = new HubBundles.State("AA", readings(), HubBundles.LID_OPEN, -1,
            HubBundles.Control.DISCONNECTED, true, false, HubBundles.SCAN_LIVE, 1, 1, 1, 1, 5L);
        HubBundles.State two = new HubBundles.State("AA", later, HubBundles.LID_OPEN, -1,
            HubBundles.Control.DISCONNECTED, true, false, HubBundles.SCAN_LIVE, 9, 9, 9, 9, 5L);
        // Diagnostic counters change with every advertisement and are pulled, not announced.
        assertTrue(one.sameContent(two));
        later.put(4, new Reading(82, true, true, 9999L, true));
        HubBundles.State three = new HubBundles.State("AA", later, HubBundles.LID_OPEN, -1,
            HubBundles.Control.DISCONNECTED, true, false, HubBundles.SCAN_LIVE, 1, 1, 1, 1, 5L);
        assertFalse(one.sameContent(three));
    }

    @Test public void controlComparesPanelValuesByContent() {
        Map<Integer, int[]> a = new LinkedHashMap<>(), b = new LinkedHashMap<>();
        a.put(0x0d, new int[] {2});
        b.put(0x0d, new int[] {2});
        HubBundles.Control one = new HubBundles.Control(true, "m", "n", "f", List.of(), a,
            false, 0, false, SpatialWire.MODE_UNKNOWN, false, false, false, 2);
        HubBundles.Control two = new HubBundles.Control(true, "m", "n", "f", List.of(), b,
            false, 0, false, SpatialWire.MODE_UNKNOWN, false, false, false, 2);
        assertTrue(one.sameContent(two));
        b.put(0x0d, new int[] {3});
        HubBundles.Control three = new HubBundles.Control(true, "m", "n", "f", List.of(), b,
            false, 0, false, SpatialWire.MODE_UNKNOWN, false, false, false, 2);
        assertFalse(one.sameContent(three));
    }

    @Test public void missingPayloadsReadAsDefaults() {
        assertSame(HubBundles.State.EMPTY, HubBundles.State.from(null));
        assertSame(HubBundles.Control.DISCONNECTED, HubBundles.Control.from(null));
        HubBundles.State empty = HubBundles.State.from(new Bundle());
        assertEquals(HubBundles.LID_UNKNOWN, empty.lid);
        assertEquals(-1, empty.product);
        assertEquals(-1, empty.control.wearCount);
        assertTrue(HubBundles.batteries(new Bundle()).isEmpty());
    }

    @Test public void batteryTargetMatchesBoundAddressOnlyWithValidReading() {
        String bound = "AA:BB:CC:DD:EE:FF";
        assertTrue(NativeControlWire.isBatteryTarget("aa:bb:cc:dd:ee:ff", bound, true, 80, -1, -1));
        assertTrue(NativeControlWire.isBatteryTarget(bound, bound, true, -1, -1, 100));
        assertFalse(NativeControlWire.isBatteryTarget(bound, bound, true, -1, -1, -1));
        assertFalse(NativeControlWire.isBatteryTarget(bound, bound, false, 80, 80, 80));
        assertFalse(NativeControlWire.isBatteryTarget("11:22:33:44:55:66", bound, true, 80, 80, 80));
    }

    @Test public void smartRoutingIslandSurvivesTheTrip() {
        HubBundles.SmartRoutingIsland show = new HubBundles.SmartRoutingIsland(true, "iPhone", 7500L);
        HubBundles.SmartRoutingIsland read = HubBundles.SmartRoutingIsland.from(parcel(show.toBundle()));
        assertTrue(read.show());
        assertEquals("iPhone", read.peerName());
        assertEquals(7500L, read.timeoutMs());

        HubBundles.SmartRoutingIsland fallback = HubBundles.SmartRoutingIsland.from(new Bundle());
        assertFalse(fallback.show());
        assertEquals("", fallback.peerName());
        assertEquals(HubBundles.SmartRoutingIsland.DEFAULT_TIMEOUT_MS, fallback.timeoutMs());
    }

    @Test public void suppressConnectToastMatchesPopupOrSmartRouting() {
        String bound = "AA:BB:CC:DD:EE:FF";
        assertTrue(NativeControlWire.shouldSuppressConnectToast("aa:bb:cc:dd:ee:ff", bound, true, false, false));
        assertTrue(NativeControlWire.shouldSuppressConnectToast(bound, bound, false, true, true));
        assertFalse(NativeControlWire.shouldSuppressConnectToast(bound, bound, false, true, false));
        assertFalse(NativeControlWire.shouldSuppressConnectToast(bound, bound, false, false, true));
        assertFalse(NativeControlWire.shouldSuppressConnectToast("11:22:33:44:55:66", bound, true, true, true));
        assertFalse(NativeControlWire.shouldSuppressConnectToast("", bound, true, true, true));
    }

    @Test public void hubStatePreservesLastHeardAtAcrossParcelTrip() {
        HubBundles.State state = new HubBundles.State("AA:BB:CC:DD:EE:FF", readings(), HubBundles.LID_OPEN,
            0x2027, HubBundles.Control.DISCONNECTED, true, true, HubBundles.SCAN_IDLE,
            10, 8, 12, 8, 999L, 123456L);
        HubBundles.State read = HubBundles.State.from(parcel(state.toBundle()));
        assertEquals(123456L, read.lastHeardAt);
        assertEquals(HubBundles.SCAN_IDLE, read.scanMode);
    }

    @Test public void audioActivityFilterExcludesSystemSoundsAndNotifications() {
        assertTrue(BluetoothAudioWire.isTakeoverAudioUsage(1));   // USAGE_MEDIA
        assertTrue(BluetoothAudioWire.isTakeoverAudioUsage(2));   // USAGE_VOICE_COMMUNICATION
        assertTrue(BluetoothAudioWire.isTakeoverAudioUsage(3));   // USAGE_VOICE_COMMUNICATION_SIGNALLING
        assertTrue(BluetoothAudioWire.isTakeoverAudioUsage(14));  // USAGE_GAME
        assertTrue(BluetoothAudioWire.isTakeoverAudioUsage(16));  // USAGE_ASSISTANT
        assertFalse(BluetoothAudioWire.isTakeoverAudioUsage(0));  // USAGE_UNKNOWN
        assertFalse(BluetoothAudioWire.isTakeoverAudioUsage(4));  // USAGE_ALARM
        assertFalse(BluetoothAudioWire.isTakeoverAudioUsage(5));  // USAGE_NOTIFICATION
        assertFalse(BluetoothAudioWire.isTakeoverAudioUsage(10)); // USAGE_NOTIFICATION_EVENT
        assertFalse(BluetoothAudioWire.isTakeoverAudioUsage(13)); // USAGE_ASSISTANCE_SONIFICATION (lock/unlock/click)

        assertTrue(BluetoothAudioWire.isExcludedAudioClientUid(1000, 10099));
        assertTrue(BluetoothAudioWire.isExcludedAudioClientUid(101000, 10099));
        assertTrue(BluetoothAudioWire.isExcludedAudioClientUid(10099, 10099));
        assertTrue(BluetoothAudioWire.isExcludedAudioClientUid(110099, 10099));
        assertFalse(BluetoothAudioWire.isExcludedAudioClientUid(10250, 10099));
        assertFalse(BluetoothAudioWire.isExcludedAudioClientUid(-1, 10099));
    }

    @Test public void takeoverPlaybackAllowsSpeakerZeroVolumeButRejectsClientSilence() {
        int started = BluetoothAudioWire.PLAYER_STATE_STARTED;
        int media = 1;
        int appUid = 10250;
        int sysUiUid = 10099;

        // Active player passes directly.
        assertTrue(BluetoothAudioWire.isTakeoverPlaybackActive(true, started, 0, appUid, sysUiUid, media, true));

        // Started player marked isActive=false solely by output volume/mute still triggers takeover.
        assertTrue(BluetoothAudioWire.isTakeoverPlaybackActive(
            false, started, BluetoothAudioWire.MUTED_BY_STREAM_VOLUME, appUid, sysUiUid, media, false));
        assertTrue(BluetoothAudioWire.isTakeoverPlaybackActive(
            false, started, BluetoothAudioWire.MUTED_BY_PORT_VOLUME, appUid, sysUiUid, media, false));
        assertTrue(BluetoothAudioWire.isTakeoverPlaybackActive(
            false, started, BluetoothAudioWire.MUTED_BY_STREAM_MUTED | BluetoothAudioWire.MUTED_BY_MASTER,
            appUid, sysUiUid, media, false));

        // Client-muted, VolumeShaper-muted, or AppOps-muted players remain excluded even at zero speaker volume.
        assertFalse(BluetoothAudioWire.isTakeoverPlaybackActive(
            false, started, BluetoothAudioWire.MUTED_BY_CLIENT_VOLUME, appUid, sysUiUid, media, true));
        assertFalse(BluetoothAudioWire.isTakeoverPlaybackActive(
            false, started,
            BluetoothAudioWire.MUTED_BY_STREAM_VOLUME | BluetoothAudioWire.MUTED_BY_CLIENT_VOLUME,
            appUid, sysUiUid, media, true));
        assertFalse(BluetoothAudioWire.isTakeoverPlaybackActive(
            false, started, BluetoothAudioWire.MUTED_BY_VOLUME_SHAPER, appUid, sysUiUid, media, true));
        assertFalse(BluetoothAudioWire.isTakeoverPlaybackActive(
            false, started, BluetoothAudioWire.MUTED_BY_OP_PLAY_AUDIO, appUid, sysUiUid, media, true));
        assertFalse(BluetoothAudioWire.isTakeoverPlaybackActive(
            false, started, BluetoothAudioWire.MUTED_BY_OP_CONTROL_AUDIO, appUid, sysUiUid, media, true));

        // Paused/stopped/excluded/non-takeover usages are rejected.
        assertFalse(BluetoothAudioWire.isTakeoverPlaybackActive(false, 3 /* PAUSED */, 0, appUid, sysUiUid, media, true));
        assertFalse(BluetoothAudioWire.isTakeoverPlaybackActive(false, started, BluetoothAudioWire.MUTED_BY_STREAM_VOLUME, 1000, sysUiUid, media, true));
        assertFalse(BluetoothAudioWire.isTakeoverPlaybackActive(false, started, BluetoothAudioWire.MUTED_BY_STREAM_VOLUME, appUid, sysUiUid, 13, true));

        // When mutedBy cannot be read (< 0), fall back to AudioManager.isMusicActive().
        assertTrue(BluetoothAudioWire.isTakeoverPlaybackActive(false, started, -1, appUid, sysUiUid, media, true));
        assertFalse(BluetoothAudioWire.isTakeoverPlaybackActive(false, started, -1, appUid, sysUiUid, media, false));
    }

    @Test public void hubWireV2PayloadsSurviveTheTrip() {
        HubBundles.SetControl setControl = HubBundles.SetControl.from(parcel(
            new HubBundles.SetControl(0x0d, new int[]{2, 0, 0, 0}).toBundle()));
        assertEquals(0x0d, setControl.id());
        assertArrayEquals(new int[]{2, 0, 0, 0}, setControl.values());

        HubBundles.SpatialCalibrationCmd calCmd = HubBundles.SpatialCalibrationCmd.from(parcel(
            new HubBundles.SpatialCalibrationCmd(HubWire.CAL_FINISH, new float[]{1, 0, 0, 0, 1, 0, 0, 0, 1}).toBundle()));
        assertEquals(HubWire.CAL_FINISH, calCmd.action());
        assertArrayEquals(new float[]{1, 0, 0, 0, 1, 0, 0, 0, 1}, calCmd.matrix(), 0.0001f);

        HubBundles.HostMessage msg = HubBundles.HostMessage.from(parcel(
            new HubBundles.HostMessage(HubWire.MSG_CONTROL_REJECTED, "0x0d").toBundle()));
        assertEquals(HubWire.MSG_CONTROL_REJECTED, msg.code());
        assertEquals("0x0d", msg.arg());

        HubBundles.Control control = new HubBundles.Control(true, "A3065", "AirPods", "91.0",
            Collections.emptyList(), Collections.emptyMap(), true, 0L, true,
            SpatialWire.MODE_HEAD_TRACKING, true, false, true, 2,
            new int[]{1, 40, 50, 60}, new int[]{0x0d, 0x28});
        HubBundles.Control readControl = HubBundles.Control.from(parcel(control.toBundle()));
        assertArrayEquals(new int[]{1, 40, 50, 60}, readControl.equalizer);
        assertArrayEquals(new int[]{0x0d, 0x28}, readControl.pendingIds);

        assertEquals(2, HubWire.VERSION);

        HubBundles.State state = new HubBundles.State("AA:BB:CC:DD:EE:FF", readings(), HubBundles.LID_OPEN,
            0x2027, control, true, true, HubBundles.SCAN_LIVE,
            10, 8, 12, 8, 999L, 123456L, true, "11:22:33:44:55:66",
            3, 2, 4, true, 1, true, 75, true, true, false);
        HubBundles.State readState = HubBundles.State.from(parcel(state.toBundle()));
        assertEquals("11:22:33:44:55:66", readState.localBluetoothMac);
        assertEquals(3, readState.earStatusCode);
        assertEquals(2, readState.conversationCode);
        assertEquals(4, readState.smartRoutingCode);
        assertTrue(readState.smartRoutingStealthAwake);
        assertEquals(1, readState.spatialStatusCode);
        assertTrue(readState.spatialTrackingActive);
        assertEquals(75, readState.spatialCalibrationProgress);
        assertTrue(readState.vendorSpoofInstalled);
        assertTrue(readState.spatialCollecting);
        assertFalse(readState.spatialCalibrationPreparing);
        assertTrue(state.sameContent(readState));

        HubBundles.State headless = new HubBundles.State("AA:BB:CC:DD:EE:FF", readings(), HubBundles.LID_OPEN,
            0x2027, control, false, true, HubBundles.SCAN_LIVE,
            10, 8, 12, 8, 999L, 123456L, true);
        assertFalse(headless.appAlive);
        assertTrue(headless.controlAlive());
    }
}
