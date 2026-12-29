package me.phie.tawc.saya

import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.os.CancellationSignal
import android.os.FileObserver
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintDocumentInfo
import android.print.PrintManager
import android.util.Log
import me.phie.tawc.install.InstallationStore
import java.io.File
import java.io.FileOutputStream

/**
 * Printing: Chrome runs with --kiosk-printing, so print() and Ctrl+P save a PDF without asking,
 * into savefile.default_directory, which saya-chrome points at the rootfs's /tmp/saya-print.
 * This hands each PDF that lands there to Android's print dialog, then deletes it.
 */
internal object SayaPrint {
    private const val TAG = "saya"
    private const val SPOOL = "tmp/saya-print"

    private val main = Handler(Looper.getMainLooper())
    // held: a collected FileObserver stops watching
    private var watcher: FileObserver? = null
    // the PDF whose dialog is open: one at a time, a page that prints again and again would stack them
    private var printing: File? = null

    /** Watch the spool (again: saya-chrome's start may have made a new /tmp). */
    fun watch(context: Context) {
        val app = context.applicationContext
        val dir = File(InstallationStore(app).rootfsDir(SayaWelcomeActivity.INSTALL_ID), SPOOL)
        if (!dir.isDirectory && !dir.mkdirs()) return
        // PDFs left from before are stale: printing them now would surprise
        dir.listFiles()?.forEach { it.delete() }
        watcher?.stopWatching()
        watcher = object : FileObserver(dir, CLOSE_WRITE or MOVED_TO) {
            override fun onEvent(event: Int, path: String?) {
                // Ctrl+S (save page) shares the folder: only PDFs are prints
                if (path == null || path.startsWith(".") || !path.endsWith(".pdf", ignoreCase = true)) return
                val f = File(dir, path)
                main.post {
                    if (f == printing) return@post // the same file again (closed twice, or renamed into place)
                    if (printing != null || !f.isFile) return@post f.delete().let {}
                    printing = f
                    Log.i(TAG, "print: $path (${f.length()} bytes)")
                    SayaPickActivity.print(app, f) { f.delete(); printing = null }
                }
            }
        }.apply { startWatching() }
    }

    /** Opens Android's print dialog over [activity] for [pdf]; [done] runs once the dialog is over. */
    fun print(activity: Activity, pdf: File, done: () -> Unit) {
        val name = pdf.name.removeSuffix(".pdf").ifBlank { "Saya" }
        val adapter = object : PrintDocumentAdapter() {
            override fun onLayout(old: PrintAttributes?, new: PrintAttributes, cancel: CancellationSignal, cb: LayoutResultCallback, extras: Bundle?) {
                if (cancel.isCanceled) return cb.onLayoutCancelled()
                cb.onLayoutFinished(PrintDocumentInfo.Builder(pdf.name).setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT).build(), old != new)
            }

            // the PDF is already laid out by Chrome: the whole of it goes, Android picks the pages
            override fun onWrite(pages: Array<out PageRange>, out: ParcelFileDescriptor, cancel: CancellationSignal, cb: WriteResultCallback) {
                runCatching { pdf.inputStream().use { i -> FileOutputStream(out.fileDescriptor).use { i.copyTo(it) } } }
                    .onSuccess { cb.onWriteFinished(arrayOf(PageRange.ALL_PAGES)) }
                    .onFailure { Log.w(TAG, "print: write", it); cb.onWriteFailed(it.message) }
            }

            override fun onFinish() = done()
        }
        runCatching { (activity.getSystemService(Context.PRINT_SERVICE) as PrintManager).print(name, adapter, null) }
            .onFailure { Log.w(TAG, "print", it); done() }
    }
}
