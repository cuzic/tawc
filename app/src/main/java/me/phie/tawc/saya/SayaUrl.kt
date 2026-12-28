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
        return search(text)
    }

    private val webUrl = Regex("https?://[^\\s<>\"]+")

    /** What another app shared as text: the first http(s) URL in it, else the text as typed, but only to a web page. */
    fun fromShared(input: String): String? {
        webUrl.find(input)?.let { return it.value }
        val url = toUrl(input) ?: return null
        return if (url.startsWith("https://") || url.startsWith("http://")) url else search(input.trim())
    }

    private fun search(text: String) = "https://www.google.com/search?q=" + URLEncoder.encode(text, "UTF-8")
}
