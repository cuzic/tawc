package me.phie.tawc.install

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Test

class RootfsEnvLanguagesTest {
    @Test
    fun phoneLanguagesBecomeGettextList() {
        assertEquals("ja_JP:ja:en_US:en", RootfsEnv.languages(listOf(Locale.JAPAN, Locale.US)))
        assertEquals("fr:en", RootfsEnv.languages(listOf(Locale.FRENCH)))
        assertEquals("en", RootfsEnv.languages(emptyList()))
    }
}
