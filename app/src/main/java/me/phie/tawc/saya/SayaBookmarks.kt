package me.phie.tawc.saya

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Saya's own bookmarks (kiosk Chrome shows none): title and URL, Netflix to start with. */
internal object SayaBookmarks {
    private const val KEY = "bookmarks"
    private val DEFAULT = listOf("Netflix" to "https://www.netflix.com/")

    private fun prefs(context: Context) = context.getSharedPreferences("saya", Context.MODE_PRIVATE)

    fun list(context: Context): List<Pair<String, String>> {
        val json = prefs(context).getString(KEY, null) ?: return DEFAULT
        val a = JSONArray(json)
        return (0 until a.length()).map { a.getJSONObject(it).let { o -> o.getString("title") to o.getString("url") } }
    }

    fun add(context: Context, title: String, url: String) = save(context, list(context) + (title to url))

    fun remove(context: Context, url: String) = save(context, list(context).filter { it.second != url })

    private fun save(context: Context, marks: List<Pair<String, String>>) {
        val a = JSONArray(marks.map { (t, u) -> JSONObject().put("title", t).put("url", u) })
        prefs(context).edit().putString(KEY, a.toString()).apply()
    }
}
