package com.quonfig.android

import android.app.Application
import android.content.Context
import android.os.Build
import java.io.File

/** The current process, for the multi-process rules of plan section 9. */
internal object ProcessInfo {
    /** This process's name (`com.example.app`, `com.example.app:sync`), or null when it cannot be read. */
    fun currentName(): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) return Application.getProcessName()
        return try {
            val raw = File("/proc/self/cmdline").readBytes()
            val end = raw.indexOf(0.toByte()).let { if (it < 0) raw.size else it }
            String(raw, 0, end, Charsets.UTF_8).trim().takeIf { it.isNotEmpty() }
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Whether [processName] is the app's main process. An unknown name counts
     * as main, so the lifecycle observer is only skipped when we know better.
     */
    fun isMainProcess(
        context: Context,
        processName: String?,
    ): Boolean = processName == null || processName == context.applicationInfo.processName
}
