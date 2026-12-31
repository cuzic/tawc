package me.phie.tawc.saya

import android.content.Context
import android.content.pm.ActivityInfo
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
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
 * One cast at a time. When the receiver stops acknowledging (a weak Wi-Fi
 * for a while) it connects again, a few times.
 */
internal object SayaCastScreen {
    private const val TAG = "saya"
    private const val FPS = 30
    /** Reconnects in a row before giving up; a cast that ran a minute starts the count over. */
    private const val RETRIES = 3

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

    private class Target(val name: String, val host: String, val port: Int, val height: Int, val remote: Boolean)

    /** On the cast thread: reconnects since the count started over, and when this connection began. */
    private var retries = 0
    private var openedAt = 0L

    /** Cast [height]p to the receiver [name] at [host]:[port], [remote] or mirrored, and tell the user how it went and when it ends. */
    fun start(context: Context, name: String, host: String, port: Int, height: Int, remote: Boolean) = handler.post {
        if (active) return@post
        active = true
        retries = 0
        main.post { activity()?.castChanged() }
        open(context, Target(name, host, port, height, remote))
    }

    private fun open(context: Context, t: Target) {
        val width = t.height * 16 / 9
        // The most: tawc_cast's RateControl goes below while the receiver falls behind.
        val bitRate = if (t.height > 720) 8_000_000 else 4_000_000
        openedAt = SystemClock.elapsedRealtime()
        NativeBridge.onCastEnded = { why -> handler.post { if (active) ended(context, t, why) } }
        // The native side's reasons are already in Japanese (cast_jni.rs's CastError).
        NativeBridge.nativeCastStart(t.host, t.port, width, t.height, FPS, bitRate)?.let {
            say(context, "キャストできませんでした: $it")
            return stop(it)
        }
        me.phie.tawc.audio.speakerTap = NativeBridge::nativeCastFeed
        if (t.remote) {
            NativeBridge.nativeCastRemote(true)
            remote = true
            main.post { cover(true) }
        } else main.post {
            val a = SayaBridge.window?.get() ?: return@post
            if (turned == null) turned = java.lang.ref.WeakReference(a) to a.requestedOrientation
            a.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
        Log.i(TAG, "cast: ${width}x${t.height} to ${t.host}:${t.port}")
        if (retries == 0) say(context, if (t.remote) "「${t.name}」をリモコンで操作しています" else "「${t.name}」に Linux の画面をキャストしています")
    }

    /** The cast ended by itself: connect again when the receiver only stopped acknowledging, else tell why. */
    private fun ended(context: Context, t: Target, why: String) {
        val lasted = SystemClock.elapsedRealtime() - openedAt
        if (lasted > 60_000) retries = 0
        // tawc_cast's ACK_TIMEOUT, inside cast_jni.rs's Japanese reason. Or the
        // receiver closing, at once, a mirroring left open by an earlier cast
        // (an LG webOS TV hands it to the next launch, then stops it).
        val again = why.contains("receiver stopped acknowledging") ||
            (why.contains("the receiver closed the mirroring") && lasted < 10_000)
        if (!again || retries >= RETRIES) {
            say(context, "キャストが終わりました: $why")
            return stop(why)
        }
        retries++
        Log.i(TAG, "cast: again ($retries): $why")
        say(context, "受信機との送信が切れたので、つなぎ直します")
        // Blocks while the receiver closes its app; the next start would find this one busy.
        NativeBridge.nativeCastStop()
        if (active) open(context, t)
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
