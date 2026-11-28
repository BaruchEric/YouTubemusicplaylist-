package com.cratesync.server

import io.ktor.client.request.get
import io.ktor.client.request.head
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CrateSyncServerTest {
    private val sampleRelease = "a".repeat(64)
    private val legacyRelease = "b".repeat(64)

    @Test
    fun healthAndAiAuthGuardRoutesWork() = testApplication {
        application {
            crateSyncServerModule(webDir = null, legacyStudioDir = null)
        }

        val health = client.get("/api/health")
        assertEquals(HttpStatusCode.OK, health.status)
        assertTrue(health.bodyAsText().contains("\"status\":\"ok\""))

        val unauthMeta = client.post("/api/metadata/suggest") {
            contentType(ContentType.Application.Json)
            setBody("""{"tracks":[]}""")
        }
        assertEquals(HttpStatusCode.Unauthorized, unauthMeta.status)

        val unauthGenre = client.post("/api/genres/classify") {
            contentType(ContentType.Application.Json)
            setBody("""{"tracks":[]}""")
        }
        assertEquals(HttpStatusCode.Unauthorized, unauthGenre.status)
    }

    @Test
    fun versionedWebReleaseHostingPinsAssetsRedirectsStudioAndBlocksTraversal() {
        val tempRoot = Files.createTempDirectory("cratesync-web-test")
        try {
            val releasesDir = Files.createDirectories(tempRoot.resolve("web/releases"))
            val releaseDir = Files.createDirectories(releasesDir.resolve(sampleRelease))
            val currentLink = tempRoot.resolve("web/current")
            Files.createSymbolicLink(currentLink, releaseDir)

            val wasmBytes = byteArrayOf(0x00, 0x61, 0x73, 0x6D, 0x01, 0x00, 0x00, 0x00)
            Files.writeString(
                releaseDir.resolve("index.html"),
                "<!doctype html><html><head><title>CrateSync</title></head><body><script src=\"cratesyncWeb.js\"></script></body></html>",
            )
            Files.writeString(releaseDir.resolve("cratesyncWeb.js"), "console.log('cratesync');")
            Files.writeString(releaseDir.resolve("firebase-applet-config.json"), """{"projectId":"test"}""")
            Files.write(releaseDir.resolve("app.wasm"), wasmBytes)
            Files.writeString(tempRoot.resolve("secret.txt"), "do-not-leak")

            val legacyStudioDir = Files.createDirectories(tempRoot.resolve("studio/releases/$legacyRelease"))
            Files.write(legacyStudioDir.resolve("old.wasm"), wasmBytes)

            testApplication {
                application {
                    crateSyncServerModule(
                        webDir = currentLink,
                        legacyStudioDir = tempRoot.resolve("studio"),
                    )
                }

                val root = client.get("/")
                assertEquals(HttpStatusCode.OK, root.status)
                assertEquals("no-store", root.headers[HttpHeaders.CacheControl])
                assertEquals("nosniff", root.headers["X-Content-Type-Options"])
                assertTrue(root.bodyAsText().contains("<base href=\"/releases/$sampleRelease/\">"))

                val headRoot = client.head("/")
                assertEquals(HttpStatusCode.OK, headRoot.status)
                assertEquals("no-store", headRoot.headers[HttpHeaders.CacheControl])

                val wasm = client.get("/releases/$sampleRelease/app.wasm")
                assertEquals(HttpStatusCode.OK, wasm.status)
                assertEquals("application/wasm", wasm.contentType()?.withoutParameters()?.toString())
                assertTrue(wasm.headers[HttpHeaders.CacheControl].orEmpty().contains("immutable"))
                assertContentEquals(wasmBytes, wasm.bodyAsBytes())

                val config = client.get("/releases/$sampleRelease/firebase-applet-config.json")
                assertEquals(HttpStatusCode.OK, config.status)
                assertTrue(config.bodyAsText().contains("\"projectId\":\"test\""))

                val missing = client.get("/releases/$sampleRelease/does-not-exist.wasm")
                assertEquals(HttpStatusCode.NotFound, missing.status)
                assertEquals("text/plain", missing.contentType()?.withoutParameters()?.toString())

                val traversal = client.get("/releases/$sampleRelease/..%2F..%2Fsecret.txt")
                assertEquals(HttpStatusCode.NotFound, traversal.status)

                val noFollow = createClient { followRedirects = false }
                val studioRedirect = noFollow.get("/studio/")
                assertEquals(HttpStatusCode.MovedPermanently, studioRedirect.status)
                assertEquals("/", studioRedirect.headers[HttpHeaders.Location])

                val legacyAsset = client.get("/studio/releases/$legacyRelease/old.wasm")
                assertEquals(HttpStatusCode.OK, legacyAsset.status)
                assertEquals("application/wasm", legacyAsset.contentType()?.withoutParameters()?.toString())
                assertContentEquals(wasmBytes, legacyAsset.bodyAsBytes())
            }
        } finally {
            tempRoot.toFile().deleteRecursively()
        }
    }

    @Test
    fun flatDirectoryHostingServesEntryAndAssets() {
        val tempDir = Files.createTempDirectory("cratesync-flat-web")
        try {
            Files.writeString(tempDir.resolve("index.html"), "<html><head></head><body>Flat</body></html>")
            Files.writeString(tempDir.resolve("cratesyncWeb.js"), "window.__ok = true;")

            testApplication {
                application {
                    crateSyncServerModule(webDir = tempDir, legacyStudioDir = null)
                }

                val root = client.get("/")
                assertEquals(HttpStatusCode.OK, root.status)
                assertEquals("no-store", root.headers[HttpHeaders.CacheControl])
                assertTrue(root.bodyAsText().contains("Flat"))

                val script = client.get("/cratesyncWeb.js")
                assertEquals(HttpStatusCode.OK, script.status)
                assertTrue(script.bodyAsText().contains("__ok"))

                val missing = client.get("/missing.js")
                assertEquals(HttpStatusCode.NotFound, missing.status)
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }
}
