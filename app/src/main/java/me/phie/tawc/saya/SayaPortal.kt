package me.phie.tawc.saya

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.net.Uri
import android.os.FileObserver
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.OpenableColumns
import android.util.Log
import android.webkit.MimeTypeMap
import android.widget.Toast
import me.phie.tawc.BuildConfig
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.notify.MediaPlayers
import me.phie.tawc.notify.NotificationServer
import me.phie.tawc.notify.ScreenSaver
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
 * SaveFile creates the document with Android's "save as", hands Chrome a path in /tmp/saya-saved,
 * and copies the file into the document each time Chrome finishes writing it there.
 * Folders answer "cancelled" for now.
 * The same connection serves Chrome's notifications ([SayaNotifications]) and its screen-saver
 * inhibit (the screen stays on while a video plays, [SayaDevice.setInhibited]) and what Chrome
 * reads about the desktop ([SayaDesktop]).
 */
internal object SayaPortal {
    private const val TAG = "saya"
    private const val SOCKET = "tmp/saya-bus"
    private const val PICKED = "tmp/saya-picked"
    private const val SAVED = "tmp/saya-saved"
    private const val NAME = "org.freedesktop.portal.Desktop"
    private const val PATH = "/org/freedesktop/portal/desktop"
    private const val IFACE = "org.freedesktop.portal.FileChooser"
    private const val REQUEST = "org.freedesktop.portal.Request"
    private const val PROPERTIES = "org.freedesktop.DBus.Properties"
    private const val CAMERA = "org.freedesktop.portal.Camera"
    private const val SCREENCAST = "org.freedesktop.portal.ScreenCast"
    private const val SESSION = "org.freedesktop.portal.Session"
    // the rootfs's PipeWire (tawc-audio.sh), where the camera nodes are
    private const val PIPEWIRE = "tmp/pipewire-0"
    private const val ERR_UNKNOWN = "org.freedesktop.DBus.Error.UnknownMethod"
    private const val ERR_ARGS = "org.freedesktop.DBus.Error.InvalidArgs"
    private const val CANCELLED = 1L
    private const val FAILED = 2L
    private const val KEEP_MS = 24 * 3600_000L
    private const val BIG = 50L shl 20

    private lateinit var app: Context
    private val secrets by lazy { SayaSecrets(app) }
    @Volatile private var conn: DBusConnection? = null
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "saya-portal") }

    // held: a collected FileObserver stops watching
    private var watcher: FileObserver? = null
    // held: a collected MulticastLock releases itself
    private var multicast: android.net.wifi.WifiManager.MulticastLock? = null
    private val saving = java.util.concurrent.ConcurrentHashMap<File, FileObserver>()

    fun init(context: Context) {
        app = context.applicationContext
        SayaNotifications.init(app)
        SayaMedia.init(app)
        SayaDesktop.init(app)
        SayaBluetooth.init(app)
        // Chrome finds Chromecasts by mDNS; many Wi-Fi chips drop multicast unless an app holds this.
        // Process-long: Chrome lives as long as this process. Released when the process dies.
        multicast = app.getSystemService(android.net.wifi.WifiManager::class.java)
            ?.createMulticastLock("saya-cast")?.apply { setReferenceCounted(false); acquire() }
        // Chrome asks for the portal once, when it starts: be on the bus the moment saya-chrome starts it
        val tmp = File(rootfs(), "tmp")
        watcher = object : FileObserver(tmp, CREATE) {
            override fun onEvent(event: Int, path: String?) {
                if (path != SOCKET.substringAfter('/')) return
                connect(fresh = true)
                SayaOpen.watch(app)
                SayaPrint.watch(app)
            }
        }.apply { startWatching() }
        SayaOpen.watch(app)
        SayaPrint.watch(app)
        // a mark from an earlier app process: Chrome must wait for this one's names
        File(rootfs(), "$SOCKET.ready").delete()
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
            // the camera's PipeWire socket goes to Chrome as a file descriptor
            attachFds = { s.setFileDescriptorsForSend(it.toTypedArray()) },
        )
        c.onError = { Log.w(TAG, "portal: ${it.message}") }
        // Chrome looks for a notification server once, at start: own the name with the portal's.
        // The server takes the connection's calls and passes it what isn't a notification.
        // Chrome asks the screen saver to wait while a video plays
        val saver = ScreenSaver(c) { SayaDevice.setInhibited(it.isNotEmpty()) }
        // what Chrome plays (MPRIS) as an Android media player
        val media = MediaPlayers(c, SayaMedia, SystemClock::elapsedRealtime)
        val notes = NotificationServer(c, SayaNotifications, BuildConfig.VERSION_NAME,
            other = { SayaBluetooth.handle(c, it) || handle(c, it) || saver.handle(it) || secrets.handle(c, it) || SayaDesktop.handle(c, it) }, clientGone = { saver.senderGone(it) }, signals = media::onSignal)
        val notifying = runCatching { notes.register() }.getOrDefault(false)
        if (!notifying) Log.w(TAG, "portal: another notification server runs")
        if (!runCatching { saver.register() }.getOrDefault(false)) Log.w(TAG, "portal: another screen saver runs")
        // the bus ends with Chrome, before any client-gone signal
        c.onClosed = { saver.close(); media.close(); SayaBluetooth.detach(c); File(rootfs(), "$SOCKET.ready").delete() }
        // before the portal's name, which saya-chrome waits for: Chrome looks for it once, at start,
        // and without it takes what it encrypted with the stored key as lost
        val sr = runCatching { c.call(DBusConnection.BUS, DBusConnection.BUS_PATH, DBusConnection.BUS, "RequestName", "su", listOf(SayaSecrets.NAME, 4L))[0] }
        if (sr.getOrNull() != 1L && sr.getOrNull() != 4L) Log.w(TAG, "portal: no secret service: ${sr.exceptionOrNull()?.message ?: sr.getOrNull()}")
        // DO_NOT_QUEUE; 1 primary owner, 4 already owner
        val r = c.call(DBusConnection.BUS, DBusConnection.BUS_PATH, DBusConnection.BUS, "RequestName", "su", listOf(NAME, 4L))[0]
        if (r != 1L && r != 4L) {
            c.close()
            Log.w(TAG, "portal: another portal runs")
            return
        }
        conn?.close()
        conn = c
        if (notifying) SayaNotifications.server = notes
        media.start()
        SayaDesktop.attach(c)
        SayaBluetooth.attach(c)
        // saya-chrome starts Chrome once this is there (its names are all owned)
        runCatching { File(rootfs(), "$SOCKET.ready").createNewFile() }
        Log.i(TAG, "portal: serving FileChooser and Notifications")
    }

    /** A portal call: answers it and is true. Anything else is false, for the notification server. */
    private fun handle(c: DBusConnection, msg: DBusMessage): Boolean {
        if (msg.type != DBusMessage.METHOD_CALL) return false
        try {
            when {
                msg.path == PATH && msg.iface == PROPERTIES -> properties(c, msg,
                    when (msg.body.getOrNull(0)) {
                        IFACE -> mapOf("version" to Variant("u", 4L))
                        CAMERA -> mapOf("version" to Variant("u", 1L), "IsCameraPresent" to Variant("b", File(rootfs(), PIPEWIRE).exists()))
                        // the screen only (1), no windows; version 4 for restore_token, which Chrome's second session brings
                        SCREENCAST -> mapOf("version" to Variant("u", 4L), "AvailableSourceTypes" to Variant("u", 1L), "AvailableCursorModes" to Variant("u", 3L))
                        else -> SayaDesktop.portalProperties(msg.body.getOrNull(0)) ?: return false
                    })
                msg.path == PATH && (msg.iface == IFACE || msg.iface == null) && msg.member == "OpenFile" -> openFile(c, msg)
                msg.path == PATH && (msg.iface == IFACE || msg.iface == null) && msg.member == "SaveFile" -> saveFile(c, msg)
                // the camera: always allowed here (a denial would hold until Chrome restarts); Chrome asks the
                // site, and Android's permission is asked for when a camera first streams
                msg.path == PATH && msg.iface == CAMERA && msg.member == "AccessCamera" -> request(c, msg, msg.body[0] as Map<*, *>)(0L, emptyList())
                msg.path == PATH && msg.iface == CAMERA && msg.member == "OpenPipeWireRemote" -> pipewire(c, msg)
                msg.path == PATH && msg.iface == SCREENCAST -> screenCast(c, msg)
                // the end of a share is when nobody watches the screen (SayaScreen)
                msg.iface == SESSION && msg.member == "Close" -> c.reply(msg)
                // Chrome registers its app id first; nothing to keep
                msg.path == PATH && msg.iface == "org.freedesktop.host.portal.Registry" && msg.member == "Register" -> c.reply(msg)
                // Close of a request: Android's picker can't be taken down from here; its answer still comes
                msg.iface == REQUEST && msg.member == "Close" -> c.reply(msg)
                else -> return false
            }
        } catch (e: RuntimeException) {
            c.error(msg, ERR_ARGS, e.message ?: "invalid arguments")
        }
        return true
    }

    private fun properties(c: DBusConnection, msg: DBusMessage, all: Map<String, Variant>) {
        when (msg.member) {
            "Get" -> all[msg.body.getOrNull(1)]?.let { c.reply(msg, "v", listOf(it)) }
                ?: c.error(msg, "org.freedesktop.DBus.Error.UnknownProperty", "no property ${msg.body.getOrNull(1)}")
            "GetAll" -> c.reply(msg, "a{sv}", listOf(all))
            else -> c.error(msg, ERR_UNKNOWN, "read-only")
        }
    }

    /** Answers the call with its Request object; the returned function sends the Response with these uris. */
    private fun request(c: DBusConnection, msg: DBusMessage, options: Map<*, *> = msg.body[2] as Map<*, *>): (Long, List<String>) -> Unit {
        val respond = requestWith(c, msg, options)
        return { code, uris -> respond(code, if (uris.isEmpty()) emptyMap() else mapOf("uris" to Variant("as", uris))) }
    }

    private fun requestWith(c: DBusConnection, msg: DBusMessage, options: Map<*, *>): (Long, Map<String, Variant>) -> Unit {
        val sender = msg.sender ?: throw DBusException("no sender")
        val token = (options["handle_token"] as? Variant)?.value as? String ?: "saya${System.nanoTime()}"
        val handle = "$PATH/request/${sender.removePrefix(":").replace('.', '_')}/$token"
        c.reply(msg, "o", listOf(handle))
        return { code, results ->
            runCatching { c.signal(handle, REQUEST, "Response", "ua{sv}", listOf(code, results), destination = sender) }
                .onFailure { Log.w(TAG, "portal: response failed", it) }
        }
    }

    /**
     * Android's screen as Chrome's "Entire Screen" ([SayaScreen]). Start asks Android's consent; the
     * second session of the same share (with a restore_token) gets the same screen without asking.
     */
    private fun screenCast(c: DBusConnection, msg: DBusMessage) {
        when (msg.member) {
            "CreateSession" -> {
                val options = msg.body[0] as Map<*, *>
                val token = (options["session_handle_token"] as? Variant)?.value as? String ?: "saya${System.nanoTime()}"
                val session = "$PATH/session/${(msg.sender ?: throw DBusException("no sender")).removePrefix(":").replace('.', '_')}/$token"
                requestWith(c, msg, options)(0L, mapOf("session_handle" to Variant("s", session)))
            }
            "SelectSources" -> requestWith(c, msg, msg.body[1] as Map<*, *>)(0L, emptyMap())
            "Start" -> {
                val respond = requestWith(c, msg, msg.body[2] as Map<*, *>)
                SayaScreen.start(app) { s ->
                    if (s == null) return@start respond(CANCELLED, emptyMap())
                    val stream = listOf(s.node.toLong(), mapOf("size" to Variant("(ii)", listOf(s.width, s.height)), "source_type" to Variant("u", 1L)))
                    respond(0L, mapOf("streams" to Variant("a(ua{sv})", listOf(stream)), "restore_token" to Variant("s", "saya-screen")))
                }
            }
            "OpenPipeWireRemote" -> pipewire(c, msg)
            else -> c.error(msg, ERR_UNKNOWN, "no ${msg.member}")
        }
    }

    /** A connection to the rootfs's PipeWire, for Chrome to find the cameras (and the shared screen) on. */
    private fun pipewire(c: DBusConnection, msg: DBusMessage) {
        val s = LocalSocket(LocalSocket.SOCKET_STREAM)
        try {
            s.connect(LocalSocketAddress(File(rootfs(), PIPEWIRE).path, LocalSocketAddress.Namespace.FILESYSTEM))
            c.reply(msg, "h", listOf(0), fds = listOf(s.fileDescriptor))
        } catch (e: java.io.IOException) {
            Log.w(TAG, "portal: no PipeWire for the camera: ${e.message}")
            c.error(msg, "org.freedesktop.portal.Error.Failed", "no PipeWire")
        } finally {
            // Chrome holds its own copy
            runCatching { s.close() }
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

    private fun saveFile(c: DBusConnection, msg: DBusMessage) {
        val options = msg.body[2] as Map<*, *>
        val respond = request(c, msg)
        val suggested = safeName((options["current_name"] as? Variant)?.value as? String) ?: "file"
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(suggested.substringAfterLast('.', "").lowercase())
        SayaPickActivity.pick(app, false, listOfNotNull(mime), create = suggested) { uris ->
            val uri = uris.firstOrNull() ?: return@pick respond(CANCELLED, emptyList())
            executor.execute {
                runCatching { saveTarget(uri, suggested) }
                    .onSuccess { respond(0L, listOf(it)) }
                    .onFailure {
                        Log.w(TAG, "portal: preparing the save failed", it)
                        respond(FAILED, emptyList())
                    }
            }
        }
    }

    /** A fresh guest path for Chrome to write; whenever a file lands there under that name, it goes into [uri]. */
    private fun saveTarget(uri: Uri, suggested: String): String {
        val base = File(rootfs(), SAVED)
        sweep(base)
        val dir = File(base, UUID.randomUUID().toString().take(8)).apply { mkdirs() }
        // the name chosen in the picker, so Chrome shows what Android saved
        val name = app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) safeName(it.getString(0)) else null
        } ?: suggested
        val file = File(dir, name)
        // Chrome writes a .crdownload and renames it (MOVED_TO), or writes the name itself (CLOSE_WRITE)
        saving[dir] = object : FileObserver(dir, CLOSE_WRITE or MOVED_TO) {
            override fun onEvent(event: Int, path: String?) {
                if (path == name) executor.execute { deliver(file, uri) }
            }
        }.apply { startWatching() }
        return "file:///$SAVED/${dir.name}/${Uri.encode(name)}"
    }

    private fun deliver(file: File, uri: Uri) {
        runCatching {
            (app.contentResolver.openOutputStream(uri, "wt") ?: throw java.io.IOException("no stream for $uri")).use { out ->
                file.inputStream().use { it.copyTo(out) }
            }
        }.onSuccess { toast("${file.name} を保存しました") }
            .onFailure {
                Log.w(TAG, "portal: saving into $uri failed", it)
                toast("${file.name} を保存できませんでした")
            }
    }

    /** Drops the day-old dirs (and their watchers) under [base]. */
    private fun sweep(base: File) {
        val old = System.currentTimeMillis() - KEEP_MS
        base.listFiles()?.filter { it.lastModified() < old }?.forEach {
            saving.remove(it)?.stopWatching()
            it.deleteRecursively()
        }
    }

    private fun safeName(name: String?) = name?.replace('/', '_')?.takeIf { it.isNotBlank() && it != "." && it != ".." }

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

    /** Files another app shared, copied where Chrome reads them; [done] gets their file:// URLs (null: failed) on the main thread. */
    fun importShared(uris: List<Uri>, done: (List<String>?) -> Unit) {
        val main = Handler(Looper.getMainLooper())
        if (!::app.isInitialized) return done(null)
        executor.execute {
            val urls = runCatching { copy(uris) }.onFailure { Log.w(TAG, "portal: copying the shared files failed", it) }.getOrNull()
            main.post { done(urls) }
        }
    }

    private fun copy(uris: List<Uri>): List<String> {
        val base = File(rootfs(), PICKED)
        // a picked file is read when the page sends it, maybe much later: keep a day's
        sweep(base)
        val dir = File(base, UUID.randomUUID().toString().take(8)).apply { mkdirs() }
        val cr = app.contentResolver
        val info = uris.map { uri ->
            cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) to (if (it.isNull(1)) 0L else it.getLong(1)) else null
            } ?: (null to 0L)
        }
        if (info.sumOf { it.second } > BIG) toast("ファイルを Linux 側に写しています…")
        return uris.mapIndexed { i, uri ->
            var name = safeName(info[i].first) ?: "file"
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
