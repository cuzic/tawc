package me.phie.tawc.saya

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.core.app.NotificationCompat
import me.phie.tawc.notify.LinuxNotification
import me.phie.tawc.notify.NotificationServer

/**
 * Chrome's notifications (org.freedesktop.Notifications on its session bus, served by [SayaPortal]'s
 * connection) as Android ones. A tap hands Chrome the action (Chrome shows the page) and brings
 * Chrome's window to the front; a swipe tells Chrome it was closed.
 */
internal object SayaNotifications : NotificationServer.Sink {
    private const val TAG = "saya"
    private const val CHANNEL = "saya_chrome"
    private const val NOTE_TAG = "saya-chrome"
    private const val EXTRA_ID = "id"
    private const val EXTRA_ACTION = "action"

    private lateinit var app: Context
    @Volatile var server: NotificationServer? = null
        set(value) {
            // a new bus is a new Chrome: the old one's notifications lead nowhere
            if (value !== field) cancelAll()
            field = value
        }

    fun init(context: Context) {
        app = context.applicationContext
        cancelAll()
    }

    override fun show(n: LinuxNotification) {
        val nm = app.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Chrome の通知", NotificationManager.IMPORTANCE_HIGH))
        }
        val b = NotificationCompat.Builder(app, CHANNEL)
            .setSmallIcon(me.phie.tawc.R.drawable.ic_launcher_monochrome)
            // its own group: bundled with the session notification, a tap would open Saya's launcher
            .setGroup(NOTE_TAG)
            .setContentTitle(n.summary.ifEmpty { n.appName })
            .setShowWhen(true)
            .setAutoCancel(true)
            .setOnlyAlertOnce(n.replaced)
            .setSilent(n.silent || n.urgency == 0)
            .setContentIntent(tap(n.id, NotificationServer.DEFAULT_ACTION, 0))
            .setDeleteIntent(dismiss(n.id))
        if (n.body.isNotEmpty()) b.setContentText(n.body).setStyle(NotificationCompat.BigTextStyle().bigText(n.body))
        n.image?.let { img ->
            img.toArgb()?.let { b.setLargeIcon(Bitmap.createBitmap(it, img.width, img.height, Bitmap.Config.ARGB_8888)) }
        }
        // Android shows three buttons at most
        n.buttons.take(3).forEachIndexed { i, (key, label) -> b.addAction(0, label, tap(n.id, key, i + 1)) }
        runCatching { nm.notify(NOTE_TAG, n.id.toInt(), b.build()) }.onFailure { Log.w(TAG, "notifications: posting failed", it) }
    }

    override fun withdraw(id: Long) = cancel(id)

    private fun cancel(id: Long) {
        app.getSystemService(NotificationManager::class.java)?.cancel(NOTE_TAG, id.toInt())
    }

    private fun cancelAll() {
        if (!::app.isInitialized) return
        val nm = app.getSystemService(NotificationManager::class.java) ?: return
        runCatching { nm.activeNotifications }.getOrNull()?.filter { it.tag == NOTE_TAG }?.forEach { nm.cancel(NOTE_TAG, it.id) }
    }

    // a distinct data URI per (id, button), else Android reuses one PendingIntent for all
    private fun uri(id: Long, index: Int) = Uri.parse("saya-notification://$id/$index")

    private fun tap(id: Long, action: String, index: Int) = PendingIntent.getActivity(
        app, 0,
        Intent(app, TapActivity::class.java).setData(uri(id, index)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(EXTRA_ID, id).putExtra(EXTRA_ACTION, action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun dismiss(id: Long) = PendingIntent.getBroadcast(
        app, 0,
        Intent(app, DismissReceiver::class.java).setData(uri(id, -1)).putExtra(EXTRA_ID, id),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** Invisible: Android lets only an activity started from the notification bring a task to the front. */
    class TapActivity : Activity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)
            val id = intent.getLongExtra(EXTRA_ID, 0)
            val action = intent.getStringExtra(EXTRA_ACTION) ?: NotificationServer.DEFAULT_ACTION
            cancel(id)
            // D-Bus calls block: off the main thread
            Thread { runCatching { server?.invoke(id, action, null) } }.start()
            SayaStartup.openChrome(this, null)
            finish()
        }
    }

    class DismissReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val id = intent.getLongExtra(EXTRA_ID, 0)
            val pending = goAsync()
            Thread {
                try { server?.dismissed(id) } finally { pending.finish() }
            }.start()
        }
    }
}
