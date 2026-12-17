package com.quonfig.android

import android.util.Log
import java.util.Collections

/** Keeps every SDK log line (and mirrors it to logcat for the CI artifact). */
internal class RecordingLogSink : QuonfigLogSink {
    val lines: MutableList<Pair<QuonfigLogLevel, String>> = Collections.synchronizedList(mutableListOf())

    override fun emit(
        level: QuonfigLogLevel,
        message: String,
    ) {
        lines.add(level to message)
        Log.i("QuonfigSmoke", "$level $message")
    }

    fun any(
        level: QuonfigLogLevel,
        substring: String,
    ): Boolean = synchronized(lines) { lines.any { it.first == level && it.second.contains(substring) } }
}
