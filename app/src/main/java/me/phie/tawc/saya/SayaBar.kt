package me.phie.tawc.saya

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import org.json.JSONObject

/**
 * Saya's native bar under Chrome: back, forward, the address field,
 * reload and the tab list. Everything goes to Chrome through [SayaBridge];
 * Chrome itself runs --kiosk, so this is the only browser UI.
 */
class SayaBar(context: Context) : LinearLayout(context) {
    private val address = EditText(context)
    private var keyboardOnFocus = false
    private var tabUrl = ""
    private var tabTitle = ""

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(Color.rgb(32, 33, 36))
        val pad = dp(4)
        setPadding(pad, pad, pad, pad)

        addView(button("‹", "戻る") { SayaBridge.send("page.back") })
        addView(button("›", "進む") { SayaBridge.send("page.forward") })
        address.apply {
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO
            setSelectAllOnFocus(true)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            hint = "URL または検索語"
            textSize = 15f
            contentDescription = "アドレス"
            setOnEditorActionListener { _, action, event ->
                val go = action == EditorInfo.IME_ACTION_GO ||
                    (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
                if (go) open(text.toString())
                go
            }
        }
        addView(address, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        addView(button("↻", "再読み込み") { SayaBridge.send("page.reload") })
        addView(button("▢", "タブ") { showTabs() })

        SayaBridge.onActiveTab = { url, title ->
            tabUrl = url
            tabTitle = title
            if (!address.hasFocus()) address.setText(url)
        }
    }

    private fun open(text: String) {
        val url = SayaUrl.toUrl(text) ?: return
        SayaBridge.send("page.open", JSONObject().put("url", url))
        address.clearFocus()
        context.getSystemService(InputMethodManager::class.java)
            .hideSoftInputFromWindow(address.windowToken, 0)
    }

    private fun showTabs() {
        SayaBridge.send("tabs.list") { reply ->
            val tabs = reply.optJSONArray("result") ?: return@send
            val items = (0 until tabs.length()).map { tabs.getJSONObject(it) }
            val labels = items.map { t ->
                (if (t.optBoolean("active")) "● " else "") + t.optString("title").ifBlank { t.optString("url") }
            } + "＋ 新しいタブ" + "お気に入り…" + "ログイン情報を入れる…" + "拡張…" + "起動時に開くもの…" + "ホーム画面に追加…" + "ターミナル" + "Android のフォルダ…" + "ダウンロード" + "アプリで開く" + "Chrome にログイン（パスキー）" + "画面をキャスト（Android）…" +
                (if (SayaCast.mirroring != null) "キャストを止める" else "このタブをキャスト…") +
                (if (SayaCastScreen.active) "Linux の画面のキャストを止める" else "Linux の画面をキャスト…") +
                (if (SayaZoom.on) "拡大・移動を終える" else "画面を拡大・移動する")
            val dialog = AlertDialog.Builder(context)
                .setTitle("タブ（長押しで閉じる）")
                .setItems(labels.toTypedArray()) { _, which ->
                    if (which == items.size + 14) {
                        SayaZoom.on = !SayaZoom.on
                        if (SayaZoom.on) android.widget.Toast.makeText(context, "2 本指で拡大縮小、1 本指で移動、ダブルタップで元の大きさ。終えるときはもう一度メニューから", android.widget.Toast.LENGTH_LONG).show()
                    } else if (which == items.size + 13) {
                        if (SayaCastScreen.active) SayaCastScreen.stop() else SayaCastFind.pick(context)
                    } else if (which == items.size + 12) {
                        if (SayaCast.mirroring != null) SayaCast.stopMirroring()
                        else SayaCast.mirrorShownTab { android.widget.Toast.makeText(context, it, android.widget.Toast.LENGTH_SHORT).show() }
                    } else if (which == items.size + 11) {
                        // Chrome casts from a site's Cast button only: kiosk has no "Cast…" menu, so mirroring goes through Android
                        runCatching { context.startActivity(android.content.Intent(android.provider.Settings.ACTION_CAST_SETTINGS)) }
                            .onFailure { android.widget.Toast.makeText(context, "この端末にはキャストの設定がありません", android.widget.Toast.LENGTH_SHORT).show() }
                    } else if (which == items.size + 10) {
                        // passkeys come from Google Password Manager once Chrome is signed in with password sync on
                        SayaBridge.send("tabs.create", JSONObject().put("url", "chrome://settings/people"))
                    } else if (which == items.size + 9) {
                        SayaOpen.openInApp(context, tabUrl)
                    } else if (which == items.size + 8) {
                        // --kiosk shows no download bubble: its list is the way to open or find a download
                        SayaBridge.send("tabs.create", JSONObject().put("url", "chrome://downloads"))
                    } else if (which == items.size + 7) {
                        SayaFolders.show(context)
                    } else if (which == items.size + 6) {
                        SayaStartup.openTerminal(context)
                    } else if (which == items.size + 5) {
                        SayaShortcut.pinCurrentPage(context)
                    } else if (which == items.size + 4) {
                        SayaStartup.choose(context)
                    } else if (which == items.size + 3) {
                        showExtensions()
                    } else if (which == items.size + 2) {
                        SayaLogin.show(context, tabUrl)
                    } else if (which == items.size + 1) {
                        showBookmarks()
                    } else if (which == items.size) {
                        SayaBridge.send("tabs.create", JSONObject().put("url", "about:blank"))
                        address.setText("")
                        address.requestFocus()
                        keyboardOnFocus = true // shown once the dialog hands window focus back
                    } else {
                        SayaBridge.send("tabs.activate", JSONObject().put("id", items[which].getInt("id")))
                    }
                }
                .setNegativeButton("閉じる", null)
                .show()
            dialog.listView.setOnItemLongClickListener { _, _, which, _ ->
                if (which >= items.size) return@setOnItemLongClickListener false
                SayaBridge.send("tabs.close", JSONObject().put("id", items[which].getInt("id")))
                dialog.dismiss()
                true
            }
        }
    }

    private fun showBookmarks() {
        val marks = SayaBookmarks.list(context)
        val canAdd = tabUrl.startsWith("http") && marks.none { it.second == tabUrl }
        val labels = marks.map { it.first } + listOfNotNull("＋ このページを追加".takeIf { canAdd })
        val dialog = AlertDialog.Builder(context)
            .setTitle("お気に入り（長押しで消す）")
            .setItems(labels.toTypedArray()) { _, which ->
                if (which < marks.size) open(marks[which].second)
                else SayaBookmarks.add(context, tabTitle.ifBlank { tabUrl }, tabUrl)
            }
            .setNegativeButton("閉じる", null)
            .show()
        dialog.listView.setOnItemLongClickListener { _, _, which, _ ->
            if (which >= marks.size) return@setOnItemLongClickListener false
            SayaBookmarks.remove(context, marks[which].second)
            dialog.dismiss()
            true
        }
    }

    // Pages of the extensions saya-ext.sh installed: kiosk Chrome has no
    // toolbar to open their popups from, so they open as tabs.
    private fun showExtensions() {
        SayaBridge.send("ext.list") { reply ->
            val exts = reply.optJSONArray("result") ?: return@send
            val pages = (0 until exts.length()).map { exts.getJSONObject(it) }.flatMap { e ->
                listOf("popup" to "", "options" to " の設定").mapNotNull { (key, suffix) ->
                    e.optString(key).takeIf { it.isNotEmpty() && it != "null" }
                        ?.let { Triple(e.getString("name") + suffix, e.getString("id"), it) }
                }
            }
            AlertDialog.Builder(context)
                .setTitle("拡張")
                .apply {
                    if (pages.isEmpty()) setMessage("saya-ext.sh で入れた拡張は無い")
                    else setItems(pages.map { it.first }.toTypedArray()) { _, which ->
                        val (_, id, page) = pages[which]
                        SayaBridge.send("ext.open", JSONObject().put("id", id).put("page", page))
                    }
                }
                .setNegativeButton("閉じる", null)
                .show()
        }
    }

    private fun button(label: String, description: String, onClick: () -> Unit) = Button(context).apply {
        text = label
        contentDescription = description
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
        setTextColor(Color.WHITE)
        setBackgroundColor(Color.TRANSPARENT)
        minWidth = dp(44)
        minimumWidth = dp(44)
        setPadding(0, 0, 0, 0)
        layoutParams = LayoutParams(dp(44), dp(44))
        setOnClickListener { onClick() }
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (hasWindowFocus && keyboardOnFocus) {
            keyboardOnFocus = false
            address.post { context.getSystemService(InputMethodManager::class.java).showSoftInput(address, 0) }
        }
    }

    /** The address field is being edited, so the compositor must leave the keyboard alone. */
    fun editing() = address.hasFocus()

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    /** Hidden while the page is fullscreen (immersive). */
    fun setImmersive(immersive: Boolean) {
        visibility = if (immersive) View.GONE else View.VISIBLE
    }
}
