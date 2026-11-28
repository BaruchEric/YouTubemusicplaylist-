package com.cratesync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class WasmAuthTokenStateTest {
    @Test
    fun expiredGoogleAccessTokensAreUnavailableAndLoseTheirScope() {
        val state = WasmAuthTokenState()
        state.setDriveToken("drive-token", issuedAtMs = 1_000L)

        assertEquals("drive-token", state.driveAccessToken(nowMs = 1_000L))
        assertNull(
            state.driveAccessToken(
                nowMs = 1_000L + WasmAuthTokenState.ACCESS_TOKEN_LIFETIME_MS + 1L,
            ),
        )
        assertFalse(state.hasDriveToken(nowMs = 1_000L + WasmAuthTokenState.ACCESS_TOKEN_LIFETIME_MS + 1L))
    }

    @Test
    fun clearingCredentialsRemovesDriveAndYouTubeTokensTogether() {
        val state = WasmAuthTokenState()
        state.setDriveToken("drive-token", issuedAtMs = 1_000L)
        state.setYouTubeToken("youtube-token", issuedAtMs = 1_000L)

        state.clear()

        assertNull(state.driveAccessToken(nowMs = 1_001L))
        assertNull(state.youtubeAccessToken(nowMs = 1_001L))
        assertFalse(state.hasDriveToken(nowMs = 1_001L))
        assertFalse(state.hasYouTubeToken(nowMs = 1_001L))
    }
}
