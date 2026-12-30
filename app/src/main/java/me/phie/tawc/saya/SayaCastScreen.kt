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
 * them into an H.264 encoder, what tawc-audio plays goes into an AAC one,
 * and both go out over Cast Streaming; all of that is
 * compositor/src/cast_jni.rs. The phone shows the windows fit-scaled
 * meanwhile, and Saya turns landscape so the 16:9 picture fills it too; or,
 * in remote-control mode, the TV is the screen with its own cursor and the
 * phone a dark touchpad.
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

    /** Remote-control mode: the TV is the screen and the phone a touchpad
     *  (CompositorActivity's remoteTouch); otherwise the phone mirrors. */
    @Volatile var remote = false
        private set

    private val main = Handler(Looper.getMainLooper())
    /** The Activity turned landscape and its orientation before; main thread's. */
    private var turned: Pair<java.lang.ref.WeakReference<android.app.Activity>, Int>? = null

    private fun say(context: Context, text: String) = main.post { Toast.makeText(context, text, Toast.LENGTH_SHORT).show() }

    /** Cast [height]p to the receiver [name] at [host]:[port], [remote] or mirrored, and tell the user how it went and when it ends. */
    fun start(context: Context, name: String, host: String, port: Int, height: Int, remote: Boolean) = handler.post {
        if (active) return@post
        active = true
        main.post { activity()?.castChanged() }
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
        if (remote) {
            NativeBridge.nativeCastRemote(true)
            this.remote = true
            main.post { cover(true) }
        } else main.post {
            val a = SayaBridge.window?.get() ?: return@post
            if (turned == null) turned = java.lang.ref.WeakReference(a) to a.requestedOrientation
            a.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
        Log.i(TAG, "cast: ${width}x$height to $host:$port")
        say(context, if (remote) "「$name」をリモコンで操作しています" else "「$name」に Linux の画面をキャストしています")
    }

    /** Stop casting, from the menu. */
    fun stop() = handler.post { if (active) stop("stopped") }

    private fun activity() = SayaBridge.window?.get() as? me.phie.tawc.compositor.CompositorActivity
    private fun cover(on: Boolean) = activity()?.showRemoteCover(on)

    private fun stop(why: String) {
        Log.i(TAG, "cast: over: $why")
        active = false
        remote = false
        me.phie.tawc.audio.speakerTap = null
        main.post { cover(false); turned?.let { (a, was) -> a.get()?.requestedOrientation = was }; turned = null; activity()?.castChanged() }
        // Blocks while the receiver closes its app.
        Thread { NativeBridge.nativeCastStop() }.start()
    }
}
