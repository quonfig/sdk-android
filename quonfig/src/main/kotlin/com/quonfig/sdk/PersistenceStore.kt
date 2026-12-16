package com.quonfig.sdk

/**
 * The last-known-good cache seam (sdk-swift `Persistence`), keyed by
 * `(envKey, context fingerprint)`. Init reads it on `Dispatchers.IO` and serves
 * a hit at once; every applied current-context fetch is saved. The file-backed
 * store under `noBackupFilesDir` is plan section 9 (a later PR); tests use an
 * in-memory one.
 *
 * Implementations must not throw for an ordinary miss, and must apply the
 * reject-older generation watermark on [save].
 */
internal interface PersistenceStore {
    fun load(
        envKey: String,
        fingerprint: String,
    ): EvalEnvelope?

    fun save(
        envelope: EvalEnvelope,
        envKey: String,
        fingerprint: String,
    )
}
