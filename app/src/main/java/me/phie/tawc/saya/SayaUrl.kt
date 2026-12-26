package me.phie.tawc.saya

import java.net.URLEncoder

/** What the address bar opens for typed text: a URL as is, a bare host with https (http for local ones), else a search. */
object SayaUrl {
    private val scheme = Regex("^([a-zA-Z][a-zA-Z0-9+.-]*://|about:|data:|view-source:)")
    // Local hosts rarely have TLS (dev servers, routers).
    private val local = Regex("^(localhost|\\d{1,3}(\\.\\d{1,3}){3})(:\\d+)?(/.*)?$")
    private val host = Regex("^(localhost|[^\\s/]+\\.[^\\s/]+|\\d{1,3}(\\.\\d{1,3}){3})(:\\d+)?(/.*)?$")

    fun toUrl(input: String): String? {
        val text = input.trim()
        if (text.isEmpty()) return null
        if (scheme.containsMatchIn(text) && !text.contains(' ')) return text
        if (local.matches(text)) return "http://$text"
        if (host.matches(text)) return "https://$text"
        return "https://www.google.com/search?q=" + URLEncoder.encode(text, "UTF-8")
    }
}
