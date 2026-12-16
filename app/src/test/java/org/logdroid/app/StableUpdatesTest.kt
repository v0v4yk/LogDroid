package org.logdroid.app

import org.junit.Assert.*
import org.junit.Test

class StableUpdatesTest {
    @Test fun comparesNumericStableVersions() {
        assertTrue(isNewerStableVersion("v0.10.0", "0.9.9"))
        assertTrue(isNewerStableVersion("v1.0.0", "0.99.99"))
        assertFalse(isNewerStableVersion("v0.1.0", "0.1.0"))
        assertFalse(isNewerStableVersion("v0.1.0", "0.1.1"))
    }

    @Test fun rejectsPrereleasesAndMalformedTags() {
        for (tag in listOf("v2.0.0-beta.1", "nightly", "v2.00.0", "v2.0.0/../other", "v9999999999.1.0")) {
            assertFalse(isNewerStableVersion(tag, "0.1.0"))
        }
    }
}
