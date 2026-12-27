package me.phie.tawc.saya

import android.app.AlertDialog
import android.content.Context
import android.net.Uri
import android.text.InputType
import android.view.View
import android.view.ViewStructure
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import org.json.JSONObject

/**
 * Lets Android's autofill (Google Password Manager, 1Password, …) sign in
 * to the page: native fields marked with the page's domain, so the
 * password manager offers that site's saved login; their values go to the
 * page through the bridge (`page.fillLogin`) and are not kept or logged.
 */
internal object SayaLogin {
    /** An EditText that tells autofill which website it belongs to. */
    private class SiteField(context: Context, private val domain: String, hint: String) : EditText(context) {
        init {
            setAutofillHints(hint)
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_YES
            setSingleLine()
        }

        override fun onProvideAutofillStructure(structure: ViewStructure, flags: Int) {
            super.onProvideAutofillStructure(structure, flags)
            structure.setWebDomain(domain)
        }
    }

    fun show(context: Context, url: String) {
        val host = Uri.parse(url).host
        if (url.isBlank() || host.isNullOrBlank() || !url.startsWith("http")) {
            Toast.makeText(context, "ログインするページを開いてから選んでください", Toast.LENGTH_SHORT).show()
            return
        }
        val user = SiteField(context, host, View.AUTOFILL_HINT_USERNAME).apply {
            hint = "メールアドレスまたはユーザー名"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
        }
        val pass = SiteField(context, host, View.AUTOFILL_HINT_PASSWORD).apply {
            hint = "パスワード"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val pad = (16 * context.resources.displayMetrics.density).toInt()
        val form = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(user)
            addView(pass)
        }
        AlertDialog.Builder(context)
            .setTitle("$host にログイン")
            .setMessage("パスワードマネージャーの候補から選ぶか、入力してください。ページの入力欄に入れます。")
            .setView(form)
            .setPositiveButton("ページに入れる") { _, _ ->
                val args = JSONObject().put("host", host)
                    .put("username", user.text.toString()).put("password", pass.text.toString())
                val sent = SayaBridge.send("page.fillLogin", args) { reply ->
                    if (!reply.optBoolean("ok")) {
                        Toast.makeText(context, "入れられませんでした: ${reply.optString("error")}", Toast.LENGTH_LONG).show()
                    }
                }
                if (!sent) Toast.makeText(context, "Chrome とつながっていません", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("やめる", null)
            .show()
        user.requestFocus()
    }
}
