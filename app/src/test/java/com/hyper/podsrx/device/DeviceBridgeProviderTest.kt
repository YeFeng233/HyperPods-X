package com.hyper.podsrx.device

import android.Manifest
import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import com.hyper.podsrx.hook.HubBundles
import com.hyper.podsrx.hook.HubWire
import com.hyper.podsrx.protocol.ControlCommands
import com.hyper.podsrx.protocol.Reading
import com.hyper.podsrx.wire.DeviceBridgeWire as Wire
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBinder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], manifest = Config.NONE, application = Application::class)
class DeviceBridgeProviderTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val address = "AA:BB:CC:DD:EE:10"
    private val callerUid = 12345
    private val callerPid = 313

    @Before fun setUp() {
        DeviceRepository.initialize(app)
        DeviceRepository.update { PodsState() }
        Robolectric.setupContentProvider(DeviceBridgeProvider::class.java, Wire.AUTHORITY)
        ShadowBinder.setCallingUid(callerUid)
        ShadowBinder.setCallingPid(callerPid)
        shadowOf(app).grantPermissions(callerPid, callerUid, Manifest.permission.BLUETOOTH_CONNECT)
    }

    @Test fun callsRequireNearbyDevicesPermissionEvenWhenBridgeIsEnabled() {
        DeviceRepository.setExternalBridgeEnabled(true)
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        shadowOf(app).denyPermissions(callerPid, callerUid, Manifest.permission.BLUETOOTH_CONNECT)

        assertThrows(SecurityException::class.java) { call(Wire.GET_STATE) }
        assertThrows(SecurityException::class.java) { call(Wire.SET_NOISE_MODE, "2") }
    }

    @Test fun bridgeStartsDisabledAndRevocationAppliesToFurtherCalls() {
        val disabled = call(Wire.GET_STATE)
        assertEquals(setOf(Wire.API_VERSION, Wire.STATUS), disabled.keySet())
        assertEquals(Wire.DISABLED, disabled.getString(Wire.STATUS))
        assertEquals(Wire.DISABLED, call(Wire.SET_NOISE_MODE, "2").getString(Wire.STATUS))
        DeviceRepository.setExternalBridgeEnabled(true)
        assertEquals(Wire.OK, call(Wire.GET_STATE).getString(Wire.STATUS))
        DeviceRepository.setExternalBridgeEnabled(false)
        assertEquals(Wire.DISABLED, call(Wire.GET_STATE).getString(Wire.STATUS))
    }

    @Test fun snapshotCarriesReportedModeAndMappedBatteryReadings() {
        DeviceRepository.setExternalBridgeEnabled(true)
        DeviceRepository.update {
            it.copy(address = address, running = true, connected = true,
                controls = mapOf(ControlCommands.MODE to listOf(Wire.TRANSPARENCY), 0x34 to listOf(2)),
                batteries = mapOf(4 to Reading(0, true, true, 123L), 2 to Reading(70, false, false, 124L),
                    8 to Reading(null, false, false, 125L)))
        }

        val state = call(Wire.GET_STATE)
        assertEquals(setOf(Wire.API_VERSION, Wire.STATUS, Wire.DEVICE_BOUND, Wire.CONTROL_CONNECTED, Wire.BATTERIES,
            Wire.NOISE_MODE, Wire.AVAILABLE_NOISE_MODES, Wire.NOISE_BUSY), state.keySet())
        assertEquals(Wire.VERSION, state.getInt(Wire.API_VERSION))
        assertTrue(state.getBoolean(Wire.DEVICE_BOUND))
        assertTrue(state.getBoolean(Wire.CONTROL_CONNECTED))
        assertEquals(Wire.TRANSPARENCY, state.getInt(Wire.NOISE_MODE))
        assertArrayEquals(intArrayOf(2, 3, 4), state.getIntArray(Wire.AVAILABLE_NOISE_MODES))
        val batteries = requireNotNull(state.getBundle(Wire.BATTERIES))
        assertEquals(setOf(Wire.LEFT, Wire.RIGHT), batteries.keySet())
        val left = requireNotNull(batteries.getBundle(Wire.LEFT))
        assertEquals(setOf(Wire.LEVEL, Wire.CHARGING, Wire.PRECISE), left.keySet())
        assertEquals(0, left.getInt(Wire.LEVEL, -1))
        assertTrue(left.getBoolean(Wire.CHARGING))
        assertTrue(left.getBoolean(Wire.PRECISE))
        val right = requireNotNull(batteries.getBundle(Wire.RIGHT))
        assertEquals(70, right.getInt(Wire.LEVEL))
        assertFalse(right.getBoolean(Wire.PRECISE))
    }

    @Test fun writesReportInvalidDisconnectedUnreportedDisabledOffAndBusyStates() {
        DeviceRepository.setExternalBridgeEnabled(true)
        assertEquals(Wire.INVALID_MODE, setMode("5"))
        assertEquals(Wire.INVALID_MODE, setMode(null))
        assertEquals(Wire.DISCONNECTED, setMode("2"))
        DeviceRepository.update { it.copy(running = true, connected = true) }
        assertEquals(Wire.UNAVAILABLE, setMode("2"))
        DeviceRepository.update {
            it.copy(controls = mapOf(ControlCommands.MODE to listOf(Wire.NOISE_CANCELLATION), 0x34 to listOf(2)))
        }
        assertEquals(Wire.ALREADY_SET, setMode("2"))
        assertEquals(Wire.UNAVAILABLE, setMode("1"))
        DeviceRepository.update { it.copy(pending = setOf(ControlCommands.ADAPTIVE)) }
        assertEquals(Wire.BUSY, setMode("3"))
        DeviceRepository.update { it.copy(connected = false, pending = emptySet(), controlRefreshUntil = 1000L) }
        assertEquals(Wire.BUSY, setMode("3"))
        val snapshot = call(Wire.GET_STATE)
        assertEquals(Wire.UNKNOWN, snapshot.getInt(Wire.NOISE_MODE))
        assertTrue(snapshot.getBoolean(Wire.NOISE_BUSY))
    }

    @Test fun stoppedServiceCanReadOnlyTheBoundDevicesHubBatteries() {
        DeviceRepository.setExternalBridgeEnabled(true)
        val hub = Robolectric.setupContentProvider(TestHub::class.java, Uri.parse(HubWire.PROVIDER_URI).authority!!)
        app.getSharedPreferences("app", Context.MODE_PRIVATE).edit().putString("address", address).apply()
        hub.address = "AA:BB:CC:DD:EE:11"
        assertTrue(call(Wire.GET_STATE).getBundle(Wire.BATTERIES)!!.isEmpty)

        hub.address = address.lowercase()
        val snapshot = call(Wire.GET_STATE)
        assertEquals(88, snapshot.getBundle(Wire.BATTERIES)!!.getBundle(Wire.CASE)!!.getInt(Wire.LEVEL))
        assertFalse(snapshot.getBoolean(Wire.CONTROL_CONNECTED))
    }

    private fun setMode(mode: String?) = call(Wire.SET_NOISE_MODE, mode).getString(Wire.STATUS)

    private fun call(method: String, arg: String? = null): Bundle =
        requireNotNull(app.contentResolver.call(Uri.parse(Wire.URI), method, arg, null))

    class TestHub : ContentProvider() {
        var address = ""
        override fun onCreate() = true
        override fun call(method: String, arg: String?, extras: Bundle?) = HubBundles.State(
            address, mapOf(8 to Reading(88, false, true, 1L)), HubBundles.LID_UNKNOWN, -1,
            HubBundles.Control.DISCONNECTED, false, false, HubBundles.SCAN_IDLE, 0, 0, 0, 0, 1L
        ).toBundle()

        override fun getType(uri: Uri): String? = null
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?,
            sortOrder: String?): Cursor? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    }
}
