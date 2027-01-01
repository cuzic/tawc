package me.phie.tawc.saya

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.Log
import android.view.inputmethod.EditorInfo
import me.phie.tawc.compositor.NativeBridge
import org.json.JSONObject
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Saya's end of the Chrome bridge. Chrome's bridge extension starts
 * bridge-host over Native Messaging; bridge-host connects here (the rootfs
 * sees this socket as `/usr/share/tawc/saya-bridge.sock`, passed in
 * `BRIDGE_SOCK`). Frames are a 4-byte little-endian length plus JSON:
 * commands `{id, op, args}` go out, replies `{id, ok, ...}` and events
 * `{event, ...}` come in.
 *
 * Page fullscreen is only visible here (Chrome --kiosk never asks the
 * compositor), so this drives the Activity's immersive mode, and Back
 * leaves page fullscreen before anything else.
 */
object SayaBridge {
    private const val TAG = "saya"
    const val SOCKET_NAME = "saya-bridge.sock"

    /** The compositor Activity that last had window focus (Chrome's). */
    @Volatile var activityId: String? = null
    @Volatile var pageFullscreen = false
        private set
    @Volatile private var out: OutputStream? = null

    /** Chrome's bridge-host is attached (so Chrome is running). */
    val connected: Boolean get() = out != null
    private val main = Handler(Looper.getMainLooper())
    private val pending = ConcurrentHashMap<Int, (JSONObject) -> Unit>()

    /** The active tab's URL and title, for the address bar (called on the main thread). */
    @Volatile var onActiveTab: ((url: String, title: String) -> Unit)? = null
    private val nextId = AtomicInteger()
    private val writer = Executors.newSingleThreadExecutor { r -> Thread(r, "saya-bridge-write") }

    // The bound socket owns the listening fd: if it were only a local, GC would
    // close the fd under LocalServerSocket (EBADF on accept; seen in release builds).
    private var bound: LocalSocket? = null

    fun start(shareDir: File) {
        thread(name = "saya-bridge", isDaemon = true) {
            while (true) {
                try {
                    serve(File(shareDir, SOCKET_NAME))
                } catch (e: IOException) {
                    Log.w(TAG, "bridge socket failed; listening again", e)
                    bound?.close()
                    Thread.sleep(1000)
                }
            }
        }
    }

    private fun serve(path: File) {
        path.delete()
        val bound = LocalSocket(LocalSocket.SOCKET_STREAM).also { this.bound = it }
        bound.bind(LocalSocketAddress(path.path, LocalSocketAddress.Namespace.FILESYSTEM))
        val server = LocalServerSocket(bound.fileDescriptor)
        Log.i(TAG, "bridge listening at $path")
        while (true) {
            val conn = server.accept()
            thread(name = "saya-bridge-conn", isDaemon = true) { handle(conn) }
        }
    }

    private fun handle(conn: LocalSocket) {
        val stream = conn.outputStream
        out = stream // the newest bridge-host wins; Chrome restarts it on reconnect
        SayaPortal.connect() // in case the portal missed the bus coming up
        try {
            val input = DataInputStream(conn.inputStream)
            while (true) {
                val len = Integer.reverseBytes(input.readInt())
                if (len < 0 || len > MAX_FRAME) throw IOException("bad frame length $len")
                val buf = ByteArray(len)
                input.readFully(buf)
                onMessage(JSONObject(String(buf, Charsets.UTF_8)))
            }
        } catch (e: IOException) {
            Log.i(TAG, "bridge connection closed: ${e.message}")
        } catch (e: org.json.JSONException) {
            Log.w(TAG, "bad bridge message", e)
        } finally {
            if (out === stream) {
                out = null
                setPageFullscreen(false)
                setInputHint("", "")
                main.post { SayaLocation.unwatch(); SayaNfc.stop() }
            }
            conn.close()
        }
    }

    private fun onMessage(m: JSONObject) {
        if (m.has("call")) {
            main.post { answer(m) }
            return
        }
        when (m.optString("event")) {
            "page.fullscreen" -> setPageFullscreen(m.optBoolean("value"))
            "tab.activated" -> m.optJSONObject("tab")?.let(::activeTab)
            "tab.updated" -> m.optJSONObject("tab")?.takeIf { it.optBoolean("active") }?.let(::activeTab)
            "input.hint" -> setInputHint(m.optString("mode"), m.optString("enter"))
            "" -> {
                if (!m.optBoolean("ok", true)) Log.w(TAG, "bridge op ${m.opt("id")} failed: ${m.opt("error")}")
                pending.remove(m.optInt("id"))?.let { cb -> main.post { cb(m) } }
            }
        }
    }

    private fun activeTab(tab: JSONObject) {
        val url = tab.optString("url")
        val title = tab.optString("title")
        main.post { onActiveTab?.invoke(url, title); siteIcon(url) }
    }

    private var iconHost = "" // the host whose icon the card shows or is being fetched, main thread
    /** The active tab's site icon (null: none, or not a web page); Chrome's window takes it when it gains focus too. */
    var siteIconNow: android.graphics.Bitmap? = null
        private set

    /** The recents card shows the active tab's site (Netflix's icon, not Chrome's): fetched once per change of host, from the extension's page.icon. */
    private fun siteIcon(url: String) {
        val host = android.net.Uri.parse(url).host.takeIf { SayaShortcut.isWebUrl(url) }.orEmpty()
        if (host == iconHost) return
        iconHost = host
        val show = { icon: android.graphics.Bitmap? -> siteIconNow = icon; (window?.get() as? me.phie.tawc.compositor.CompositorActivity)?.setSiteIcon(icon); Unit }
        if (host.isEmpty()) return show(null)
        val asked = send("page.icon") { reply ->
            val b64 = reply.optJSONObject("result")?.optString("icon").orEmpty().takeIf { it.isNotEmpty() && it != "null" }
            val icon = b64?.let { val b = android.util.Base64.decode(it, android.util.Base64.DEFAULT); android.graphics.BitmapFactory.decodeByteArray(b, 0, b.size) }
            if (iconHost == host) show(icon) // the tab may have moved on while the icon came
        }
        if (!asked) iconHost = "" // not connected: ask again at the next tab event
    }

    /** Page fullscreen drives the focused Activity's immersive mode (also the debug `set-page-fullscreen`). */
    fun setPageFullscreen(value: Boolean) {
        if (pageFullscreen == value) return
        pageFullscreen = value
        activityId?.let {
            // Tell the compositor first (host state, redraw), then Android (immersive).
            NativeBridge.nativeOnActivityFullscreenChanged(it, value)
            NativeBridge.setActivityFullscreen(it, value)
        }
    }

    /** The focused field's inputmode and enterkeyhint (content.js; also the
     *  debug `set-input-hint`): Chrome's Wayland text-input sends neither. */
    fun setInputHint(mode: String, enter: String) {
        activityId?.let { NativeBridge.setInputHint(it, inputHint(mode, enter)) }
    }

    /** `(inputType or 0, IME action or 0)` for an inputmode and enterkeyhint,
     *  null for neither. Not next/previous: the action key sends Enter. */
    fun inputHint(mode: String, enter: String): Pair<Int, Int>? {
        val type = when (mode) {
            "numeric" -> InputType.TYPE_CLASS_NUMBER
            "decimal" -> InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            "tel" -> InputType.TYPE_CLASS_PHONE
            "email" -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            "url" -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            else -> 0
        }
        val action = when (enter.ifEmpty { if (mode == "search") "search" else "" }) {
            "go" -> EditorInfo.IME_ACTION_GO
            "done" -> EditorInfo.IME_ACTION_DONE
            "search" -> EditorInfo.IME_ACTION_SEARCH
            "send" -> EditorInfo.IME_ACTION_SEND
            else -> 0
        }
        return if (type == 0 && action == 0) null else type to action
    }

    /** An item chosen in the extension's tab menu (`menu.run`: item, and the url and title of the tab Chrome is back on), on the main thread. */
    @Volatile var onMenu: ((args: JSONObject) -> Unit)? = null

    /** The focused Saya window, for the device controls extensions ask for. */
    @Volatile var window: java.lang.ref.WeakReference<android.app.Activity>? = null

    /** An extension's request through the bridge (`callApp`): `{call, op, args}` → `{call, ok, result | error}`. */
    private fun answer(m: JSONObject) {
        val res = JSONObject().put("call", m.getInt("call"))
        // answered later, when Android has a position or the share sheet closes
        val activity = window?.get()
        val later: ((android.content.Context, JSONObject, (Result<Any>) -> Unit) -> Unit)? = when (m.optString("op")) {
            "geo.get" -> SayaLocation::get; "geo.watch" -> SayaLocation::watch; "share.send" -> SayaDevice::share
            "nfc.scan" -> SayaNfc::scan; "nfc.push" -> SayaNfc::push; "nfc.abort" -> SayaNfc::abort; else -> null
        }
        if (later != null && activity != null) return later(activity, m.optJSONObject("args") ?: JSONObject()) { r ->
            r.fold({ res.put("ok", true).put("result", it) }, { res.put("ok", false).put("error", it.message) })
            write(res)
        }
        if (m.optString("op") == "menu.run") {
            onMenu?.invoke(m.optJSONObject("args") ?: JSONObject())
            write(res.put("ok", true).put("result", true))
            return
        }
        try {
            val result = SayaDevice.handle(m.optString("op"), m.optJSONObject("args") ?: JSONObject(), activity)
            res.put("ok", true).put("result", result)
        } catch (e: Exception) {
            res.put("ok", false).put("error", e.message ?: e.toString())
        }
        write(res)
    }

    /** Send a command. [reply] gets `{id, ok, result | error}` on the main thread. */
    fun send(op: String, args: JSONObject = JSONObject(), reply: ((JSONObject) -> Unit)? = null): Boolean {
        val id = nextId.incrementAndGet()
        if (reply != null) pending[id] = reply
        return write(JSONObject().put("id", id).put("op", op).put("args", args)).also { if (!it) pending.remove(id) }
    }

    private fun write(message: JSONObject): Boolean {
        val o = out ?: return false
        val body = message.toString().toByteArray(Charsets.UTF_8)
        writer.execute {
            try {
                synchronized(o) {
                    o.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(body.size).array())
                    o.write(body)
                    o.flush()
                }
            } catch (e: IOException) {
                Log.w(TAG, "bridge write failed", e)
            }
        }
        return true
    }

    /** Back while the page is fullscreen leaves fullscreen. Returns true when handled. */
    fun onBack(): Boolean = pageFullscreen && send("page.exitFullscreen")

    private const val MAX_FRAME = 16 shl 20
}
