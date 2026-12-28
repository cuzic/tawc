package me.phie.tawc.saya

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Shows Android's file picker for [SayaPortal] and hands back what was chosen (empty: cancelled). Invisible itself. */
class SayaPickActivity : Activity() {
    companion object {
        private const val EXTRA_ID = "id"
        private const val EXTRA_MULTIPLE = "multiple"
        private const val EXTRA_MIMES = "mimes"
        private val waiting = ConcurrentHashMap<Int, (List<Uri>) -> Unit>()
        private val ids = AtomicInteger()

        /** [done] runs once, on the main thread. */
        fun pick(context: Context, multiple: Boolean, mimes: List<String>, done: (List<Uri>) -> Unit) {
            val id = ids.incrementAndGet()
            waiting[id] = done
            Handler(Looper.getMainLooper()).post {
                // From Chrome's window, so the picker opens over it in the same task
                val from: Context = SayaBridge.window?.get()?.takeUnless { it.isFinishing } ?: context
                val intent = Intent(from, SayaPickActivity::class.java)
                    .putExtra(EXTRA_ID, id).putExtra(EXTRA_MULTIPLE, multiple).putExtra(EXTRA_MIMES, mimes.toTypedArray())
                if (from !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching { from.startActivity(intent) }.onFailure { waiting.remove(id)?.invoke(emptyList()) }
            }
        }
    }

    private var id = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        id = intent.getIntExtra(EXTRA_ID, 0)
        if (savedInstanceState != null) return // recreated: the picker's result still comes
        val mimes = intent.getStringArrayExtra(EXTRA_MIMES).orEmpty()
        val pick = Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType(mimes.singleOrNull() ?: "*/*")
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, intent.getBooleanExtra(EXTRA_MULTIPLE, false))
        if (mimes.size > 1) pick.putExtra(Intent.EXTRA_MIME_TYPES, mimes)
        runCatching { startActivityForResult(pick, 1) }.onFailure { finish() }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        val clip = data?.clipData
        val uris = when {
            resultCode != RESULT_OK -> emptyList()
            clip != null -> (0 until clip.itemCount).map { clip.getItemAt(it).uri }
            else -> listOfNotNull(data?.data)
        }
        waiting.remove(id)?.invoke(uris)
        finish()
    }

    override fun onDestroy() {
        super.onDestroy()
        // Chrome waits for an answer: never leave it without one
        if (isFinishing) waiting.remove(id)?.invoke(emptyList())
    }
}
