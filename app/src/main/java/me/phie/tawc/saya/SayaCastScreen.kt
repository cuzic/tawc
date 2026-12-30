package me.phie.tawc.saya

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import me.phie.tawc.compositor.NativeBridge
import java.nio.ByteBuffer

/**
 * Android's screen (Saya's, so the Linux desktop) cast to a Chromecast
 * without Chrome: MediaProjection draws into MediaCodec's H.264 encoder,
 * and each access unit goes to compositor/src/cast_jni.rs (Cast Streaming,
 * the `tawc_cast` crate). Video only; one cast at a time.
 */
internal object SayaCastScreen {
    private const val TAG = "saya"
    private const val MAX_SIDE = 1280
    private const val FPS = 30
    // shortcut: fixed, as tawc_cast's; upgrade with its congestion control.
    private const val BIT_RATE = 4_000_000

    private val handler by lazy { Handler(HandlerThread("saya-cast-enc").apply { start() }.looper) }

    /** True from [start] until the cast is over. */
    @Volatile var active = false
        private set

    // The cast thread's.
    private lateinit var app: Context
    private var host = ""
    private var port = 0
    private var done: ((String?) -> Unit)? = null
    private var projection: MediaProjection? = null
    private var codec: MediaCodec? = null
    private var display: VirtualDisplay? = null
    private val units = AccessUnits()
    private var origin = -1L

    /** Cast the screen to the receiver at [host]:[port] after Android's consent. [done]: once, on the cast thread: null when casting, else why not. */
    fun start(context: Context, host: String, port: Int, done: (String?) -> Unit) = handler.post {
        if (active) return@post done("already casting")
        active = true
        app = context.applicationContext
        this.host = host
        this.port = port
        this.done = done
        SayaPickActivity.project(app) { data ->
            if (data == null) handler.post { stop("refused") }
            else runCatching { app.startForegroundService(Intent(app, SayaCastService::class.java).putExtra(SayaScreenService.EXTRA_DATA, data)) }
                .onFailure { Log.w(TAG, "cast: no service", it); handler.post { stop("no service") } }
        }
    }

    /** From [SayaCastService], once in the foreground. */
    fun projected(service: SayaScreenService, data: Intent?) = handler.post {
        val p = data?.let { runCatching { service.getSystemService(MediaProjectionManager::class.java).getMediaProjection(Activity.RESULT_OK, it) }.getOrNull() }
        if (p == null || !active || projection != null) {
            p?.stop()
            if (projection == null) stop("no projection")
            return@post
        }
        projection = p
        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                handler.post { if (projection === p) stop("projection stopped") }
            }
        }, handler)
        runCatching { begin(p) }.onFailure {
            Log.w(TAG, "cast: no encoder", it)
            stop("no encoder")
        }
    }

    private fun begin(p: MediaProjection) {
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION") // the newer WindowMetrics need API 30
        app.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(metrics)
        val scale = minOf(1f, MAX_SIDE.toFloat() / maxOf(metrics.widthPixels, metrics.heightPixels))
        // Encoders want multiples of 16. shortcut: the size of the moment it starts, as SayaScreen.
        val width = (metrics.widthPixels * scale).toInt() and 15.inv()
        val height = (metrics.heightPixels * scale).toInt() and 15.inv()
        NativeBridge.nativeCastStart(host, port, width, height, FPS, BIT_RATE)?.let { return stop(it) }
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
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
                if (origin < 0) origin = info.presentationTimeUs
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
        display = p.createVirtualDisplay("saya-cast", width, height, metrics.densityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, handler)
        Log.i(TAG, "cast: ${width}x$height to $host:$port")
        done?.invoke(null)
        done = null
    }

    /** Stop casting, from the menu or the notification. */
    fun stop() = handler.post { if (active) stop("stopped") }

    private fun stop(why: String) {
        Log.i(TAG, "cast: over: $why")
        active = false
        done?.invoke(why)
        done = null
        display?.release()
        display = null
        codec?.let { runCatching { it.stop() }; it.release() }
        codec = null
        origin = -1L
        projection?.let { projection = null; it.stop() }
        if (::app.isInitialized) app.stopService(Intent(app, SayaCastService::class.java))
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

/** The foreground service while casting. */
class SayaCastService : SayaScreenService() {
    override val id = 0x5a5d
    override val title = "画面をキャストしています"
    override fun projected(data: Intent?) = SayaCastScreen.projected(this, data)
}
