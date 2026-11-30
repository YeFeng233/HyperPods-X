package com.hyper.podsrx.device

import android.os.Process.BLUETOOTH_UID
import com.hyper.podsrx.R
import com.hyper.podsrx.hook.HubWire

internal object HostRestartPolicy {
    data class Host(val pkg: String, val labelRes: Int, val service: String? = null)
    data class Process(val pid: Int, val uid: Int, val name: String)
    val hosts = listOf(
        Host("com.xiaomi.bluetooth", R.string.host_xiaomi_bluetooth, "com.android.bluetooth.ble.app.MiuiNearbyService"),
        Host("com.android.bluetooth", R.string.host_aosp_bluetooth),
        Host("com.milink.service", R.string.host_interconnectivity, "com.milink.server.MiLinkProcessAliveService"),
        Host("com.android.settings", R.string.host_settings),
        Host("com.android.systemui", R.string.host_system_ui),
        Host("com.miui.securitycenter", R.string.host_security),
        Host(HubWire.SOUND_SETTINGS, R.string.host_sound_settings),
    )
    private val auxiliary = setOf("com.milink.runtime", "com.milink.crossdeviceservice", "com.xiaomi.vtcamera")

    fun acceptsName(pkg: String, name: String, aosp: Boolean = false): Boolean {
        if (pkg == HubWire.AOSP_HOST) return aosp && name == pkg
        return hosts.any { it.pkg == pkg } && name.matches(Regex("[A-Za-z0-9_.:]+")) &&
        // Only the widget provider process of the security center is hooked.
            if (pkg == "com.miui.securitycenter") name == HostReloadPolicy.WIDGET_PROCESS
            else if (pkg == HubWire.SOUND_SETTINGS) name == pkg
            else name == pkg || name.startsWith("${pkg}:") || pkg == "com.milink.service" && name in auxiliary
    }

    fun parse(line: String): Process? {
        val parts = line.trim().split(Regex("\\s+"))
        if (parts.size != 3) return null
        val pid = parts[0].toIntOrNull()?.takeIf { it > 1 } ?: return null
        val uid = parts[1].toIntOrNull()?.takeIf { it >= 0 } ?: return null
        return Process(pid, uid, parts[2])
    }

    fun matches(process: Process, pkg: String, uid: Int, declared: Set<String>, aosp: Boolean = false): Boolean =
        process.uid == uid && process.name in declared && acceptsName(pkg, process.name, aosp)

    fun stopCommand(process: Process, aosp: Boolean = false): String {
        require(process.pid > 1 && process.uid >= 0 && hosts.any { acceptsName(it.pkg, process.name, aosp) })
        if (process.name == HubWire.AOSP_HOST) require(process.uid == BLUETOOTH_UID)
        // Recheck both identities immediately before signaling: a stale PID must not kill its successor.
        return """
            if [ -r /proc/${process.pid}/status ] &&
               [ "${'$'}(awk '/^Uid:/{print ${'$'}2; exit}' /proc/${process.pid}/status)" = '${process.uid}' ] &&
               [ "${'$'}(tr '\000' '\n' < /proc/${process.pid}/cmdline | head -n 1)" = '${process.name}' ]; then
                if kill -TERM ${process.pid}; then echo STOPPED:${process.pid}; else echo FAILED:${process.pid}; fi
            else
                echo GONE:${process.pid}
            fi
        """.trimIndent()
    }
}
