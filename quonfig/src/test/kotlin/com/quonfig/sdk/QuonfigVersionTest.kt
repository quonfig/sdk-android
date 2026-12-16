package com.quonfig.sdk

import org.junit.Assert.assertEquals
import org.junit.Test

class QuonfigVersionTest {
    @Test
    fun versionMatchesTheGradleBuildVersion() {
        val expected = System.getProperty("quonfig.expectedSdkVersion")
        assertEquals(expected, QuonfigVersion.NAME)
    }
}
