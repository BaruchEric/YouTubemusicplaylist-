package com.cratesync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WasmGoogleScopeGrantTest {
    @Test
    fun syntheticSuccessfulCredentialContainsEveryRequestedScope() {
        val granted = setOf(DRIVE_READ_ONLY_SCOPE, DRIVE_FILE_SCOPE, YOUTUBE_SCOPE)

        assertTrue(missingGoogleScopes(granted, drive = true, youtube = true).isEmpty())
    }

    @Test
    fun declinedGranularScopeIsReportedBeforeTokenIsStored() {
        val granted = setOf(DRIVE_READ_ONLY_SCOPE)

        assertEquals(
            setOf(DRIVE_FILE_SCOPE, YOUTUBE_SCOPE),
            missingGoogleScopes(granted, drive = true, youtube = true),
        )
    }
}
