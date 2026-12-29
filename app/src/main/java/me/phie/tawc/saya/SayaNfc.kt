package me.phie.tawc.saya

import android.app.Activity
import android.content.Context
import android.nfc.FormatException
import android.nfc.NdefMessage
import android.nfc.NdefRecord
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.Ndef
import android.nfc.tech.NdefFormatable
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/**
 * Web NFC for the bridge extension's nfc.js: Android's NfcAdapter in reader mode on Saya's window while a page
 * scans (`nfc.scan {on}`) or waits to write (`nfc.push {records?, overwrite, readOnly}`, answered once a tag
 * took it; `nfc.abort` gives up). Tags read are sent as `nfc.reading {serialNumber, records}` or `{error}`.
 * Records are raw `{tnf, type, id, payload}` (base64): nfc.js turns them into Web NFC's types.
 * Errors: "unsupported", "off", "aborted", "exists" (overwrite false and the tag has data), else the I/O's.
 */
object SayaNfc {
    private const val TAG = "saya"
    private const val FLAGS = NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_NFC_B or
        NfcAdapter.FLAG_READER_NFC_F or NfcAdapter.FLAG_READER_NFC_V or NfcAdapter.FLAG_READER_NO_PLATFORM_SOUNDS
    private val main = Handler(Looper.getMainLooper())

    // main thread only
    private var scanning = false
    private var push: Pair<JSONObject, (Result<Any>) -> Unit>? = null
    // shortcut: reader mode stays on the window that asked; a second Saya window does not take it over
    private var on: Activity? = null

    fun scan(context: Context, args: JSONObject, done: (Result<Any>) -> Unit) {
        scanning = args.optBoolean("on")
        done(update(context).map { scanning })
    }

    fun push(context: Context, args: JSONObject, done: (Result<Any>) -> Unit) {
        push?.second?.invoke(Result.failure(Exception("aborted")))
        push = args to done
        update(context).onFailure { push = null; done(Result.failure(it)) }
    }

    fun abort(context: Context, args: JSONObject, done: (Result<Any>) -> Unit) {
        push?.second?.invoke(Result.failure(Exception("aborted")))
        push = null
        update(context)
        done(Result.success(true))
    }

    /** The bridge went away: nothing waits any more. Main thread. */
    fun stop() {
        scanning = false
        push?.second?.invoke(Result.failure(Exception("aborted")))
        push = null
        on?.let { runCatching { NfcAdapter.getDefaultAdapter(it)?.disableReaderMode(it) } }
        on = null
    }

    private fun update(context: Context): Result<Unit> = runCatching {
        val activity = context as? Activity ?: throw Exception("no Saya window")
        val nfc = NfcAdapter.getDefaultAdapter(activity) ?: throw Exception("unsupported")
        val want = scanning || push != null
        if (!want) {
            on?.let { nfc.disableReaderMode(it) }
            on = null
            return@runCatching
        }
        if (!nfc.isEnabled) throw Exception("off")
        if (on !== activity) {
            on?.let { runCatching { nfc.disableReaderMode(it) } }
            // throws when the window is not in front; then the page hears the error
            nfc.enableReaderMode(activity, ::onTag, FLAGS, null)
            on = activity
            Log.i(TAG, "nfc: reader mode on")
        }
    }.onFailure { if (it.message != "unsupported" && it.message != "off") Log.w(TAG, "nfc: ${it.message}") }

    // A binder thread: the tag's I/O is done here, the answers on the main thread.
    private fun onTag(tag: Tag) {
        val serial = tag.id.joinToString(":") { "%02x".format(it) }
        val taken = java.util.concurrent.FutureTask { push.also { push = null } }
        main.post(taken)
        val p = taken.get()
        if (p != null) {
            val (args, done) = p
            val r = runCatching { write(tag, args); true }
            Log.i(TAG, "nfc: wrote $serial ${r.exceptionOrNull()?.message ?: "ok"}")
            main.post { done(r); update(on ?: return@post) }
            return
        }
        val reading = try {
            JSONObject().put("serialNumber", serial).put("records", records(read(tag)))
        } catch (e: Exception) {
            JSONObject().put("serialNumber", serial).put("error", e.message ?: e.toString())
        }
        Log.i(TAG, "nfc: read $serial ${reading.optString("error", "${reading.optJSONArray("records")?.length()} records")}")
        if (scanning) SayaBridge.send("nfc.reading", reading)
    }

    // null: a blank tag that can be formatted (Web NFC reads it as no records)
    private fun read(tag: Tag): NdefMessage? {
        val ndef = Ndef.get(tag) ?: if (NdefFormatable.get(tag) != null) return null else throw IOException("not an NDEF tag")
        return ndef.use { it.connect(); it.ndefMessage }
    }

    private fun write(tag: Tag, args: JSONObject) {
        val records = args.optJSONArray("records")
        val message = records?.let { a -> NdefMessage(Array(a.length()) { record(a.getJSONObject(it)) }) }
        val ndef = Ndef.get(tag)
        if (ndef == null) {
            val f = NdefFormatable.get(tag) ?: throw IOException("not an NDEF tag")
            return f.use {
                it.connect()
                val m = message ?: NdefMessage(NdefRecord(NdefRecord.TNF_EMPTY, null, null, null))
                if (args.optBoolean("readOnly")) it.formatReadOnly(m) else it.format(m)
            }
        }
        ndef.use {
            it.connect()
            if (message != null) {
                if (!it.isWritable) throw IOException("the tag is read-only")
                if (!args.optBoolean("overwrite", true) && it.ndefMessage?.records?.any { r -> r.tnf != NdefRecord.TNF_EMPTY } == true) {
                    throw Exception("exists")
                }
                it.writeNdefMessage(message)
            }
            if (args.optBoolean("readOnly") && !it.makeReadOnly()) throw IOException("the tag cannot be made read-only")
        }
    }

    private fun bytes(s: String?) = Base64.decode(s ?: "", Base64.DEFAULT)
    private fun b64(b: ByteArray?) = Base64.encodeToString(b ?: ByteArray(0), Base64.NO_WRAP)

    private fun record(o: JSONObject) = try {
        NdefRecord(o.getInt("tnf").toShort(), bytes(o.optString("type")), bytes(o.optString("id")), bytes(o.optString("payload")))
    } catch (e: IllegalArgumentException) {
        throw FormatException(e.message)
    }

    private fun records(m: NdefMessage?) = JSONArray().also { a ->
        m?.records?.forEach {
            a.put(JSONObject().put("tnf", it.tnf.toInt()).put("type", b64(it.type)).put("id", b64(it.id)).put("payload", b64(it.payload)))
        }
    }
}
