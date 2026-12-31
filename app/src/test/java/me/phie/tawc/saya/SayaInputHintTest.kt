package me.phie.tawc.saya

import android.text.InputType
import android.view.inputmethod.EditorInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SayaInputHintTest {
    @Test
    fun inputmodeChoosesTheKeyboard() {
        assertEquals(InputType.TYPE_CLASS_NUMBER to 0, SayaBridge.inputHint("numeric", ""))
        assertEquals(InputType.TYPE_CLASS_PHONE to 0, SayaBridge.inputHint("tel", ""))
        assertEquals(
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL to EditorInfo.IME_ACTION_DONE,
            SayaBridge.inputHint("decimal", "done"),
        )
    }

    @Test
    fun searchModeGivesTheSearchKeyUnlessEnterkeyhintSaysOtherwise() {
        assertEquals(0 to EditorInfo.IME_ACTION_SEARCH, SayaBridge.inputHint("search", ""))
        assertEquals(0 to EditorInfo.IME_ACTION_GO, SayaBridge.inputHint("search", "go"))
    }

    @Test
    fun nothingForPlainTextOrNext() {
        assertNull(SayaBridge.inputHint("", ""))
        assertNull(SayaBridge.inputHint("text", "enter"))
        // The action key sends Enter, which would submit instead of moving on.
        assertNull(SayaBridge.inputHint("", "next"))
    }
}
