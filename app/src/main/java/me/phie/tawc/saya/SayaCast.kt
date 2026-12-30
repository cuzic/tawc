package me.phie.tawc.saya

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.ArrayAdapter
import me.phie.tawc.R
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

/**
 * Casting through Chrome's own Cast (Media Router), driven over [SayaCdp]: kiosk Chrome shows no Cast
 * dialog, so the app lists the receivers. A site's Cast button: saya_cast.js wraps
 * PresentationRequest.start() in every page and frame and asks over a CDP binding; the app shows the
 * receivers (Cast.sinksUpdated), sets the one chosen (Cast.setSinkToUse, so Chrome skips its dialog)
 * and calls start() again in that frame with a user gesture. Runtime.enable is never sent: sites
 * look for it to spot automation; so the binding is installed again on each navigation.
 */
object SayaCast {
    private val main = Handler(Looper.getMainLooper())
    private val binding = "s" + Random.nextLong().toULong().toString(36)
    private val back = "s" + Random.nextLong().toULong().toString(36)
    private lateinit var hook: String

    /** Session -> the session it was attached on ("" for a tab). Cast is only on a tab's session. */
    private val parent = ConcurrentHashMap<String, String>()
    /** Receivers (Cast.sinksUpdated) per tab session, as they come. */
    private val sinks = ConcurrentHashMap<String, List<String>>()
    /** Tabs where a cast was started: Cast.disable would end it. */
    private val started = ConcurrentHashMap.newKeySet<String>()
    /** The open list's refresh: post it on the main thread when its receivers change. */
    @Volatile var onSinks: (() -> Unit)? = null; private set
    /** The tab session being mirrored and its receiver's name, or null. */
    @Volatile var mirroring: Pair<String, String>? = null; private set

    private val cdp get() = SayaCdp.chrome

    fun init(app: Context) {
        hook = app.resources.openRawResource(R.raw.saya_cast).bufferedReader().readText()
            .replace("SAYA_B", binding).replace("SAYA_R", back)
        cdp.onConnected {
            parent.clear(); sinks.clear(); started.clear(); mirroring = null
            // waitForDebuggerOnStart: a new tab waits until saya_cast.js is set for its first page
            cdp.send("Target.setAutoAttach", autoAttach("page"))
        }
        cdp.onEvent(::event)
    }

    private fun autoAttach(type: String) = JSONObject().put("autoAttach", true).put("waitForDebuggerOnStart", true)
        .put("flatten", true).put("filter", JSONArray().put(JSONObject().put("type", type)))

    private fun event(method: String, p: JSONObject, session: String?) {
        when (method) {
            "Target.attachedToTarget" -> {
                val s = p.getString("sessionId")
                parent[s] = session ?: ""
                // the binding must be there before saya_cast.js runs on the open page
                cdp.send("Runtime.addBinding", JSONObject().put("name", binding), s) {
                    cdp.send("Page.enable", session = s)
                    cdp.send("Page.addScriptToEvaluateOnNewDocument", JSONObject().put("source", hook).put("runImmediately", true), s)
                    // a cross-site frame has its own process and session
                    cdp.send("Target.setAutoAttach", autoAttach("iframe"), s)
                    cdp.send("Runtime.runIfWaitingForDebugger", session = s)
                }
            }
            "Target.detachedFromTarget" -> p.optString("sessionId").let {
                parent.remove(it); sinks.remove(it); started.remove(it)
                if (mirroring?.first == it) mirroring = null
            }
            // a new document has none of the bindings (without Runtime.enable); saya_cast.js takes it when it comes
            "Page.frameNavigated" -> if (session != null) cdp.send("Runtime.addBinding", JSONObject().put("name", binding), session)
            "Cast.sinksUpdated" -> if (session != null) {
                val a = p.optJSONArray("sinks") ?: JSONArray()
                sinks[session] = (0 until a.length()).map { a.getJSONObject(it).getString("name") }
                onSinks?.let { main.post(it) }
            }
            "Runtime.bindingCalled" -> if (p.optString("name") == binding && session != null) {
                runCatching { start(session, p.getInt("executionContextId"), JSONObject(p.getString("payload"))) }
            }
        }
    }

    private fun tabOf(session: String): String? {
        var s = session
        while (true) { val up = parent[s] ?: return null; if (up.isEmpty()) return s; s = up }
    }

    /** start() was called in a frame of [session]: choose a receiver, then let it go on there. */
    private fun start(session: String, context: Int, req: JSONObject) {
        val tab = tabOf(session) ?: return
        val urls = req.getJSONArray("urls")
        fun resume(ok: Boolean) = cdp.send("Runtime.evaluate", JSONObject()
            .put("expression", "window['$back'](${req.getInt("id")}, $ok)")
            .put("contextId", context).put("userGesture", true), session)
        // Chrome starts on the chosen receiver at once, assuming it already knows the receiver can play the
        // page's first URL: if it does not, Chrome dereferences null and the browser crashes (cast_handler.cc).
        // So Chrome looks the URL up from now on, and the list waits a moment for the answers
        cdp.send("Cast.enable", JSONObject().put("presentationUrl", urls.getString(0)), tab)
        main.post {
            choose("キャスト先", { sinks[tab].orEmpty() }) { name ->
                if (name == null) {
                    if (tab !in started) cdp.send("Cast.disable", session = tab)
                    resume(false)
                } else {
                    started += tab
                    cdp.send("Cast.setSinkToUse", JSONObject().put("sinkName", name), tab) { resume(true) }
                }
            }
        }
    }

    /**
     * Mirrors the tab on screen (the page whose document is visible: the extension's tab ids do not map to
     * CDP targets) to a receiver chosen from the list. [said] gets a message for the user, on the main thread.
     */
    fun mirrorShownTab(said: (String) -> Unit) {
        val tabs = parent.filterValues { it.isEmpty() }.keys
        if (tabs.isEmpty()) return said("Chrome とつながっていません")
        var found = false // replies all come on the reader thread
        var left = tabs.size
        for (s in tabs) cdp.send("Runtime.evaluate", JSONObject().put("expression", "document.visibilityState"), s) { r ->
            left--
            val visible = r.optJSONObject("result")?.optJSONObject("result")?.optString("value") == "visible"
            if (!found && visible) { found = true; mirror(s, said) }
            else if (!found && left == 0) main.post { said("表示中のタブが見つかりません") }
        }
    }

    private fun mirror(tab: String, said: (String) -> Unit) {
        // as for a site's Cast, a receiver that cannot mirror the tab would crash Chrome (cast_handler.cc); assumed none such: not checked on audio-only ones
        cdp.send("Cast.enable", session = tab)
        main.post {
            choose("このタブのキャスト先", { sinks[tab].orEmpty() }) { name ->
                if (name == null) { if (tab !in started) cdp.send("Cast.disable", session = tab); return@choose }
                cdp.send("Cast.startTabMirroring", JSONObject().put("sinkName", name), tab) { r ->
                    val err = r.optJSONObject("error")?.optString("message")
                    if (err == null) { started += tab; mirroring = tab to name }
                    main.post { said(if (err == null) "「$name」にキャストしています" else "キャストできませんでした: $err") }
                }
            }
        }
    }

    // shortcut: a cast ended on the receiver's side still shows as mirroring until stopped here; watch Cast.sinksUpdated's session if that confuses
    fun stopMirroring() {
        val (tab, name) = mirroring ?: return
        mirroring = null
        cdp.send("Cast.stopCasting", JSONObject().put("sinkName", name), tab)
    }

    /**
     * The list of receivers in [current] (Chrome's for a tab once Cast.enable is sent), kept up to date while it
     * is open: [current] is read again when [onSinks] runs. Nothing is listed for [settle] ms.
     * [done] runs once on the main thread: a receiver's name, or null when closed.
     */
    fun choose(title: String, current: () -> List<String>, settle: Long = 1500, done: (String?) -> Unit) {
        val activity: Activity = SayaBridge.window?.get()?.takeUnless { it.isFinishing } ?: return done(null)
        val opened = SystemClock.elapsedRealtime()
        val names = mutableListOf<String>()
        val adapter = ArrayAdapter(activity, android.R.layout.simple_list_item_1, names)
        var answered = false
        fun answer(n: String?) { if (!answered) { answered = true; onSinks = null; done(n) } }
        val dialog = AlertDialog.Builder(activity)
            .setTitle("受信機を探しています…")
            .setAdapter(adapter) { _, which -> answer(names[which]) }
            .setNegativeButton("やめる", null)
            .setOnDismissListener { answer(null) }
            .show()
        fun refresh() {
            if (answered) return
            // shortcut: a fixed wait for Chrome's answers on the URL; a slow receiver can still be listed too early
            val now = if (SystemClock.elapsedRealtime() - opened < settle) emptyList() else current()
            if (now != names) { names.clear(); names += now; adapter.notifyDataSetChanged() }
            dialog.setTitle(if (names.isEmpty() && SystemClock.elapsedRealtime() - opened > 5000) "受信機が見つかりません" else if (names.isEmpty()) "受信機を探しています…" else title)
        }
        onSinks = ::refresh
        main.postDelayed({ refresh() }, 1600)
        main.postDelayed({ refresh() }, 5100)
    }
}
