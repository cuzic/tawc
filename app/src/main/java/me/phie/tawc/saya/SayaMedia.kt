package me.phie.tawc.saya

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import me.phie.tawc.R
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.notify.LinuxPlayer
import me.phie.tawc.notify.MediaPlayers
import java.io.File

/**
 * What Chrome plays (MPRIS on its session bus, read by [MediaPlayers] over [SayaPortal]'s
 * connection) as an Android media player: a session and a media notification with the title,
 * artwork and controls, which also reach the lock screen and headset buttons. The sound itself
 * comes through the audio bridge; this is only the controls.
 */
internal object SayaMedia : MediaPlayers.Sink {
    private const val TAG = "saya"
    private const val CHANNEL = "saya_media"
    private const val NOTE_TAG = "saya-media"
    private const val EXTRA_OWNER = "owner"
    private const val EXTRA_ACTION = "action"
    private const val ART_PX = 512

    private class Shown(val session: MediaSession, val from: MediaPlayers, @Volatile var player: LinuxPlayer) {
        var art: Bitmap? = null
        var posted: LinuxPlayer? = null
    }

    private lateinit var app: Context
    private val main = Handler(Looper.getMainLooper())
    /** By the player's unique bus name. */
    private val shown = HashMap<String, Shown>()

    fun init(context: Context) {
        app = context.applicationContext
        // left by an earlier process: nothing answers their buttons
        val nm = app.getSystemService(NotificationManager::class.java) ?: return
        runCatching { nm.activeNotifications }.getOrNull()?.filter { it.tag?.startsWith(NOTE_TAG) == true }
            ?.forEach { nm.cancel(it.tag, it.id) }
    }

    private fun tag(owner: String) = "$NOTE_TAG:$owner"

    override fun show(player: LinuxPlayer, from: MediaPlayers) {
        val s = synchronized(shown) {
            shown.getOrPut(player.owner) { Shown(MediaSession(app, "saya"), from, player).also { open(it, player.owner) } }
        }
        val before = s.posted
        s.player = player
        s.session.setPlaybackState(stateOf(player))
        // only the position is new
        if (before != null && before.copy(positionMs = 0, positionAtMs = 0) == player.copy(positionMs = 0, positionAtMs = 0)) return
        if (before == null || before.art != player.art || s.art == null) s.art = artOf(player.art)
        s.posted = player
        val title = player.title.ifEmpty { player.identity }
        s.session.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, player.artist)
                .putString(MediaMetadata.METADATA_KEY_ALBUM, player.album)
                // no length: a live stream
                .putLong(MediaMetadata.METADATA_KEY_DURATION, if (player.lengthMs > 0) player.lengthMs else -1)
                .apply { s.art?.let { putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, it) } }
                .build(),
        )
        post(s, title)
    }

    override fun gone(owner: String) {
        val s = synchronized(shown) { shown.remove(owner) } ?: return
        app.getSystemService(NotificationManager::class.java)?.cancel(tag(owner), 0)
        s.session.release()
    }

    private fun open(s: Shown, owner: String) {
        s.session.setCallback(object : MediaSession.Callback() {
            override fun onPlay() { SayaPower.wake(); s.from.play(owner) }
            override fun onPause() { SayaPower.wake(); s.from.pause(owner) }
            override fun onStop() { SayaPower.wake(); s.from.stop(owner) }
            override fun onSkipToNext() { SayaPower.wake(); s.from.next(owner) }
            override fun onSkipToPrevious() { SayaPower.wake(); s.from.previous(owner) }
            override fun onSeekTo(pos: Long) { SayaPower.wake(); s.from.seekTo(owner, pos) }
            override fun onCustomAction(action: String, extras: Bundle?) { SayaPower.wake(); jump(action)?.let { s.from.seekBy(owner, it) } }
        }, main)
        s.session.setSessionActivity(tapIntent(owner))
        s.session.isActive = true
    }

    private fun stateOf(p: LinuxPlayer): PlaybackState {
        var actions = PlaybackState.ACTION_STOP
        if (p.canPlay) actions = actions or PlaybackState.ACTION_PLAY
        if (p.canPause) actions = actions or PlaybackState.ACTION_PAUSE
        if (p.canPlay || p.canPause) actions = actions or PlaybackState.ACTION_PLAY_PAUSE
        if (p.canNext) actions = actions or PlaybackState.ACTION_SKIP_TO_NEXT
        if (p.canPrevious) actions = actions or PlaybackState.ACTION_SKIP_TO_PREVIOUS
        if (p.canSeek) actions = actions or PlaybackState.ACTION_SEEK_TO
        val state = if (p.playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
        return PlaybackState.Builder()
            .setActions(actions)
            // Android 13 and newer put these in the slots of a missing previous / next (Netflix has neither)
            .apply { if (p.canSeek) for ((action, icon, label) in JUMPS) addCustomAction(action, label, icon) }
            .setState(state, p.positionMs, if (p.playing) p.rate.toFloat() else 0f, p.positionAtMs)
            .build()
    }

    /** Chrome writes the artwork to a file in the guest's /tmp. */
    private fun artOf(uri: String): Bitmap? {
        val path = uri.takeIf { it.startsWith("file:///") }?.let { Uri.parse(it).path } ?: return null
        val rootfs = InstallationStore(app).rootfsDir(SayaWelcomeActivity.INSTALL_ID)
        val file = File(rootfs, path).takeIf { it.canonicalPath.startsWith(rootfs.canonicalPath + "/") } ?: return null
        val b = runCatching { BitmapFactory.decodeFile(file.path) }.getOrNull() ?: return null
        val scale = ART_PX.toFloat() / maxOf(b.width, b.height)
        return if (scale >= 1f) b else Bitmap.createScaledBitmap(b, (b.width * scale).toInt(), (b.height * scale).toInt(), true)
    }

    private fun post(s: Shown, title: String) {
        val nm = app.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Chrome のメディア", NotificationManager.IMPORTANCE_LOW))
        }
        val p = s.player
        val b = Notification.Builder(app, CHANNEL)
            // its own group, like SayaNotifications: else the session notification's summary takes the tap
            .setGroup(NOTE_TAG)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(title)
            .setContentText(p.artist)
            .setLargeIcon(s.art)
            .setShowWhen(false)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(p.playing)
            .setContentIntent(tapIntent(p.owner))
            .setDeleteIntent(buttonIntent(p.owner, DISMISS))
        // Android 13 and newer take the buttons from the session; older ones from here
        val buttons = listOfNotNull(
            if (p.canPrevious) button(p.owner, PREVIOUS, R.drawable.ic_media_skip_previous, "前へ")
            else if (p.canSeek) button(p.owner, BACK, JUMPS[0].second, JUMPS[0].third) else null,
            when {
                p.playing && p.canPause -> button(p.owner, PAUSE, R.drawable.ic_media_pause, "一時停止")
                !p.playing && p.canPlay -> button(p.owner, PLAY, R.drawable.ic_media_play, "再生")
                else -> null
            },
            if (p.canNext) button(p.owner, NEXT, R.drawable.ic_media_skip_next, "次へ")
            else if (p.canSeek) button(p.owner, FORWARD, JUMPS[1].second, JUMPS[1].third) else null,
        )
        buttons.forEach(b::addAction)
        b.style = Notification.MediaStyle().setMediaSession(s.session.sessionToken)
            .setShowActionsInCompactView(*buttons.indices.toList().toIntArray())
        try {
            synchronized(shown) { if (shown[p.owner] === s) nm.notify(tag(p.owner), 0, b.build()) }
        } catch (e: RuntimeException) {
            Log.w(TAG, "media: posting failed", e)
        }
    }

    private const val PLAY = "play"
    private const val PAUSE = "pause"
    private const val NEXT = "next"
    private const val PREVIOUS = "previous"
    private const val DISMISS = "dismiss"
    private const val BACK = "back10"
    private const val FORWARD = "forward10"
    /** The custom actions: 10 seconds back and forward, as video players' buttons. */
    private val JUMPS = listOf(Triple(BACK, android.R.drawable.ic_media_rew, "10 秒戻る"), Triple(FORWARD, android.R.drawable.ic_media_ff, "10 秒進む"))
    private fun jump(action: String?) = when (action) { BACK -> -10_000L; FORWARD -> 10_000L; else -> null }

    private fun button(owner: String, action: String, icon: Int, label: String) =
        Notification.Action.Builder(Icon.createWithResource(app, icon), label, buttonIntent(owner, action)).build()

    // a distinct data URI per (player, action), else Android reuses one PendingIntent for all
    private fun uri(owner: String, action: String) = Uri.Builder().scheme("saya-media").authority("player")
        .appendPath(owner).appendPath(action).build()

    private fun buttonIntent(owner: String, action: String) = PendingIntent.getBroadcast(
        app, 0,
        Intent(app, ButtonReceiver::class.java).setData(uri(owner, action))
            .putExtra(EXTRA_OWNER, owner).putExtra(EXTRA_ACTION, action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun tapIntent(owner: String) = PendingIntent.getActivity(
        app, 0,
        Intent(app, TapActivity::class.java).setData(uri(owner, "open"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra(EXTRA_OWNER, owner),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun shownFor(intent: Intent) = synchronized(shown) { shown[intent.getStringExtra(EXTRA_OWNER)] }

    class ButtonReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val s = shownFor(intent) ?: return
            SayaPower.wake()
            val owner = s.player.owner
            when (intent.getStringExtra(EXTRA_ACTION)) {
                PLAY -> s.from.play(owner)
                PAUSE -> s.from.pause(owner)
                NEXT -> s.from.next(owner)
                PREVIOUS -> s.from.previous(owner)
                DISMISS -> s.from.dismiss(owner)
                else -> jump(intent.getStringExtra(EXTRA_ACTION))?.let { s.from.seekBy(owner, it) }
            }
        }
    }

    /** Invisible: Chrome's window to the front, and Chrome selects the playing tab. */
    class TapActivity : Activity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)
            shownFor(intent)?.let { it.from.raise(it.player.owner) }
            SayaStartup.openChrome(this, null)
            finish()
        }
    }
}
