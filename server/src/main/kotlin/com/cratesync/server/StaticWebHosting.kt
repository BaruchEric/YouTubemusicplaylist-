package com.cratesync.server

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

private val SHA256_HEX = Regex("^[a-f0-9]{64}$")
private const val ONE_YEAR_IMMUTABLE = "public, max-age=31536000, immutable"

sealed class WebReleaseTarget {
    data class Versioned(
        val releaseId: String,
        val releaseDir: Path,
        val releasesRoot: Path,
        val legacyAssetsDir: Path?,
    ) : WebReleaseTarget()

    data class Flat(
        val rootDir: Path,
    ) : WebReleaseTarget()
}

internal fun resolveDefaultWebDir(): Path? {
    System.getenv("CRATESYNC_WEB_DIR")
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?.let { return Paths.get(it) }

    val candidates = listOf(
        Paths.get("web/current"),
        Paths.get("composeApp/build/dist/wasmJs/productionExecutable"),
        Paths.get("../composeApp/build/dist/wasmJs/productionExecutable"),
    )
    return candidates.firstOrNull { Files.exists(it) }
}

internal fun resolveDefaultLegacyStudioDir(): Path? {
    System.getenv("CRATESYNC_LEGACY_STUDIO_DIR")
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?.let { return Paths.get(it) }

    val defaultDir = Paths.get("/opt/stacks/cratesync/studio")
    return defaultDir.takeIf { Files.isDirectory(it) }
}

internal fun resolveWebReleaseTarget(webDir: Path?): WebReleaseTarget? {
    if (webDir == null || !Files.exists(webDir)) return null
    val real = runCatching { webDir.toRealPath() }.getOrNull() ?: return null
    if (!Files.isDirectory(real)) return null
    val name = real.fileName?.toString().orEmpty()
    val parent = real.parent
    if (SHA256_HEX.matches(name) && parent?.fileName?.toString() == "releases") {
        val legacyDir = parent.parent?.resolve("legacy-assets")?.takeIf { Files.isDirectory(it) }
        return WebReleaseTarget.Versioned(
            releaseId = name,
            releaseDir = real,
            releasesRoot = parent,
            legacyAssetsDir = legacyDir,
        )
    }
    return WebReleaseTarget.Flat(real)
}

internal fun safeResolveFile(root: Path, segments: List<String>): Path? {
    if (segments.isEmpty()) return null
    if (segments.any { it.isBlank() || it == "." || it == ".." || it.contains('/') || it.contains('\\') || it.contains('\u0000') }) {
        return null
    }
    val canonicalRoot = runCatching { root.toRealPath() }.getOrNull() ?: return null
    var cursor = canonicalRoot
    for (seg in segments) cursor = cursor.resolve(seg)
    val resolved = runCatching { cursor.toRealPath() }.getOrNull() ?: return null
    if (!resolved.startsWith(canonicalRoot) || !Files.isRegularFile(resolved)) return null
    return resolved
}

private fun contentTypeForPath(file: Path): ContentType {
    val name = file.fileName?.toString().orEmpty().lowercase()
    return when {
        name.endsWith(".html") || name.endsWith(".htm") -> ContentType.Text.Html
        name.endsWith(".js") || name.endsWith(".mjs") -> ContentType.Application.JavaScript
        name.endsWith(".wasm") -> ContentType("application", "wasm")
        name.endsWith(".json") -> ContentType.Application.Json
        name.endsWith(".css") -> ContentType.Text.CSS
        name.endsWith(".svg") -> ContentType.Image.SVG
        name.endsWith(".png") -> ContentType.Image.PNG
        name.endsWith(".jpg") || name.endsWith(".jpeg") -> ContentType.Image.JPEG
        name.endsWith(".webp") -> ContentType("image", "webp")
        name.endsWith(".ico") -> ContentType("image", "x-icon")
        name.endsWith(".txt") -> ContentType.Text.Plain
        name.endsWith(".map") -> ContentType.Application.Json
        else -> ContentType.Application.OctetStream
    }
}

private suspend fun ApplicationCall.respondStaticFile(file: Path, cacheControl: String) {
    response.header(HttpHeaders.CacheControl, cacheControl)
    response.header("X-Content-Type-Options", "nosniff")
    respondBytes(
        bytes = Files.readAllBytes(file),
        contentType = contentTypeForPath(file),
        status = HttpStatusCode.OK,
    )
}

private suspend fun ApplicationCall.respondEntryHtml(webDir: Path?) {
    val target = resolveWebReleaseTarget(webDir)
    if (target == null) {
        respondText(
            "CrateSync web distribution is not configured or unavailable.",
            ContentType.Text.Plain,
            HttpStatusCode.ServiceUnavailable,
        )
        return
    }
    when (target) {
        is WebReleaseTarget.Versioned -> {
            val indexFile = safeResolveFile(target.releaseDir, listOf("index.html"))
            if (indexFile == null) {
                respondText("Web entry page missing.", ContentType.Text.Plain, HttpStatusCode.ServiceUnavailable)
                return
            }
            val html = Files.readString(indexFile)
            val pinned = html.replaceFirst("<head>", "<head><base href=\"/releases/${target.releaseId}/\">")
            response.header(HttpHeaders.CacheControl, "no-store")
            response.header("X-Content-Type-Options", "nosniff")
            respondText(pinned, ContentType.Text.Html, HttpStatusCode.OK)
        }
        is WebReleaseTarget.Flat -> {
            val indexFile = safeResolveFile(target.rootDir, listOf("index.html"))
            if (indexFile == null) {
                respondText("Web entry page missing.", ContentType.Text.Plain, HttpStatusCode.ServiceUnavailable)
                return
            }
            response.header(HttpHeaders.CacheControl, "no-store")
            response.header("X-Content-Type-Options", "nosniff")
            respondText(Files.readString(indexFile), ContentType.Text.Html, HttpStatusCode.OK)
        }
    }
}

/**
 * Serves the Kotlin/Wasm production distribution at `/` with versioned immutable `/releases/<sha256>/`
 * asset URLs, preserves `/studio/` redirects and legacy `/studio/releases/<sha256>/` asset access,
 * and ensures missing assets always return `404` instead of HTML.
 */
fun Routing.installWebAppRoutes(
    webDir: Path? = resolveDefaultWebDir(),
    legacyStudioDir: Path? = resolveDefaultLegacyStudioDir(),
) {
    get("/") { call.respondEntryHtml(webDir) }
    get("/index.html") { call.respondEntryHtml(webDir) }

    // Redirect legacy /studio entrypoints to root now that Kotlin/Wasm is the primary web client.
    get("/studio") { call.respondRedirect("/", permanent = true) }
    get("/studio/") { call.respondRedirect("/", permanent = true) }
    get("/studio/index.html") { call.respondRedirect("/", permanent = true) }

    // Versioned immutable release assets for current and previous releases.
    get("/releases/{release}/{asset...}") {
        val release = call.parameters["release"].orEmpty()
        val segments = call.parameters.getAll("asset").orEmpty()
        if (!SHA256_HEX.matches(release) || segments.isEmpty()) {
            call.respondText("Not found", ContentType.Text.Plain, HttpStatusCode.NotFound)
            return@get
        }
        val target = resolveWebReleaseTarget(webDir) as? WebReleaseTarget.Versioned
        val releaseDir = target?.releasesRoot?.resolve(release)
        val file = releaseDir?.let { safeResolveFile(it, segments) }
        if (file == null) {
            call.respondText("Not found", ContentType.Text.Plain, HttpStatusCode.NotFound)
            return@get
        }
        call.respondStaticFile(file, ONE_YEAR_IMMUTABLE)
    }

    // Keep pre-cutover /studio/releases/<sha256>/ tabs serving their pinned assets cleanly.
    get("/studio/releases/{release}/{asset...}") {
        val release = call.parameters["release"].orEmpty()
        val segments = call.parameters.getAll("asset").orEmpty()
        if (!SHA256_HEX.matches(release) || segments.isEmpty()) {
            call.respondText("Not found", ContentType.Text.Plain, HttpStatusCode.NotFound)
            return@get
        }
        val candidateRoots = buildList {
            (resolveWebReleaseTarget(webDir) as? WebReleaseTarget.Versioned)?.let { add(it.releasesRoot) }
            legacyStudioDir?.resolve("releases")?.takeIf { Files.isDirectory(it) }?.let { add(it) }
        }
        val file = candidateRoots.firstNotNullOfOrNull { root ->
            safeResolveFile(root.resolve(release), segments)
        }
        if (file == null) {
            call.respondText("Not found", ContentType.Text.Plain, HttpStatusCode.NotFound)
            return@get
        }
        call.respondStaticFile(file, ONE_YEAR_IMMUTABLE)
    }

    // Static assets at root (e.g. direct requests in flat dev builds, firebase-applet-config.json, legacy wasm).
    get("/{asset...}") {
        val segments = call.parameters.getAll("asset").orEmpty()
        if (segments.isEmpty() || segments.first() == "api") {
            call.respondText("Not found", ContentType.Text.Plain, HttpStatusCode.NotFound)
            return@get
        }
        val target = resolveWebReleaseTarget(webDir)
        val activeDir = when (target) {
            is WebReleaseTarget.Versioned -> target.releaseDir
            is WebReleaseTarget.Flat -> target.rootDir
            null -> null
        }
        val file = activeDir?.let { safeResolveFile(it, segments) }
            ?: (target as? WebReleaseTarget.Versioned)?.legacyAssetsDir?.let { safeResolveFile(it, segments) }
            ?: legacyStudioDir?.resolve("legacy-assets")?.let { safeResolveFile(it, segments) }

        if (file == null) {
            call.respondText("Not found", ContentType.Text.Plain, HttpStatusCode.NotFound)
            return@get
        }
        val fileName = file.fileName?.toString().orEmpty().lowercase()
        val cache = when {
            fileName.endsWith(".wasm") -> ONE_YEAR_IMMUTABLE
            fileName.endsWith(".html") -> "no-store"
            else -> "no-cache"
        }
        call.respondStaticFile(file, cache)
    }
}
