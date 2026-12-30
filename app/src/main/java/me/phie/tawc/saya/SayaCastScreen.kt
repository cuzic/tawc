package me.phie.tawc.saya

import android.content.Context
import android.content.pm.ActivityInfo
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.widget.Toast
import me.phie.tawc.compositor.NativeBridge

/**
 * The Linux windows cast to a Chromecast without Chrome, in 16:9: the
 * compositor sizes them to 1280x720 (logical) on a second output and draws
 * them into an H.264 encoder, what tawc-audio plays goes into an Opus one,
 * and both go out over Cast Streaming; all of that is
 * compositor/src/cast_jni.rs. The phone shows the windows fit-scaled
 * meanwhile, and Saya turns landscape so the 16:9 picture fills it too.
 * One cast at a time.
 */
internal object SayaCastScreen {
    private const val TAG = "saya"
    private const val FPS = 30

    /** The resolutions offered, by height; 16:9. */
    val HEIGHTS = listOf(720, 1080)

    private val handler by lazy { Handler(HandlerThread("saya-cast").apply { start() }.looper) }

    /** True from [start] until the cast is over: connecting or casting. */
    @Volatile var active = false
        private set

    private val main = Handler(Looper.getMainLooper())
    /** The Activity turned landscape and its orientation before; main thread's. */
    private var turned: Pair<java.lang.ref.WeakReference<android.app.Activity>, Int>? = null

    private fun say(context: Context, text: String) = main.post { Toast.makeText(context, text, Toast.LENGTH_SHORT).show() }

    /** Cast [height]p to the receiver [name] at [host]:[port], and tell the user how it went and when it ends. */
    fun start(context: Context, name: String, host: String, port: Int, height: Int) = handler.post {
        if (active) return@post
        active = true
        val width = height * 16 / 9
        // shortcut: fixed, as tawc_cast's; upgrade with its congestion control.
        val bitRate = if (height > 720) 8_000_000 else 4_000_000
        NativeBridge.onCastEnded = { why -> handler.post { if (active) { say(context, "キャストが終わりました: $why"); stop(why) } } }
        // The native side's reasons are already in Japanese (cast_jni.rs's CastError).
        NativeBridge.nativeCastStart(host, port, width, height, FPS, bitRate)?.let {
            say(context, "キャストできませんでした: $it")
            return@post stop(it)
        }
        me.phie.tawc.audio.speakerTap = NativeBridge::nativeCastFeed
        main.post {
            val a = SayaBridge.window?.get() ?: return@post
            if (turned == null) turned = java.lang.ref.WeakReference(a) to a.requestedOrientation
            a.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
        Log.i(TAG, "cast: ${width}x$height to $host:$port")
        say(context, "「$name」に Linux の画面をキャストしています")
    }

    /** Stop casting, from the menu. */
    fun stop() = handler.post { if (active) stop("stopped") }

    private fun stop(why: String) {
        Log.i(TAG, "cast: over: $why")
        active = false
        me.phie.tawc.audio.speakerTap = null
        main.post { turned?.let { (a, was) -> a.get()?.requestedOrientation = was }; turned = null }
        // Blocks while the receiver closes its app.
        Thread { NativeBridge.nativeCastStop() }.start()
    }
}
