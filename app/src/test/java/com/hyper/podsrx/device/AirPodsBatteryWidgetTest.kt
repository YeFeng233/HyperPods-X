package com.hyper.podsrx.device

import android.app.Application
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import android.widget.LinearLayout
import android.widget.RemoteViews
import android.widget.TextView
import com.hyper.podsrx.R
import com.hyper.podsrx.hook.HubBundles
import com.hyper.podsrx.protocol.Reading
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAppWidgetManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], manifest = Config.NONE, application = Application::class,
    shadows = [AirPodsBatteryWidgetTest.CapturingWidgetManager::class])
class AirPodsBatteryWidgetTest {
    @Implements(AppWidgetManager::class)
    class CapturingWidgetManager : ShadowAppWidgetManager() {
        var views: RemoteViews? = null

        @Implementation
        public override fun updateAppWidget(ids: IntArray, views: RemoteViews) {
            this.views = views
        }
    }

    // Exercise RemoteViews on the supported API 36 runtime without loading an API 37 APK.
    private val context: Context
        get() {
            val app = RuntimeEnvironment.getApplication()
            val original = app.resources
            @Suppress("DEPRECATION")
            val strings = object : Resources(original.assets, original.displayMetrics, original.configuration) {
                override fun getText(id: Int): CharSequence =
                    if (id == R.string.battery_widget_readings) "%1\$s | %2\$s | %3\$s" else original.getText(id)
            }
            return object : ContextWrapper(app) {
                override fun getResources() = strings
            }
        }
    private val manager get() = AppWidgetManager.getInstance(context)

    private fun visibleText(): CharSequence {
        val view = LinearLayout(context).apply {
            id = R.id.widget_content
            addView(TextView(context).apply { id = R.id.widget_readings })
        }
        (shadowOf(manager) as CapturingWidgetManager).views!!.reapply(context, view)
        return view.findViewById<TextView>(R.id.widget_readings).text
    }

    private fun snapshot() = HubBundles.State(
        "AA:BB:CC:DD:EE:FF",
        mapOf(4 to Reading(83, false, true, 1), 2 to Reading(76, false, true, 1),
            8 to Reading(55, false, true, 1)),
        HubBundles.LID_CLOSED, -1, HubBundles.Control.DISCONNECTED,
        false, false, HubBundles.SCAN_IDLE, 0, 0, 0, 0, 0,
    )

    @Test fun firstWidgetReadsTheHubWithoutWaitingForABatteryChange() {
        var requests = 0
        val widget = AirPodsBatteryWidget { _, callback ->
            requests++
            callback(snapshot())
        }

        widget.onUpdate(context, manager, intArrayOf(1))

        assertEquals(1, requests)
        val text = visibleText()
        assertTrue(text.contains("83%") && text.contains("76%") && text.contains("55%"))
    }

    @Test fun unavailableHubKeepsTheCachedReadingsVisible() {
        context.getSharedPreferences("battery_widget", Context.MODE_PRIVATE).edit()
            .putInt("left", 41).putInt("right", 42).putInt("case", 43).commit()
        val widget = AirPodsBatteryWidget { _, callback -> callback(null) }

        widget.onUpdate(context, manager, intArrayOf(1))

        val text = visibleText()
        assertTrue(text.contains("41%") && text.contains("42%") && text.contains("43%"))
    }

    @Test fun aLaterWidgetCanUseThePreviouslyFetchedSnapshot() {
        AirPodsBatteryWidget { _, callback -> callback(snapshot()) }
            .onUpdate(context, manager, intArrayOf(1))

        AirPodsBatteryWidget { _, callback -> callback(null) }
            .onUpdate(context, manager, intArrayOf(2))

        val text = visibleText()
        assertTrue(text.contains("83%") && text.contains("76%") && text.contains("55%"))
    }
}
