package me.phie.tawc.saya

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.util.Log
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
        val app = activity.applicationContext
        thread(name = "saya-startup") {
            val inst = InstallationStore(app).load(SayaWelcomeActivity.INSTALL_ID) ?: return@thread
            // setup.sh points this entry at /opt/saya/saya-chrome; not there until Chrome is set up
            val chrome = LauncherEntry.find(app, inst, "google-chrome") ?: return@thread
            val entry = if (choice == "netflix") chrome.copy(exec = chrome.exec + " https://www.netflix.com/") else chrome
            activity.runOnUiThread {
                Log.i("saya", "startup: $choice")
                EntryLauncher.launch(app, inst, entry)
            }
        }
    }
}
