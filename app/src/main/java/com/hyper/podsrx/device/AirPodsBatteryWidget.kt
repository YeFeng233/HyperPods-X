package com.hyper.podsrx.device

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Process
import android.widget.RemoteViews
import com.hyper.podsrx.MainActivity
import com.hyper.podsrx.R
import com.hyper.podsrx.hook.HubBundles
import com.hyper.podsrx.hook.HubWire

class AirPodsBatteryWidget internal constructor(
    private val requestSnapshot: (Context, (HubBundles.State?) -> Unit) -> Unit,
) : AppWidgetProvider() {
    constructor() : this(HubSnapshotReader::request)

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != HubWire.WIDGET_BATTERY) {
            super.onReceive(context, intent)
            return
        }
        if (sentFromUid != Process.BLUETOOTH_UID || !HubWire.isAosp(context)) return
        save(context, intent.getIntExtra("left", -1), intent.getIntExtra("right", -1),
            intent.getIntExtra("case", -1))
        val manager = AppWidgetManager.getInstance(context)
        render(context, manager, manager.getAppWidgetIds(ComponentName(context, javaClass)))
    }

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        render(context, manager, ids)
        if (ids.isEmpty() || !HubWire.isAosp(context)) return
        val pending = goAsync()
        requestSnapshot(context.applicationContext) { state ->
            try {
                if (state != null) {
                    fun level(component: Int) = state.readings[component]?.level ?: -1
                    save(context, level(4), level(2), level(8))
                    render(context, manager, ids)
                }
            } finally {
                pending?.finish()
            }
        }
    }

    private fun save(context: Context, left: Int, right: Int, case: Int) {
        fun valid(level: Int) = level.takeIf { it in 0..100 } ?: -1
        context.getSharedPreferences("battery_widget", Context.MODE_PRIVATE).edit()
            .putInt("left", valid(left)).putInt("right", valid(right)).putInt("case", valid(case))
            .apply()
    }

    private fun render(context: Context, manager: AppWidgetManager, ids: IntArray) {
        if (ids.isEmpty()) return
        val battery = context.getSharedPreferences("battery_widget", Context.MODE_PRIVATE)
        fun level(key: String) = battery.getInt(key, -1).let { if (it in 0..100) "$it%" else "—" }
        val readings = context.getString(R.string.battery_widget_readings, level("left"), level("right"), level("case"))
        val opensApp = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val views = RemoteViews(context.packageName, R.layout.airpods_battery_widget).apply {
            setTextViewText(R.id.widget_readings, readings)
            setOnClickPendingIntent(R.id.widget_content, opensApp)
        }
        manager.updateAppWidget(ids, views)
    }
}
