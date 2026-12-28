package me.phie.tawc.saya

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import me.phie.tawc.R
import me.phie.tawc.launcher.LaunchErrorActivity

/**
 * Where Android's http(s) links enter (and what makes Saya a default-browser choice): opens the
 * link in Chrome. Exported, as any browser's link activity must be, so only the link is read.
 */
class SayaOpenLinkActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val url = intent?.data?.normalizeScheme()?.toString()?.takeIf { SayaShortcut.isWebUrl(it) } ?: return finish()
        SayaStartup.openChrome(this, url) { ok ->
            if (!ok) LaunchErrorActivity.start(this, getString(R.string.launcher_launch_failed_title, url),
                "Chrome の準備がまだです。Saya を開いて準備してください。")
            finish()
        }
    }
}
