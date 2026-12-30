package me.phie.tawc.saya

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Against a fake Chrome on real FIFOs, opened read-write the way saya-chrome opens them. */
class SayaCdpTest {
    private val tmp = Files.createTempDirectory("cdp").toFile()

    /** Answers each command with its method, sends one event first, and quits after [count] commands. */
    private fun fakeChrome(count: Int) = thread {
        RandomAccessFile(File(tmp, SayaCdp.IN), "rw").use { i ->
            RandomAccessFile(File(tmp, SayaCdp.OUT), "rw").use { o ->
                repeat(count) {
                    val f = ByteArrayOutputStream()
                    while (true) { val b = i.read(); if (b <= 0) break; f.write(b) }
                    val m = JSONObject(f.toString("UTF-8"))
                    val s = m.optString("sessionId")
                    o.write((JSONObject().put("method", "Cast.sinksUpdated").put("params", JSONObject().put("n", it)).put("sessionId", s).toString() + "\u0000").toByteArray())
                    o.write((JSONObject().put("id", m.getInt("id")).put("result", JSONObject().put("method", m.getString("method"))).toString() + "\u0000").toByteArray())
                }
            }
        }
    }

    @Test
    fun repliesEventsAndReconnects() {
        for (f in listOf(SayaCdp.IN, SayaCdp.OUT)) assertEquals(0, ProcessBuilder("mkfifo", File(tmp, f).path).start().waitFor())
        val cdp = SayaCdp(tmp)
        val ups = LinkedBlockingQueue<Int>()
        val events = LinkedBlockingQueue<String>()
        val replies = LinkedBlockingQueue<JSONObject>()
        var n = 0
        cdp.onConnected { ups += ++n }
        cdp.onEvent { m, p, s -> events += "$m ${p.getInt("n")} $s" }
        // nobody there yet: fails at once instead of waiting
        cdp.send("Cast.enable") { replies += it }
        assertEquals("disconnected", replies.poll(5, TimeUnit.SECONDS)!!.getJSONObject("error").getString("message"))

        var chrome = fakeChrome(2)
        cdp.start()
        assertEquals(1, ups.poll(5, TimeUnit.SECONDS))
        cdp.send("Cast.enable", session = "S1") { replies += it }
        assertEquals("Cast.sinksUpdated 0 S1", events.poll(5, TimeUnit.SECONDS))
        assertEquals("Cast.enable", replies.poll(5, TimeUnit.SECONDS)!!.getJSONObject("result").getString("method"))
        cdp.send("Target.getTargets") { replies += it }
        assertEquals("Target.getTargets", replies.poll(5, TimeUnit.SECONDS)!!.getJSONObject("result").getString("method"))
        chrome.join()

        // Chrome is gone: the next one is picked up
        chrome = fakeChrome(1)
        assertEquals(2, ups.poll(5, TimeUnit.SECONDS))
        cdp.send("Cast.disable") { replies += it }
        assertEquals("Cast.disable", replies.poll(5, TimeUnit.SECONDS)!!.getJSONObject("result").getString("method"))
        chrome.join()
    }
}
