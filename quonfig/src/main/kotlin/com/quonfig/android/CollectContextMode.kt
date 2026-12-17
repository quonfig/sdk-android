package com.quonfig.android

/**
 * How much of the evaluation context api-delivery records for the context
 * explorer. Sent as the `collectContextMode` query parameter on every
 * `eval-with-context` request (sdk-swift `CollectContextMode`).
 */
public enum class CollectContextMode(
    /** The query-parameter value api-delivery parses (`ParseCollectMode`), kept apart from the Kotlin name. */
    internal val wireValue: String,
) {
    /** Record nothing about the context. */
    NONE("NONE"),

    /** Record attribute names and types, never values. */
    SHAPE_ONLY("SHAPE_ONLY"),

    /** Record a periodic example context (the default). */
    PERIODIC_EXAMPLE("PERIODIC_EXAMPLE"),
}
