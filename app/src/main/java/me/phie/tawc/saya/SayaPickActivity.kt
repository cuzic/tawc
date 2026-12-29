package me.phie.tawc.saya

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Shows Android's file picker (or, with a name, its "save as") for [SayaPortal] and hands back what was chosen (empty: cancelled). Invisible itself. */
class SayaPickActivity : Activity() {
    companion object {
        private const val EXTRA_ID = "id"
        private const val EXTRA_MULTIPLE = "multiple"
        private const val EXTRA_MIMES = "mimes"
        private const val EXTRA_CREATE = "create"
        private const val EXTRA_PERMS = "perms"
        private const val EXTRA_SHARE = "share"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_PRINT = "print"
        private const val EXTRA_PROJECT = "project"
        // The consent of the last screen share, until its [project] callback takes it.
        @Volatile private var projection: Intent? = null
        private val waiting = ConcurrentHashMap<Int, (List<Uri>) -> Unit>()
        private val ids = AtomicInteger()

        /** [done] runs once, on the main thread. */
        /** [create]: a name to save under (ACTION_CREATE_DOCUMENT) instead of opening. */
        fun pick(context: Context, multiple: Boolean, mimes: List<String>, create: String? = null, done: (List<Uri>) -> Unit) =
            start(context, done) { it.putExtra(EXTRA_MULTIPLE, multiple).putExtra(EXTRA_MIMES, mimes.toTypedArray()).putExtra(EXTRA_CREATE, create) }

        /** Asks Android for [perms] over Chrome's window; [done] runs once, on the main thread, whatever the answer. */
        fun permit(context: Context, perms: Array<String>, done: () -> Unit) = start(context, { done() }) { it.putExtra(EXTRA_PERMS, perms) }

        /** Shows Android's share sheet for [send]; [done] runs once, on the main thread: true when an app was chosen, false when the sheet was closed. */
        fun share(context: Context, send: Intent, title: String?, done: (Boolean) -> Unit) =
            start(context, { done(it.isNotEmpty()) }) { it.putExtra(EXTRA_SHARE, send).putExtra(EXTRA_TITLE, title) }

        /** Shows Android's print dialog for [pdf]; [done] runs once, on the main thread, when it is over. */
        fun print(context: Context, pdf: java.io.File, done: () -> Unit) = start(context, { done() }) { it.putExtra(EXTRA_PRINT, pdf.path) }

        /** Asks Android's consent to share the screen; [done] runs once, on the main thread, with what MediaProjection wants, null when refused. */
        fun project(context: Context, done: (Intent?) -> Unit) =
            start(context, { done(if (it.isEmpty()) null else projection.also { projection = null }) }) { it.putExtra(EXTRA_PROJECT, true) }

        private fun start(context: Context, done: (List<Uri>) -> Unit, extras: (Intent) -> Intent) {
            val id = ids.incrementAndGet()
            waiting[id] = done
            Handler(Looper.getMainLooper()).post {
                // From Chrome's window, so the picker opens over it in the same task
                val from: Context = SayaBridge.window?.get()?.takeUnless { it.isFinishing } ?: context
                val intent = extras(Intent(from, SayaPickActivity::class.java).putExtra(EXTRA_ID, id))
                if (from !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching { from.startActivity(intent) }.onFailure { waiting.remove(id)?.invoke(emptyList()) }
            }
        }
    }

    private var id = 0
    private var sharing: BroadcastReceiver? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        id = intent.getIntExtra(EXTRA_ID, 0)
        if (savedInstanceState != null) return // recreated: the picker's result still comes
        intent.getStringArrayExtra(EXTRA_PERMS)?.let { return requestPermissions(it, 2) }
        intent.getStringExtra(EXTRA_PRINT)?.let { return SayaPrint.print(this, java.io.File(it)) { finish() } }
        @Suppress("DEPRECATION") intent.getParcelableExtra<Intent>(EXTRA_SHARE)?.let { return share(it) }
        if (intent.getBooleanExtra(EXTRA_PROJECT, false)) {
            val consent = getSystemService(android.media.projection.MediaProjectionManager::class.java).createScreenCaptureIntent()
            return runCatching { startActivityForResult(consent, 3) }.onFailure { finish() }.let {}
        }
        val mimes = intent.getStringArrayExtra(EXTRA_MIMES).orEmpty()
        val create = intent.getStringExtra(EXTRA_CREATE)
        val pick = if (create != null) {
            Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType(mimes.singleOrNull() ?: "application/octet-stream").putExtra(Intent.EXTRA_TITLE, create)
        } else {
            Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType(mimes.singleOrNull() ?: "*/*")
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, intent.getBooleanExtra(EXTRA_MULTIPLE, false))
                .also { if (mimes.size > 1) it.putExtra(Intent.EXTRA_MIME_TYPES, mimes) }
        }
        runCatching { startActivityForResult(pick, 1) }.onFailure { finish() }
    }

    // Android tells which app was chosen through an IntentSender; the sheet closing alone (any result) means none was
    private fun share(send: Intent) {
        val action = "$packageName.SHARED.$id"
        sharing = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) { waiting.remove(id)?.invoke(listOf(Uri.EMPTY)) }
        }.also { androidx.core.content.ContextCompat.registerReceiver(this, it, IntentFilter(action), androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED) }
        val chosen = PendingIntent.getBroadcast(this, id, Intent(action).setPackage(packageName),
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        runCatching { startActivityForResult(Intent.createChooser(send, intent.getStringExtra(EXTRA_TITLE), chosen.intentSender), 1) }
            .onFailure { finish() }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        // shortcut: the chosen app's broadcast may land just after the sheet closes; a second covers it, the sheet's own actions (copy) count as closed
        if (sharing != null) return Handler(Looper.getMainLooper()).postDelayed({ finish() }, 1000).let {}
        if (requestCode == 3) {
            if (resultCode == RESULT_OK && data != null) projection = data
            waiting.remove(id)?.invoke(if (resultCode == RESULT_OK && data != null) listOf(Uri.EMPTY) else emptyList())
            return finish()
        }
        val clip = data?.clipData
        val uris = when {
            resultCode != RESULT_OK -> emptyList()
            clip != null -> (0 until clip.itemCount).map { clip.getItemAt(it).uri }
            else -> listOfNotNull(data?.data)
        }
        waiting.remove(id)?.invoke(uris)
        finish()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        waiting.remove(id)?.invoke(emptyList())
        finish()
    }

    override fun onDestroy() {
        super.onDestroy()
        sharing?.let { unregisterReceiver(it) }
        // Chrome waits for an answer: never leave it without one
        if (isFinishing) waiting.remove(id)?.invoke(emptyList())
    }
}
