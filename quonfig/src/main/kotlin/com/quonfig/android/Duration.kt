package com.quonfig.android

/** The largest duration Quonfig accepts: `P36500D` (100 years), in milliseconds. */
internal const val MAX_DURATION_MILLIS: Long = 36_500L * 86_400_000L

/**
 * Parses a Quonfig ISO-8601 duration into milliseconds, or null when the
 * string is outside the shared grammar (`integration-test-data/tests/duration/grammar.yaml`):
 *
 *     ^P(?:\d+D)?(?:T(?:\d+H)?(?:\d+M)?(?:\d+(?:\.\d+)?S)?)?$
 *
 * plus: at least one component; no dangling `T`; a fraction only on `S`, at
 * most 9 fractional digits; total magnitude <= `P36500D`. ASCII digits only,
 * whole-string match. Exact integer arithmetic, rounded half up. A port of
 * sdk-swift `parseISODurationMillis`.
 */
internal fun parseIsoDurationMillis(s: String): Long? {
    var i = 0

    fun isDigit(c: Char) = c in '0'..'9'

    fun readInt(): Long? {
        val start = i
        var n = 0L
        var overflow = false
        while (i < s.length && isDigit(s[i])) {
            if (!overflow) {
                val digit = (s[i] - '0').toLong()
                if (n > (Long.MAX_VALUE - digit) / 10) overflow = true else n = n * 10 + digit
            }
            i++
        }
        return if (i == start || overflow) null else n
    }

    var total = 0L

    fun add(
        value: Long,
        unit: Long,
    ): Boolean {
        if (value > (Long.MAX_VALUE - total) / unit) return false
        total += value * unit
        return true
    }

    if (i >= s.length || s[i] != 'P') return null
    i++

    var fractionNanos = 0L
    var components = 0

    if (i < s.length && isDigit(s[i])) {
        val d = readInt() ?: return null
        if (i >= s.length || s[i] != 'D') return null
        i++
        if (!add(d, 86_400_000L)) return null
        components++
    }

    if (i < s.length && s[i] == 'T') {
        i++
        var timeComponents = 0
        var nextAllowed = 0 // 0 = H, 1 = M, 2 = S, 3 = none
        while (i < s.length) {
            val n = readInt() ?: return null
            if (i >= s.length) return null
            val fraction = StringBuilder()
            if (s[i] == '.') {
                i++
                while (i < s.length && isDigit(s[i])) {
                    fraction.append(s[i])
                    i++
                }
                if (fraction.isEmpty() || fraction.length > 9) return null
                if (i >= s.length || s[i] != 'S') return null
            }
            when {
                s[i] == 'H' && nextAllowed <= 0 -> {
                    if (!add(n, 3_600_000L)) return null
                    nextAllowed = 1
                }
                s[i] == 'M' && nextAllowed <= 1 -> {
                    if (!add(n, 60_000L)) return null
                    nextAllowed = 2
                }
                s[i] == 'S' && nextAllowed <= 2 -> {
                    if (!add(n, 1_000L)) return null
                    var nanos = 0L
                    for (k in 0 until 9) nanos = nanos * 10 + (if (k < fraction.length) (fraction[k] - '0').toLong() else 0L)
                    fractionNanos = nanos
                    nextAllowed = 3
                }
                else -> return null
            }
            i++
            timeComponents++
        }
        if (timeComponents == 0) return null // dangling T
        components += timeComponents
    }

    if (i != s.length || components == 0) return null
    if (total > MAX_DURATION_MILLIS || (total == MAX_DURATION_MILLIS && fractionNanos > 0)) return null
    return total + (fractionNanos + 500_000L) / 1_000_000L
}
