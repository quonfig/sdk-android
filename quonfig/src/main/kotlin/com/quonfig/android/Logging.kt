package com.quonfig.android

/** Builds a log message only when the record passes the gate. A `fun interface`, so Kotlin and Java lambdas both fit. */
public fun interface QuonfigMessageSupplier {
    /** The message. */
    public fun get(): String
}

/**
 * A logger whose minimum level a Quonfig `log_level` config controls live
 * (sdk-swift `QuonfigLogger`). Each record is checked with [Quonfig.shouldLog]
 * on every call, so changing the config takes effect at once; a record that
 * passes goes to [sink] (`android.util.Log`, tag `Quonfig`, by default).
 *
 * A client evaluates on the server for its one context, so one `log_level`
 * config gives one threshold for every logger that names it.
 *
 * ```kotlin
 * val log = QuonfigLogger(quonfig, "log-level.my-app")
 * log.debug { "cache warm: $count entries" }   // built only when DEBUG passes
 * ```
 */
public class QuonfigLogger
    @JvmOverloads
    constructor(
        private val quonfig: Quonfig,
        private val loggerKey: String,
        sink: QuonfigLogSink? = null,
    ) {
        private val sink: QuonfigLogSink = sink ?: AndroidLogSink

        /** Emit [message] at [level] when the threshold allows it. */
        public fun log(
            level: QuonfigLogLevel,
            message: String,
        ) {
            if (quonfig.shouldLog(level, loggerKey)) emitSafely(sink, level, message)
        }

        /** Emit the supplied message at [level] when the threshold allows it; a suppressed record never builds it. */
        public fun log(
            level: QuonfigLogLevel,
            message: QuonfigMessageSupplier,
        ) {
            if (quonfig.shouldLog(level, loggerKey)) emitSafely(sink, level, message.get())
        }

        public fun trace(message: String): Unit = log(QuonfigLogLevel.TRACE, message)

        public fun trace(message: QuonfigMessageSupplier): Unit = log(QuonfigLogLevel.TRACE, message)

        public fun debug(message: String): Unit = log(QuonfigLogLevel.DEBUG, message)

        public fun debug(message: QuonfigMessageSupplier): Unit = log(QuonfigLogLevel.DEBUG, message)

        public fun info(message: String): Unit = log(QuonfigLogLevel.INFO, message)

        public fun info(message: QuonfigMessageSupplier): Unit = log(QuonfigLogLevel.INFO, message)

        public fun warn(message: String): Unit = log(QuonfigLogLevel.WARN, message)

        public fun warn(message: QuonfigMessageSupplier): Unit = log(QuonfigLogLevel.WARN, message)

        public fun error(message: String): Unit = log(QuonfigLogLevel.ERROR, message)

        public fun error(message: QuonfigMessageSupplier): Unit = log(QuonfigLogLevel.ERROR, message)

        public fun fatal(message: String): Unit = log(QuonfigLogLevel.FATAL, message)

        public fun fatal(message: QuonfigMessageSupplier): Unit = log(QuonfigLogLevel.FATAL, message)
    }
