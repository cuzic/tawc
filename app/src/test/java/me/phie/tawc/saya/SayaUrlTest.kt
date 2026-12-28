package me.phie.tawc.saya

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SayaUrlTest {
    @Test
    fun keepsUrlsWithScheme() {
        assertEquals("https://example.com/a?b=1", SayaUrl.toUrl("https://example.com/a?b=1"))
        assertEquals("http://127.0.0.1:8766/", SayaUrl.toUrl(" http://127.0.0.1:8766/ "))
        assertEquals("chrome://version", SayaUrl.toUrl("chrome://version"))
        assertEquals("about:blank", SayaUrl.toUrl("about:blank"))
    }

    @Test
    fun addsHttpsToBareHosts() {
        assertEquals("https://netflix.com", SayaUrl.toUrl("netflix.com"))
        assertEquals("https://www.example.co.jp/path", SayaUrl.toUrl("www.example.co.jp/path"))
        assertEquals("http://localhost:8080", SayaUrl.toUrl("localhost:8080"))
        assertEquals("http://192.168.0.1", SayaUrl.toUrl("192.168.0.1"))
        assertEquals("http://127.0.0.1:8766/fs.html", SayaUrl.toUrl("127.0.0.1:8766/fs.html"))
    }

    @Test
    fun searchesEverythingElse() {
        assertEquals("https://www.google.com/search?q=%E5%A4%A9%E6%B0%97", SayaUrl.toUrl("天気"))
        assertEquals("https://www.google.com/search?q=hello+world", SayaUrl.toUrl("hello world"))
        assertEquals("https://www.google.com/search?q=what+is+example.com", SayaUrl.toUrl("what is example.com"))
        assertNull(SayaUrl.toUrl("   "))
    }

    @Test
    fun sharedTextOpensItsLinkOrASearch() {
        assertEquals("https://developer.mozilla.org/", SayaUrl.fromShared("Learn web development on MDN! https://developer.mozilla.org/"))
        assertEquals("https://example.com/a?b=1", SayaUrl.fromShared("見て\nhttps://example.com/a?b=1 です"))
        assertEquals("https://netflix.com", SayaUrl.fromShared("netflix.com"))
        assertEquals("https://www.google.com/search?q=%E5%A4%A9%E6%B0%97", SayaUrl.fromShared("天気"))
        assertEquals("https://www.google.com/search?q=javascript%3Aalert%281%29", SayaUrl.fromShared("javascript:alert(1)"))
        assertNull(SayaUrl.fromShared(" "))
    }
}
