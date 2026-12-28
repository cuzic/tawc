package me.phie.tawc.saya

import android.content.ContentResolver
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.IntentCompat
import me.phie.tawc.R
import me.phie.tawc.launcher.LaunchErrorActivity

/**
 * Where Android's http(s) links enter (and what makes Saya a default-browser choice): opens the
 * link in Chrome. Exported, as any browser's link activity must be, so only the link is read.
 * Text shared to Saya (ACTION_SEND) opens the link in it, or a search for it. Shared files
 * (images, video, PDF…) are copied into the rootfs and open as file:// tabs (Chrome shows them as
 * it would a local file; no Web Share Target, which needs an installed web app to receive them).
 */
class SayaOpenLinkActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val files = sharedFiles()
        if (files.isNotEmpty()) {
            SayaPortal.importShared(files) { urls ->
                if (urls == null) {
                    Toast.makeText(this, "共有されたファイルを読めませんでした", Toast.LENGTH_LONG).show()
                    return@importShared finish()
                }
                // shortcut: without the bridge Chrome starts with the first file only; open the rest once it is up if wanted
                (if (SayaBridge.connected) urls else urls.take(1)).forEach { open(it) }
            }
            return
        }
        val url = if (intent?.action == Intent.ACTION_SEND) {
            intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.let(SayaUrl::fromShared)
        } else {
            intent?.data?.normalizeScheme()?.toString()?.takeIf { SayaShortcut.isWebUrl(it) }
        } ?: return finish()
        open(url)
    }

    private fun open(url: String) = SayaStartup.openChrome(this, url) { ok ->
        if (!ok) LaunchErrorActivity.start(this, getString(R.string.launcher_launch_failed_title, url),
            "Chrome の準備がまだです。Saya を開いて準備してください。")
        finish()
    }

    /** EXTRA_STREAM of a SEND / SEND_MULTIPLE: content URIs only, and none of this app's own providers (a sender must not reach our files through us). */
    private fun sharedFiles(): List<Uri> {
        val i = intent ?: return emptyList()
        val uris = when (i.action) {
            Intent.ACTION_SEND -> listOfNotNull(IntentCompat.getParcelableExtra(i, Intent.EXTRA_STREAM, Uri::class.java))
            Intent.ACTION_SEND_MULTIPLE -> IntentCompat.getParcelableArrayListExtra(i, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
            else -> return emptyList()
        }
        @Suppress("DEPRECATION")
        val own = packageManager.getPackageInfo(packageName, PackageManager.GET_PROVIDERS).providers.orEmpty()
            .flatMap { it.authority.split(';') }.toSet()
        return uris.filter { it.scheme == ContentResolver.SCHEME_CONTENT && it.authority !in own }
    }
}
