package me.phie.tawc.saya

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import androidx.core.app.ServiceCompat

/**
 * Android's screen for Chrome's "Entire Screen" (SayaPortal's ScreenCast):
 * MediaProjection draws into an ImageReader, and the frames go to
 * tawc-audio's screen node (audiobridge/camera.h) while Chrome watches it.
 * Chrome makes two sessions for one share (the picker's preview, then the
 * share itself), so one projection serves both; Android allows one
 * display per consent. Chrome 159 doesn't close its sessions: sharing ends
 * when nobody has watched the node for [LINGER_MS].
 */
internal object SayaScreen {
    private const val TAG = "saya"
    private const val MAX_SIDE = 1280
    private const val FRAME_MS = 66L // about 15 a second
    private const val LINGER_MS = 5000L

    private val handler by lazy { Handler(HandlerThread("saya-screen").apply { start() }.looper) }

    /** A node id and its size. */
    class Stream(val node: Int, val width: Int, val height: Int)

    // The screen thread's.
    private lateinit var app: Context
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var width = 0
    private var height = 0
    private var node = 0
    private val waiting = mutableListOf<(Stream?) -> Unit>()
    private var watched = false
    private var frame = ByteArray(0)
    private var have = false
    private var sentAt = 0L
    private val packet = ByteArray(SayaCamera.HEADER + SayaCamera.PART)

    /** The screen as a stream, asking Android's consent if not shared yet. [done]: on the screen thread, null when refused. */
    fun start(context: Context, done: (Stream?) -> Unit) = handler.post {
        app = context.applicationContext
        if (projection != null || waiting.isNotEmpty()) {
            if (node != 0) done(Stream(node, width, height)) else waiting += done
            return@post
        }
        if (SayaCamera.link == null) return@post done(null)
        waiting += done
        SayaPickActivity.project(app) { data ->
            if (data == null) handler.post { fail() }
            // Android 14: the projection only once the service is in the foreground.
            else runCatching { app.startForegroundService(Intent(app, SayaScreenService::class.java).putExtra(SayaScreenService.EXTRA_DATA, data)) }
                .onFailure { Log.w(TAG, "screen: no service", it); handler.post { fail() } }
        }
    }

    /** From [SayaScreenService], once in the foreground. */
    fun projected(service: Service, data: Intent?) = handler.post {
        val p = data?.let { runCatching { service.getSystemService(MediaProjectionManager::class.java).getMediaProjection(Activity.RESULT_OK, it) }.getOrNull() }
        if (p == null || waiting.isEmpty()) {
            p?.stop()
            return@post fail()
        }
        begin(p)
    }

    private fun begin(p: MediaProjection) {
        projection = p
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION") // the newer WindowMetrics need API 30
        app.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(metrics)
        val scale = minOf(1f, MAX_SIDE.toFloat() / maxOf(metrics.widthPixels, metrics.heightPixels))
        // shortcut: the size of the moment it starts; turned later, Android fits the screen in, with bars.
        width = (metrics.widthPixels * scale).toInt() and 1.inv()
        height = (metrics.heightPixels * scale).toInt() and 1.inv()
        frame = ByteArray(width * height * 4)
        have = false
        val r = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        reader = r
        r.setOnImageAvailableListener({ it.acquireLatestImage()?.use { image ->
            val plane = image.planes[0]
            val pixels = plane.buffer
            for (row in 0 until height) {
                pixels.position(row * plane.rowStride)
                pixels.get(frame, row * width * 4, width * 4)
            }
            have = true
            if (watched && SystemClock.uptimeMillis() - sentAt >= FRAME_MS) send()
        } }, handler)
        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                handler.post { if (projection === p) stop() }
            }
        }, handler)
        display = runCatching {
            p.createVirtualDisplay("saya-screen", width, height, metrics.densityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, handler)
        }.onFailure { Log.w(TAG, "screen: no display", it) }.getOrNull()
        if (display == null || SayaCamera.link?.message(SayaCamera.SCREEN_ADD, width, height) != true) return stop()
        Log.i(TAG, "screen: sharing ${width}x$height")
    }

    fun onNode(id: Int) = handler.post {
        if (projection == null) return@post
        node = id
        val stream = Stream(id, width, height)
        waiting.toList().also { waiting.clear() }.forEach { it(stream) }
    }

    fun watched(on: Boolean) = handler.post {
        watched = on
        if (on && have) send()
        if (!on) handler.postDelayed({ if (!watched) stop() }, LINGER_MS)
    }

    fun linkGone() = handler.post { if (projection != null) stop() }

    private fun send() {
        sentAt = SystemClock.uptimeMillis()
        SayaCamera.link?.sendFrame(packet, 2, frame, frame.size)
    }

    private fun fail() {
        waiting.toList().also { waiting.clear() }.forEach { it(null) }
    }

    private fun stop() {
        val p = projection ?: return fail()
        projection = null
        display?.release()
        display = null
        reader?.close()
        reader = null
        p.stop()
        if (node != 0) SayaCamera.link?.message(SayaCamera.SCREEN_REMOVE)
        node = 0
        watched = false
        fail()
        app.stopService(Intent(app, SayaScreenService::class.java))
        Log.i(TAG, "screen: no longer shared")
    }
}

/** The foreground service Android wants while the screen is shared. */
open class SayaScreenService : Service() {
    companion object {
        const val EXTRA_DATA = "data"
        private const val ACTION_STOP = "stop"
        private const val CHANNEL = "saya-screen"
    }

    protected open val id = 0x5a5c
    protected open val title = "画面を共有しています"
    protected open fun projected(data: Intent?) = SayaScreen.projected(this, data)
    /** The notification's 「止める」, when there is one. */
    protected open val stop: (() -> Unit)? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stop?.invoke(); return START_NOT_STICKY }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "画面の共有", NotificationManager.IMPORTANCE_LOW))
        val note = Notification.Builder(this, CHANNEL)
            .setContentTitle(title)
            .setSmallIcon(me.phie.tawc.R.drawable.ic_launcher_monochrome)
            .setOngoing(true)
            .apply {
                if (stop != null) addAction(Notification.Action.Builder(null as android.graphics.drawable.Icon?, "止める", PendingIntent.getService(
                    this@SayaScreenService, 0, Intent(this@SayaScreenService, javaClass).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)).build())
            }
            .build()
        ServiceCompat.startForeground(this, id, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        @Suppress("DEPRECATION") projected(intent?.getParcelableExtra(EXTRA_DATA))
        return START_NOT_STICKY
    }
}
