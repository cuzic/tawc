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
        // an extension's page shows its name (its URL is an ID); editing starts from the URL
        address.setOnFocusChangeListener { _, focused ->
            if (tabUrl.isNotEmpty() && address.text.toString() != shown(focused)) {
                address.setText(shown(focused))
                if (focused) address.selectAll()
            }
        }
        addView(address, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        addView(button("↻", "再読み込み") { SayaBridge.send("page.reload") })
        addView(button("▢", "タブ") { showMenu() }.apply {
            setOnLongClickListener { showFallbackMenu(); true }
        })
        SayaBridge.onMenu = ::runMenuItem

        SayaBridge.onActiveTab = { url, title ->
            tabUrl = url
            tabTitle = title
            if (!address.hasFocus()) address.setText(shown(false))
        }
    }

    /** The address field's text: the URL, or the tab's title for an extension's page while the field is not edited. */
    private fun shown(editing: Boolean) =
        if (!editing && tabUrl.startsWith("chrome-extension://") && tabTitle.isNotBlank()) tabTitle else tabUrl

    private fun open(text: String) {
        val url = SayaUrl.toUrl(text) ?: return
        SayaBridge.send("page.open", JSONObject().put("url", url))
        address.clearFocus()
        context.getSystemService(InputMethodManager::class.java)
            .hideSoftInputFromWindow(address.windowToken, 0)
    }

    // The tab menu is the bridge extension's page (menu.html): it lists the tabs and hands Android's items back as menu.run.
    private fun showMenu() {
        peek.visibility = View.GONE
        // the menu is a page in the window, and in the mode touch on it would zoom instead
        if (SayaZoom.on) {
            SayaZoom.on = false
            android.widget.Toast.makeText(context, "拡大・移動を終えました", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        SayaZoom.unzoom()
        // leave the address field, or it keeps the old text while the menu switches tabs (onActiveTab skips a focused field)
        address.clearFocus()
        context.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(address.windowToken, 0)
        val args = JSONObject().put("cast", SayaCastScreen.active).put("zoom", SayaZoom.on)
        // no Chrome, or an extension from before menu.show
        if (!SayaBridge.send("menu.show", args) { if (!it.optBoolean("ok")) showFallbackMenu() }) showFallbackMenu()
    }

    /** "▢" held, or no menu from Chrome: what still works when Chrome does not answer. */
    private fun showFallbackMenu() {
        val items = listOf("Chrome を開き直す" to { SayaFolders.restartChrome(context) }) +
            listOfNotNull(("Linux の画面のキャストを止める" to { SayaCastScreen.stop(); Unit }).takeIf { SayaCastScreen.active })
        AlertDialog.Builder(context)
            .setItems(items.map { it.first }.toTypedArray()) { _, which -> items[which].second() }
            .setNegativeButton("閉じる", null)
            .show()
    }

    private fun runMenuItem(args: JSONObject) {
        // the tab's activation can reach the bridge after menu.run
        tabUrl = args.optString("url", tabUrl)
        tabTitle = args.optString("title", tabTitle)
        if (!address.hasFocus()) address.setText(shown(false))
        when (args.optString("item")) {
            "newTab" -> {
                SayaBridge.send("tabs.create", JSONObject().put("url", "about:blank"))
                tabUrl = "" // the field starts empty, not from the last tab's URL
                tabTitle = ""
                address.setText("")
                address.requestFocus()
                // no dialog took the window focus from the menu in Chrome, so the keyboard can show now
                if (hasWindowFocus()) address.post { context.getSystemService(InputMethodManager::class.java).showSoftInput(address, 0) }
                else keyboardOnFocus = true
            }
            "bookmarks" -> showBookmarks()
            "login" -> SayaLogin.show(context, tabUrl)
            "startup" -> SayaStartup.choose(context)
            "pin" -> SayaShortcut.pinCurrentPage(context)
            "terminal" -> SayaStartup.openTerminal(context)
            "folders" -> SayaFolders.show(context)
            "openInApp" -> SayaOpen.openInApp(context, tabUrl)
            // Chrome casts from a site's Cast button only: kiosk has no "Cast…" menu, so mirroring goes through Android
            "androidCast" -> runCatching { context.startActivity(android.content.Intent(android.provider.Settings.ACTION_CAST_SETTINGS)) }
                .onFailure { android.widget.Toast.makeText(context, "この端末にはキャストの設定がありません", android.widget.Toast.LENGTH_SHORT).show() }
            "cast" -> if (SayaCastScreen.active) SayaCastScreen.stop() else SayaCastFind.pick(context)
            "zoom" -> {
                SayaZoom.on = !SayaZoom.on
                if (SayaZoom.on) android.widget.Toast.makeText(context, "2 本指で拡大縮小、1 本指で移動、ダブルタップで元の大きさ。終えるときは ▢", android.widget.Toast.LENGTH_LONG).show()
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
        if (!immersive) peek.visibility = View.GONE
    }

    /** The bar's "⋮" over the page's top left corner while the bar is hidden (fullscreen): a touch on the page shows it for a
     *  few seconds, as a video player's controls. The caller puts it over the page. The top right is Ruby Captions' ⚙. */
    val peek: Button = button("⋮", "メニュー") { showMenu() }.apply {
        background = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.OVAL
            setColor(0x99000000.toInt())
            setStroke(dp(1), 0x99FFFFFF.toInt())
        }
        setOnLongClickListener { showFallbackMenu(); true }
        visibility = View.GONE
    }
    private val hidePeek = Runnable { peek.visibility = View.GONE }

    /** A touch on the page: in fullscreen, show [peek] for a few seconds more. It also ends editing the address, as a
     *  browser does: true when the field was being edited, and the caller then gives the page the focus (the field shows the tab again). */
    fun pageTouched(): Boolean {
        if (visibility == View.GONE) {
            peek.visibility = View.VISIBLE
            peek.removeCallbacks(hidePeek)
            peek.postDelayed(hidePeek, 3000)
        }
        if (!address.hasFocus()) return false
        context.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(address.windowToken, 0)
        return true
    }
}
