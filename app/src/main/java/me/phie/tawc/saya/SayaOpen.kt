package me.phie.tawc.saya

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.FileObserver
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.util.Log
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.core.content.FileProvider
import me.phie.tawc.install.InstallationStore
import java.io.File

/**
 * Saya's xdg-open (and xdg-email): what Linux programs hand to "the desktop" opens on Android.
 * Chrome calls it for links it can't open itself (tel:, mailto:, intent:, geo: …), for "Show in
 * folder" and for opening a downloaded file. The script (/opt/saya/xdg-open) drops one file per
 * request into the rootfs's /tmp/saya-open; this picks it up: a URL, or an absolute guest path.
 */
internal object SayaOpen {
    private const val TAG = "saya"
    private const val SPOOL = "tmp/saya-open"
    private const val STORAGE = "/storage/emulated/0"

    private lateinit var app: Context
    private val main = Handler(Looper.getMainLooper())
    // held: a collected FileObserver stops watching
    private var watcher: FileObserver? = null

    /** Watch the spool (again: saya-chrome's start may have made a new /tmp). */
    fun watch(context: Context) {
        app = context.applicationContext
        val dir = File(InstallationStore(app).rootfsDir(SayaWelcomeActivity.INSTALL_ID), SPOOL)
        if (!dir.isDirectory && !dir.mkdirs()) return
        // requests left from before are stale: opening them now would surprise
        dir.listFiles()?.forEach { it.delete() }
        watcher?.stopWatching()
        watcher = object : FileObserver(dir, MOVED_TO) {
            override fun onEvent(event: Int, path: String?) {
                if (path == null || path.startsWith(".")) return
                val f = File(dir, path)
                val target = runCatching { f.readText() }.getOrNull()
                f.delete()
                if (!target.isNullOrBlank()) main.post { open(target.trim()) }
            }
        }.apply { startWatching() }
    }

    private fun open(target: String) {
        Log.i(TAG, "open: ${target.take(200)}")
        when {
            target.startsWith("/") -> openPath(target)
            target.startsWith("file:", ignoreCase = true) -> Uri.parse(target).path?.let(::openPath)
            target.startsWith("http://", ignoreCase = true) || target.startsWith("https://", ignoreCase = true) ->
                SayaStartup.openChrome(app, target)
            else -> openUri(target)
        }
    }

    /** tel:, mailto:, intent: and the like, as a browser would: browsable activities only, never this app's. */
    private fun openUri(target: String) {
        val scheme = target.substringBefore(':')
        val intent = runCatching {
            if (scheme.equals("intent", ignoreCase = true)) Intent.parseUri(target, Intent.URI_INTENT_SCHEME)
            else Intent(Intent.ACTION_VIEW, Uri.parse(target))
        }.getOrElse { return toast("開けないリンクです") }
        intent.component = null
        intent.selector = null
        intent.addCategory(Intent.CATEGORY_BROWSABLE)
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        intent.removeFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        if (intent.`package` == app.packageName) return toast("開けないリンクです")
        try {
            app.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            // intent: links may name a web page for when no app takes them
            val fallback = intent.getStringExtra("browser_fallback_url")
            if (fallback != null && (fallback.startsWith("https://") || fallback.startsWith("http://"))) SayaStartup.openChrome(app, fallback)
            else toast("$scheme: を開けるアプリがありません")
        } catch (e: SecurityException) {
            toast("$scheme: を開けませんでした")
        }
    }

    /** The page at [url] in the app that owns its links (YouTube, Maps…), never a browser: Chrome-on-Android's "Open in app". */
    fun openInApp(context: Context, url: String) {
        if (!url.startsWith("https://") && !url.startsWith("http://")) return toast(context, "このページはアプリで開けません")
        val view = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val intent = if (Build.VERSION.SDK_INT >= 30) {
            view.addFlags(Intent.FLAG_ACTIVITY_REQUIRE_NON_BROWSER)
        } else {
            // Android 10 has no such flag: leave out whatever also takes any web page (browsers, this app)
            val pm = context.packageManager
            val browsers = pm.queryIntentActivities(Intent(Intent.ACTION_VIEW, Uri.parse("https://example.invalid/")), 0)
                .map { android.content.ComponentName(it.activityInfo.packageName, it.activityInfo.name) }
            val apps = pm.queryIntentActivities(view, 0).filter { r -> browsers.none { it.packageName == r.activityInfo.packageName } }
            if (apps.isEmpty()) return toast(context, "このページを開けるアプリはありません")
            Intent.createChooser(view, null).putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, browsers.toTypedArray()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            context.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            toast(context, "このページを開けるアプリはありません")
        }
    }

    private fun toast(context: Context, text: String) = Toast.makeText(context, text, Toast.LENGTH_LONG).show()

    /** A guest path: a folder in Android's shared storage opens in the Files app; a file, in an app for its type. */
    private fun openPath(guest: String) {
        val file = File(hostPath(guest) ?: return toast("$guest は開けません"))
        if (file.isDirectory) {
            val rel = file.path.removePrefix(STORAGE).trim('/')
            if (file.path != STORAGE && !file.path.startsWith("$STORAGE/")) {
                return toast("Linux の中のフォルダは開けません（「Android のフォルダ…」でつなぐと開けます）")
            }
            val uri = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:$rel")
            start(Intent(Intent.ACTION_VIEW).setDataAndType(uri, DocumentsContract.Document.MIME_TYPE_DIR), "ファイルアプリ")
            return
        }
        if (!file.isFile) return toast("$guest が見つかりません")
        val uri = runCatching { FileProvider.getUriForFile(app, "${app.packageName}.files", file) }
            .getOrElse { Log.w(TAG, "open: no uri for $file", it); return toast("$guest を開けませんでした") }
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase()) ?: "*/*"
        start(Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), file.name)
    }

    private fun start(intent: Intent, what: String) = try {
        app.startActivity(Intent.createChooser(intent, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (e: ActivityNotFoundException) {
        toast("$what を開けるアプリがありません")
    }

    /**
     * Where a guest path is on Android: through the longest matching folder bind, else inside the
     * rootfs. Null if it resolves (.., links) outside both: the app's own files are not to be handed out.
     */
    private fun hostPath(guest: String): String? {
        val store = InstallationStore(app)
        val binds = store.load(SayaWelcomeActivity.INSTALL_ID)?.externalBinds.orEmpty()
        val rootfs = store.rootfsDir(SayaWelcomeActivity.INSTALL_ID)
        val bind = binds.filter { guest == it.guestPath || guest.startsWith(it.guestPath.trimEnd('/') + "/") }
            .maxByOrNull { it.guestPath.length }
        val host = bind?.let { it.hostPath.trimEnd('/') + guest.removePrefix(it.guestPath.trimEnd('/')) }
            ?: File(rootfs, guest).path
        // /sdcard is the same storage
        fun canon(p: String) = File(p).canonicalPath.replaceFirst(Regex("^/sdcard(?=/|$)"), STORAGE)
        val path = canon(host)
        val roots = binds.map { canon(it.hostPath) } + rootfs.canonicalPath
        return path.takeIf { p -> roots.any { p == it || p.startsWith("$it/") } }
    }

    private fun toast(text: String) = Toast.makeText(app, text, Toast.LENGTH_LONG).show()
}
