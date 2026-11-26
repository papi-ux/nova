package com.papi.nova.manager

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Point
import android.hardware.display.DeviceProductInfo
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display
import com.papi.nova.ui.NovaSystemBars
import com.papi.nova.utils.UiHelper
import org.json.JSONObject

/** Facts about the Game window's output. Stream resolution and the requested routing preference
 * can both differ from the display Android actually gave the activity. */
internal object AndroidDisplayPreview {
    data class Device(val deviceClass: String, val model: String?, val thor: Boolean)
    enum class Connection { BUILTIN, EXTERNAL, UNKNOWN }
    data class Panel(val id: Int, val width: Int, val height: Int, val connection: Connection)

    fun device(context: Context): Device {
        val app = context.applicationContext
        val primary = (app.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)?.getDisplay(Display.DEFAULT_DISPLAY)
        val primaryContext = primary?.let(app::createDisplayContext)
        val smallestDp = primaryContext?.resources?.configuration?.smallestScreenWidthDp ?: 0
        val mobile = app.packageManager.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN)
        val model = Build.MODEL?.trim()?.takeIf { it.isNotEmpty() && !it.equals(Build.UNKNOWN, true) &&
            it.toByteArray().size <= 128 && it.none(Char::isISOControl) }
        val thor = model.equals("AYN Thor", true) ||
            (Build.MANUFACTURER.equals("AYN", true) && model.equals("Thor", true))
        val deviceClass = when {
            UiHelper.isTvDevice(primaryContext ?: app) -> "tv"
            thor || NovaSystemBars.isGamingHandheld() -> "handheld"
            mobile && smallestDp >= 600 -> "tablet"
            mobile && smallestDp > 0 -> "phone"
            else -> "unknown"
        }
        return Device(deviceClass, model, thor)
    }

    @Suppress("DEPRECATION")
    fun panel(display: Display?): Panel? {
        if (display == null || !display.isValid || display.state == Display.STATE_OFF) return null
        val sink = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try { display.deviceProductInfo?.connectionToSinkType } catch (_: RuntimeException) { null }
        } else null
        val connection = when (sink) {
            DeviceProductInfo.CONNECTION_TO_SINK_BUILT_IN -> Connection.BUILTIN
            DeviceProductInfo.CONNECTION_TO_SINK_DIRECT, DeviceProductInfo.CONNECTION_TO_SINK_TRANSITIVE -> Connection.EXTERNAL
            else -> Connection.UNKNOWN
        }
        // Mode dimensions are physical pixels. The full display's size supplies its current
        // orientation even on handheld firmware which mounts a portrait panel sideways.
        val size = Point()
        display.getRealSize(size)
        if (size.x > 0 && size.y > 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val mode = display.mode
            val long = maxOf(mode.physicalWidth, mode.physicalHeight)
            val short = minOf(mode.physicalWidth, mode.physicalHeight)
            if (size.x >= size.y) size.set(long, short) else size.set(short, long)
        }
        return Panel(display.displayId, size.x, size.y, connection)
    }

    private fun output(device: Device, panel: Panel?): String = when {
        panel == null -> "unknown"
        panel.connection == Connection.EXTERNAL -> "external"
        device.deviceClass == "tv" && panel.id == Display.DEFAULT_DISPLAY -> "tv"
        device.thor && panel.id == Display.DEFAULT_DISPLAY -> "upper"
        // Stock Thor Android 13 exposes its lower 1240x1080 panel as display 4 even
        // when it supplies no sink metadata. Other non-default displays can be docks.
        device.thor && (panel.connection == Connection.BUILTIN ||
            (panel.id == 4 && maxOf(panel.width, panel.height) == 1240 && minOf(panel.width, panel.height) == 1080)) -> "lower"
        panel.connection == Connection.BUILTIN -> "builtin"
        panel.id == Display.DEFAULT_DISPLAY && device.deviceClass in setOf("handheld", "phone", "tablet") -> "builtin"
        else -> "unknown"
    }

    fun build(device: Device, stream: Panel?, companion: Panel?): JSONObject {
        val streamOutput = output(device, stream)
        return JSONObject().apply {
            put("device_class", device.deviceClass)
            put("output", streamOutput)
            device.model?.let { put("model", it) }
            if (stream != null && stream.width > 0 && stream.height > 0) {
                put("width", stream.width)
                put("height", stream.height)
            }
            if (streamOutput == "upper" || streamOutput == "lower") {
                val other = output(device, companion)
                if (companion == null || other != "unknown") {
                    put("companion", other == if (streamOutput == "upper") "lower" else "upper")
                }
            }
        }
    }
}
