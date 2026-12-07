package com.hyper.podsrx.device

import android.app.Application
import android.content.res.Resources
import android.os.Binder
import com.hyper.podsrx.i18n.TestStrings
import com.hyper.podsrx.protocol.Aacp
import com.hyper.podsrx.protocol.ControlCommands
import com.hyper.podsrx.protocol.Event
import com.hyper.podsrx.protocol.SmartRoutingSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], manifest = Config.NONE, application = NativeSettingsReadbackTest.CatalogApplication::class)
class NativeSettingsReadbackTest {
    class CatalogApplication : Application() {
        private val catalog by lazy {
            val original = super.getResources()
            @Suppress("DEPRECATION")
            object : Resources(original.assets, original.displayMetrics, original.configuration) {
                override fun getString(id: Int, vararg args: Any?) =
                    if (id ushr 24 == 0x7f) TestStrings.english(id, *args) else original.getString(id, *args)
            }
        }
        override fun getResources(): Resources = catalog
    }

    private val app: Application = RuntimeEnvironment.getApplication()
    private val link = HubClient.NativeAacp(Binder(), 1, "AA:BB:CC:DD:EE:FF")
    private val writes = Channel<ByteArray>(Channel.UNLIMITED)
    private val restarts = Channel<HubClient.NativeAacp>(Channel.UNLIMITED)
    private val host = object : ControlSession.Host {
        override val nativeAacp = MutableStateFlow<HubClient.NativeAacp?>(link)
        override fun canOpenDirect(address: String, allowOnDemand: Boolean): Boolean =
            error("Unexpected direct socket")
        override fun restartNativeAacp(link: HubClient.NativeAacp) =
            link === nativeAacp.value && restarts.trySend(link).isSuccess
        override suspend fun prepareNativeHandoff() = error("Already on the native socket")
        override fun writeAacp(link: HubClient.NativeAacp, packet: ByteArray) =
            link === nativeAacp.value && writes.trySend(packet).isSuccess
    }

    private suspend fun expectSubscriptions() {
        assertArrayEquals(Aacp.features(), writes.receive())
        assertArrayEquals(Aacp.notifications(), writes.receive())
        for (type in listOf(1, 4)) assertArrayEquals(Aacp.keyRequest(type), writes.receive())
    }

    @Test fun silentWritesShareOneNewNativeSocketAndWaitForMatchingReports() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val opened = Channel<Boolean>(Channel.UNLIMITED)
        val lost = Channel<Boolean>(Channel.UNLIMITED)
        lateinit var control: ControlSession
        control = ControlSession(app, scope, host, object : ControlSession.Listener {
            override fun onOpened(wasReadback: Boolean) { opened.trySend(wasReadback) }
            override fun onLost(forReadback: Boolean) { lost.trySend(forReadback) }
            override fun onAccepted(command: ControlCommands.Command) = Unit
            override fun onSpatialPacket(packet: ByteArray) = Unit
            override fun onEvent(event: Event, session: Long) {
                when (event) {
                    is Event.Control -> control.onControl(event, session)
                    is Event.Equalizer -> control.onEqualizer(event)
                    else -> Unit
                }
            }
        })
        DeviceRepository.initialize(app)
        DeviceRepository.update { PodsState(address = link.address, running = true) }
        val initial = mapOf(0x25 to 1, 0x23 to 0, 0x26 to 1, 0x28 to 1, 0x35 to 1, 0x01 to 0)
        val targets = mapOf(0x25 to 2, 0x23 to 1, 0x26 to 2, 0x28 to 2, 0x35 to 2, 0x01 to 2)
        val initialEq = listOf(2, 54, 28, 68)
        val targetEq = listOf(2, 55, 28, 68)
        try {
            withTimeout(12_000) {
                // AirCore delivers its cached settings when the app attaches.
                link.packets.send(Aacp.control(ControlCommands.MODE, listOf(2)))
                control.start()
                assertFalse(opened.receive())
                expectSubscriptions()
                for ((id, value) in initial) link.packets.send(Aacp.control(id, listOf(value)))
                link.packets.send(Aacp.equalizer(initialEq))
                val state = DeviceRepository.state.first { it.equalizer == initialEq }

                for ((id, value) in targets) {
                    val values = Controls.valuesForWrite(id, value, state.controls.getValue(id))
                    assertTrue(control.enqueue(id, values) is ControlCommands.Admission.Accepted)
                }
                assertTrue(control.enqueue(ControlCommands.EQUALIZER, targetEq) is ControlCommands.Admission.Accepted)
                for ((id, value) in targets) assertArrayEquals(Aacp.control(id, listOf(value)), writes.receive())
                assertArrayEquals(Aacp.equalizer(targetEq), writes.receive())
                link.packets.send(Aacp.control(ControlCommands.MODE, listOf(3)))
                assertSame(link, restarts.receive())
                assertEquals(targets.keys + ControlCommands.EQUALIZER, DeviceRepository.state.value.pending)
                assertEquals(initialEq, DeviceRepository.state.value.equalizer)

                // The A3441 reports these settings only after the ROM opens a fresh L2CAP socket.
                val next = HubClient.NativeAacp(link.host, link.session + 1, link.address)
                host.nativeAacp.value = next
                link.packets.cancel()
                assertTrue(lost.receive())
                assertFalse(DeviceRepository.state.value.connected)
                assertEquals(targets.keys + ControlCommands.EQUALIZER, DeviceRepository.state.value.pending)
                next.packets.send(Aacp.control(ControlCommands.MODE, listOf(3)))
                assertTrue(opened.receive())
                expectSubscriptions()
                for ((id, value) in targets) next.packets.send(Aacp.control(id, listOf(value)))
                next.packets.send(Aacp.equalizer(initialEq))
                DeviceRepository.state.first { it.pending == setOf(ControlCommands.EQUALIZER) }
                next.packets.send(Aacp.equalizer(targetEq))
                val confirmed = DeviceRepository.state.first { it.pending.isEmpty() }
                assertEquals(initial.keys + ControlCommands.MODE, confirmed.controls.keys)
                for ((id, value) in targets) assertEquals(value, confirmed.controls.getValue(id).first())
                assertEquals(targetEq, confirmed.equalizer)
                assertTrue(confirmed.connected)
                assertEquals(0L, confirmed.controlRefreshUntil)
                assertTrue(control.enqueue(0x25, listOf(1)) is ControlCommands.Admission.Accepted)
                val echo = Aacp.control(0x25, listOf(1))
                assertArrayEquals(echo, writes.receive())
                next.packets.send(echo)
                DeviceRepository.state.first { it.pending.isEmpty() && it.controls[0x25]?.first() == 1 }
                assertNull(withTimeoutOrNull(1_000) { restarts.receive() })
            }
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
            control.close()
            DeviceRepository.flushDiagnostics()
        }
    }

    @Test fun earPlaybackPreferenceSurvivesHardwareReadbackAndAppRestart() {
        DeviceRepository.initialize(app)
        DeviceRepository.update { PodsState(connected = true, pending = setOf(0x28)) }
        for (enabled in listOf(true, false)) {
            DeviceRepository.setEarAutomation(enabled)
            DeviceRepository.update { it.copy(controls = mapOf(0x0a to listOf(if (enabled) 2 else 1))) }
            assertEquals(enabled, DeviceRepository.state.value.earAutomation)
            DeviceRepository.update { PodsState(earAutomation = !enabled) }
            DeviceRepository.initialize(app)
            assertEquals(enabled, DeviceRepository.state.value.earAutomation)
        }
    }

    @Test fun nativeReadbackWatchdogDoesNotRestartAacpDuringSmartRoutingStandby() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val opened = Channel<Boolean>(Channel.UNLIMITED)
        lateinit var control: ControlSession
        control = ControlSession(app, scope, host, object : ControlSession.Listener {
            override fun onOpened(wasReadback: Boolean) { opened.trySend(wasReadback) }
            override fun onLost(forReadback: Boolean) = Unit
            override fun onAccepted(command: ControlCommands.Command) = Unit
            override fun onSpatialPacket(packet: ByteArray) = Unit
            override fun onEvent(event: Event, session: Long) = Unit
        })
        DeviceRepository.initialize(app)
        DeviceRepository.update {
            PodsState(
                address = link.address,
                running = true,
                vendorSpoof = true,
                smartRouting = true,
                smartRoutingState = SmartRoutingSnapshot(audioSourceIsRemote = true, yieldedToPeer = true),
            )
        }
        try {
            withTimeout(8_000) {
                control.audioDisconnected()
                link.packets.send(Aacp.control(ControlCommands.MODE, listOf(2)))
                control.start()
                assertFalse(opened.receive())
                expectSubscriptions()
                // Wait past READBACK_AFTER_MS (3s); standby AACP must not be torn down for readback.
                assertNull(withTimeoutOrNull(ControlCommands.READBACK_AFTER_MS + 600L) { restarts.receive() })
                assertTrue(DeviceRepository.state.value.connected)
            }
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
            control.close()
            DeviceRepository.flushDiagnostics()
        }
    }
}
