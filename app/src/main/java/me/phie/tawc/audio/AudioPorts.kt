package me.phie.tawc.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.util.Log

/**
 * Opens Android's speaker and microphone in the bridge's fixed formats
 * (s16, 48 kHz, stereo out, mono in) on Android's default routes.
 */
internal object AudioPorts {
    private const val TAG = "tawc"
    const val RATE = 48000
    const val OUT_FRAME = 4
    const val IN_FRAME = 2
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

    // MIC, not VOICE_COMMUNICATION: Chrome cancels echo and noise itself.
    @SuppressLint("MissingPermission") // checked by micAllowed
    fun openRecord(@Suppress("UNUSED_PARAMETER") context: Context): AudioRecord? = try {
        val min = AudioRecord.getMinBufferSize(
            RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
        )
        val r = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.MIC)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build(),
            )
            .setBufferSizeInBytes(maxOf(min, RATE * IN_FRAME / 10))
            .build()
        if (r.state != AudioRecord.STATE_INITIALIZED) {
            Log.w(TAG, "audio in: AudioRecord did not initialize")
            r.release()
            null
        } else {
            r.startRecording()
            r
        }
    } catch (t: Throwable) {
        Log.w(TAG, "audio in: AudioRecord failed", t)
        null
    }

    fun close(r: AudioRecord) {
        runCatching { r.stop() }
        r.release()
    }

    fun micAllowed(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
}
