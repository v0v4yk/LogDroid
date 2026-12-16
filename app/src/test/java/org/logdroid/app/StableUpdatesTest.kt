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

    @Test fun recognizesOldAndVersionedReleaseApks() {
        assertTrue(isUploadedReleaseApk("LogDroid.apk", "uploaded"))
        assertTrue(isUploadedReleaseApk("LogDroid-1.0.0.apk", "uploaded"))

        // Earlier packages could use a version in the filename different from the release tag.
        assertTrue(isNewerStableVersion("v1.0.0", "0.1.0"))
        assertTrue(isUploadedReleaseApk("LogDroid-0.1.0.apk", "uploaded"))
    }

    @Test fun rejectsNonReleaseAssetsAndIncompleteUploads() {
        for (name in listOf(
            "LogDroid-1.0.0-debug.apk",
            "LogDroid-1.0.0-unsigned.apk",
            "LogDroid-1.0.0.apk.sha256",
            "LogDroid-1.0.0-beta.1.apk",
            "Other-1.0.0.apk"
        )) {
            assertFalse(name, isUploadedReleaseApk(name, "uploaded"))
        }
        assertFalse(isUploadedReleaseApk("LogDroid-1.0.0.apk", "starter"))
    }
}
