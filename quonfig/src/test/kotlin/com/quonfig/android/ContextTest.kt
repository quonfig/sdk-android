package com.quonfig.android

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest
import java.util.Base64

/**
 * Context canonical JSON, base64url, path segment and fingerprint (plan
 * section 7 "Context encoding", TDD step 1).
 *
 * The canonical JSON is owned by Kotlin: the requirement is determinism and
 * that api-delivery decodes it, not byte equality with Swift. The plain-ASCII
 * vectors below happen to equal Swift's bytes (`FoundationTests.swift`).
 */
class ContextTest {
    private fun ctx(vararg namespaces: Pair<String, Map<String, ContextValue>>) = QuonfigContext(mapOf(*namespaces))

    private fun json(c: QuonfigContext) = String(c.canonicalJson(), Charsets.UTF_8)

    // Golden vectors

    @Test
    fun singleNamespaceGoldenVector() {
        val c = ctx("user" to mapOf("key" to ContextValue.Str("u_1")))
        assertEquals("""{"user":{"key":"u_1"}}""", json(c))
        assertEquals("eyJ1c2VyIjp7ImtleSI6InVfMSJ9fQ", c.encodedPathSegment())
    }

    @Test
    fun keysSortedAtBothLevelsWithNoWhitespace() {
        val c =
            ctx(
                "user" to mapOf("b" to ContextValue.Str("2"), "a" to ContextValue.Str("1")),
                "device" to mapOf("os" to ContextValue.Str("Android")),
            )
        assertEquals("""{"device":{"os":"Android"},"user":{"a":"1","b":"2"}}""", json(c))
    }

    @Test
    fun everyValueTypeGoldenVector() {
        val c =
            ctx(
                "user" to
                    mapOf(
                        "key" to ContextValue.Str("u_1"),
                        "n" to ContextValue.IntV(7),
                        "neg" to ContextValue.IntV(-9_007_199_254_740_993),
                        "on" to ContextValue.Bool(true),
                        "off" to ContextValue.Bool(false),
                        "ratio" to ContextValue.Dbl(1.5),
                        "whole" to ContextValue.Dbl(2.0),
                        "tags" to ContextValue.StrList(listOf("a", "b")),
                        "empty" to ContextValue.StrList(emptyList()),
                    ),
            )
        assertEquals(
            """{"user":{"empty":[],"key":"u_1","n":7,"neg":-9007199254740993,"off":false,""" +
                """"on":true,"ratio":1.5,"tags":["a","b"],"whole":2}}""",
            json(c),
        )
    }

    /** Same bytes as Swift `FoundationTests.testNonFiniteDoublesEncodeAsNull`. */
    @Test
    fun nonFiniteDoublesEncodeAsNull() {
        val c =
            ctx(
                "user" to
                    mapOf(
                        "key" to ContextValue.Str("u_1"),
                        "nan" to ContextValue.Dbl(Double.NaN),
                        "inf" to ContextValue.Dbl(Double.POSITIVE_INFINITY),
                        "negInf" to ContextValue.Dbl(Double.NEGATIVE_INFINITY),
                        "ok" to ContextValue.Dbl(1.5),
                    ),
            )
        assertEquals("""{"user":{"inf":null,"key":"u_1","nan":null,"negInf":null,"ok":1.5}}""", json(c))
        assertEquals(64, c.defaultFingerprint().length)
        assertFalse(c.encodedPathSegment().isEmpty())
    }

    @Test
    fun stringEscapingIsStandardJsonAndDoesNotEscapeSlash() {
        val c = ctx("u" to mapOf("s" to ContextValue.Str("a/b\"c\\d\n\t\r\b\u000c\u0001é😀")))
        assertEquals("{\"u\":{\"s\":\"a/b\\\"c\\\\d\\n\\t\\r\\b\\f\\u0001é😀\"}}", json(c))
    }

    @Test
    fun loneSurrogateIsEscapedNotReplaced() {
        val c = ctx("u" to mapOf("s" to ContextValue.Str("x\uD800y")))
        assertEquals("""{"u":{"s":"x\ud800y"}}""", json(c))
    }

    /** UTF-16 unit order would put U+1F600 first; code-point order puts U+FF61 first. */
    @Test
    fun keysSortByCodePointNotUtf16Unit() {
        val astral = "😀" // U+1F600
        val bmpHigh = "｡" // U+FF61, a larger UTF-16 unit than 0xD83D, a smaller code point
        val c = ctx("u" to mapOf(astral to ContextValue.IntV(1), bmpHigh to ContextValue.IntV(2)))
        assertEquals("{\"u\":{\"$bmpHigh\":2,\"$astral\":1}}", json(c))
    }

    @Test
    fun doubleFormatIsDeterministicAndValidJson() {
        val values = listOf(0.1, -0.0, 1e21, 1e-7, 123456.789, 9_007_199_254_740_992.0, Double.MIN_VALUE, Double.MAX_VALUE)
        for (v in values) {
            val c = ctx("u" to mapOf("d" to ContextValue.Dbl(v)))
            val a = json(c)
            assertEquals(a, json(ctx("u" to mapOf("d" to ContextValue.Dbl(v)))))
            val parsed = JSONObject(a).getJSONObject("u").getDouble("d")
            assertEquals("round trip of $v via $a", v, parsed, 0.0)
        }
        assertEquals("""{"u":{"d":0}}""", json(ctx("u" to mapOf("d" to ContextValue.Dbl(-0.0)))))
    }

    @Test
    fun canonicalJsonIsIndependentOfInsertionOrder() {
        val a = ctx("user" to linkedMapOf("b" to ContextValue.Str("2"), "a" to ContextValue.Str("1")))
        val b = ctx("user" to linkedMapOf("a" to ContextValue.Str("1"), "b" to ContextValue.Str("2")))
        assertTrue(a.canonicalJson().contentEquals(b.canonicalJson()))
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
    }

    // base64url

    @Test
    fun base64UrlMatchesJdkUrlEncoderWithoutPadding() {
        val jdk = Base64.getUrlEncoder().withoutPadding()
        val rnd = java.util.Random(42)
        for (len in 0..64) {
            repeat(8) {
                val bytes = ByteArray(len).also { rnd.nextBytes(it) }
                assertEquals(jdk.encodeToString(bytes), base64UrlEncode(bytes))
            }
        }
        val plusProne = byteArrayOf(0xFB.toByte(), 0xFF.toByte(), 0xBF.toByte(), 0xFE.toByte(), 0xFF.toByte())
        val enc = base64UrlEncode(plusProne)
        assertFalse(enc.contains('+') || enc.contains('/') || enc.contains('='))
    }

    @Test
    fun pathSegmentHasOnlyUnreservedCharacters() {
        val values = (0 until 50).associate { "ns$it" to mapOf("v" to ContextValue.Str("payload-$it-ÿþ")) }
        val seg = QuonfigContext(values).encodedPathSegment()
        assertTrue(seg, seg.all { it.isLetterOrDigit() && it.code < 128 || it in "-._~" })
    }

    @Test
    fun percentEncodeEscapesEverythingOutsideUnreserved() {
        assertEquals("aZ09-._~%2B%2F%3D%20%C3%A9", percentEncodeUnreserved("aZ09-._~+/= é"))
    }

    /** api-delivery tries URL (padded), Std, then RawURL (`eval_context.go`); one must decode the token. */
    @Test
    fun serverDecodersRoundTripTheToken() {
        val contexts =
            listOf(
                ctx("user" to mapOf("key" to ContextValue.Str("u_1"), "n" to ContextValue.IntV(7), "on" to ContextValue.Bool(true))),
                ctx("u" to mapOf("s" to ContextValue.Str("é😀/?&"))),
                ctx("a" to mapOf("x" to ContextValue.Str("1")), "bb" to mapOf("y" to ContextValue.Dbl(0.25))),
            )
        for (c in contexts) {
            val token = c.encodedPathSegment()
            val decoded =
                listOf(
                    { Base64.getUrlDecoder().decode(token.padEnd((token.length + 3) / 4 * 4, '=')) },
                    { Base64.getDecoder().decode(token) },
                    { Base64.getUrlDecoder().decode(token) },
                ).firstNotNullOfOrNull { runCatching(it).getOrNull() }!!
            assertTrue(decoded.contentEquals(c.canonicalJson()))
            val user = JSONObject(String(decoded, Charsets.UTF_8))
            assertEquals(c.contexts.keys, user.keys().asSequence().toSet())
        }
    }

    // Fingerprint

    @Test
    fun defaultFingerprintIsSha256HexOfCanonicalJson() {
        val c = ctx("user" to mapOf("key" to ContextValue.Str("u_1")))
        val expected =
            MessageDigest.getInstance("SHA-256").digest(c.canonicalJson()).joinToString("") { "%02x".format(it) }
        assertEquals(expected, c.defaultFingerprint())
        assertEquals(expected, ContextFingerprintFn.DEFAULT.fingerprint(c))
        assertEquals(64, expected.length)
    }

    @Test
    fun fingerprintIsOrderIndependentAndContextSensitive() {
        val a = ctx("user" to linkedMapOf("b" to ContextValue.Str("2"), "a" to ContextValue.Str("1")))
        val b = ctx("user" to linkedMapOf("a" to ContextValue.Str("1"), "b" to ContextValue.Str("2")))
        assertEquals(a.defaultFingerprint(), b.defaultFingerprint())
        val u1 = ctx("user" to mapOf("key" to ContextValue.Str("u_1")))
        val u2 = ctx("user" to mapOf("key" to ContextValue.Str("u_2")))
        assertNotEquals(u1.defaultFingerprint(), u2.defaultFingerprint())
    }

    @Test
    fun fingerprintIsInjectable() {
        val custom = ContextFingerprintFn { "constant-key" }
        assertEquals("constant-key", custom.fingerprint(ctx("user" to mapOf("key" to ContextValue.Str("u_1")))))
    }

    // Builders

    @Test
    fun javaStyleBuilderAndKotlinDslBuildTheSameContext() {
        val java =
            QuonfigContext
                .Builder()
                .put("user", "key", "u1")
                .put("user", "age", 42L)
                .put("user", "score", 0.5)
                .put("user", "beta", true)
                .put("user", "tags", listOf("a"))
                .put("device", "os", "Android")
                .build()
        val dsl =
            QuonfigContext
                .Builder()
                .context("user") {
                    put("key", "u1")
                    put("age", 42L)
                    put("score", 0.5)
                    put("beta", true)
                    put("tags", listOf("a"))
                }.context("device") { put("os", "Android") }
                .build()
        assertEquals(java, dsl)
        assertEquals(ContextValue.IntV(42), java.contexts["user"]!!["age"])
        assertEquals(
            listOf(
                ContextValue.Str("x"),
                ContextValue.IntV(1),
                ContextValue.Dbl(1.5),
                ContextValue.Bool(false),
                ContextValue.StrList(listOf("y")),
            ),
            listOf(ContextValue.of("x"), ContextValue.of(1L), ContextValue.of(1.5), ContextValue.of(false), ContextValue.of(listOf("y"))),
        )
    }

    @Test
    fun contextIsADefensiveCopy() {
        val inner = mutableMapOf<String, ContextValue>("key" to ContextValue.Str("u1"))
        val outer = mutableMapOf<String, Map<String, ContextValue>>("user" to inner)
        val c = QuonfigContext(outer)
        val before = c.defaultFingerprint()
        inner["key"] = ContextValue.Str("u2")
        outer["device"] = mapOf("os" to ContextValue.Str("x"))
        assertEquals(before, c.defaultFingerprint())
        assertEquals(setOf("user"), c.contexts.keys)
    }

    @Test
    fun contextCopiesStrListValuesPassedDirectly() {
        val list = mutableListOf("a")
        val c = QuonfigContext(mapOf("user" to mapOf("groups" to ContextValue.StrList(list))))
        val before = c.defaultFingerprint()
        list.add("b")
        assertEquals(before, c.defaultFingerprint())
        assertEquals(ContextValue.StrList(listOf("a")), c.contexts["user"]!!["groups"])
    }

    @Test
    fun contextsMapsRejectJavaStyleMutation() {
        val c = QuonfigContext.Builder().put("user", "key", "u1").build()

        @Suppress("UNCHECKED_CAST")
        val outer = c.contexts as MutableMap<String, Map<String, ContextValue>>
        assertThrows(UnsupportedOperationException::class.java) { outer["device"] = emptyMap() }
        @Suppress("UNCHECKED_CAST")
        val inner = c.contexts["user"] as MutableMap<String, ContextValue>
        assertThrows(UnsupportedOperationException::class.java) { inner["key"] = ContextValue.Str("u2") }
        assertEquals(ContextValue.Str("u1"), c.contexts["user"]!!["key"])
    }

    @Test
    fun kotlinIntAttributesWidenToLong() {
        val age: Int = 42
        val c =
            QuonfigContext
                .Builder()
                .context("user") { put("age", age) }
                .put("user", "n", age)
                .build()
        assertEquals(ContextValue.IntV(42L), c.contexts["user"]!!["age"])
        assertEquals(ContextValue.IntV(42L), c.contexts["user"]!!["n"])
    }
}
