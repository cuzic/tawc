package me.phie.tawc.saya

import android.Manifest
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import me.phie.tawc.audio.AudioPorts

/**
 * Android's microphone permission, asked for when Chrome has recorded for
 * [ASK_AFTER_MS]: Chrome opens and closes the microphone around a
 * getUserMedia, and a page that only lists devices shouldn't ask. Until
 * granted tawc-audio records silence; afterwards the recording turns real
 * without starting over. [begin] and [end] come from the audio thread.
 */
object SayaMic {
    private const val ASK_AFTER_MS = 500L
    /** After an answer, the same page's next tries don't ask again for this long. */
    private const val QUIET_MS = 60_000L
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var recording = false
    private var asking = false
    private var answeredAt = -QUIET_MS

    fun begin(context: Context) {
        recording = true
        val app = context.applicationContext
        main.postDelayed({ ask(app) }, ASK_AFTER_MS)
    }

    fun end() {
        recording = false
    }

    private fun ask(app: Context) {
        val now = SystemClock.uptimeMillis()
        if (!recording || asking || AudioPorts.micAllowed(app) || now - answeredAt < QUIET_MS) return
        asking = true
        SayaPickActivity.permit(app, arrayOf(Manifest.permission.RECORD_AUDIO)) {
            asking = false
            answeredAt = SystemClock.uptimeMillis()
        }
    }
}
