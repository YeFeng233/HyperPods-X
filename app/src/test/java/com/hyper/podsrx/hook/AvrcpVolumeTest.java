package com.hyper.podsrx.hook;

import static org.junit.Assert.*;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import java.lang.reflect.InvocationTargetException;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class AvrcpVolumeTest {
    private final BluetoothDevice device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice("00:11:22:33:44:55");

    public static class Sender {
        final List<Integer> sent = new ArrayList<>();
        BluetoothDevice target;
        public void sendVolumeChanged(BluetoothDevice device, int value) {
            target = device;
            sent.add(value);
        }
    }

    public static class Legacy {
        final Sender mVolumeManager = new Sender();
    }

    public static class Vendor extends Legacy {
        final Sender uncached = new Sender();
        public void sendVolumeChangedNotStoreVolume(BluetoothDevice device, int value) {
            uncached.sendVolumeChanged(device, value);
        }
    }

    public static class Service extends Vendor {
        Sender mNativeInterface = new Sender();
    }

    @Test public void sendsExactAbsoluteLevelEvenWhenUnchangedWithoutNudging() throws Exception {
        Service service = new Service();
        assertTrue(SpatialHost.dispatchAvrcpVolume(service, device, 84, 71));
        assertTrue(SpatialHost.dispatchAvrcpVolume(service, device, 84, 71));
        assertEquals(List.of(71, 71), service.mNativeInterface.sent);
        assertSame(device, service.mNativeInterface.target);
        assertTrue(service.mVolumeManager.sent.isEmpty());
        assertTrue(service.uncached.sent.isEmpty());
    }

    @Test public void fallbacksReceiveOnlySystemIndexes() throws Exception {
        Vendor vendor = new Vendor();
        assertFalse(SpatialHost.dispatchAvrcpVolume(vendor, device, 84, 71));
        assertEquals(List.of(84), vendor.uncached.sent);
        assertTrue(vendor.mVolumeManager.sent.isEmpty());
        Legacy legacy = new Legacy();
        assertFalse(SpatialHost.dispatchAvrcpVolume(legacy, device, 84, 71));
        assertEquals(List.of(84), legacy.mVolumeManager.sent);
    }

    @Test public void doesNotDuplicateAnAttemptAfterTheSenderThrows() {
        Service service = new Service();
        service.mNativeInterface = new Sender() {
            @Override public void sendVolumeChanged(BluetoothDevice device, int value) {
                throw new IllegalStateException("closed");
            }
        };
        assertThrows(InvocationTargetException.class, () -> SpatialHost.dispatchAvrcpVolume(service, device, 84, 71));
        assertTrue(service.uncached.sent.isEmpty());
        assertTrue(service.mVolumeManager.sent.isEmpty());
    }
}
