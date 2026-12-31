package me.phie.tawc.saya

import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.launcher.EntryLauncher
import me.phie.tawc.launcher.LauncherEntry
import me.phie.tawc.launcher.LaunchRegistry
import me.phie.tawc.compositor.NativeBridge
import me.phie.tawc.terminal.TerminalSessions
import kotlin.concurrent.thread

/** What Saya opens when it starts: its own screen (the launcher), Chrome, or Chrome on Netflix. The user picks. */
internal object SayaStartup {
    private const val KEY = "startup"
    private val CHOICES = listOf(
        "launcher" to "Saya の画面",
        "chrome" to "Chrome",
        "netflix" to "Chrome で Netflix",
        "terminal" to "ターミナル",
    )

    private fun prefs(context: Context) = context.getSharedPreferences("saya", Context.MODE_PRIVATE)

    private fun current(context: Context) = prefs(context).getString(KEY, "launcher")

    fun choose(context: Context) {
        val now = CHOICES.indexOfFirst { it.first == current(context) }.coerceAtLeast(0)
        AlertDialog.Builder(context)
            .setTitle("Saya を開いたときに出すもの")
            .setSingleChoiceItems(CHOICES.map { it.second }.toTypedArray(), now) { d, which ->
                prefs(context).edit().putString(KEY, CHOICES[which].first).apply()
                d.dismiss()
            }
            .setNegativeButton("閉じる", null)
            .show()
    }

    /** Saya's last screen was a window (Chrome), not its own: the icon goes back there, as Android's does to an app's last screen. */
    @Volatile var windowLast = false

    private fun windowId(task: ActivityManager.AppTask) =
        runCatching { task.taskInfo.baseIntent.data?.takeIf { it.scheme == "tawc" }?.lastPathSegment }.getOrNull()

    /** Window tasks this process opened; not the cards left from before an update, which hold nothing. */
    private fun windowTasks(context: Context, live: Boolean = true) = context.getSystemService(ActivityManager::class.java).appTasks
        .filter { t -> windowId(t)?.let { (LaunchRegistry.get(it) != null || NativeBridge.wasSpawned(it)) == live } == true }

    /** Bring Chrome's window to the front; false when there is none. */
    fun showWindow(context: Context): Boolean =
        windowTasks(context).firstOrNull()?.apply { moveToFront() } != null

    /** The icon, when Saya's last screen was a window: that window, not Saya's own screen. */
    fun resumeWindow(context: Context) = windowLast && showWindow(context)

    /** Hide Saya's own card while a window is open and no shell runs, so recents shows Saya as one card (Chrome). */
    fun hideOwnCard(activity: Activity, hide: Boolean) {
        activity.getSystemService(ActivityManager::class.java).appTasks
            .firstOrNull { runCatching { it.taskInfo.taskId == activity.taskId }.getOrDefault(false) }
            ?.setExcludeFromRecents(hide && TerminalSessions.all().isEmpty() && windowTasks(activity).isNotEmpty())
    }

    /** Remove recents cards left from before an update: tapping one would show nothing. */
    fun dropStaleCards(context: Context) {
        windowTasks(context, live = false)
            .filter { runCatching { !it.taskInfo.isRunning }.getOrDefault(false) } // not one opening right now
            .forEach { runCatching { it.finishAndRemoveTask() } }
    }

    /** From the launcher's first start. A running Chrome keeps its window: this is only for a cold start. */
    fun maybeStart(activity: Activity) {
        dropStaleCards(activity)
        if (resumeWindow(activity)) return
        val choice = current(activity)
        if (choice == "launcher") return
        Log.i("saya", "startup: $choice")
        if (choice == "terminal") return openTerminal(activity)
        if (SayaBridge.connected) return
        openChrome(activity.applicationContext, if (choice == "netflix") "https://www.netflix.com/" else null)
    }

    /** A new shell tab in the Saya Linux (the launcher's built-in terminal entry). */
    fun openTerminal(context: Context) {
        val app = context.applicationContext
        val inst = InstallationStore(app).load(SayaWelcomeActivity.INSTALL_ID) ?: return
        EntryLauncher.launch(app, inst, LauncherEntry.builtin(app, LauncherEntry.Builtin.TERM))
    }

    /**
     * Show Chrome, on [url] if given: a new tab in the running Chrome (brought to the front), else a
     * fresh Chrome. False when Chrome is not set up yet. Call on the main thread.
     */
    fun openChrome(context: Context, url: String?, done: (Boolean) -> Unit = {}) {
        val app = context.applicationContext
        SayaPower.wake()
        if (SayaBridge.connected) {
            if (url != null) SayaBridge.send("tabs.create", JSONObject().put("url", url))
            showWindow(app)
            done(true)
            return
        }
        dropStaleCards(app)
        val main = Handler(Looper.getMainLooper())
        thread(name = "saya-chrome") {
            val inst = InstallationStore(app).load(SayaWelcomeActivity.INSTALL_ID)
            // setup.sh points this entry at /opt/saya/saya-chrome; not there until Chrome is set up
            val chrome = inst?.let { LauncherEntry.find(app, it, "google-chrome") }
            main.post {
                if (inst == null || chrome == null) return@post done(false)
                // Exec runs in a shell: the URL goes in single quotes
                val entry = if (url == null) chrome else chrome.copy(exec = chrome.exec + " '" + url.replace("'", "'\\''") + "'")
                EntryLauncher.launch(app, inst, entry)
                done(true)
            }
        }
    }
}
