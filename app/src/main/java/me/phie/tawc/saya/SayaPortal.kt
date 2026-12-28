package me.phie.tawc.saya

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.net.Uri
import android.os.FileObserver
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.util.Log
import android.webkit.MimeTypeMap
import android.widget.Toast
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.notify.DBusConnection
import me.phie.tawc.notify.DBusMessage
import me.phie.tawc.notify.Variant
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors

/**
 * The XDG desktop portal's FileChooser on Chrome's session bus (saya-chrome starts dbus-daemon at
 * guest /tmp/saya-bus before Chrome). Chrome's `<input type=file>` calls OpenFile; Android's
 * picker ([SayaPickActivity]) chooses, and the files are copied into the rootfs's /tmp/saya-picked
 * (works for any document provider, folders connected or not) and handed back as file:// URIs.
 * Folders and SaveFile answer "cancelled" for now.
 */
internal object SayaPortal {
    private const val TAG = "saya"
    private const val SOCKET = "tmp/saya-bus"
    private const val PICKED = "tmp/saya-picked"
    private const val NAME = "org.freedesktop.portal.Desktop"
    private const val PATH = "/org/freedesktop/portal/desktop"
    private const val IFACE = "org.freedesktop.portal.FileChooser"
    private const val REQUEST = "org.freedesktop.portal.Request"
    private const val PROPERTIES = "org.freedesktop.DBus.Properties"
    private const val ERR_UNKNOWN = "org.freedesktop.DBus.Error.UnknownMethod"
    private const val ERR_ARGS = "org.freedesktop.DBus.Error.InvalidArgs"
    private const val CANCELLED = 1L
    private const val FAILED = 2L
    private const val KEEP_MS = 24 * 3600_000L
    private const val BIG = 50L shl 20

    private lateinit var app: Context
    @Volatile private var conn: DBusConnection? = null
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "saya-portal") }

    // held: a collected FileObserver stops watching
    private var watcher: FileObserver? = null

    fun init(context: Context) {
        app = context.applicationContext
        // Chrome asks for the portal once, when it starts: be on the bus the moment saya-chrome starts it
        val tmp = File(rootfs(), "tmp")
        watcher = object : FileObserver(tmp, CREATE) {
            override fun onEvent(event: Int, path: String?) {
                if (path == SOCKET.substringAfter('/')) connect(fresh = true)
            }
        }.apply { startWatching() }
        connect()
    }

    /** Be the portal on Chrome's bus, if it runs ([fresh]: it was just started, and may not listen yet). Async. */
    fun connect(fresh: Boolean = false) {
        if (!::app.isInitialized) return
        executor.execute {
            if (conn?.isOpen == true && !fresh) return@execute
            if (!File(rootfs(), SOCKET).exists()) return@execute
            // a socket left by a bus that is gone refuses at once; only a new one is worth waiting for
            val attempts = if (fresh) 20 else 1
            for (attempt in 1..attempts) {
                val failure = runCatching { open() }.exceptionOrNull() ?: return@execute
                if (attempt == attempts) Log.w(TAG, "portal: no session bus: ${failure.message}")
                Thread.sleep(50)
            }
        }
    }

    private fun rootfs() = InstallationStore(app).rootfsDir(SayaWelcomeActivity.INSTALL_ID)

    private fun open() {
        val s = LocalSocket(LocalSocket.SOCKET_STREAM)
        try {
            s.connect(LocalSocketAddress(File(rootfs(), SOCKET).path, LocalSocketAddress.Namespace.FILESYSTEM))
        } catch (t: Throwable) {
            runCatching { s.close() }
            throw t
        }
        // tawcroot shows the app to the guest as uid 0; other methods see the real uid
        val c = DBusConnection.open(
            s.inputStream, s.outputStream,
            { runCatching { s.shutdownInput() }; runCatching { s.close() }; Unit },
            uids = listOf(0L, android.os.Process.myUid().toLong()), name = "saya-dbus",
        )
        c.handler = { handle(c, it) }
        c.onError = { Log.w(TAG, "portal: ${it.message}") }
        // DO_NOT_QUEUE; 1 primary owner, 4 already owner
        val r = c.call(DBusConnection.BUS, DBusConnection.BUS_PATH, DBusConnection.BUS, "RequestName", "su", listOf(NAME, 4L))[0]
        if (r != 1L && r != 4L) {
            c.close()
            Log.w(TAG, "portal: another portal runs")
            return
        }
        conn?.close()
        conn = c
        Log.i(TAG, "portal: serving FileChooser")
    }

    private fun handle(c: DBusConnection, msg: DBusMessage) {
        if (msg.type != DBusMessage.METHOD_CALL) return
        try {
            when {
                msg.path == PATH && msg.iface == PROPERTIES -> properties(c, msg)
                msg.path == PATH && (msg.iface == IFACE || msg.iface == null) && msg.member == "OpenFile" -> openFile(c, msg)
                msg.path == PATH && (msg.iface == IFACE || msg.iface == null) && msg.member == "SaveFile" ->
                    request(c, msg).invoke(CANCELLED, emptyList())
                // Close of a request: Android's picker can't be taken down from here; its answer still comes
                msg.iface == REQUEST && msg.member == "Close" -> c.reply(msg)
                else -> c.error(msg, ERR_UNKNOWN, "no method ${msg.iface}.${msg.member}")
            }
        } catch (e: RuntimeException) {
            c.error(msg, ERR_ARGS, e.message ?: "invalid arguments")
        }
    }

    private fun properties(c: DBusConnection, msg: DBusMessage) {
        if (msg.body.getOrNull(0) != IFACE) return c.error(msg, "org.freedesktop.DBus.Error.UnknownInterface", "no interface ${msg.body.getOrNull(0)}")
        val all = mapOf("version" to Variant("u", 4L))
        when (msg.member) {
            "Get" -> all[msg.body.getOrNull(1)]?.let { c.reply(msg, "v", listOf(it)) }
                ?: c.error(msg, "org.freedesktop.DBus.Error.UnknownProperty", "no property ${msg.body.getOrNull(1)}")
            "GetAll" -> c.reply(msg, "a{sv}", listOf(all))
            else -> c.error(msg, ERR_UNKNOWN, "read-only")
        }
    }

    /** Answers the call with its Request object; the returned function sends the Response. */
    private fun request(c: DBusConnection, msg: DBusMessage): (Long, List<String>) -> Unit {
        val options = msg.body[2] as Map<*, *>
        val sender = msg.sender ?: throw DBusException("no sender")
        val token = (options["handle_token"] as? Variant)?.value as? String ?: "saya${System.nanoTime()}"
        val handle = "$PATH/request/${sender.removePrefix(":").replace('.', '_')}/$token"
        c.reply(msg, "o", listOf(handle))
        return { code, uris ->
            val results: Map<String, Variant> = if (uris.isEmpty()) emptyMap() else mapOf("uris" to Variant("as", uris))
            runCatching { c.signal(handle, REQUEST, "Response", "ua{sv}", listOf(code, results), destination = sender) }
                .onFailure { Log.w(TAG, "portal: response failed", it) }
        }
    }

    private fun openFile(c: DBusConnection, msg: DBusMessage) {
        val options = msg.body[2] as Map<*, *>
        val respond = request(c, msg)
        fun flag(key: String) = (options[key] as? Variant)?.value == true
        // shortcut: folders (webkitdirectory) are cancelled; upgrade with ACTION_OPEN_DOCUMENT_TREE and a tree copy
        if (flag("directory")) return respond(CANCELLED, emptyList())
        SayaPickActivity.pick(app, flag("multiple"), mimeTypes(options)) { uris ->
            if (uris.isEmpty()) return@pick respond(CANCELLED, emptyList())
            executor.execute {
                runCatching { copy(uris) }
                    .onSuccess { respond(0L, it) }
                    .onFailure {
                        Log.w(TAG, "portal: copying the picked files failed", it)
                        toast("ファイルを読めませんでした")
                        respond(FAILED, emptyList())
                    }
            }
        }
    }

    /** MIME types for Android's picker from the chosen (else every) filter; any glob it can't map means all. */
    private fun mimeTypes(options: Map<*, *>): List<String> {
        val current = (options["current_filter"] as? Variant)?.value as? List<*>
        val filters = current?.let { listOf(it) } ?: ((options["filters"] as? Variant)?.value as? List<*>).orEmpty()
        val out = LinkedHashSet<String>()
        for (f in filters) {
            for (p in (f as List<*>)[1] as List<*>) {
                val (kind, pattern) = (p as List<*>).let { it[0] as Long to it[1] as String }
                val ext = pattern.removePrefix("*.").lowercase()
                out += if (kind == 1L) pattern
                else if (pattern.startsWith("*.") && '*' !in ext) MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: return listOf("*/*")
                else return listOf("*/*")
            }
        }
        return out.toList().ifEmpty { listOf("*/*") }
    }

    private fun copy(uris: List<Uri>): List<String> {
        val base = File(rootfs(), PICKED)
        val old = System.currentTimeMillis() - KEEP_MS
        // a picked file is read when the page sends it, maybe much later: keep a day's
        base.listFiles()?.filter { it.lastModified() < old }?.forEach { it.deleteRecursively() }
        val dir = File(base, UUID.randomUUID().toString().take(8)).apply { mkdirs() }
        val cr = app.contentResolver
        val info = uris.map { uri ->
            cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) to (if (it.isNull(1)) 0L else it.getLong(1)) else null
            } ?: (null to 0L)
        }
        if (info.sumOf { it.second } > BIG) toast("ファイルを Linux 側に写しています…")
        return uris.mapIndexed { i, uri ->
            var name = info[i].first?.replace('/', '_')?.takeIf { it.isNotBlank() && it != "." && it != ".." } ?: "file"
            if (File(dir, name).exists()) name = "${i + 1}-$name"
            val dest = File(dir, name)
            (cr.openInputStream(uri) ?: throw java.io.IOException("no stream for $uri")).use { input ->
                dest.outputStream().use { input.copyTo(it) }
            }
            "file:///$PICKED/${dir.name}/${Uri.encode(name)}"
        }
    }

    private fun toast(text: String) = Handler(Looper.getMainLooper()).post { Toast.makeText(app, text, Toast.LENGTH_LONG).show() }

    private class DBusException(message: String) : RuntimeException(message)
}
