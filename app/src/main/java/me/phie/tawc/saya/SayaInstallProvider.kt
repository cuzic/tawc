package me.phie.tawc.saya

import android.content.Context
import me.phie.tawc.install.TawcInstall
import me.phie.tawc.install.TawcInstallProvider
import org.json.JSONObject
import java.io.File

/**
 * Ships Saya's pieces (assets/saya, made by the saya repo's
 * android-build/saya-assets.sh) into every rootfs at /opt/saya: the setup
 * script the Debian install runs after its base packages (AptCommon), the
 * Chrome wrapper, bridge-host, and the extensions Chrome force-installs.
 * Re-copied on every app upgrade like the other providers, so new
 * extension versions reach the rootfs; saya-chrome registers them.
 *
 * Optional extensions (meta "optional": true, i.e. Ruby Captions) ship only
 * when chosen on the welcome screen ([wantsOptional]).
 */
internal object SayaInstallProvider : TawcInstallProvider {
    override val name: String = "saya"

    private const val ASSETS = "saya"
    private const val GUEST_DIR = "/opt/saya"
    private val EXECUTABLE = setOf("bridge-host", "saya-chrome", "setup.sh", "ext-sync.sh", "slim-rootfs.sh", "xdg-open")

    private fun prefs(context: Context) = context.getSharedPreferences("saya", Context.MODE_PRIVATE)

    /** Whether the optional extensions (Ruby Captions) go into the rootfs. */
    fun wantsOptional(context: Context): Boolean = prefs(context).getBoolean("optional_extensions", false)

    fun setWantsOptional(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("optional_extensions", value).apply()

    override fun entries(context: Context, methodKey: String): List<TawcInstall> {
        val assets = context.assets
        val files = assets.list(ASSETS)?.flatMap { name ->
            val sub = assets.list("$ASSETS/$name").orEmpty()
            if (sub.isEmpty()) listOf(name) else sub.map { "$name/$it" }
        }.orEmpty()
        // Nothing of Saya's (and so no Chrome download) without the welcome screen's consent.
        if (files.isEmpty() || !SayaWelcomeActivity.consented(context)) return emptyList()
        val optional = wantsOptional(context)
        val skipped = files.filter { it.startsWith("ext/") && it.endsWith(".meta") }
            .filter { JSONObject(assets.open("$ASSETS/$it").bufferedReader().readText()).optBoolean("optional") && !optional }
            .map { it.removeSuffix(".meta") }
        val out = File(context.filesDir, ASSETS)
        out.deleteRecursively()
        return files.filter { f -> skipped.none { f.startsWith("$it.") } }.map { rel ->
            val src = File(out, rel)
            src.parentFile?.mkdirs()
            assets.open("$ASSETS/$rel").use { input -> src.outputStream().use { input.copyTo(it) } }
            if (src.name in EXECUTABLE) src.setExecutable(true, true)
            TawcInstall(src = src.absolutePath, dest = "$GUEST_DIR/$rel", type = TawcInstall.Type.COPY)
        }
    }
}
