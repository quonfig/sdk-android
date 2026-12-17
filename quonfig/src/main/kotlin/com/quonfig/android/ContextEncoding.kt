package com.quonfig.android

import java.math.BigDecimal
import java.security.MessageDigest

// Context encoding (plan section 7). The canonical JSON is owned by this SDK:
// the requirements are determinism (same context, same bytes) and that
// api-delivery decodes it. Byte equality with sdk-swift is not a goal.
//
//   - object keys sorted by Unicode code point, at both levels
//   - no whitespace
//   - standard JSON string escaping; `/` is not escaped; non-ASCII is raw UTF-8;
//     a lone surrogate is written as a \uXXXX escape
//   - IntV prints as a plain integer
//   - a finite whole double with magnitude below 1e21 prints with no decimal
//     point (as JavaScript and Foundation do); other finite doubles use
//     Double.toString; NaN and infinities are null

/** Orders strings by Unicode code point, not UTF-16 unit. */
internal val codePointOrder: Comparator<String> =
    Comparator { a, b ->
        var i = 0
        var j = 0
        while (i < a.length && j < b.length) {
            val ca = a.codePointAt(i)
            val cb = b.codePointAt(j)
            if (ca != cb) return@Comparator ca.compareTo(cb)
            i += Character.charCount(ca)
            j += Character.charCount(cb)
        }
        (a.length - i).compareTo(b.length - j)
    }

/** The canonical JSON bytes (UTF-8) of this context. */
internal fun QuonfigContext.canonicalJson(): ByteArray {
    val sb = StringBuilder()
    sb.append('{')
    contexts.keys.sortedWith(codePointOrder).forEachIndexed { i, type ->
        if (i > 0) sb.append(',')
        writeJsonString(sb, type)
        sb.append(":{")
        val attrs = contexts.getValue(type)
        attrs.keys.sortedWith(codePointOrder).forEachIndexed { k, key ->
            if (k > 0) sb.append(',')
            writeJsonString(sb, key)
            sb.append(':')
            writeContextValue(sb, attrs.getValue(key))
        }
        sb.append('}')
    }
    sb.append('}')
    return sb.toString().toByteArray(Charsets.UTF_8)
}

/**
 * The path segment for `GET /api/v2/configs/eval-with-context/{ctx}`:
 * percent-encode(base64url(canonical JSON)).
 */
internal fun QuonfigContext.encodedPathSegment(): String = percentEncodeUnreserved(base64UrlEncode(canonicalJson()))

/** SHA-256 hex of the canonical context JSON. */
internal fun QuonfigContext.defaultFingerprint(): String = sha256Hex(canonicalJson())

private fun writeContextValue(
    sb: StringBuilder,
    value: ContextValue,
) {
    when (value) {
        is ContextValue.Str -> writeJsonString(sb, value.value)
        is ContextValue.IntV -> sb.append(value.value)
        is ContextValue.Dbl -> sb.append(formatJsonDouble(value.value))
        is ContextValue.Bool -> sb.append(value.value)
        is ContextValue.StrList -> {
            sb.append('[')
            value.value.forEachIndexed { i, s ->
                if (i > 0) sb.append(',')
                writeJsonString(sb, s)
            }
            sb.append(']')
        }
    }
}

internal fun formatJsonDouble(d: Double): String {
    if (d.isNaN() || d.isInfinite()) return "null"
    if (d == Math.rint(d) && Math.abs(d) < 1e21) return BigDecimal(d).toPlainString()
    return d.toString()
}

internal fun writeJsonString(
    sb: StringBuilder,
    s: String,
) {
    sb.append('"')
    var i = 0
    while (i < s.length) {
        val c = s[i]
        when {
            c == '"' -> sb.append("\\\"")
            c == '\\' -> sb.append("\\\\")
            c == '\n' -> sb.append("\\n")
            c == '\r' -> sb.append("\\r")
            c == '\t' -> sb.append("\\t")
            c == '\b' -> sb.append("\\b")
            c == '\u000c' -> sb.append("\\f")
            c < ' ' -> sb.append(unicodeEscape(c))
            Character.isHighSurrogate(c) && i + 1 < s.length && Character.isLowSurrogate(s[i + 1]) -> {
                sb.append(c).append(s[i + 1])
                i++
            }
            Character.isSurrogate(c) -> sb.append(unicodeEscape(c))
            else -> sb.append(c)
        }
        i++
    }
    sb.append('"')
}

private fun unicodeEscape(c: Char): String = "\\u" + c.code.toString(16).padStart(4, '0')

private const val BASE64_URL_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

/**
 * base64url without padding. Hand-written because `java.util.Base64` needs
 * API 26 and minSdk is 24 (plan section 3).
 */
internal fun base64UrlEncode(bytes: ByteArray): String {
    val sb = StringBuilder((bytes.size + 2) / 3 * 4)
    var i = 0
    while (i + 2 < bytes.size) {
        val n = (bytes[i].toInt() and 0xff shl 16) or (bytes[i + 1].toInt() and 0xff shl 8) or (bytes[i + 2].toInt() and 0xff)
        sb.append(BASE64_URL_ALPHABET[n ushr 18 and 63])
        sb.append(BASE64_URL_ALPHABET[n ushr 12 and 63])
        sb.append(BASE64_URL_ALPHABET[n ushr 6 and 63])
        sb.append(BASE64_URL_ALPHABET[n and 63])
        i += 3
    }
    when (bytes.size - i) {
        1 -> {
            val n = bytes[i].toInt() and 0xff shl 16
            sb.append(BASE64_URL_ALPHABET[n ushr 18 and 63])
            sb.append(BASE64_URL_ALPHABET[n ushr 12 and 63])
        }
        2 -> {
            val n = (bytes[i].toInt() and 0xff shl 16) or (bytes[i + 1].toInt() and 0xff shl 8)
            sb.append(BASE64_URL_ALPHABET[n ushr 18 and 63])
            sb.append(BASE64_URL_ALPHABET[n ushr 12 and 63])
            sb.append(BASE64_URL_ALPHABET[n ushr 6 and 63])
        }
    }
    return sb.toString()
}

/**
 * Percent-encodes everything outside the RFC 3986 unreserved set
 * (`A-Z a-z 0-9 - . _ ~`), as UTF-8. A no-op for base64url output, kept for
 * parity with sdk-swift: a raw `+` must never reach the server's path decoder.
 */
internal fun percentEncodeUnreserved(s: String): String {
    val sb = StringBuilder(s.length)
    for (b in s.toByteArray(Charsets.UTF_8)) {
        val c = b.toInt() and 0xff
        val ch = c.toChar()
        if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '-' || ch == '.' || ch == '_' || ch == '~') {
            sb.append(ch)
        } else {
            sb.append('%').append("0123456789ABCDEF"[c ushr 4]).append("0123456789ABCDEF"[c and 15])
        }
    }
    return sb.toString()
}

internal fun sha256Hex(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    val sb = StringBuilder(digest.size * 2)
    for (b in digest) {
        val v = b.toInt() and 0xff
        sb.append("0123456789abcdef"[v ushr 4]).append("0123456789abcdef"[v and 15])
    }
    return sb.toString()
}
