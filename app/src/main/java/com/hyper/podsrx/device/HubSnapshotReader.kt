package com.hyper.podsrx.device

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.SystemClock
import com.hyper.podsrx.hook.DiagnosticLog
import com.hyper.podsrx.hook.HubBundles
import com.hyper.podsrx.hook.HubWire
import kotlin.coroutines.resume
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Reads the hub without joining or replacing the application's control session. */
internal object HubSnapshotReader {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun request(context: Context, onResult: (HubBundles.State?) -> Unit) {
        scope.launch {
            val snapshot = runCatching {
                withTimeoutOrNull(3_000L) {
                    findHub(context)?.let(::read)
                }
            }.getOrElse {
                DiagnosticLog.w("HyperPods-X", "Widget hub snapshot unavailable", it)
                null
            }
            withContext(Dispatchers.Main) { onResult(snapshot) }
        }
    }

    private suspend fun findHub(context: Context): IBinder? = suspendCancellableCoroutine { continuation ->
        context.sendOrderedBroadcast(
            Intent(HubWire.CONNECT).setPackage(HubWire.bluetoothHost(context))
                .putExtra(HubWire.EXTRA_CREATED, SystemClock.elapsedRealtime())
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND),
            null,
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    val binder = if (resultCode == 1) getResultExtras(false)?.getBinder(HubWire.EXTRA_BINDER) else null
                    if (continuation.isActive) continuation.resume(binder)
                }
            },
            Handler(Looper.getMainLooper()), 0, null, null,
        )
    }

    private fun read(binder: IBinder): HubBundles.State? {
        val input = Parcel.obtain()
        val output = Parcel.obtain()
        return try {
            input.writeInterfaceToken(HubWire.DESCRIPTOR)
            input.writeBundle(Bundle.EMPTY)
            if (!binder.transact(HubWire.GET_STATE, input, output, 0)) return null
            output.readException()
            if (output.readInt() != HubWire.OK) return null
            output.readBundle(HubSnapshotReader::class.java.classLoader)?.let(HubBundles.State::from)
        } finally {
            output.recycle()
            input.recycle()
        }
    }
}
