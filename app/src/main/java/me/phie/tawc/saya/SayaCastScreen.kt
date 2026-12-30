package me.phie.tawc.saya

import android.content.Context
import android.content.pm.ActivityInfo
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import me.phie.tawc.compositor.NativeBridge
import java.nio.ByteBuffer

/**
 * The Linux windows cast to a Chromecast without Chrome, in 16:9: the
 * compositor sizes them to 1280x720 (logical) and draws them into
 * MediaCodec's H.264 encoder (nativeCastSurface; the phone shows them
 * fit-scaled meanwhile), what tawc-audio plays goes into an Opus one
 * ([CastAudio]), and each access unit goes to compositor/src/cast_jni.rs
 * (Cast Streaming, the `tawc_cast` crate). One cast at a time. Both streams'
 * times count from [origin] on System.nanoTime's clock, which a Surface's
 * frames use. Saya turns landscape meanwhile, so the 16:9 picture fills
 * the phone too.
 */
internal object SayaCastScreen {
    private const val TAG = "saya"
    private const val FPS = 30

    /** The resolutions offered, by height; 16:9. */
    val HEIGHTS = listOf(720, 1080)

    private val handler by lazy { Handler(HandlerThread("saya-cast-enc").apply { start() }.looper) }

    /** True from [start] until the cast is over. */
    @Volatile var active = false
        private set

    // The cast thread's.
    private var done: ((String?) -> Unit)? = null
    private var codec: MediaCodec? = null
    private var drawing = false
    private val units = AccessUnits()
    private var origin = 0L
    private var audio: CastAudio? = null

    private val main = Handler(Looper.getMainLooper())
    /** The Activity turned landscape and its orientation before; main thread's. */
    private var turned: Pair<java.lang.ref.WeakReference<android.app.Activity>, Int>? = null

    /** Cast [height]p to the receiver at [host]:[port]. [done]: once, on the cast thread: null when casting, else why not. */
    fun start(context: Context, host: String, port: Int, height: Int, done: (String?) -> Unit) = handler.post {
        if (active) return@post done("already casting")
        active = true
        this.done = done
        runCatching { begin(host, port, height * 16 / 9, height) }.onFailure {
            Log.w(TAG, "cast: no encoder", it)
            stop("no encoder")
        }
    }

    private fun begin(host: String, port: Int, width: Int, height: Int) {
        // shortcut: fixed, as tawc_cast's; upgrade with its congestion control.
        val bitRate = if (height > 720) 8_000_000 else 4_000_000
        NativeBridge.nativeCastStart(host, port, width, height, FPS, bitRate)?.let { return stop(it) }
        origin = System.nanoTime() / 1000
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
            setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
            // A key frame a second until the receiver catches up; Cast can't take B frames.
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            // A still screen makes no frames; repeat so the receiver doesn't time out.
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
        }
        val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        codec = c
        c.setCallback(object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {}
            override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {}
            override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                // Stopped later, not from inside the codec's own callback.
                handler.post { if (codec === this@SayaCastScreen.codec) stop("encoder: ${e.diagnosticInfo}") }
            }
            override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                if (codec !== this@SayaCastScreen.codec) return
                val n = codec.getOutputBuffer(index)?.let {
                    it.position(info.offset).limit(info.offset + info.size)
                    units.take(it, info.flags)
                } ?: 0
                codec.releaseOutputBuffer(index, false)
                if (n == 0) return
                val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                if (!NativeBridge.nativeCastSend(units.out, n, key, info.presentationTimeUs - origin)) {
                    handler.post { if (codec === this@SayaCastScreen.codec) stop("receiver gone") }
                    return
                }
                if (NativeBridge.nativeCastKeyRequest()) codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
            }
        }, handler)
        c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surface = c.createInputSurface()
        c.start()
        drawing = true
        if (!NativeBridge.nativeCastSurface(surface, width, height)) return stop("no compositor")
        audio = runCatching { CastAudio(origin) }.onFailure { Log.w(TAG, "cast: no Opus encoder, video only", it) }.getOrNull()
            ?.also { a -> me.phie.tawc.audio.speakerTap = a::feed }
        main.post {
            val a = SayaBridge.window?.get() ?: return@post
            if (turned == null) turned = java.lang.ref.WeakReference(a) to a.requestedOrientation
            a.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
        Log.i(TAG, "cast: ${width}x$height to $host:$port")
        done?.invoke(null)
        done = null
    }

    /** Stop casting, from the menu. */
    fun stop() = handler.post { if (active) stop("stopped") }

    private fun stop(why: String) {
        Log.i(TAG, "cast: over: $why")
        active = false
        done?.invoke(why)
        done = null
        // Before the encoder goes: the compositor stops drawing into its Surface.
        if (drawing) { drawing = false; NativeBridge.nativeCastSurface(null, 0, 0) }
        codec?.let { runCatching { it.stop() }; it.release() }
        codec = null
        me.phie.tawc.audio.speakerTap = null
        audio?.close()
        audio = null
        main.post { turned?.let { (a, was) -> a.get()?.requestedOrientation = was }; turned = null }
        // Blocks while the receiver closes its app.
        Thread { NativeBridge.nativeCastStop() }.start()
    }
}

/**
 * MediaCodec's output as Cast wants it: every key frame carries the SPS/PPS,
 * which the encoder gives only once, as its codec-config buffer.
 */
internal class AccessUnits {
    private var config = ByteArray(0)
    var out = ByteArray(0)
        private set

    /** Reads [src] to its limit; the access unit's size in [out], or 0 for a config buffer. */
    fun take(src: ByteBuffer, flags: Int): Int {
        val size = src.remaining()
        if (flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
            config = ByteArray(size).also { src.get(it) }
            return 0
        }
        val head = if (flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0) config.size else 0
        if (out.size < head + size) out = ByteArray(head + size)
        config.copyInto(out, 0, 0, head)
        src.get(out, head, size)
        return head + size
    }
}

/**
 * Opus from what the speaker plays, on its thread. shortcut: nothing is sent
 * while Linux plays nothing (tawc-audio goes quiet); upgrade with silence if
 * a receiver stalls the picture waiting for sound.
 */
private class CastAudio(private val origin: Long) {
    private val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS).apply {
        configure(MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, RATE, 2).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
        }, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        start()
    }
    private val clock = SampleClock(RATE)
    private val info = MediaCodec.BufferInfo()
    private var packet = ByteArray(0)
    private var closed = false

    @Synchronized fun feed(pcm: ByteArray, offset: Int, bytes: Int) {
        if (closed) return
        var at = offset
        val end = offset + bytes
        while (at < end) {
            val i = codec.dequeueInputBuffer(10_000)
            if (i < 0) break // shortcut: the encoder fell behind; the rest of this packet is lost.
            val buf = codec.getInputBuffer(i) ?: break
            val n = minOf(end - at, buf.capacity()) and 3.inv()
            buf.put(pcm, at, n)
            codec.queueInputBuffer(i, 0, n, clock.next(System.nanoTime() / 1000, n / 4), 0)
            at += n
        }
        while (true) {
            val i = codec.dequeueOutputBuffer(info, 0)
            if (i == MediaCodec.INFO_TRY_AGAIN_LATER) return
            if (i < 0) continue // format or buffers changed
            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0) {
                if (packet.size < info.size) packet = ByteArray(info.size)
                codec.getOutputBuffer(i)?.apply { position(info.offset) }?.get(packet, 0, info.size)
                // A failed send is the video's to notice.
                NativeBridge.nativeCastSendAudio(packet, info.size, info.presentationTimeUs - origin)
            }
            codec.releaseOutputBuffer(i, false)
        }
    }

    @Synchronized fun close() {
        closed = true
        runCatching { codec.stop() }
        codec.release()
    }

    private companion object {
        const val RATE = 48_000
    }
}

/**
 * Times for PCM that comes in packets: each follows the last without a gap,
 * so they only grow, and start over at the present after a pause.
 */
internal class SampleClock(private val rate: Int) {
    private var next = 0L

    /** The time of [frames] frames arriving at [nowUs]. */
    fun next(nowUs: Long, frames: Int): Long {
        if (nowUs - next > GAP_US) next = nowUs
        return next.also { next += frames * 1_000_000L / rate }
    }

    private companion object {
        const val GAP_US = 100_000L
    }
}
