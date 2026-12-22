package com.keyfall.app.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckerTest {
    @Test
    fun semverComparisonHandlesStandardAndPrefixedVersions() {
        assertTrue(UpdateChecker.isNewerVersion("v1.2", "1.1"))
        assertTrue(UpdateChecker.isNewerVersion("v1.10", "1.2"))
        assertTrue(UpdateChecker.isNewerVersion("v2.0.0", "1.9.5"))
        assertFalse(UpdateChecker.isNewerVersion("v1.1", "1.1"))
        assertFalse(UpdateChecker.isNewerVersion("v1.0", "1.1"))
        assertFalse(UpdateChecker.isNewerVersion("1.1.0", "1.1"))
    }
}
