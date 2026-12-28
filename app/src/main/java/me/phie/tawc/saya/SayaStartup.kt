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
import kotlin.concurrent.thread

/** What Saya opens when it starts: its own screen (the launcher), Chrome, or Chrome on Netflix. The user picks. */
internal object SayaStartup {
    private const val KEY = "startup"
    private val CHOICES = listOf(
        "launcher" to "Saya の画面",
        "chrome" to "Chrome",
        "netflix" to "Chrome で Netflix",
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

    /** From the launcher's first start. A running Chrome keeps its window: this is only for a cold start. */
    fun maybeStart(activity: Activity) {
        val choice = current(activity)
        if (choice == "launcher" || SayaBridge.connected) return
        Log.i("saya", "startup: $choice")
        openChrome(activity.applicationContext, if (choice == "netflix") "https://www.netflix.com/" else null)
    }

    /**
     * Show Chrome, on [url] if given: a new tab in the running Chrome (brought to the front), else a
     * fresh Chrome. False when Chrome is not set up yet. Call on the main thread.
     */
    fun openChrome(context: Context, url: String?, done: (Boolean) -> Unit = {}) {
        val app = context.applicationContext
        if (SayaBridge.connected) {
            if (url != null) SayaBridge.send("tabs.create", JSONObject().put("url", url))
            // Chrome's window is a compositor task keyed tawc://activity/<id>
            app.getSystemService(ActivityManager::class.java).appTasks
                .firstOrNull { runCatching { it.taskInfo.baseIntent.data?.scheme == "tawc" }.getOrDefault(false) }
                ?.moveToFront()
            done(true)
            return
        }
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
