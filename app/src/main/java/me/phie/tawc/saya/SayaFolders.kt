package me.phie.tawc.saya

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import me.phie.tawc.install.AllFilesAccess
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.ManageBindsActivity

/**
 * Android's shared folders in the Saya Linux, through tawc's external binds: Download as
 * ~/Downloads (Chrome saves there), Documents, Pictures, Music, Movies as ~/Videos, DCIM, and all
 * of shared storage as /home/android. Binds apply to processes started after the change.
 */
internal object SayaFolders {
    fun show(context: Context) {
        if (!AllFilesAccess.declared(context)) return
        val inst = InstallationStore(context).load(SayaWelcomeActivity.INSTALL_ID) ?: return
        val on = inst.externalBinds.isNotEmpty()
        AlertDialog.Builder(context)
            .setTitle("Android のフォルダ")
            .setMessage(
                (if (on) "つないであります。" else "つないでいません。") +
                    "\n\nつなぐと、Android の Download が Linux の ~/Downloads に、Documents・Pictures・Music なども同じ名前のフォルダになります。" +
                    "Chrome で落としたファイルが Android の Download に入り、Android のファイルを Chrome で選べます。" +
                    "\n\n変えたあとは Chrome を開き直すと効きます。",
            )
            .setPositiveButton(if (on) "つなぎ直す" else "つなぐ") { _, _ -> connect(context) }
            .setNeutralButton("細かく設定…") { _, _ ->
                context.startActivity(
                    Intent(context, ManageBindsActivity::class.java)
                        .putExtra(ManageBindsActivity.EXTRA_INSTALL_ID, SayaWelcomeActivity.INSTALL_ID),
                )
            }
            .setNegativeButton("閉じる", null)
            .show()
    }

    private fun connect(context: Context) {
        if (!AllFilesAccess.granted()) {
            AlertDialog.Builder(context)
                .setMessage("Android の設定で、Saya に「すべてのファイルへのアクセス」を許可してください。許可したら、もう一度「Android のフォルダ…」からつなぎます。")
                .setPositiveButton("設定を開く") { _, _ -> AllFilesAccess.openSettings(context) }
                .setNegativeButton("やめる", null)
                .show()
            return
        }
        // the Android root (/android) is browse-only clutter here: shared storage is what files move through
        // a bind whose Android folder is missing stops every Linux process from starting (fail closed)
        val wanted = AllFilesAccess.commonDirBinds()
            .filter { it.guestPath != "/android" && !AllFilesAccess.hostDirVerifiablyMissing(it.hostPath) }
        InstallationStore(context).update(SayaWelcomeActivity.INSTALL_ID) { cur ->
            cur.copy(externalBinds = cur.externalBinds + wanted.filter { w -> cur.externalBinds.none { it.guestPath == w.guestPath } })
        }
        AlertDialog.Builder(context)
            .setMessage("つなぎました。Chrome を開き直すと効きます。")
            .setPositiveButton("開き直す") { _, _ -> restartChrome(context) }
            .setNegativeButton("あとで", null)
            .show()
    }

    /** Quit Chrome through the bridge, then start it again once the bridge is gone (Chrome has exited). */
    private fun restartChrome(context: Context) {
        val app = context.applicationContext
        SayaBridge.send("browser.quit")
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        var waited = 0
        main.post(object : Runnable {
            override fun run() {
                if (SayaBridge.connected && waited < 15_000) { waited += 250; main.postDelayed(this, 250); return }
                SayaStartup.openChrome(app, null)
            }
        })
    }
}
