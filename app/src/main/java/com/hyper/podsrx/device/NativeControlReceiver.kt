package com.hyper.podsrx.device

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import com.hyper.podsrx.hook.HeadsetModels
import com.hyper.podsrx.hook.NativeControlWire
import com.hyper.podsrx.hook.SpatialWire

/** Only the app-issued mutable PendingIntent can reach this private endpoint. */
class NativeControlReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != NativeControlWire.COMMAND) return
        val age = SystemClock.elapsedRealtime() - intent.getLongExtra("created", -1)
        if (age !in 0..2_000) return
        val state = DeviceRepository.state.value
        val canWake = state.canWakeControl
        if ((!state.connected && !canWake) || state.controlRefreshUntil != 0L ||
            !state.address.equals(intent.getStringExtra("address"), true)) return
        val value = intent.getIntExtra("value", -1)
        when (intent.getStringExtra("command")) {
            "anc" -> if (HeadsetModels.nativeControls(state.model) && value in 1..4 &&
                (0x0d in state.controls || canWake) && (0x0d !in state.pending || canWake)) {
                DeviceRepository.log("Native panel ANC request: $value")
                PodsService.setControl(0x0d, value)
            }
            "spatial" -> if (state.spatial.bridge && state.spatial.route && !state.spatial.nativeModePending) {
                val mode = when (value) {
                    SpatialWire.MODE_OFF -> SpatialMode.OFF
                    SpatialWire.MODE_FIXED -> SpatialMode.FIXED
                    SpatialWire.MODE_HEAD_TRACKING -> SpatialMode.HEAD_TRACKING
                    else -> return
                }
                DeviceRepository.log("Native panel spatial request: $mode")
                PodsService.spatialMode(mode)
            }
        }
    }
}
