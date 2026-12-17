package com.quonfig.android

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.yaml.snakeyaml.Yaml
import java.io.File

/**
 * Drift guard for the typed-getter contract (qfg-zvyy), as sdk-javascript
 * `test/itd-getter-contract.test.js`. Client SDKs do not run the generated ITD
 * suite, so this reads the sibling integration-test-data checkout (CI pins it
 * to a tag) and
 *
 *  1. fails if a `getter.contract.*` fixture was added, removed or changed and
 *     [STORED] was not updated to match;
 *  2. runs every `getter.contract` row of get.yaml, get_or_raise.yaml and
 *     enabled.yaml against a store loaded through the real envelope decoder;
 *  3. fails on any row it cannot classify, so a new function or type in the
 *     ITD matrix is a red build here.
 *
 * ENV_VAR ("provided") rows are server-only: api-delivery omits those keys for
 * frontend keys (qfg-2agi.20), which the missing-key cases already cover.
 *
 * Mapping to this SDK's surface: a typed getter WITH a default calls the
 * getter (`json(key) ?: default` for JSON; `details(key, BOOL)` for BOOLEAN,
 * which has no default-taking getter). A row with NO default and every
 * get_or_raise row read `details(key, type)`: the absent value is a null
 * `value`, and a raise is `errorCode == TYPE_MISMATCH`.
 */
class ItdGetterContractTest {
    /** The ITD fixtures this SDK mirrors: name -> (type, stored value as in the ITD JSON). */
    private val stored: Map<String, Pair<String, Any?>> =
        mapOf(
            "bool" to ("bool" to true),
            "double" to ("double" to "3.9"),
            "double.huge" to ("double" to "1e300"),
            "double.malformed" to ("double" to "abc"),
            "double.unsafe" to ("double" to "9007199254740992"),
            "double.whole" to ("double" to "3.0"),
            "duration" to ("duration" to "PT30S"),
            "int" to ("int" to "30"),
            "int.malformed" to ("int" to "twelve"),
            "json" to ("json" to mapOf("a" to 1L)),
            "string" to ("string" to "fast"),
            "string.duration" to ("string" to "PT1S"),
            "string.false" to ("string" to "false"),
            "string.number" to ("string" to "3"),
            "string.true" to ("string" to "true"),
            "string_list" to ("string_list" to listOf("a", "b")),
        )

    private val prefix = "getter.contract."

    private fun itd(): File {
        val dir = Fixtures.itdDir()
        assumeTrue("no integration-test-data checkout", dir != null)
        return dir!!
    }

    @Test
    fun everyNonEnvVarFixtureIsInTheHandTable() {
        val configs = File(itd(), "data/integration-tests/configs")
        val fromItd =
            configs
                .listFiles { f -> f.name.startsWith(prefix) && f.name.endsWith(".json") }!!
                .map { normalize(Yaml().load<Map<String, Any?>>(it.readText())) as Map<*, *> }
                .mapNotNull { cfg ->
                    @Suppress("UNCHECKED_CAST")
                    val value = (((cfg["default"] as Map<*, *>)["rules"] as List<Map<*, *>>)[0]["value"]) as Map<*, *>
                    if (value["type"] == "provided") return@mapNotNull null
                    (cfg["key"] as String).removePrefix(prefix) to (value["type"] as String to value["value"])
                }.toMap()
        assertTrue(fromItd.isNotEmpty())
        assertEquals(stored.toSortedMap(), fromItd.toSortedMap())
    }

    @Test
    fun everyGetterContractRowPassesOnThePublicReadPaths() {
        val dir = itd()
        val rows = listOf("get.yaml", "get_or_raise.yaml", "enabled.yaml").flatMap { readRows(File(dir, "tests/eval/$it")) }
        assertTrue(rows.size > 100)
        val store = loadedStore()
        val failures = mutableListOf<String>()
        var ran = 0
        var serverOnly = 0
        for (row in rows) {
            val outcome =
                try {
                    run(store, row)
                } catch (e: Exception) {
                    "threw $e"
                }
            when (outcome) {
                SERVER_ONLY -> serverOnly++
                null -> ran++
                else -> failures.add("${row.where}: $outcome")
            }
        }
        assertEquals(failures.joinToString("\n"), emptyList<String>(), failures)
        assertTrue("ran $ran rows", ran > 150)
        assertTrue(serverOnly > 0)
    }

    /** Null on pass, [SERVER_ONLY] for a skipped row, else the failure. */
    private fun run(
        s: Store,
        row: Row,
    ): String? {
        val input = row.case["input"] as Map<*, *>
        val key = input["key"] as String
        val name = key.removePrefix(prefix)
        if (row.case.containsKey("env_vars") || name.startsWith("provided.")) return SERVER_ONLY
        if (name !in stored) return "unknown fixture $name"
        val expected = row.case["expected"] as Map<*, *>
        val fn = row.case["function"]
        val type = row.case["type"] as String?
        val hasDefault = input.containsKey("default")
        val default = input["default"]
        return when {
            fn == "enabled" -> check(expected["value"], s.isEnabled(key))
            fn == "get" && hasDefault -> {
                val got: Any? =
                    when (type) {
                        "STRING" -> s.string(key, default as String)
                        "INT" -> s.int(key, (default as Number).toLong())
                        "DOUBLE" -> s.double(key, (default as Number).toDouble())
                        "BOOLEAN" -> (s.details(key, QuonfigValueType.BOOL).value as QuonfigValue.Bool?)?.value ?: default
                        "STRING_LIST" -> {
                            @Suppress("UNCHECKED_CAST")
                            s.stringList(key, default as List<String>)
                        }
                        "JSON" -> s.json(key) ?: default
                        "DURATION" -> s.durationMillis(key, (default as Number).toLong())
                        else -> return "unknown type $type"
                    }
                check(if ("millis" in expected) expected["millis"] else expected["value"], got)
            }
            fn == "get" ->
                check(
                    if ("millis" in
                        expected
                    ) {
                        expected["millis"]
                    } else {
                        expected["value"]
                    },
                    typedPlain(s, key, type) ?: return "unknown type $type",
                )
            fn == "get_or_raise" -> {
                val valueType = valueType(type) ?: return "unknown type $type"
                if (expected["status"] == "raise") {
                    val code = s.details(key, valueType).errorCode
                    if (code == EvaluationErrorCode.TYPE_MISMATCH) null else "expected TYPE_MISMATCH for ${expected["error"]}, got $code"
                } else {
                    check(if ("millis" in expected) expected["millis"] else expected["value"], typedPlain(s, key, type))
                }
            }
            else -> "unknown function $fn"
        }
    }

    /** `details(key, type).value` as a plain value (durations in millis); null when absent. */
    private fun typedPlain(
        s: Store,
        key: String,
        type: String?,
    ): Any? {
        val t = valueType(type) ?: return null
        return when (val v = s.details(key, t).value) {
            null -> NO_VALUE
            is QuonfigValue.Str -> if (t == QuonfigValueType.DURATION) parseIsoDurationMillis(v.value) else v.value
            else -> v.toPlain()
        }
    }

    private fun QuonfigValue.toPlain(): Any? =
        when (this) {
            is QuonfigValue.Bool -> value
            is QuonfigValue.IntV -> value
            is QuonfigValue.Dbl -> value
            is QuonfigValue.Str -> value
            is QuonfigValue.StrList -> value
            is QuonfigValue.Json -> value
            QuonfigValue.Null -> null
        }

    private fun valueType(type: String?): QuonfigValueType? =
        when (type) {
            "STRING" -> QuonfigValueType.STRING
            "INT" -> QuonfigValueType.INT
            "DOUBLE" -> QuonfigValueType.DOUBLE
            "BOOLEAN" -> QuonfigValueType.BOOL
            "STRING_LIST" -> QuonfigValueType.STRING_LIST
            "JSON" -> QuonfigValueType.JSON
            "DURATION" -> QuonfigValueType.DURATION
            else -> null
        }

    private fun check(
        expected: Any?,
        got: Any?,
    ): String? {
        val want = normalize(expected)
        val have = normalize(if (got === NO_VALUE) null else got)
        return if (want == have) null else "expected $want, got $have"
    }

    /** Integral numbers as Long, other numbers as Double, recursively. */
    private fun normalize(v: Any?): Any? =
        when (v) {
            is Int, is Long, is Short, is Byte -> (v as Number).toLong()
            is java.math.BigInteger -> v.toLong()
            is Float -> v.toDouble()
            is Map<*, *> -> v.entries.associate { it.key to normalize(it.value) }
            is List<*> -> v.map(::normalize)
            else -> v
        }

    /** A store loaded from the ITD fixtures in api-delivery's wire form, through the real decoder. */
    private fun loadedStore(): Store {
        val evaluations = JSONObject()
        for ((name, tv) in stored) {
            val (type, value) = tv
            evaluations.put(
                prefix + name,
                JSONObject()
                    .put("value", JSONObject("""{"type":"$type","value":${wireJson(type, value)}}"""))
                    .put("configId", "cfg_$name")
                    .put("configType", "config")
                    .put("valueType", type)
                    .put("reason", "STATIC"),
            )
        }
        val body = """{"evaluations":$evaluations,"meta":{"version":"v","environment":"production"}}"""
        val decoded = EnvelopeDecoder.decode(body)
        assertEquals(emptyList<String>(), decoded.droppedKeys)
        return Store(CapturingLogSink()).also { it.apply(decoded.envelope) }
    }

    /**
     * api-delivery sends numeric strings in int/double fixtures as JSON
     * numbers; malformed ones ("twelve", "abc") stay strings.
     */
    private fun wireJson(
        type: String,
        value: Any?,
    ): String =
        when {
            (type == "int" || type == "double") && value is String && value.toDoubleOrNull()?.isFinite() == true -> value
            value is String -> JSONObject.quote(value)
            value is List<*> -> value.joinToString(",", "[", "]") { JSONObject.quote(it as String) }
            value is Map<*, *> -> JSONObject(value).toString()
            else -> value.toString()
        }

    private class Row(
        val where: String,
        val case: Map<*, *>,
    )

    private fun readRows(file: File): List<Row> {
        val doc = Yaml().load<Map<String, Any?>>(file.readText())
        val rows = mutableListOf<Row>()
        for (group in doc["tests"] as List<*>) {
            for (case in (group as Map<*, *>)["cases"] as List<*>) {
                val c = case as Map<*, *>
                val key = (c["input"] as? Map<*, *>)?.get("key") as? String ?: continue
                if (key.startsWith(prefix)) rows.add(Row("${file.name} \"${c["name"]}\"", c))
            }
        }
        return rows
    }

    private companion object {
        const val SERVER_ONLY = "server-only"
        val NO_VALUE = Any()
    }
}
