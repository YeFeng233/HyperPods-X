package com.hyper.podsrx.device

import android.Manifest
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import com.hyper.podsrx.protocol.ControlCommands
import com.hyper.podsrx.wire.DeviceBridgeWire as Wire
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

class DeviceBridgeProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val context = requireContext()
        // ContentProvider.call does not enforce the manifest's read/write permissions.
        context.enforcePermission(
            Manifest.permission.BLUETOOTH_CONNECT,
            Binder.getCallingPid(),
            Binder.getCallingUid(),
            "HyperPods-X device bridge",
        )
        val identity = Binder.clearCallingIdentity()
        return try {
            if (!DeviceRepository.externalBridgeEnabled(context)) return Wire.result(Wire.DISABLED)
            when (method) {
                Wire.GET_STATE -> snapshot(context)
                Wire.SET_NOISE_MODE -> runBlocking(Dispatchers.IO) {
                    if (!DeviceRepository.externalBridgeEnabled(context)) Wire.result(Wire.DISABLED)
                    else setNoiseMode(context, arg?.toIntOrNull() ?: Wire.UNKNOWN)
                }
                else -> Wire.result(Wire.UNKNOWN_METHOD)
            }
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    private fun snapshot(context: Context): Bundle {
        val hubState = HubClient.readState(context)
        val localState = DeviceRepository.state.value
        val address = localState.address.ifEmpty {
            DeviceRepository.savedAddress(context).ifEmpty { hubState?.address ?: "" }
        }
        val readings = hubState?.takeIf { it.address.equals(address, ignoreCase = true) }?.readings
            ?: localState.batteries
        val noise = BridgeNoiseState.from(hubState, localState)
        return Wire.snapshot(address.isNotBlank(), noise.connected, readings, noise.mode, noise.availableModes, noise.busy)
    }

    private suspend fun setNoiseMode(context: Context, mode: Int): Bundle {
        val hubState = HubClient.readState(context)
        val localState = DeviceRepository.state.value
        val address = (hubState?.address ?: "").ifEmpty {
            localState.address.ifEmpty { DeviceRepository.savedAddress(context) }
        }
        val noise = BridgeNoiseState.from(hubState, localState)
        val smartRouting = hubState?.smartRouting ?: (localState.vendorSpoof && localState.smartRouting)
        val canStealthWake = !noise.connected && smartRouting && address.isNotBlank() && mode in Wire.OFF..Wire.ADAPTIVE
        if (canStealthWake) {
            val values = ControlCommands.valuesForWrite(ControlCommands.MODE, mode, emptyList()).toIntArray()
            return Wire.result(if (DeviceRepository.sendBridgeControlSync(ControlCommands.MODE, values)) Wire.QUEUED else Wire.DISCONNECTED)
        }
        val status = noise.requestStatus(mode)
        if (status != null) return Wire.result(status)
        val current = hubState?.control?.controls?.get(ControlCommands.MODE)?.toList()
            ?: localState.controls[ControlCommands.MODE].orEmpty()
        val values = ControlCommands.valuesForWrite(ControlCommands.MODE, mode, current).toIntArray()
        return Wire.result(if (DeviceRepository.sendBridgeControlSync(ControlCommands.MODE, values)) Wire.QUEUED else Wire.BUSY)
    }

    override fun getType(uri: Uri): String? = null

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = throw UnsupportedOperationException()

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = throw UnsupportedOperationException()

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()
}

private class BridgeNoiseState(
    val connected: Boolean,
    val busy: Boolean,
    val mode: Int,
    val availableModes: IntArray,
) {
    /** Null means the command can enter the host control queue. */
    fun requestStatus(requested: Int): String? = when {
        requested !in Wire.OFF..Wire.ADAPTIVE -> Wire.INVALID_MODE
        busy -> Wire.BUSY
        !connected -> Wire.DISCONNECTED
        requested == mode -> Wire.ALREADY_SET
        requested !in availableModes -> Wire.UNAVAILABLE
        else -> null
    }

    companion object {
        fun from(hubState: com.hyper.podsrx.hook.HubBundles.State?, localState: PodsState): BridgeNoiseState {
            val ctrl = hubState?.control
            val connected = ctrl?.connected ?: localState.connected
            val refreshUntil = ctrl?.refreshUntil ?: localState.controlRefreshUntil
            val pending = ctrl?.pendingIds?.toSet() ?: localState.pending
            val busy = refreshUntil != 0L || ControlCommands.MODE in pending || ControlCommands.ADAPTIVE in pending
            val rawMode = ctrl?.control(ControlCommands.MODE, Wire.UNKNOWN)
                ?: localState.controls[ControlCommands.MODE]?.firstOrNull() ?: Wire.UNKNOWN
            val mode = rawMode.takeIf { connected && it in Wire.OFF..Wire.ADAPTIVE } ?: Wire.UNKNOWN
            val offAllowed = (ctrl?.control(0x34, 0) ?: localState.controls[0x34]?.firstOrNull() ?: 0) != 2
            val availableModes = if (mode == Wire.UNKNOWN) intArrayOf() else {
                val first = if (offAllowed) Wire.OFF else Wire.NOISE_CANCELLATION
                (first..Wire.ADAPTIVE).toList().toIntArray()
            }
            return BridgeNoiseState(connected, busy, mode, availableModes)
        }
    }
}
