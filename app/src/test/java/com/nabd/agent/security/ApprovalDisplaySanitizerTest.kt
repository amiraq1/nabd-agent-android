package com.nabd.agent.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The approval dialog is the last line of defence, so what it renders must mean the same thing
 * the user reads. Bidi controls and IDN homographs let a hostile page make a fetch to
 * `attacker.tld` look like a fetch to a site the user trusts.
 */
class ApprovalDisplaySanitizerTest {

    @Test
    fun bidiOverrideAndIsolatesAreNeutralised() {
        val spoofed = "https://www.google.com/\u202Emoc.live//:sptth"
        val cleaned = ApprovalDisplaySanitizer.sanitizeForDisplay(spoofed)

        assertFalse("بقي محرف تجاوز اتجاه", cleaned.contains('\u202E'))
        assertTrue("لم يُستبدل المحرف بمحرف بديل", cleaned.contains('\uFFFD'))
        assertFalse(cleaned.contains("google.com/\u202E"))

        val mixed = "a\u2066b\u2069c\u061Cd\u200Fe"
        val cleanedMixed = ApprovalDisplaySanitizer.sanitizeForDisplay(mixed)
        assertEquals("a\uFFFDb\uFFFDc\uFFFDd\uFFFDe", cleanedMixed)
        listOf('\u2066', '\u2069', '\u061C', '\u200E', '\u200F').forEach { control ->
            assertFalse("لم يُستبدل $control", cleanedMixed.contains(control))
        }
    }

    @Test
    fun controlCharsAndLongValuesAreBounded() {
        val cleaned = ApprovalDisplaySanitizer.sanitizeForDisplay("a\u0000b\nc\td\u007F")
        assertEquals("a\uFFFDb\uFFFDc\uFFFDd\uFFFD", cleaned)
        listOf('\u0000', '\n', '\t', '\u007F').forEach { control ->
            assertFalse("لم يُستبدل $control", cleaned.contains(control))
        }

        val bounded = ApprovalDisplaySanitizer.sanitizeForDisplay("x".repeat(5_000), maxChars = 100)
        assertEquals(101, bounded.length)
        assertTrue("لا توجد علامة اقتطاع", bounded.endsWith("…"))

        val exactlyAtLimit = ApprovalDisplaySanitizer.sanitizeForDisplay("y".repeat(10), maxChars = 10)
        assertEquals(10, exactlyAtLimit.length)
        assertFalse(exactlyAtLimit.endsWith("…"))
    }

    @Test
    fun idnHomographHostIsRevealedAsPunycode() {
        // "gооgle.com" with two Cyrillic 'о' (U+043E), not Latin 'o'.
        val host = ApprovalDisplaySanitizer.extractTargetHost("https://g\u043E\u043Egle.com/path")

        assertNotNull("تعذّر استخراج المضيف", host)
        assertTrue("المضيف ليس بصيغة punycode الصريحة: $host", host!!.startsWith("xn--"))
        assertNotEquals("google.com", host)
    }

    @Test
    fun invalidUrlReturnsNullHost() {
        assertNull(ApprovalDisplaySanitizer.extractTargetHost("not a url"))
        assertNull(ApprovalDisplaySanitizer.extractTargetHost("javascript:alert(1)"))
        assertNull(ApprovalDisplaySanitizer.extractTargetHost(""))
    }

    @Test
    fun plainUrlHostIsReturnedUnchanged() {
        assertEquals(
            "example.com",
            ApprovalDisplaySanitizer.extractTargetHost("https://example.com/a/b?c=d")
        )
    }
}
