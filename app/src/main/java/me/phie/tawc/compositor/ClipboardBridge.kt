package me.phie.tawc.compositor

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.FileProvider
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Process-local bridge between Android's real ClipboardManager and the
 * native Wayland selection state: text, HTML (with its text) and images
 * (PNG on the Wayland side, a content:// URI on Android's).
 *
 * The Android→Wayland direction is announce-only: change/focus/startup
 * syncs read just the [android.content.ClipDescription] (which never
 * triggers Android's "pasted from clipboard" toast) and tell native a
 * text clip exists. The real `getPrimaryClip()` read happens in
 * [getForPaste], only when a client actually pastes — so the toast
 * fires exactly once per paste.
 *
 * Since Android 10, clip-changed listeners only fire while this app holds
 * input focus, so copies made in other apps are invisible until the user
 * returns. [syncOnWindowFocusGained] re-announces the clipboard when a
 * compositor window regains focus to pick those up.
 */
object ClipboardBridge {
    private const val TAG = "tawc"
    private const val MAX_TEXT_BYTES = 1024 * 1024
    private const val MAX_IMAGE_BYTES = 32 * 1024 * 1024

    /** What a clip holds, as told to native (bits, as in clipboard.rs). */
    const val KIND_TEXT = 1
    const val KIND_HTML = 2
    const val KIND_PNG = 4

    /** Clip label [setTextFromCompositor] writes. Announces carrying it
     *  are echoes of our own Wayland→Android mirror, which native must
     *  not bounce back over a live client-owned selection. */
    private const val OWN_CLIP_LABEL = "tawc"

    /** Clipboard reads can still be denied (null) for a short window
     *  after `onWindowFocusChanged(true)`; retry briefly before giving up. */
    private const val FOCUS_SYNC_ATTEMPTS = 3
    private const val FOCUS_SYNC_RETRY_MS = 250L

    private val handler = Handler(Looper.getMainLooper())

    /** Volatile: [getForPaste] runs on a native clipboard-fetch
     *  thread; everything else stays on the main thread. */
    @Volatile
    private var clipboard: ClipboardManager? = null

    @Volatile
    private var appContext: Context? = null

    /** One-entry `(timestamp, mime) → bytes` cache for [getForPaste]:
     *  repeat pastes of an unchanged clip skip `getPrimaryClip()`, and
     *  with it the per-read paste toast some OEM builds show. Disabled
     *  when the clip carries no timestamp (0). */
    @Volatile
    private var pasteCache: Triple<Long, String, ByteArray>? = null

    private var focusSyncAttemptsLeft = 0

    private val listener = ClipboardManager.OnPrimaryClipChangedListener {
        announceClip()
    }

    private val focusSyncRunnable = object : Runnable {
        override fun run() {
            focusSyncAttemptsLeft--
            if (!announceClip() && focusSyncAttemptsLeft > 0) {
                handler.postDelayed(this, FOCUS_SYNC_RETRY_MS)
            }
        }
    }

    fun attach(context: Context) {
        val ctx = context.applicationContext
        clipboard?.removePrimaryClipChangedListener(listener)
        appContext = ctx
        clipboard = ctx.getSystemService(ClipboardManager::class.java)
        clipboard?.addPrimaryClipChangedListener(listener)
    }

    fun detach() {
        clipboard?.removePrimaryClipChangedListener(listener)
        handler.removeCallbacks(focusSyncRunnable)
        clipboard = null
        appContext = null
        pasteCache = null
        focusSyncAttemptsLeft = 0
    }

    fun setTextFromCompositor(text: String, html: String? = null) {
        val cm = clipboard ?: return
        if (text.toByteArray(Charsets.UTF_8).size > MAX_TEXT_BYTES) {
            Log.w(TAG, "ClipboardBridge: refusing to write compositor text over ${MAX_TEXT_BYTES}B")
            return
        }
        cm.setPrimaryClip(
            if (html != null) ClipData.newHtmlText(OWN_CLIP_LABEL, text, html)
            else ClipData.newPlainText(OWN_CLIP_LABEL, text)
        )
    }

    /** A client copied an image: keep it in the cache and put its
     *  FileProvider URI in the clip (readers get a grant from Android).
     *  Only the newest copy is kept. */
    fun setPngFromCompositor(png: ByteArray) {
        val cm = clipboard ?: return
        val ctx = appContext ?: return
        if (png.size > MAX_IMAGE_BYTES) return
        val dir = File(ctx.cacheDir, "clipboard").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        // A new name each time: a reader holding the old URI must not see new bytes.
        val file = File(dir, "copy-${System.currentTimeMillis()}.png")
        try {
            file.writeBytes(png)
            val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", file)
            cm.setPrimaryClip(ClipData.newUri(ctx.contentResolver, OWN_CLIP_LABEL, uri))
        } catch (e: Exception) {
            Log.w(TAG, "ClipboardBridge: could not put the image in the clipboard", e)
        }
    }

    /** Debug-only write; production copies go through [setTextFromCompositor].
     *  [asHtml] mimics Firefox/Gecko web-content copies: an HTML clip whose
     *  description has no text/plain MIME but whose item carries the text.
     *  The label is deliberately not [OWN_CLIP_LABEL] so dev clips announce
     *  like a foreign app's. */
    fun setTextFromDevAction(text: String, asHtml: Boolean = false) {
        val cm = clipboard ?: return
        if (text.toByteArray(Charsets.UTF_8).size > MAX_TEXT_BYTES) {
            Log.w(TAG, "ClipboardBridge: refusing to write dev text over ${MAX_TEXT_BYTES}B")
            return
        }
        val clip = if (asHtml) {
            ClipData.newHtmlText("tawc-dev", text, "<span>$text</span>")
        } else {
            ClipData.newPlainText("tawc-dev", text)
        }
        cm.setPrimaryClip(clip)
    }

    /** Debug-only full read; production pastes go through [getTextForPaste]. */
    fun getTextForDevAction(): String {
        return currentText() ?: ""
    }

    /** Announce whatever clip the service starts up with. */
    fun announceCurrentClip() {
        announceClip()
    }

    /** Re-announce the clipboard now that the app regained window focus,
     *  catching copies made in other apps while we were backgrounded. */
    fun syncOnWindowFocusGained() {
        if (clipboard == null) return
        handler.removeCallbacks(focusSyncRunnable)
        focusSyncAttemptsLeft = FOCUS_SYNC_ATTEMPTS
        focusSyncRunnable.run()
    }

    /** The real clipboard read backing a paste in progress, as bytes of
     *  [mime] (text/plain and text/html in UTF-8, or image/png). Called via
     *  reverse JNI from a native clipboard-fetch thread; ClipboardManager
     *  is a binder proxy, safe to use off the main thread. */
    fun getForPaste(mime: String): ByteArray? {
        val cm = clipboard ?: return null
        val ts = cm.primaryClipDescription?.timestamp ?: 0L
        if (ts != 0L) {
            pasteCache?.let { (cachedTs, cachedMime, bytes) ->
                if (cachedTs == ts && cachedMime == mime) return bytes
            }
        }
        val bytes = when (mime) {
            ClipDescription.MIMETYPE_TEXT_HTML -> currentHtml()?.toByteArray(Charsets.UTF_8)
            "image/png" -> currentPng()
            else -> currentText()?.toByteArray(Charsets.UTF_8)
        } ?: return null
        if (ts != 0L) pasteCache = Triple(ts, mime, bytes)
        return bytes
    }

    /** Describe the current clip to native without reading its content.
     *  Returns false when the description read was denied (no focus yet)
     *  so the focus-gain retry loop keeps going.
     *
     *  The HTML MIME covers Firefox/Gecko web-content copies, whose clips
     *  advertise text/html only. Deliberately not a text/`*` wildcard:
     *  URI and Intent clips advertise text/uri-list / text/vnd.android.intent
     *  yet carry no item text, and announcing them would replace a live
     *  client selection with an unpasteable one. Clips whose text lives
     *  solely in an item with no text MIME in the description are not
     *  caught — acceptable, rare. */
    private fun announceClip(): Boolean {
        val desc = clipboard?.primaryClipDescription ?: return false
        val kinds = clipKinds { desc.hasMimeType(it) }
        if (kinds == 0) return true
        val ownWrite = desc.label?.toString() == OWN_CLIP_LABEL
        NativeBridge.nativeOnAndroidClipAvailable(desc.timestamp, ownWrite, kinds)
        return true
    }

    /** No ClipDescription MIME gate: Firefox/Gecko copies of web content are
     *  HTML clips that advertise only text/html yet carry the plain text in
     *  the item. Non-text clips (images, URIs) have a null item text. */
    private fun currentText(): String? {
        val clip = clipboard?.primaryClip ?: return null
        if (clip.itemCount <= 0) return null
        val text = clip.getItemAt(0).text ?: return null
        // UTF-8 is never shorter than UTF-16 code units, so the cheap
        // length check bounds the encode the byte check needs.
        if (text.length > MAX_TEXT_BYTES) return null
        val str = text.toString()
        if (str.toByteArray(Charsets.UTF_8).size > MAX_TEXT_BYTES) return null
        return str
    }

    /** [KIND_TEXT] etc. for a clip whose description answers [has]. Any
     *  image becomes PNG for Wayland clients. */
    internal fun clipKinds(has: (String) -> Boolean): Int {
        var kinds = 0
        if (has(ClipDescription.MIMETYPE_TEXT_PLAIN)) kinds = kinds or KIND_TEXT
        if (has(ClipDescription.MIMETYPE_TEXT_HTML)) kinds = kinds or KIND_HTML
        if (has("image/*")) kinds = kinds or KIND_PNG
        return kinds
    }

    private fun currentHtml(): String? {
        val clip = clipboard?.primaryClip ?: return null
        if (clip.itemCount <= 0) return null
        val html = clip.getItemAt(0).htmlText ?: return null
        return html.takeIf { it.length <= MAX_TEXT_BYTES }
    }

    /** The clip's image as PNG: PNG bytes as they are, other formats
     *  decoded and re-encoded. */
    private fun currentPng(): ByteArray? {
        val ctx = appContext ?: return null
        val clip = clipboard?.primaryClip ?: return null
        if (clip.itemCount <= 0) return null
        val uri = clip.getItemAt(0).uri ?: return null
        val cr = ctx.contentResolver
        if (cr.getType(uri) == "image/png") {
            return cr.openInputStream(uri)?.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > MAX_IMAGE_BYTES) return null
                }
                out.toByteArray()
            }
        }
        val bitmap = cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) } ?: return null
        val out = ByteArrayOutputStream()
        bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
        bitmap.recycle()
        return out.toByteArray().takeIf { it.size <= MAX_IMAGE_BYTES }
    }
}
