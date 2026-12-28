package me.phie.tawc.saya

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import me.phie.tawc.notify.DBusConnection
import me.phie.tawc.notify.DBusMessage
import me.phie.tawc.notify.Variant
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The Secret Service (org.freedesktop.secrets) on Chrome's bus, with `--password-store=gnome-libsecret`:
 * Chrome keeps the key that encrypts its passwords and cookies ("Chrome Safe Storage") here instead
 * of using the fixed "basic" one. Secrets are stored in the app's own files (outside the rootfs),
 * encrypted with an Android Keystore key. One collection, always unlocked, plain sessions only:
 * what Chrome asks (ReadAlias, Unlock, OpenSession, SearchItems, GetSecrets, CreateItem).
 *
 * Losing a stored secret loses what Chrome encrypted with it, so nothing here deletes one except
 * an explicit Item.Delete, and the file is replaced atomically.
 */
internal class SayaSecrets(context: Context) {
    private val file = File(context.filesDir, "saya-secrets.json")
    private val lock = Any()
    private var nextSession = 0L

    private class Item(val id: Long, val label: String, val attributes: Map<String, String>, val secret: String, val type: String)

    /** Calls for the service, its collection, items and sessions: answers and is true. */
    fun handle(c: DBusConnection, msg: DBusMessage): Boolean {
        val path = msg.path ?: return false
        if (msg.type != DBusMessage.METHOD_CALL || !path.startsWith(ROOT)) return false
        try {
            when {
                path == ROOT && msg.iface == SERVICE -> service(c, msg)
                path == COLLECTION && msg.iface == COLLECTION_IFACE -> collection(c, msg)
                path == COLLECTION && msg.iface == PROPERTIES -> properties(c, msg, collectionProps())
                path.startsWith("$COLLECTION/") && msg.iface == ITEM_IFACE -> item(c, msg, itemOf(path))
                path.startsWith("$COLLECTION/") && msg.iface == PROPERTIES -> properties(c, msg, itemOf(path)?.let(::itemProps))
                path.startsWith("$ROOT/session/") && msg.member == "Close" -> c.reply(msg)
                else -> c.error(msg, UNKNOWN, "no method ${msg.iface}.${msg.member} at $path")
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "secrets: ${msg.member} failed", e)
            c.error(msg, "org.freedesktop.DBus.Error.Failed", e.message ?: "failed")
        }
        return true
    }

    private fun service(c: DBusConnection, msg: DBusMessage) = when (msg.member) {
        "OpenSession" -> if (msg.body.getOrNull(0) == "plain") {
            c.reply(msg, "vo", listOf(Variant("s", ""), "$ROOT/session/${synchronized(lock) { ++nextSession }}"))
        } else {
            c.error(msg, "org.freedesktop.DBus.Error.NotSupported", "plain sessions only")
        }
        "ReadAlias" -> c.reply(msg, "o", listOf(if (msg.body.getOrNull(0) == "default") COLLECTION else "/"))
        // always unlocked, never a prompt
        "Unlock" -> c.reply(msg, "aoo", listOf(msg.body.getOrNull(0) as? List<*> ?: emptyList<String>(), "/"))
        "CreateCollection" -> c.reply(msg, "oo", listOf(COLLECTION, "/"))
        "SearchItems" -> c.reply(msg, "aoao", listOf(search(msg.body.getOrNull(0)), emptyList<String>()))
        "GetSecrets" -> {
            val session = msg.body.getOrNull(1) as? String ?: "/"
            val out = LinkedHashMap<String, List<Any?>>()
            for (p in (msg.body.getOrNull(0) as? List<*>).orEmpty()) {
                val item = itemOf(p.toString()) ?: continue
                out[p.toString()] = secretStruct(item, session)
            }
            c.reply(msg, "a{o(oayays)}", listOf(out))
        }
        else -> c.error(msg, UNKNOWN, "no method ${msg.member}")
    }

    private fun collection(c: DBusConnection, msg: DBusMessage) = when (msg.member) {
        "SearchItems" -> c.reply(msg, "ao", listOf(search(msg.body.getOrNull(0))))
        "CreateItem" -> {
            val props = msg.body[0] as Map<*, *>
            val secret = msg.body[1] as List<*>
            val replace = msg.body.getOrNull(2) == true
            @Suppress("UNCHECKED_CAST")
            val attributes = ((props["$ITEM_IFACE.Attributes"] as? Variant)?.value as? Map<String, String>).orEmpty()
            val label = (props["$ITEM_IFACE.Label"] as? Variant)?.value as? String ?: ""
            val value = secret[2] as? ByteArray ?: (secret[2] as List<*>).map { (it as Number).toByte() }.toByteArray()
            val id = synchronized(lock) {
                val items = load()
                val same = if (replace) items.firstOrNull { it.attributes == attributes } else null
                val id = same?.id ?: ((items.maxOfOrNull { it.id } ?: 0L) + 1)
                save(items.filter { it.id != id } + Item(id, label, attributes, seal(value), secret[3] as? String ?: "text/plain"))
                id
            }
            Log.i(TAG, "secrets: stored \"$label\"")
            c.reply(msg, "oo", listOf("$COLLECTION/$id", "/"))
        }
        else -> c.error(msg, UNKNOWN, "no method ${msg.member}")
    }

    private fun item(c: DBusConnection, msg: DBusMessage, item: Item?) {
        if (item == null) return c.error(msg, "org.freedesktop.Secret.Error.NoSuchObject", "no such item")
        when (msg.member) {
            "GetSecret" -> c.reply(msg, "(oayays)", listOf(secretStruct(item, msg.body.getOrNull(0) as? String ?: "/")))
            "Delete" -> {
                synchronized(lock) { save(load().filter { it.id != item.id }) }
                Log.i(TAG, "secrets: deleted \"${item.label}\"")
                c.reply(msg, "o", listOf("/"))
            }
            else -> c.error(msg, UNKNOWN, "no method ${msg.member}")
        }
    }

    private fun properties(c: DBusConnection, msg: DBusMessage, all: Map<String, Variant>?) {
        if (all == null) return c.error(msg, "org.freedesktop.Secret.Error.NoSuchObject", "no such object")
        when (msg.member) {
            "GetAll" -> c.reply(msg, "a{sv}", listOf(all))
            "Get" -> all[msg.body.getOrNull(1)]?.let { c.reply(msg, "v", listOf(it)) }
                ?: c.error(msg, "org.freedesktop.DBus.Error.UnknownProperty", "no property ${msg.body.getOrNull(1)}")
            else -> c.error(msg, "org.freedesktop.DBus.Error.PropertyReadOnly", "read-only")
        }
    }

    private fun collectionProps() = mapOf(
        "Label" to Variant("s", "Login"),
        "Locked" to Variant("b", false),
        "Items" to Variant("ao", synchronized(lock) { load() }.map { "$COLLECTION/${it.id}" }),
        "Created" to Variant("t", 0L),
        "Modified" to Variant("t", 0L),
    )

    private fun itemProps(item: Item) = mapOf(
        "Label" to Variant("s", item.label),
        "Attributes" to Variant("a{ss}", item.attributes),
        "Locked" to Variant("b", false),
        "Created" to Variant("t", 0L),
        "Modified" to Variant("t", 0L),
    )

    private fun secretStruct(item: Item, session: String) = listOf(session, ByteArray(0), unseal(item.secret), item.type)

    /** Items whose attributes include all of [wanted]'s. */
    private fun search(wanted: Any?): List<String> {
        val w = (wanted as? Map<*, *>).orEmpty()
        return synchronized(lock) { load() }.filter { item -> w.all { (k, v) -> item.attributes[k] == v } }.map { "$COLLECTION/${it.id}" }
    }

    private fun itemOf(path: String) = path.removePrefix("$COLLECTION/").toLongOrNull()?.let { id -> synchronized(lock) { load() }.firstOrNull { it.id == id } }

    private fun load(): List<Item> {
        if (!file.exists()) return emptyList()
        val a = JSONArray(file.readText())
        return (0 until a.length()).map { i ->
            val o = a.getJSONObject(i)
            val attrs = o.getJSONObject("attributes")
            Item(o.getLong("id"), o.getString("label"), attrs.keys().asSequence().associateWith { attrs.getString(it) }, o.getString("secret"), o.optString("type", "text/plain"))
        }
    }

    private fun save(items: List<Item>) {
        val a = JSONArray()
        for (it in items) {
            a.put(JSONObject().put("id", it.id).put("label", it.label).put("attributes", JSONObject(it.attributes)).put("secret", it.secret).put("type", it.type))
        }
        val tmp = File(file.path + ".tmp")
        tmp.outputStream().use { out -> out.write(a.toString().toByteArray()); out.fd.sync() }
        if (!tmp.renameTo(file)) throw IllegalStateException("could not save the secrets")
    }

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(
                KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build(),
            )
        }.generateKey()
    }

    /** base64 of the 12-byte IV and the AES-GCM ciphertext. */
    private fun seal(plain: ByteArray): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        return Base64.encodeToString(cipher.iv + cipher.doFinal(plain), Base64.NO_WRAP)
    }

    private fun unseal(sealed: String): ByteArray {
        val b = Base64.decode(sealed, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, b, 0, 12)) }
        return cipher.doFinal(b, 12, b.size - 12)
    }

    companion object {
        const val NAME = "org.freedesktop.secrets"
        private const val TAG = "saya"
        private const val ROOT = "/org/freedesktop/secrets"
        private const val COLLECTION = "$ROOT/collection/login"
        private const val SERVICE = "org.freedesktop.Secret.Service"
        private const val COLLECTION_IFACE = "org.freedesktop.Secret.Collection"
        private const val ITEM_IFACE = "org.freedesktop.Secret.Item"
        private const val PROPERTIES = "org.freedesktop.DBus.Properties"
        private const val UNKNOWN = "org.freedesktop.DBus.Error.UnknownMethod"
        private const val KEY_ALIAS = "saya-secrets"
    }
}
