package me.phie.tawc.saya

import android.app.Activity
import android.media.AudioManager
import android.provider.Settings
import org.json.JSONObject
import kotlin.math.roundToInt

/**
 * The phone's controls that extensions ask for through the bridge
 * (`callApp` in the bridge extension). Values are fractions 0..1; with no
 * `value` the current one is returned (`display.keepOn` takes and returns a boolean), and a change returns the value now in
 * effect. Main thread only.
 */
object SayaDevice {
    fun handle(op: String, args: JSONObject, activity: Activity?): Any {
        if (op == "display.keepOn") {
            return keepOn(activity ?: throw IllegalStateException("no Saya window"), args.opt("value") as? Boolean)
        }
        val value = if (args.has("value")) args.getDouble("value").coerceIn(0.0, 1.0) else null
        return when (op) {
            "display.brightness" -> brightness(activity ?: throw IllegalStateException("no Saya window"), value)
            "audio.volume" -> volume(activity ?: throw IllegalStateException("no Saya window"), value)
            else -> throw IllegalArgumentException("unknown op: $op")
        }
    }

    // The window's own brightness: the system setting stays, and it ends when Saya's window goes.
    private fun brightness(activity: Activity, value: Double?): Double {
        val lp = activity.window.attributes
        if (value != null) {
            // 0 turns the backlight off on some phones
            lp.screenBrightness = value.toFloat().coerceAtLeast(0.01f)
            activity.window.attributes = lp
        }
        if (lp.screenBrightness >= 0) return lp.screenBrightness.toDouble()
        // shortcut: the 0..255 setting is only roughly what the screen shows (curves differ per phone)
        return Settings.System.getInt(activity.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128) / 255.0
    }

    // FLAG_KEEP_SCREEN_ON: like brightness, it belongs to the window and ends with it.
    private fun keepOn(activity: Activity, value: Boolean?): Boolean {
        val flag = android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        when (value) {
            true -> activity.window.addFlags(flag)
            false -> activity.window.clearFlags(flag)
            null -> {}
        }
        return activity.window.attributes.flags and flag != 0
    }

    private fun volume(activity: Activity, value: Double?): Double {
        val audio = activity.getSystemService(AudioManager::class.java)
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        // No Android volume panel: the extension shows its own.
        if (value != null) audio.setStreamVolume(AudioManager.STREAM_MUSIC, (value * max).roundToInt(), 0)
        return audio.getStreamVolume(AudioManager.STREAM_MUSIC).toDouble() / max
    }
}
