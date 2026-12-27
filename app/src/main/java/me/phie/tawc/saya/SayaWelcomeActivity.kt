package me.phie.tawc.saya

import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import me.phie.tawc.OpenDistro
import me.phie.tawc.R
import me.phie.tawc.install.Installation
import me.phie.tawc.install.InstallationService
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.TawcrootMethod
import me.phie.tawc.ops.LogScreenActivity

/**
 * First start: says what Saya will download (Debian, then Google Chrome
 * from Google's repository) and asks before fetching anything. Declining
 * is one tap and downloads nothing; the Saya pieces only go into a rootfs
 * after consent ([SayaInstallProvider]). Accepting installs Debian with
 * Saya's setup and opens the install log; Chrome is then in the apps list.
 */
class SayaWelcomeActivity : Activity() {
    companion object {
        const val INSTALL_ID = "saya"

        private fun prefs(context: Context) = context.getSharedPreferences("saya", Context.MODE_PRIVATE)
        fun consented(context: Context) = prefs(context).getBoolean("consented", false)

        /** Show once, on a phone with no rootfs yet. */
        fun shouldShow(context: Context) =
            !prefs(context).getBoolean("welcomed", false) && InstallationStore(context).list().isEmpty()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val ruby = CheckBox(this).apply { setText(R.string.saya_welcome_ruby); isChecked = true }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
            addView(TextView(this@SayaWelcomeActivity).apply {
                setText(R.string.saya_welcome_title); textSize = 24f
            })
            addView(TextView(this@SayaWelcomeActivity).apply {
                setText(R.string.saya_welcome_body); textSize = 16f; setPadding(0, pad, 0, pad)
            })
            addView(ruby)
            addView(LinearLayout(this@SayaWelcomeActivity).apply {
                gravity = Gravity.END
                setPadding(0, pad, 0, 0)
                addView(Button(this@SayaWelcomeActivity).apply {
                    setText(R.string.saya_welcome_decline)
                    setOnClickListener { done(consent = false, ruby = false) }
                })
                addView(Button(this@SayaWelcomeActivity).apply {
                    setText(R.string.saya_welcome_accept)
                    setOnClickListener { done(consent = true, ruby = ruby.isChecked) }
                })
            })
        }
        setContentView(ScrollView(this).apply { addView(column) })
    }

    private fun done(consent: Boolean, ruby: Boolean) {
        prefs(this).edit().putBoolean("welcomed", true).putBoolean("consented", consent).apply()
        if (consent) {
            SayaInstallProvider.setWantsOptional(this, ruby)
            InstallationService.startInstall(
                this, INSTALL_ID, TawcrootMethod.KEY, Installation.DISTRO_DEBIAN_SID, label = "Saya",
            )
            OpenDistro.set(INSTALL_ID)
            startActivity(LogScreenActivity.intentFor(this, "install:$INSTALL_ID"))
        }
        finish()
    }
}
