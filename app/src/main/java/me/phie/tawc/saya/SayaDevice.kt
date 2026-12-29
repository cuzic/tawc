package me.phie.tawc.saya

import android.app.Activity
import android.media.AudioManager
import android.provider.Settings
import org.json.JSONObject
import kotlin.math.roundToInt

/**
 * The phone's controls that extensions ask for through the bridge
 * (`callApp` in the bridge extension). Values are fractions 0..1; with no
 * `value` the current one is returned (`display.keepOn` takes and returns a boolean), and a change returns the value now in
 * effect. Main thread only.
 */
object SayaDevice {
    fun handle(op: String, args: JSONObject, activity: Activity?): Any {
        if (op == "geo.unwatch") return SayaLocation.unwatch().let { true }
        if (op == "display.keepOn") {
            return keepOn(activity ?: throw IllegalStateException("no Saya window"), args.opt("value") as? Boolean)
        }
        val value = if (args.has("value")) args.getDouble("value").coerceIn(0.0, 1.0) else null
        return when (op) {
            "display.brightness" -> brightness(activity ?: throw IllegalStateException("no Saya window"), value)
            "audio.volume" -> volume(activity ?: throw IllegalStateException("no Saya window"), value)
            "geo.get", "geo.watch", "share.send", "nfc.scan", "nfc.push", "nfc.abort" -> throw IllegalStateException("no Saya window") // with one, SayaBridge answers it
            else -> throw IllegalArgumentException("unknown op: $op")
        }
    }

    // The window's own brightness: the system setting stays, and it ends when Saya's window goes.
    private fun brightness(activity: Activity, value: Double?): Double {
        val lp = activity.window.attributes
        if (value != null) {
            // 0 turns the backlight off on some phones
            lp.screenBrightness = value.toFloat().coerceAtLeast(0.01f)
            activity.window.attributes = lp
        }
        if (lp.screenBrightness >= 0) return lp.screenBrightness.toDouble()
        // shortcut: the 0..255 setting is only roughly what the screen shows (curves differ per phone)
        return Settings.System.getInt(activity.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128) / 255.0
    }

    // FLAG_KEEP_SCREEN_ON: like brightness, it belongs to the window and ends with it.
    // The flag is (an extension asked for that window) or (Chrome inhibits the screen saver and it is the focused one).
    private val asked = java.util.WeakHashMap<Activity, Boolean>()
    @Volatile private var inhibited = false
    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    private fun keepOn(activity: Activity, value: Boolean?): Boolean {
        if (value != null) {
            asked[activity] = value
            apply(activity)
        }
        return asked[activity] == true
    }

    /** Chrome holds (or let go of) org.freedesktop.ScreenSaver's Inhibit. Any thread. */
    fun setInhibited(value: Boolean) {
        main.post {
            if (inhibited == value) return@post
            inhibited = value
            android.util.Log.i("saya", "screen saver: ${if (value) "inhibited" else "free"}")
            asked.keys.toList().forEach(::apply)
        }
    }

    /** A Saya window got focus: the inhibit moves to it. Main thread. */
    fun focused(activity: Activity) {
        asked.putIfAbsent(activity, false)
        asked.keys.toList().forEach(::apply)
    }

    private fun apply(activity: Activity) {
        val flag = android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        val on = asked[activity] == true || (inhibited && SayaBridge.window?.get() === activity)
        if (on) activity.window.addFlags(flag) else activity.window.clearFlags(flag)
    }

    // A page's navigator.share (title, text, url, files): Android's share sheet, text and url joined as Chrome on Android does.
    /** The page's navigator.share: [done] gets true when an app was chosen, false when the sheet was closed. */
    fun share(activity: android.content.Context, args: JSONObject, done: (Result<Boolean>) -> Unit) {
        val text = listOf("text", "url").mapNotNull { k -> args.optString(k).takeIf { it.isNotEmpty() } }.joinToString(" ")
        val uris = args.optJSONArray("files")?.let { sharedFiles(activity, it) }.orEmpty()
        val send = when (uris.size) {
            0 -> android.content.Intent(android.content.Intent.ACTION_SEND).setType("text/plain")
            1 -> android.content.Intent(android.content.Intent.ACTION_SEND).setType(uris[0].second)
                .putExtra(android.content.Intent.EXTRA_STREAM, uris[0].first)
            else -> android.content.Intent(android.content.Intent.ACTION_SEND_MULTIPLE).setType(commonType(uris.map { it.second }))
                .putParcelableArrayListExtra(android.content.Intent.EXTRA_STREAM, ArrayList(uris.map { it.first }))
        }
        if (text.isNotEmpty()) send.putExtra(android.content.Intent.EXTRA_TEXT, text)
        args.optString("title").takeIf { it.isNotEmpty() }?.let { send.putExtra(android.content.Intent.EXTRA_SUBJECT, it) }
        if (uris.isNotEmpty()) {
            // the chooser and the chosen app read the files through ClipData's grant
            send.clipData = android.content.ClipData.newRawUri(null, uris[0].first).apply { uris.drop(1).forEach { addItem(android.content.ClipData.Item(it.first)) } }
            send.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        SayaPickActivity.share(activity, send, args.optString("title").ifEmpty { null }) { done(Result.success(it)) }
    }

    /** The page's files ({name, type, data: base64}) written under the cache (a day's kept), as content URIs and their types. */
    private fun sharedFiles(activity: android.content.Context, files: org.json.JSONArray): List<Pair<android.net.Uri, String>> {
        val base = java.io.File(activity.cacheDir, "saya-share")
        val old = System.currentTimeMillis() - 24 * 3600_000L
        base.listFiles()?.filter { it.lastModified() < old }?.forEach { it.deleteRecursively() }
        val dir = java.io.File(base, java.util.UUID.randomUUID().toString()).apply { mkdirs() }
        return (0 until files.length()).map { i ->
            val f = files.getJSONObject(i)
            val name = f.optString("name").replace('/', '_').takeIf { it.isNotBlank() && it != "." && it != ".." } ?: "file"
            val file = java.io.File(dir, if (java.io.File(dir, name).exists()) "${i + 1}-$name" else name)
            file.writeBytes(android.util.Base64.decode(f.getString("data"), android.util.Base64.DEFAULT))
            androidx.core.content.FileProvider.getUriForFile(activity, "${activity.packageName}.files", file) to
                f.optString("type").ifEmpty { "application/octet-stream" }
        }
    }

    /** One MIME type for several files: the same type, else the same kind with *, else * / *. */
    internal fun commonType(types: List<String>): String = when {
        types.distinct().size == 1 -> types[0]
        types.map { it.substringBefore('/') }.distinct().size == 1 -> types[0].substringBefore('/') + "/*"
        else -> "*/*"
    }

    private fun volume(activity: Activity, value: Double?): Double {
        val audio = activity.getSystemService(AudioManager::class.java)
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        // No Android volume panel: the extension shows its own.
        if (value != null) audio.setStreamVolume(AudioManager.STREAM_MUSIC, (value * max).roundToInt(), 0)
        return audio.getStreamVolume(AudioManager.STREAM_MUSIC).toDouble() / max
    }
}
