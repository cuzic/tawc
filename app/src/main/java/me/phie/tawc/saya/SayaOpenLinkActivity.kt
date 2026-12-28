package me.phie.tawc.saya

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import me.phie.tawc.R
import me.phie.tawc.launcher.LaunchErrorActivity

/**
 * Where Android's http(s) links enter (and what makes Saya a default-browser choice): opens the
 * link in Chrome. Exported, as any browser's link activity must be, so only the link is read.
 * Text shared to Saya (ACTION_SEND) opens the link in it, or a search for it.
 */
class SayaOpenLinkActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val url = if (intent?.action == Intent.ACTION_SEND) {
            intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.let(SayaUrl::fromShared)
        } else {
            intent?.data?.normalizeScheme()?.toString()?.takeIf { SayaShortcut.isWebUrl(it) }
        } ?: return finish()
        SayaStartup.openChrome(this, url) { ok ->
            if (!ok) LaunchErrorActivity.start(this, getString(R.string.launcher_launch_failed_title, url),
                "Chrome の準備がまだです。Saya を開いて準備してください。")
            finish()
        }
    }
}
