package com.quonfig.sdk

/**
 * How much of the evaluation context api-delivery records for the context
 * explorer. Sent as the `collectContextMode` query parameter on every
 * `eval-with-context` request (sdk-swift `CollectContextMode`).
 */
public enum class CollectContextMode {
    /** Record nothing about the context. */
    NONE,

    /** Record attribute names and types, never values. */
    SHAPE_ONLY,

    /** Record a periodic example context (the default). */
    PERIODIC_EXAMPLE,
}
