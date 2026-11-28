package com.cratesync.platform

import java.net.Socket
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

class DesktopAuthLoopbackTest {
    @Test
    fun callbackRequiresExactOriginAndNonce() = runBlocking {
        val server = testServer(requireAccessToken = true)
        try {
            server.start()
            val callback = async { server.awaitCallback() }
            val wrongOrigin = post(server, callbackBody(server, nonce = "wrong"), origin = "http://localhost:9999")
            assertEquals(403, wrongOrigin)
            assertFalse(callback.isCompleted)

            val wrongNonce = post(server, callbackBody(server, nonce = "wrong"))
            assertEquals(403, wrongNonce)
            assertFalse(callback.isCompleted)

            val accepted = post(server, callbackBody(server, nonce = TEST_NONCE))
            assertEquals(200, accepted)
            val result = callback.await()
            assertEquals("firebase-id-token", result.firebaseIdToken)
            assertEquals("google-access-token", result.googleAccessToken)
            assertEquals("uid-1", result.uid)
            assertEquals("person@example.com", result.email)
        } finally {
            server.close()
        }
    }

    @Test
    fun callbackRejectsOversizedBodyBeforeParsing() {
        val server = testServer(requireAccessToken = false)
        try {
            server.start()
            val status = post(
                server,
                body = "{}",
                declaredLength = 32 * 1024 + 1L,
            )
            assertEquals(413, status)
        } finally {
            server.close()
        }
    }

    @Test
    fun callbackCancellationClosesTheListener() = runBlocking {
        val server = testServer(requireAccessToken = false)
        server.start()
        try {
            val result = withTimeoutOrNull(100) { server.awaitCallback() }
            assertNull(result)
            assertTrue(server.isClosedForTests)
        } finally {
            server.close()
        }
    }

    @Test
    fun tokenCacheExpiresAtBoundAndPreservesFreshValue() {
        val token = TimedDesktopToken("memory-only", expiresAtMillis = 1_000L)
        assertEquals("memory-only", desktopTokenIfFresh(token, nowMillis = 999L))
        assertNull(desktopTokenIfFresh(token, nowMillis = 1_000L))
        assertNull(desktopTokenIfFresh(token, nowMillis = 10_000L))
    }

    @Test
    fun browserFlowServesFirebaseBridgeOnAnAuthorizedLoopbackPort() = runBlocking {
        var openedUrl: String? = null
        var page: String? = null
        val opener = object : PlatformUrlOpener {
            override fun openUrl(url: String) {
                openedUrl = url
                val connection = URL(url).openConnection() as HttpURLConnection
                try {
                    connection.connectTimeout = 2_000
                    connection.readTimeout = 2_000
                    assertEquals(200, connection.responseCode)
                    page = connection.inputStream.use { it.readBytes().toString(StandardCharsets.UTF_8) }
                } finally {
                    connection.disconnect()
                }
            }
        }
        val auth = DesktopInMemoryAuth(opener, callbackTimeoutMillis = 1_000)
        runCatching { auth.signInGoogle(requestDrive = true) }
        val url = openedUrl ?: error("The system-browser opener was not called")
        assertTrue(Regex("http://localhost:(3000|3001|3002)/").matches(url))
        assertTrue(page.orEmpty().contains("initializeAppCheck"))
        assertTrue(page.orEmpty().contains("getToken(appCheck, false)"))
        assertTrue(page.orEmpty().contains("Retry browser verification"))
        assertTrue(page.orEmpty().contains("inMemoryPersistence"))
        assertTrue(page.orEmpty().contains("/callback"))
    }

    @Test
    fun signOutCancelsPendingBrowserAttempt() = runBlocking {
        val opened = CompletableDeferred<Unit>()
        val opener = object : PlatformUrlOpener {
            override fun openUrl(url: String) {
                opened.complete(Unit)
            }
        }
        val auth = DesktopInMemoryAuth(opener, callbackTimeoutMillis = 30_000)
        val pending = async { runCatching { auth.signInGoogle(requestDrive = true) } }
        withTimeoutOrNull(2_000) { opened.await() } ?: error("Browser opener was not called")
        auth.signOut()
        val outcome = pending.await()
        assertTrue(outcome.isFailure)
        assertNull(auth.user.value)
    }

    private fun testServer(requireAccessToken: Boolean) = DesktopAuthLoopbackServer(
        pageHtml = "<html>desktop auth test</html>",
        expectedNonce = TEST_NONCE,
        requireGoogleAccessToken = requireAccessToken,
        portCandidates = intArrayOf(0),
    )

    private fun callbackBody(server: DesktopAuthLoopbackServer, nonce: String): String =
        """{"nonce":"$nonce","idToken":"firebase-id-token","accessToken":"google-access-token","uid":"uid-1","email":"person@example.com","displayName":"Person"}"""

    private fun post(
        server: DesktopAuthLoopbackServer,
        body: String,
        origin: String = server.origin,
        declaredLength: Long? = null,
    ): Int {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        val port = server.origin.substringAfterLast(':').toInt()
        return Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 2_000
            val length = declaredLength ?: bytes.size.toLong()
            val request = buildString {
                append("POST /callback HTTP/1.1\r\n")
                append("Host: ${server.origin.removePrefix("http://")}\r\n")
                append("Origin: $origin\r\n")
                append("Content-Type: application/json\r\n")
                append("Content-Length: $length\r\n")
                append("Connection: close\r\n\r\n")
            }.toByteArray(StandardCharsets.US_ASCII)
            val output = socket.getOutputStream()
            output.write(request)
            output.write(bytes)
            output.flush()
            socket.shutdownOutput()
            val response = socket.getInputStream().readBytes().toString(StandardCharsets.UTF_8)
            response.lineSequence().first().split(' ').getOrNull(1)?.toInt()
                ?: error("Malformed HTTP response")
        }
    }

    private companion object {
        const val TEST_NONCE = "nonce-for-test-only"
    }
}
