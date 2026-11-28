package com.cratesync

/**
 * OAuth access tokens are deliberately kept in this short-lived, in-memory holder.
 * Firebase ID tokens are managed separately by Firebase Auth and are never persisted
 * by the Wasm client either.
 */
internal class WasmAuthTokenState {
    private var drive: Token? = null
    private var youtube: Token? = null

    fun setDriveToken(value: String, issuedAtMs: Long) {
        drive = Token(value, issuedAtMs)
    }

    fun setYouTubeToken(value: String, issuedAtMs: Long) {
        youtube = Token(value, issuedAtMs)
    }

    fun driveAccessToken(nowMs: Long): String? = validToken(drive, nowMs).also {
        if (it == null) drive = null
    }

    fun youtubeAccessToken(nowMs: Long): String? = validToken(youtube, nowMs).also {
        if (it == null) youtube = null
    }

    fun hasDriveToken(nowMs: Long): Boolean = driveAccessToken(nowMs) != null

    fun hasYouTubeToken(nowMs: Long): Boolean = youtubeAccessToken(nowMs) != null

    fun clear() {
        drive = null
        youtube = null
    }

    private fun validToken(token: Token?, nowMs: Long): String? {
        if (token == null || token.value.isBlank()) return null
        return token.value.takeIf { nowMs - token.issuedAtMs < ACCESS_TOKEN_LIFETIME_MS }
    }

    private data class Token(
        val value: String,
        val issuedAtMs: Long,
    )

    companion object {
        // Google OAuth access tokens normally live for one hour. Keep a conservative
        // 50-minute boundary so callers do not start a transfer with a nearly expired token.
        const val ACCESS_TOKEN_LIFETIME_MS: Long = 50L * 60L * 1000L
    }
}
