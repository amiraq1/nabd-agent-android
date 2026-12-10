package com.nabd.agent.security

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Makes approval-dialog text mean what it looks like.
 *
 * The dialog is the last line of defence, so it must not be possible for a hostile page to make
 * a fetch to `attacker.tld` render as a fetch to a trusted site. Two vectors are handled here:
 *
 *  - Bidi/control characters (U+202E, isolates, zero-width marks) reorder the rendered string
 *    so the visible host differs from the real one.
 *  - IDN homographs use look-alike non-Latin letters; canonicalising to punycode (`xn--…`) shows
 *    the user what will actually be contacted.
 */
object ApprovalDisplaySanitizer {

    private const val REPLACEMENT = "\uFFFD"
    private const val ELLIPSIS = "…"

    /** ASCII/C1 controls, Arabic letter mark, zero-width and bidi marks, bidi overrides/isolates, BOM. */
    private val FORBIDDEN = Regex(
        "[\\u0000-\\u001F\\u007F-\\u009F\\u061C\\u200B-\\u200F\\u202A-\\u202E\\u2060-\\u206F\\uFEFF]"
    )

    fun sanitizeForDisplay(raw: String, maxChars: Int = 2000): String {
        val cleaned = FORBIDDEN.replace(raw, REPLACEMENT)
        return if (cleaned.length <= maxChars) cleaned else cleaned.take(maxChars) + ELLIPSIS
    }

    /**
     * The host the request will actually contact, canonicalised by OkHttp (punycode for IDN).
     * Returns null when the string is not a valid http(s) URL.
     */
    fun extractTargetHost(rawUrl: String): String? =
        rawUrl.trim().toHttpUrlOrNull()?.host?.let { sanitizeForDisplay(it, maxChars = 255) }
}
