package com.voiceclean.app.ime

import android.text.InputType
import android.view.inputmethod.EditorInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EditorRulesTest {
    @Test fun passwordVariations() {
        val text = InputType.TYPE_CLASS_TEXT
        assertTrue(EditorRules.isPassword(text or InputType.TYPE_TEXT_VARIATION_PASSWORD))
        assertTrue(EditorRules.isPassword(text or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD))
        assertTrue(EditorRules.isPassword(text or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD))
        assertTrue(EditorRules.isPassword(InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD))
        assertFalse(EditorRules.isPassword(text))
        assertFalse(EditorRules.isPassword(text or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS))
        assertFalse(EditorRules.isPassword(InputType.TYPE_CLASS_NUMBER))
        assertFalse(EditorRules.isPassword(0))
    }

    @Test fun privateFlag() {
        assertTrue(EditorRules.isPrivate(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING))
        assertFalse(EditorRules.isPrivate(EditorInfo.IME_ACTION_SEND))
    }

    @Test fun spacingMatchesTheEditor() {
        assertEquals("hello", EditorRules.commitString("", "", "hello"))
        assertEquals("hello", EditorRules.commitString(null, null, "hello"))
        assertEquals(" hello", EditorRules.commitString(".", "", "hello"))
        assertEquals("hello", EditorRules.commitString(" ", "", "hello"))
        assertEquals("hello ", EditorRules.commitString("", "w", "hello"))
        assertEquals(" hello", EditorRules.commitString("a", ",", "hello"))
    }
}
