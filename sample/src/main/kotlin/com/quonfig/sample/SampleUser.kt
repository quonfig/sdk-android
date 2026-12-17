package com.quonfig.sample

import com.quonfig.android.QuonfigContext

/** The two users the sample switches between with `updateContext`. */
internal enum class SampleUser(
    val key: String,
    val email: String,
) {
    ALICE("alice", "alice@example.test"),
    BOB("bob", "bob@example.test"),
    ;

    /** Every named context gets a `key`: targeting matches on `user.key`. */
    val context: QuonfigContext
        get() =
            QuonfigContext
                .Builder()
                .context("user") {
                    put("key", key)
                    put("email", email)
                }.context("device") {
                    put("key", "sample-device")
                    put("platform", "android")
                }.build()

    val other: SampleUser get() = if (this == ALICE) BOB else ALICE
}
