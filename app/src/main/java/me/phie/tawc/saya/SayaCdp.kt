package me.phie.tawc.saya

import android.content.Context
import android.util.Log
import me.phie.tawc.install.InstallationStore
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * The app's DevTools Protocol client for Chrome (Cast and the like). saya-chrome starts Chrome with
 * `--remote-debugging-pipe` on two FIFOs in the rootfs's /tmp: Chrome reads [IN] and writes [OUT],
 * one JSON message per NUL. Opening [OUT] blocks until a Chrome holds it, and reads end (EOF) when
 * that Chrome exits, so the thread just opens it again for the next one.
 *
 * Replies and events are delivered on the reader thread. Sessions (Target.attachToTarget with
 * flatten) die with the Chrome: [onConnected] runs for each new one.
 */
class SayaCdp(private val tmp: File) {
    private val pending = ConcurrentHashMap<Int, (JSONObject) -> Unit>()
    private val listeners = CopyOnWriteArrayList<(method: String, params: JSONObject, session: String?) -> Unit>()
    private val connected = CopyOnWriteArrayList<() -> Unit>()
    private val nextId = AtomicInteger()
    @Volatile private var out: OutputStream? = null

    val isConnected: Boolean get() = out != null

    fun onEvent(l: (method: String, params: JSONObject, session: String?) -> Unit) { listeners += l }
    fun onConnected(l: () -> Unit) { connected += l }

    /**
     * Sends [method]; [reply] gets the whole reply (`result` or `error`). When Chrome is not there, or
     * goes before answering, [reply] gets `{"error": {"message": "disconnected"}}`.
     */
    fun send(method: String, params: JSONObject = JSONObject(), session: String? = null, reply: (JSONObject) -> Unit = {}) {
        val id = nextId.incrementAndGet()
        val msg = JSONObject().put("id", id).put("method", method).put("params", params)
        if (session != null) msg.put("sessionId", session)
        pending[id] = reply
        val o = out
        try {
            if (o == null) throw IOException("no Chrome")
            synchronized(o) { o.write(msg.toString().toByteArray()); o.write(0); o.flush() }
        } catch (e: IOException) {
            pending.remove(id)?.invoke(DISCONNECTED)
        }
    }

    fun start() = thread(name = "saya-cdp", isDaemon = true) {
        while (true) {
            try {
                FileInputStream(File(tmp, OUT)).use { i ->
                    FileOutputStream(File(tmp, IN)).use { o ->
                        Log.i(TAG, "cdp: Chrome connected")
                        out = o
                        connected.forEach { runCatching(it).onFailure { e -> Log.w(TAG, "cdp: onConnected", e) } }
                        read(i)
                    }
                }
            } catch (e: IOException) {
                // not made yet (Chrome never started), or the Chrome went while we wrote
            } finally {
                out = null
                pending.keys.toList().forEach { pending.remove(it)?.invoke(DISCONNECTED) }
            }
            Thread.sleep(1000)
        }
    }

    private fun read(i: InputStream) {
        val inp = i.buffered()
        val frame = ByteArrayOutputStream()
        while (true) {
            val b = inp.read()
            if (b < 0) return
            if (b != 0) { frame.write(b); continue }
            val m = try { JSONObject(frame.toString("UTF-8")) } catch (e: JSONException) {
                Log.w(TAG, "cdp: bad frame", e); null
            }
            frame.reset()
            if (m == null) continue
            // a throwing handler must not end the connection
            runCatching {
                if (m.has("id")) pending.remove(m.getInt("id"))?.invoke(m)
                else {
                    val method = m.optString("method")
                    val params = m.optJSONObject("params") ?: JSONObject()
                    val session = m.optString("sessionId").ifEmpty { null }
                    listeners.forEach { it(method, params, session) }
                }
            }.onFailure { Log.w(TAG, "cdp: handler", it) }
        }
    }

    companion object {
        private const val TAG = "saya"

        /** The one for Saya's Chrome. Its users add their handlers, then [start] it. */
        lateinit var chrome: SayaCdp
            private set

        fun init(app: Context) {
            chrome = SayaCdp(File(InstallationStore(app).rootfsDir(SayaWelcomeActivity.INSTALL_ID), "tmp"))
        }

        const val IN = "saya-cdp.in"
        const val OUT = "saya-cdp.out"
        private val DISCONNECTED get() = JSONObject().put("error", JSONObject().put("message", "disconnected"))
    }
}
