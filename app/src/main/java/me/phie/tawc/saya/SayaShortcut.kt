package me.phie.tawc.saya

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.util.Base64
import android.widget.EditText
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import me.phie.tawc.R
import me.phie.tawc.launcher.ShortcutLaunchActivity

/** A home-screen shortcut to the page Chrome shows: the site's own icon with a small Saya pea on it. */
internal object SayaShortcut {
    private const val PX = 324 // adaptive bitmap, 108 dp at xxhdpi; the launcher shows about the middle 216

    fun pinCurrentPage(context: Context) {
        if (!ShortcutManagerCompat.isRequestPinShortcutSupported(context)) {
            Toast.makeText(context, "このホームアプリはショートカットを置けません", Toast.LENGTH_LONG).show()
            return
        }
        SayaBridge.send("page.icon") { reply ->
            val r = reply.optJSONObject("result")
            val url = r?.optString("url").orEmpty()
            if (!isWebUrl(url)) {
                Toast.makeText(context, "このページはショートカットにできません", Toast.LENGTH_LONG).show()
                return@send
            }
            val title = r!!.optString("title").ifBlank { android.net.Uri.parse(url).host.orEmpty() }
            val site = r.optString("icon").takeIf { it.isNotEmpty() && it != "null" }?.let {
                val b = Base64.decode(it, Base64.DEFAULT)
                BitmapFactory.decodeByteArray(b, 0, b.size)
            }
            // the page title is often long ("Home - Netflix"): the user names the shortcut
            val name = EditText(context).apply { setText(title); setSingleLine(); selectAll() }
            AlertDialog.Builder(context)
                .setTitle("ショートカットの名前")
                .setView(name)
                .setPositiveButton("追加") { _, _ -> pin(context, url, name.text.toString().ifBlank { title }, site) }
                .setNegativeButton("やめる", null)
                .show()
        }
    }

    private fun pin(context: Context, url: String, title: String, site: Bitmap?) {
        val intent = Intent(context, ShortcutLaunchActivity::class.java)
            .setAction(Intent.ACTION_VIEW)
            .putExtra(ShortcutLaunchActivity.EXTRA_URL, url)
            .putExtra(ShortcutLaunchActivity.EXTRA_LABEL, title)
        val info = ShortcutInfoCompat.Builder(context, "saya-url:$url")
            .setShortLabel(title.take(24))
            .setLongLabel(title)
            .setIcon(IconCompat.createWithAdaptiveBitmap(icon(context, site, title)))
            .setIntent(intent)
            .build()
        // re-requesting a pinned id puts a second icon on some launchers: update it in place
        if (ShortcutManagerCompat.getShortcuts(context, ShortcutManagerCompat.FLAG_MATCH_PINNED).any { it.id == info.id }) {
            ShortcutManagerCompat.updateShortcuts(context, listOf(info))
            Toast.makeText(context, "ホーム画面のショートカットを更新しました", Toast.LENGTH_LONG).show()
        } else {
            ShortcutManagerCompat.requestPinShortcut(context, info, null)
        }
    }

    fun isWebUrl(url: String) = url.startsWith("https://") || url.startsWith("http://")

    /** The site icon (or its title's first letter) in the middle, the pea badge at the lower right. */
    private fun icon(context: Context, site: Bitmap?, title: String): Bitmap {
        val out = Bitmap.createBitmap(PX, PX, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        out.eraseColor(Color.WHITE)
        val s = 150 // site icon edge, centered
        val box = Rect((PX - s) / 2, (PX - s) / 2, (PX + s) / 2, (PX + s) / 2)
        if (site != null) {
            c.drawBitmap(site, null, box, paint)
        } else {
            paint.color = 0xFF5F6368.toInt()
            c.drawCircle(PX / 2f, PX / 2f, s / 2f, paint)
            paint.color = Color.WHITE
            paint.textSize = s * 0.55f
            paint.textAlign = Paint.Align.CENTER
            val letter = title.trim().take(1).uppercase()
            c.drawText(letter, PX / 2f, PX / 2f - (paint.descent() + paint.ascent()) / 2, paint)
        }
        // badge: inside the shown circle (radius 108 around the middle)
        badge(context, c, PX / 2f + 50f, PX / 2f + 50f, 36f)
        return out
    }

    /** Saya's pea in a cream disc with a dark rim, centered on (cx, cy): the rim keeps it apart from any icon under it,
     *  light ones too (the recents card's Chrome, a site's white icon). */
    fun badge(context: Context, c: Canvas, cx: Float, cy: Float, r: Float) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.color = 0xFF202124.toInt()
        c.drawCircle(cx, cy, r * 1.16f, paint)
        paint.color = ContextCompat.getColor(context, R.color.tawc_icon_bg)
        c.drawCircle(cx, cy, r, paint)
        ContextCompat.getDrawable(context, R.drawable.ic_tawc_logo)?.let { d ->
            c.save()
            c.clipPath(Path().apply { addCircle(cx, cy, r, Path.Direction.CW) })
            val e = r * 0.72f // the pea runs corner to corner of the logo's canvas: shrink it to fit the circle
            d.setBounds((cx - e).toInt(), (cy - e).toInt(), (cx + e).toInt(), (cy + e).toInt())
            d.draw(c)
            c.restore()
        }
    }
}
