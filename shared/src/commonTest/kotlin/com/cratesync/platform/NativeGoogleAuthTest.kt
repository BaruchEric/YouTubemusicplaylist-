package com.cratesync.platform

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class NativeGoogleAuthTest {
    @Test
    fun nativeSessionChecksIdentityScopesAttestationAndExpiry() = runTest {
        var time = 0L
        var uid = "a"
        var withholdDrive = false
        var exchanges = 0
        val http = HttpClient(MockEngine { request ->
            assertEquals("app-attestation", request.headers["X-Firebase-AppCheck"])
            assertEquals("com.cratesync.app", request.headers["X-Ios-Bundle-Identifier"])
            assertEquals("app-key", request.url.parameters["key"])
            val body = when (request.url.host) {
                "identitytoolkit.googleapis.com" -> {
                    exchanges++
                    """{"localId":"$uid","email":"$uid@example.test","idToken":"id-$uid","expiresIn":"3600","refreshToken":"refresh-$uid"}"""
                }
                "securetoken.googleapis.com" -> """{"id_token":"renewed","expires_in":"3600","refresh_token":"renewed-refresh"}"""
                else -> error("Unexpected endpoint")
            }
            respond(body, headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
        })
        try {
            val auth = NativeGoogleAuth("app-key", mapOf("X-Ios-Bundle-Identifier" to "com.cratesync.app"),
                { "app-attestation" }, { scopes ->
                    GoogleGrant("google-$uid", if (withholdDrive) scopes - GoogleScopes.drive else scopes, 3600)
                }, http, { time })
            auth.signInGoogle(requestDrive = true)
            assertEquals("google-a", auth.getDriveAccessToken())
            assertEquals("id-a", auth.getFirebaseIdToken())
            assertNull(auth.getYouTubeAccessToken())

            uid = "b"
            assertFailsWith<IllegalStateException> { auth.requestAdditionalScopes(youtube = true) }
            assertEquals("a", auth.user.value?.uid)
            assertNull(auth.getYouTubeAccessToken())
            assertEquals("google-a", auth.getDriveAccessToken())

            withholdDrive = true
            assertFailsWith<IllegalStateException> { auth.requestAdditionalScopes(drive = true) }
            assertEquals(2, exchanges)
            auth.signInGoogle(requestYouTube = true)
            assertEquals("b", auth.user.value?.uid)
            assertNull(auth.getDriveAccessToken())
            assertEquals("google-b", auth.getYouTubeAccessToken())
            time += 3_550_000
            assertNull(auth.getYouTubeAccessToken())
            assertEquals("renewed", auth.getFirebaseIdToken())
            auth.signOut()
            assertNull(auth.user.value)
            assertNull(auth.getFirebaseIdToken())
        } finally {
            http.close()
        }
    }
}
