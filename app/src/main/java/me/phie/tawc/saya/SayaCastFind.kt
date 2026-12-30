package me.phie.tawc.saya

import android.app.AlertDialog
import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast

/**
 * "Linux の画面をキャスト…": the Chromecasts on the network (mDNS `_googlecast._tcp`, named by their TXT
 * record's fn) in [SayaCast.choose]'s list, then the resolution, and [SayaCastScreen] to them.
 */
internal object SayaCastFind {
    private const val TAG = "saya"
    private val main = Handler(Looper.getMainLooper())

    fun pick(context: Context) {
        val nsd = context.getSystemService(NsdManager::class.java)
        val found = LinkedHashMap<String, Pair<String, Int>>() // name -> host, port; main thread's
        val waiting = ArrayDeque<NsdServiceInfo>()
        var resolving = false
        var over = false

        // Before API 34 a second resolve at once fails: one at a time.
        fun next() {
            if (resolving || over) return
            val s = waiting.removeFirstOrNull() ?: return
            resolving = true
            @Suppress("DEPRECATION") // its successor, registerServiceInfoCallback, needs API 34
            nsd.resolveService(s, object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo, code: Int) {
                    main.post {
                        Log.i(TAG, "cast: ${info.serviceName} not resolved: $code")
                        resolving = false; next()
                    }
                }
                override fun onServiceResolved(info: NsdServiceInfo) {
                    main.post {
                        resolving = false
                        @Suppress("DEPRECATION") val host = info.host?.hostAddress
                        val name = info.attributes["fn"]?.toString(Charsets.UTF_8) ?: info.serviceName
                        // shortcut: two receivers with one name show once; add the model (TXT md) if that happens
                        if (host != null && !over) { found[name] = host to info.port; SayaCast.onSinks?.invoke() }
                        next()
                    }
                }
            })
        }

        val discovery = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) { main.post { waiting += info; next() } }
            override fun onServiceLost(info: NsdServiceInfo) {}
            override fun onDiscoveryStarted(type: String) {}
            override fun onDiscoveryStopped(type: String) {}
            override fun onStartDiscoveryFailed(type: String, code: Int) { Log.w(TAG, "cast: no discovery: $code") }
            override fun onStopDiscoveryFailed(type: String, code: Int) {}
        }
        nsd.discoverServices("_googlecast._tcp", NsdManager.PROTOCOL_DNS_SD, discovery)

        SayaCast.choose("Linux の画面のキャスト先", { found.keys.toList() }, settle = 0) { name ->
            over = true
            runCatching { nsd.stopServiceDiscovery(discovery) }
            val (host, port) = found[name] ?: return@choose
            val activity = SayaBridge.window?.get()?.takeUnless { it.isFinishing } ?: return@choose
            val heights = SayaCastScreen.HEIGHTS
            AlertDialog.Builder(activity)
                .setTitle("「$name」の解像度（16:9）")
                .setItems(heights.map { "${it * 16 / 9}×$it" }.toTypedArray()) { _, which ->
                    SayaCastScreen.start(context, host, port, heights[which]) { why ->
                        main.post {
                            val say = if (why == null) "「$name」に Linux の画面をキャストしています" else "キャストできませんでした: $why"
                            Toast.makeText(context, say, Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                .setNegativeButton("やめる", null)
                .show()
        }
    }
}
