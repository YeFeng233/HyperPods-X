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
        context.enforcePermission(Manifest.permission.BLUETOOTH_CONNECT, Binder.getCallingPid(), Binder.getCallingUid(),
            "HyperPods-X device bridge")
        val identity = Binder.clearCallingIdentity()
        return try {
            if (!DeviceRepository.externalBridgeEnabled(context)) return Wire.result(Wire.DISABLED)
            when (method) {
                Wire.GET_STATE -> snapshot(context)
                // Service lifetime, device binding and the access toggle are managed on the main thread.
                Wire.SET_NOISE_MODE -> runBlocking(Dispatchers.Main.immediate) {
                    if (!DeviceRepository.externalBridgeEnabled(context)) Wire.result(Wire.DISABLED)
                    else setNoiseMode(arg?.toIntOrNull() ?: Wire.UNKNOWN)
                }
                else -> Wire.result(Wire.UNKNOWN_METHOD)
            }
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    private fun snapshot(context: Context): Bundle {
        val state = DeviceRepository.state.value
        val address = state.address.ifEmpty { DeviceRepository.savedAddress(context) }
        val readings = if (state.running) state.batteries else HubClient.readBatteries(context, address)
        val noise = BridgeNoiseState(state)
        return Wire.snapshot(address.isNotBlank(), noise.connected, readings, noise.mode, noise.availableModes, noise.busy)
    }

    private fun setNoiseMode(mode: Int): Bundle {
        val state = DeviceRepository.state.value
        val canStealthWake = !state.connected && state.running && state.vendorSpoof &&
            state.smartRouting && state.address.isNotBlank() && mode in Wire.OFF..Wire.ADAPTIVE
        if (canStealthWake) {
            PodsService.enqueueBridgeNoiseMode(state, mode)
            return Wire.result(Wire.QUEUED)
        }
        val status = BridgeNoiseState(state).requestStatus(mode) ?: when (val admission = PodsService.enqueueBridgeNoiseMode(state, mode)) {
            is ControlCommands.Admission.Accepted -> Wire.QUEUED
            ControlCommands.Admission.Unchanged -> Wire.BUSY
            is ControlCommands.Admission.Rejected -> when (admission.reason) {
                ControlCommands.Rejection.NOT_CONNECTED -> Wire.DISCONNECTED
                ControlCommands.Rejection.NOT_ALLOWED -> Wire.UNAVAILABLE
                else -> Wire.BUSY
            }
        }
        return Wire.result(status)
    }

    override fun getType(uri: Uri): String? = null

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?,
        sortOrder: String?): Cursor? = throw UnsupportedOperationException()

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()
}

private class BridgeNoiseState(state: PodsState) {
    val connected = state.running && state.connected
    val busy = state.running && (state.controlRefreshUntil != 0L ||
        ControlCommands.MODE in state.pending || ControlCommands.ADAPTIVE in state.pending)
    val mode = state.controls[ControlCommands.MODE]?.firstOrNull()
        ?.takeIf { connected && it in Wire.OFF..Wire.ADAPTIVE } ?: Wire.UNKNOWN
    val availableModes = if (mode == Wire.UNKNOWN) intArrayOf() else {
        val first = if (state.controls[0x34]?.firstOrNull() == 2) Wire.NOISE_CANCELLATION else Wire.OFF
        (first..Wire.ADAPTIVE).toList().toIntArray()
    }

    /** Null means the command can enter the same queue used by the settings UI. */
    fun requestStatus(requested: Int): String? = when {
        requested !in Wire.OFF..Wire.ADAPTIVE -> Wire.INVALID_MODE
        busy -> Wire.BUSY
        !connected -> Wire.DISCONNECTED
        requested == mode -> Wire.ALREADY_SET
        requested !in availableModes -> Wire.UNAVAILABLE
        else -> null
    }
}
