package me.phie.tawc.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log

/**
 * Opens Android's speaker in the bridge's fixed format (s16, 48 kHz,
 * stereo) on Android's default route. Saya has no microphone: tawc-audio
 * gives Linux apps silence instead (notes/audio.md "Microphone").
 */
internal object AudioPorts {
    private const val TAG = "tawc"
    const val RATE = 48000
    const val OUT_FRAME = 4
    /** Open tracks: the bridge opens one while sound comes and closes it when silent ([saya.SayaPower]). */
    val playing = java.util.concurrent.atomic.AtomicInteger()

    /**
     * A buffer of 100 ms or more makes Android take its deep buffer path,
     * which is later still.
     */
    @Suppress("UNUSED_PARAMETER")
    fun openTrack(context: Context, bufferMs: Int, lowLatency: Boolean): AudioTrack? = try {
        val min = AudioTrack.getMinBufferSize(
            RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT,
        )
        AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_UNKNOWN)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(
                if (lowLatency) AudioTrack.PERFORMANCE_MODE_LOW_LATENCY else AudioTrack.PERFORMANCE_MODE_NONE,
            )
            .setBufferSizeInBytes(maxOf(min, RATE * OUT_FRAME * bufferMs / 1000))
            .build()
            .also { playing.incrementAndGet() }
    } catch (t: Throwable) {
        Log.w(TAG, "audio out: AudioTrack failed", t)
        null
    }

    fun close(t: AudioTrack) {
        runCatching {
            t.pause()
            t.flush()
        }
        t.release()
        playing.decrementAndGet()
    }
}
