package com.cratesync.platform

import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.cratesync.core.AudioTransitions
import com.cratesync.core.isSupportedAudioFileName
import com.cratesync.db.CrateSyncDatabase
import com.cratesync.model.CrossfadeCurve
import com.cratesync.model.ScanErrorCode
import com.cratesync.model.ScanErrorEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.swing.Swing
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.awt.Desktop
import java.awt.KeyboardFocusManager
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.RSAPublicKeySpec
import java.text.Normalizer
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.Clip
import javax.sound.sampled.FloatControl
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import javax.swing.JFileChooser
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.log10

actual fun currentTimeMillis(): Long = System.currentTimeMillis()
actual fun randomUuid(): String = UUID.randomUUID().toString()
actual fun normalizeUnicodeNfc(input: String): String = Normalizer.normalize(input, Normalizer.Form.NFC)
actual fun normalizeUnicodeNfkdStripMarks(input: String): String =
    Normalizer.normalize(input, Normalizer.Form.NFKD).replace(Regex("\\p{M}+"), "")
actual fun detectPlatformName(): String {
    val os = System.getProperty("os.name").orEmpty().lowercase()
    return when {
        "mac" in os -> "macOS"
        "win" in os -> "Windows"
        else -> "Linux"
    }
}
actual fun createPlatformHttpClient(): HttpClient = HttpClient(CIO)

actual class PlatformDatabaseDriverFactory {
    actual fun createDriver(): SqlDriver? {
        val dir = File(System.getProperty("user.home"), ".cratesync").apply { mkdirs() }
        val dbFile = File(dir, "cratesync.db")
        val driver = JdbcSqliteDriver("jdbc:sqlite:${dbFile.absolutePath}")
        if (!dbFile.exists() || dbFile.length() == 0L) {
            CrateSyncDatabase.Schema.create(driver)
        }
        return driver
    }
}

/**
 * Desktop JVM dual-deck audio engine with PCM loudness decoding, ReplayGain dB attenuation,
 * and timed crossfade curves.
 */
class DesktopAudioEngine : PlatformAudioEngine {
    private var primaryClip: Clip? = null
    private var secondaryClip: Clip? = null
    private var masterVolume: Float = 0.85f
    private var replayGainLinear: Double = 1.0

    private val _deckState = MutableStateFlow(AudioDeckSnapshot())
    override val deckState: StateFlow<AudioDeckSnapshot> = _deckState.asStateFlow()

    private fun openClip(bytes: ByteArray): Clip? = runCatching {
        val raw = AudioSystem.getAudioInputStream(ByteArrayInputStream(bytes))
        val base = raw.format
        val pcmFormat = AudioFormat(
            AudioFormat.Encoding.PCM_SIGNED,
            base.sampleRate,
            16,
            base.channels,
            base.channels * 2,
            base.sampleRate,
            false,
        )
        val decoded = AudioSystem.getAudioInputStream(pcmFormat, raw)
        AudioSystem.getClip().apply { open(decoded) }
    }.getOrNull()

    private fun applyGain(clip: Clip?, linear: Double) {
        if (clip == null || !clip.isControlSupported(FloatControl.Type.MASTER_GAIN)) return
        val ctrl = clip.getControl(FloatControl.Type.MASTER_GAIN) as FloatControl
        val db = if (linear <= 0.0001) ctrl.minimum else (20.0 * log10(linear)).toFloat().coerceIn(ctrl.minimum, ctrl.maximum)
        ctrl.value = db
    }

    override suspend fun loadAndPlay(audioBytes: ByteArray, mimeType: String, linearGain: Double) {
        replayGainLinear = linearGain
        primaryClip?.stop()
        primaryClip?.close()
        primaryClip = openClip(audioBytes)
        applyGain(primaryClip, masterVolume * linearGain)
        primaryClip?.start()
        val dur = (primaryClip?.microsecondLength ?: 0L) / 1_000_000.0
        _deckState.value = _deckState.value.copy(isPlaying = true, positionSec = 0.0, durationSec = dur)
    }

    override suspend fun preloadNext(audioBytes: ByteArray, mimeType: String, linearGain: Double) {
        secondaryClip?.stop()
        secondaryClip?.close()
        secondaryClip = openClip(audioBytes)
        applyGain(secondaryClip, 0.0)
    }

    override suspend fun crossfadeToNext(durationSec: Double, curve: CrossfadeCurve) {
        val steps = 20
        val stepMs = ((durationSec * 1000.0) / steps).toLong().coerceAtLeast(15L)
        secondaryClip?.start()
        _deckState.value = _deckState.value.copy(isCrossfading = true)
        for (i in 0..steps) {
            val pair = AudioTransitions.evaluateCurve(i.toDouble() / steps, curve)
            applyGain(primaryClip, masterVolume * pair.outgoing)
            applyGain(secondaryClip, masterVolume * pair.incoming)
            delay(stepMs)
        }
        primaryClip?.stop()
        primaryClip?.close()
        primaryClip = secondaryClip
        secondaryClip = null
        val dur = (primaryClip?.microsecondLength ?: 0L) / 1_000_000.0
        _deckState.value = _deckState.value.copy(isPlaying = true, isCrossfading = false, durationSec = dur)
    }

    override fun play() { primaryClip?.start(); _deckState.value = _deckState.value.copy(isPlaying = true) }
    override fun pause() { primaryClip?.stop(); _deckState.value = _deckState.value.copy(isPlaying = false) }
    override fun seekTo(seconds: Double) {
        primaryClip?.microsecondPosition = (seconds * 1_000_000.0).toLong().coerceAtLeast(0L)
        _deckState.value = _deckState.value.copy(positionSec = seconds.coerceAtLeast(0.0))
    }
    override fun setVolume(volume: Float) {
        masterVolume = volume.coerceIn(0f, 1f)
        applyGain(primaryClip, masterVolume * replayGainLinear)
    }
    override fun setReplayGainLinear(linearGain: Double) {
        replayGainLinear = linearGain
        applyGain(primaryClip, masterVolume * replayGainLinear)
    }
    override suspend fun decodeForLoudness(audioBytes: ByteArray): DecodedPcmAudio? = withContext(Dispatchers.IO) {
        runCatching {
            val raw = AudioSystem.getAudioInputStream(ByteArrayInputStream(audioBytes))
            val base = raw.format
            val channels = base.channels.coerceIn(1, 2)
            val pcmFormat = AudioFormat(AudioFormat.Encoding.PCM_SIGNED, base.sampleRate, 16, channels, channels * 2, base.sampleRate, false)
            val bytes = AudioSystem.getAudioInputStream(pcmFormat, raw).readBytes()
            val frameCount = bytes.size / (channels * 2)
            val planar = List(channels) { FloatArray(frameCount) }
            var idx = 0
            for (f in 0 until frameCount) {
                for (ch in 0 until channels) {
                    val lo = bytes[idx++].toInt() and 0xff
                    val hi = bytes[idx++].toInt()
                    val sample = ((hi shl 8) or lo).toShort()
                    planar[ch][f] = sample / 32768f
                }
            }
            DecodedPcmAudio(planar, base.sampleRate.toInt())
        }.getOrNull()
    }
    override fun release() { primaryClip?.close(); secondaryClip?.close() }
}

class DesktopFileSystem : PlatformFileSystem {
    private val mountedRoots = mutableMapOf<String, File>()
    private val offlineDir = File(System.getProperty("user.home"), ".cratesync/offline_audio").apply { mkdirs() }

    override suspend fun pickAndScanFolder(): FolderScanBatch? {
        val dir = withContext(Dispatchers.Swing) {
            val chooser = JFileChooser().apply {
                fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
                dialogTitle = "Select Local Music Folder"
            }
            val owner = KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow
            if (chooser.showOpenDialog(owner) == JFileChooser.APPROVE_OPTION) chooser.selectedFile else null
        } ?: return null
        return rescanFolder(dir.name, dir.absolutePath)
    }

    override suspend fun rescanFolder(folderName: String, nativePathOrUri: String): FolderScanBatch? = withContext(Dispatchers.IO) {
        val root = File(nativePathOrUri)
        if (!root.exists() || !root.isDirectory) return@withContext null
        mountedRoots[folderName] = root
        val audioFiles = mutableListOf<ScannedPlatformFile>()
        val errors = mutableListOf<ScanErrorEntry>()
        var total = 0
        var skipped = 0
        root.walkTopDown().forEach { f ->
            if (f.isDirectory) return@forEach
            total++
            if (!isSupportedAudioFileName(f.name)) { skipped++; return@forEach }
            val rel = "$folderName/${f.relativeTo(root).path.replace('\\', '/')}"
            runCatching {
                val len = f.length()
                val head = f.inputStream().use { it.readNBytes(131_072) }
                val tail = if (len > 128L) {
                    f.inputStream().use { ins -> ins.skip(len - 128L); ins.readNBytes(128) }
                } else null
                audioFiles += ScannedPlatformFile(f.name, rel, len, head, tail)
            }.onFailure { err ->
                errors += ScanErrorEntry(rel, err.message ?: "Unable to read file", ScanErrorCode.UNREADABLE_FILE)
            }
        }
        FolderScanBatch(folderName, root.absolutePath, total, skipped, audioFiles, errors)
    }

    override suspend fun readAudioBytes(folderName: String, relativePath: String, fileKey: String): ByteArray? = withContext(Dispatchers.IO) {
        if (!isSafeRelativePath(relativePath)) return@withContext null
        val offline = File(offlineDir, "${fileKey.hashCode()}.bin")
        if (offline.exists()) return@withContext offline.readBytes()
        val root = mountedRoots[folderName] ?: return@withContext null
        val sub = relativePath.removePrefix("$folderName/")
        val target = File(root, sub).canonicalFile
        if (!target.path.startsWith(root.canonicalPath)) return@withContext null
        if (target.exists() && target.isFile) target.readBytes() else null
    }

    override suspend fun readHeadBytes(folderName: String, relativePath: String, fileKey: String, maxBytes: Int): ByteArray? =
        readAudioBytes(folderName, relativePath, fileKey)?.take(maxBytes)?.toByteArray()

    override suspend fun saveOfflineAudio(fileKey: String, bytes: ByteArray) {
        withContext(Dispatchers.IO) { File(offlineDir, "${fileKey.hashCode()}.bin").writeBytes(bytes) }
    }

    override suspend fun hasOfflineAudio(fileKey: String): Boolean = File(offlineDir, "${fileKey.hashCode()}.bin").exists()
    override suspend fun deleteOfflineAudio(fileKey: String) { File(offlineDir, "${fileKey.hashCode()}.bin").delete() }
    override suspend fun exportTextFile(suggestedFileName: String, content: String, mimeType: String): Boolean = withContext(Dispatchers.IO) {
        val chooser = JFileChooser().apply { selectedFile = File(suggestedFileName) }
        if (chooser.showSaveDialog(null) != JFileChooser.APPROVE_OPTION) return@withContext false
        chooser.selectedFile.writeText(content)
        true
    }
}

private const val DESKTOP_FIREBASE_API_KEY = "AIzaSyDDsllwmIIE6_unBWhgcnkMw5bwtmJ9JI0"
private const val DESKTOP_FIREBASE_PROJECT_ID = "gen-lang-client-0484635733"
private const val DESKTOP_FIREBASE_APP_ID = "1:1051273001982:web:de95bc7d3de57d3f289eaf"
private const val DESKTOP_FIREBASE_AUTH_DOMAIN = "$DESKTOP_FIREBASE_PROJECT_ID.firebaseapp.com"
private const val DESKTOP_FIREBASE_STORAGE_BUCKET = "$DESKTOP_FIREBASE_PROJECT_ID.firebasestorage.app"
private const val DESKTOP_FIREBASE_MESSAGING_SENDER_ID = "1051273001982"
private const val DESKTOP_FIREBASE_RECAPTCHA_SITE_KEY = "6LeBozAuAAAAAA1iWXHfI7nL821L2JXAZ5eGpa1Y"
private const val DESKTOP_GOOGLE_OAUTH_CLIENT_ID =
    "1051273001982-m85j0k0k25dhki83mpb9uqsgqj0av2j1.apps.googleusercontent.com"
private const val FIREBASE_WEB_SDK_VERSION = "13.4.0"
private const val DESKTOP_AUTH_TIMEOUT_MS = 120_000L
private const val DESKTOP_ID_TOKEN_LIFETIME_MS = 55 * 60 * 1000L
private const val DESKTOP_ACCESS_TOKEN_MAX_LIFETIME_MS = 50 * 60 * 1000L
private const val DESKTOP_AUTH_MAX_BODY_BYTES = 32 * 1024
private const val DESKTOP_AUTH_MAX_TOKEN_BYTES = 16 * 1024
private const val DESKTOP_AUTH_MAX_PROFILE_FIELD_BYTES = 512
private const val DESKTOP_JWKS_RESPONSE_MAX_BYTES = 256 * 1024
private const val DESKTOP_JWT_CLOCK_SKEW_MS = 60_000L
private val DESKTOP_AUTHORIZED_LOOPBACK_PORTS = intArrayOf(3000, 3001, 3002)
private const val FIREBASE_SECURE_TOKEN_JWKS_URL =
    "https://www.googleapis.com/service_accounts/v1/jwk/securetoken@system.gserviceaccount.com"

private const val GOOGLE_DRIVE_READ_SCOPE = "https://www.googleapis.com/auth/drive.readonly"
private const val GOOGLE_DRIVE_FILE_SCOPE = "https://www.googleapis.com/auth/drive.file"
private const val GOOGLE_YOUTUBE_SCOPE = "https://www.googleapis.com/auth/youtube"

private val desktopJson = Json { ignoreUnknownKeys = true }
private val desktopSecureRandom = SecureRandom()

/**
 * Data accepted from the short-lived localhost callback. The access token and Firebase ID token
 * are intentionally held only in this object and are never written to logs or disk.
 */
internal data class DesktopAuthCallback(
    val firebaseIdToken: String,
    val googleAccessToken: String?,
    val uid: String,
    val email: String,
    val displayName: String,
)

/**
 * A one-shot HTTP server bound to IPv4 loopback. The browser must send the exact localhost Host
 * and Origin headers as well as the unguessable per-attempt nonce before a callback is accepted.
 */
internal class DesktopAuthLoopbackServer(
    private val pageHtml: String,
    private val expectedNonce: String,
    private val requireGoogleAccessToken: Boolean,
    private val portCandidates: IntArray = DESKTOP_AUTHORIZED_LOOPBACK_PORTS,
) : AutoCloseable {
    private val callback = CompletableFuture<DesktopAuthCallback>()
    private val callbackAccepted = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private var server: HttpServer? = null
    private var executor: ExecutorService? = null

    val origin: String
        get() = "http://localhost:${server?.address?.port ?: error("Loopback server is not started")}"

    val pageUrl: String
        get() = "$origin/"

    internal val isClosedForTests: Boolean
        get() = closed.get()

    fun start() {
        check(!closed.get()) { "Loopback server is closed" }
        check(server == null) { "Loopback server is already started" }
        val bound = portCandidates
            .toList()
            .let { ports ->
                if (ports.size < 2) ports else {
                    val offset = desktopSecureRandom.nextInt(ports.size)
                    (ports.drop(offset) + ports.take(offset))
                }
            }
            .asSequence()
            .mapNotNull { port ->
                runCatching {
                    HttpServer.create(
                        InetSocketAddress(InetAddress.getByName("127.0.0.1"), port),
                        0,
                    )
                }.getOrNull()
            }
            .firstOrNull()
            ?: throw IllegalStateException(
                "CrateSync could not open an authorized localhost port (3000, 3001, or 3002). " +
                    "Close another local app and retry.",
            )
        val worker = Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "cratesync-google-auth").apply { isDaemon = true }
        }
        bound.createContext("/") { exchange -> handle(exchange) }
        bound.executor = worker
        server = bound
        executor = worker
        bound.start()
    }

    suspend fun awaitCallback(): DesktopAuthCallback = suspendCancellableCoroutine { continuation ->
        callback.whenComplete { result, failure ->
            if (!continuation.isActive) return@whenComplete
            if (failure == null && result != null) {
                continuation.resume(result)
            } else {
                continuation.resumeWithException(failure ?: IllegalStateException("Google callback failed"))
            }
        }
        continuation.invokeOnCancellation { close() }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        server?.stop(0)
        executor?.shutdownNow()
        server = null
        executor = null
        callback.completeExceptionally(java.util.concurrent.CancellationException("Loopback sign-in was closed"))
    }

    private fun handle(exchange: HttpExchange) {
        try {
            val requestPath = exchange.requestURI.rawPath.orEmpty()
            val hasQuery = exchange.requestURI.rawQuery != null
            val expectedHost = origin.removePrefix("http://")
            val hostMatches = exchange.requestHeaders.getFirst("Host") == expectedHost
            when {
                exchange.requestMethod.equals("GET", ignoreCase = true) &&
                    hostMatches && !hasQuery && (requestPath == "/" || requestPath == "/index.html") -> {
                    respond(exchange, 200, pageHtml, includeCsp = true)
                }

                exchange.requestMethod.equals("POST", ignoreCase = true) &&
                    !hasQuery && requestPath == "/callback" -> handleCallback(exchange)

                else -> respond(exchange, 404, "Not found")
            }
        } catch (_: Exception) {
            // Do not expose parser, network, or token-related exception text to the browser.
            runCatching { respond(exchange, 400, "The sign-in request was not accepted.") }
        } finally {
            exchange.close()
        }
    }

    private fun handleCallback(exchange: HttpExchange) {
        val expectedHost = origin.removePrefix("http://")
        val host = exchange.requestHeaders.getFirst("Host")
        val requestOrigin = exchange.requestHeaders.getFirst("Origin")
        if (host != expectedHost || requestOrigin != origin) {
            respond(exchange, 403, "The sign-in callback origin was rejected.")
            return
        }

        val contentType = exchange.requestHeaders.getFirst("Content-Type").orEmpty()
        if (!contentType.startsWith("application/json", ignoreCase = true)) {
            respond(exchange, 415, "The sign-in callback content type was rejected.")
            return
        }

        val declaredLength = exchange.requestHeaders.getFirst("Content-Length")?.let {
            it.toLongOrNull() ?: run {
                respond(exchange, 400, "The sign-in callback body was rejected.")
                return
            }
        }
        if (declaredLength != null && (declaredLength < 0 || declaredLength > DESKTOP_AUTH_MAX_BODY_BYTES)) {
            respond(exchange, 413, "The sign-in callback body was too large.")
            return
        }
        val body = readBounded(exchange.requestBody, DESKTOP_AUTH_MAX_BODY_BYTES)
        if (body == null) {
            respond(exchange, 413, "The sign-in callback body was too large.")
            return
        }

        val payload = parseCallback(body) ?: run {
            respond(exchange, 400, "The sign-in callback body was rejected.")
            return
        }
        if (!sameSecret(expectedNonce, payload.first)) {
            respond(exchange, 403, "The sign-in callback nonce was rejected.")
            return
        }

        if (!callbackAccepted.compareAndSet(false, true)) {
            respond(exchange, 409, "The sign-in callback was already completed.")
            return
        }
        respond(exchange, 200, "Authentication request received. You can return to CrateSync.")
        callback.complete(payload.second)
    }

    private fun parseCallback(body: ByteArray): Pair<String, DesktopAuthCallback>? = runCatching {
        val objectValue = desktopJson.parseToJsonElement(body.toString(StandardCharsets.UTF_8)).jsonObject
        val nonce = objectValue.stringValue("nonce", DESKTOP_AUTH_MAX_TOKEN_BYTES) ?: return null
        val idToken = objectValue.stringValue("idToken", DESKTOP_AUTH_MAX_TOKEN_BYTES) ?: return null
        val uid = objectValue.stringValue("uid", DESKTOP_AUTH_MAX_PROFILE_FIELD_BYTES) ?: return null
        val email = objectValue.stringValue("email", DESKTOP_AUTH_MAX_PROFILE_FIELD_BYTES) ?: return null
        val displayName = objectValue.stringValue("displayName", DESKTOP_AUTH_MAX_PROFILE_FIELD_BYTES) ?: email
        val accessToken = objectValue.stringValue("accessToken", DESKTOP_AUTH_MAX_TOKEN_BYTES)
        if (requireGoogleAccessToken && accessToken.isNullOrBlank()) return null
        nonce to DesktopAuthCallback(idToken, accessToken?.ifBlank { null }, uid, email, displayName)
    }.getOrNull()

    private fun respond(exchange: HttpExchange, status: Int, body: String, includeCsp: Boolean = false) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        val headers = exchange.responseHeaders
        headers.set("Cache-Control", "no-store, max-age=0")
        headers.set("Pragma", "no-cache")
        headers.set("Content-Type", "text/html; charset=utf-8")
        headers.set("X-Content-Type-Options", "nosniff")
        // Firebase's restricted web key/App Check validation needs the localhost origin, while
        // strict-origin avoids sending the nonce-bearing document URL to Google.
        headers.set("Referrer-Policy", "strict-origin-when-cross-origin")
        if (includeCsp) {
            headers.set(
                "Content-Security-Policy",
                "default-src 'none'; base-uri 'none'; frame-ancestors 'none'; " +
                    "style-src 'unsafe-inline'; script-src 'unsafe-inline' https://www.gstatic.com https://www.google.com https://www.recaptcha.net https://apis.google.com; " +
                    "connect-src 'self' https://www.gstatic.com https://*.googleapis.com https://*.firebaseapp.com https://www.google.com https://www.recaptcha.net https://apis.google.com; " +
                    "frame-src https://www.google.com https://www.recaptcha.net https://apis.google.com https://accounts.google.com; " +
                    "img-src 'self' data:;",
            )
        }
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { output -> output.write(bytes) }
    }

    private fun readBounded(input: InputStream, maxBytes: Int): ByteArray? {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        var total = 0
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            if (total > maxBytes) return null
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }
}

private fun JsonObject.stringValue(name: String, maxBytes: Int): String? {
    val value = this[name]?.jsonPrimitive?.contentOrNull ?: return null
    val bytes = value.toByteArray(StandardCharsets.UTF_8)
    if (bytes.isEmpty() || bytes.size > maxBytes || value.isBlank()) return null
    return value
}

private fun sameSecret(expected: String, actual: String): Boolean = MessageDigest.isEqual(
    expected.toByteArray(StandardCharsets.UTF_8),
    actual.toByteArray(StandardCharsets.UTF_8),
)

private fun randomDesktopNonce(): String = ByteArray(32).let { bytes ->
    desktopSecureRandom.nextBytes(bytes)
    Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}

private fun desktopAuthHtmlTemplate(): String {
    val resource = DesktopInMemoryAuth::class.java.classLoader.getResource("desktop-google-auth.html")
        ?: error("CrateSync desktop Google sign-in page is missing")
    return resource.openStream().use { it.readBytes().toString(StandardCharsets.UTF_8) }
}

private fun javascriptString(value: String): String = desktopJson.encodeToString(value)
    .replace("\u2028", "\\u2028")
    .replace("\u2029", "\\u2029")

private fun buildDesktopAuthPage(
    nonce: String,
    expectedEmail: String?,
    requestDrive: Boolean,
    requestYouTube: Boolean,
): String {
    val config = buildJsonObject {
        put("apiKey", DESKTOP_FIREBASE_API_KEY)
        put("authDomain", DESKTOP_FIREBASE_AUTH_DOMAIN)
        put("projectId", DESKTOP_FIREBASE_PROJECT_ID)
        put("storageBucket", DESKTOP_FIREBASE_STORAGE_BUCKET)
        put("messagingSenderId", DESKTOP_FIREBASE_MESSAGING_SENDER_ID)
        put("appId", DESKTOP_FIREBASE_APP_ID)
        put("recaptchaSiteKey", DESKTOP_FIREBASE_RECAPTCHA_SITE_KEY)
        put("oauthClientId", DESKTOP_GOOGLE_OAUTH_CLIENT_ID)
        put("sdkVersion", FIREBASE_WEB_SDK_VERSION)
    }
    return desktopAuthHtmlTemplate()
        .replace("__CRATESYNC_FIREBASE_CONFIG__", config.toString())
        .replace("__CRATESYNC_NONCE__", javascriptString(nonce))
        .replace("__CRATESYNC_EXPECTED_EMAIL__", expectedEmail?.let(::javascriptString) ?: "null")
        .replace("__CRATESYNC_REQUEST_DRIVE__", requestDrive.toString())
        .replace("__CRATESYNC_REQUEST_YOUTUBE__", requestYouTube.toString())
}

internal data class TimedDesktopToken(
    val value: String,
    val expiresAtMillis: Long,
)

internal fun desktopTokenIfFresh(token: TimedDesktopToken?, nowMillis: Long): String? =
    token?.takeIf { nowMillis < it.expiresAtMillis }?.value

private data class FirebaseIdentity(
    val uid: String,
    val email: String,
    val displayName: String,
)

private data class GoogleAccessTokenInfo(val expiresAtMillis: Long)

class DesktopInMemoryAuth(
    private val urlOpener: PlatformUrlOpener = DesktopUrlOpener(),
    private val callbackTimeoutMillis: Long = DESKTOP_AUTH_TIMEOUT_MS,
    private val clockMillis: () -> Long = System::currentTimeMillis,
) : PlatformAuth {
    private val lock = Any()
    private val _user = MutableStateFlow<AuthUserProfile?>(null)
    override val user: StateFlow<AuthUserProfile?> = _user.asStateFlow()
    private var driveToken: TimedDesktopToken? = null
    private var ytToken: TimedDesktopToken? = null
    private var idToken: TimedDesktopToken? = null
    private var authenticatedUid: String? = null
    private var authenticatedEmail: String? = null
    private val attemptGeneration = AtomicLong(0)
    private var activeFlowCancel: (() -> Unit)? = null

    override suspend fun signInGoogle(requestDrive: Boolean, requestYouTube: Boolean): AuthUserProfile {
        val generation = attemptGeneration.incrementAndGet()
        val expectedEmail = synchronized(lock) {
            expireTokensLocked(clockMillis())
            _user.value?.email ?: authenticatedEmail
        }
        val callback = runBrowserFlow(generation, expectedEmail, requestDrive, requestYouTube)
        val identity = withContext(Dispatchers.IO) {
            runCatching { verifyFirebaseIdToken(callback.firebaseIdToken, clockMillis()) }
                .getOrElse { throw IllegalStateException("Firebase identity verification failed.") }
        }
        if (identity.uid != callback.uid || !identity.email.equals(callback.email, ignoreCase = true)) {
            throw IllegalStateException("Google account identity verification failed.")
        }
        if (expectedEmail != null && !identity.email.equals(expectedEmail, ignoreCase = true)) {
            throw IllegalStateException("Choose the same Google account to continue.")
        }

        val accessTokenInfo = if (requestDrive || requestYouTube) {
            val accessToken = callback.googleAccessToken
                ?: throw IllegalStateException("The requested Google permissions were not granted.")
            withContext(Dispatchers.IO) {
                runCatching {
                    validateGoogleAccessToken(accessToken, identity.email, requestDrive, requestYouTube)
                }.getOrElse { throw IllegalStateException("The requested Google permissions were not granted.") }
            }
        } else {
            null
        }

        val now = clockMillis()
        synchronized(lock) {
            check(generation == attemptGeneration.get()) { "Google sign-in was cancelled." }
            expireTokensLocked(now)
            if (authenticatedUid != null && authenticatedUid != identity.uid) {
                driveToken = null
                ytToken = null
            }
            idToken = TimedDesktopToken(callback.firebaseIdToken, now + DESKTOP_ID_TOKEN_LIFETIME_MS)
            if (requestDrive && callback.googleAccessToken != null && accessTokenInfo != null) {
                driveToken = TimedDesktopToken(callback.googleAccessToken, accessTokenInfo.expiresAtMillis)
            }
            if (requestYouTube && callback.googleAccessToken != null && accessTokenInfo != null) {
                ytToken = TimedDesktopToken(callback.googleAccessToken, accessTokenInfo.expiresAtMillis)
            }
            val profile = AuthUserProfile(
                uid = identity.uid,
                email = identity.email,
                displayName = identity.displayName.ifBlank { callback.displayName },
                hasDriveScope = desktopTokenIfFresh(driveToken, now) != null,
                hasYouTubeScope = desktopTokenIfFresh(ytToken, now) != null,
            )
            authenticatedUid = identity.uid
            authenticatedEmail = identity.email
            _user.value = profile
            return profile
        }
    }

    override suspend fun requestAdditionalScopes(drive: Boolean, youtube: Boolean): AuthUserProfile =
        signInGoogle(requestDrive = drive, requestYouTube = youtube)

    override suspend fun getFirebaseIdToken(): String? = synchronized(lock) {
        val now = clockMillis()
        expireTokensLocked(now)
        desktopTokenIfFresh(idToken, now)
    }

    override fun getDriveAccessToken(): String? = synchronized(lock) {
        val now = clockMillis()
        expireTokensLocked(now)
        desktopTokenIfFresh(driveToken, now)
    }

    override fun getYouTubeAccessToken(): String? = synchronized(lock) {
        val now = clockMillis()
        expireTokensLocked(now)
        desktopTokenIfFresh(ytToken, now)
    }

    override suspend fun signOut() {
        synchronized(lock) {
            attemptGeneration.incrementAndGet()
            activeFlowCancel?.invoke()
            activeFlowCancel = null
            driveToken = null
            ytToken = null
            idToken = null
            authenticatedUid = null
            authenticatedEmail = null
            _user.value = null
        }
    }

    private suspend fun runBrowserFlow(
        generation: Long,
        expectedEmail: String?,
        requestDrive: Boolean,
        requestYouTube: Boolean,
    ): DesktopAuthCallback = withTimeout(callbackTimeoutMillis) {
        val nonce = randomDesktopNonce()
        val server = DesktopAuthLoopbackServer(
            pageHtml = buildDesktopAuthPage(nonce, expectedEmail, requestDrive, requestYouTube),
            expectedNonce = nonce,
            requireGoogleAccessToken = requestDrive || requestYouTube,
        )
        try {
            server.start()
            synchronized(lock) {
                if (generation != attemptGeneration.get()) {
                    server.close()
                    throw java.util.concurrent.CancellationException("Google sign-in was cancelled.")
                }
                activeFlowCancel = { server.close() }
            }
            try {
                urlOpener.openUrl(server.pageUrl)
            } catch (_: Exception) {
                throw IllegalStateException("Unable to open the system browser for Google sign-in.")
            }
            server.awaitCallback()
        } finally {
            synchronized(lock) {
                if (generation == attemptGeneration.get()) activeFlowCancel = null
            }
            server.close()
        }
    }

    private fun expireTokensLocked(nowMillis: Long) {
        val firebaseExpired = idToken != null && desktopTokenIfFresh(idToken, nowMillis) == null
        if (firebaseExpired) {
            // Do not leave a stale profile that makes the UI look connected. A later explicit
            // Google sign-in re-establishes the same account using authenticatedEmail.
            driveToken = null
            ytToken = null
            idToken = null
            _user.value = null
            return
        }
        if (desktopTokenIfFresh(driveToken, nowMillis) == null) driveToken = null
        if (desktopTokenIfFresh(ytToken, nowMillis) == null) ytToken = null
        val current = _user.value ?: return
        val updated = current.copy(
            hasDriveScope = driveToken != null,
            hasYouTubeScope = ytToken != null,
        )
        if (updated != current) _user.value = updated
    }
}

private fun verifyFirebaseIdToken(firebaseIdToken: String, nowMillis: Long): FirebaseIdentity {
    val parts = firebaseIdToken.split('.')
    if (parts.size != 3 || parts.any { it.isBlank() }) throw IllegalStateException("Malformed Firebase ID token")
    val headerBytes = Base64.getUrlDecoder().decode(parts[0])
    val payloadBytes = Base64.getUrlDecoder().decode(parts[1])
    val signatureBytes = Base64.getUrlDecoder().decode(parts[2])
    val header = desktopJson.parseToJsonElement(headerBytes.toString(StandardCharsets.UTF_8)).jsonObject
    val claims = desktopJson.parseToJsonElement(payloadBytes.toString(StandardCharsets.UTF_8)).jsonObject
    if (header.stringValue("alg", 32) != "RS256") throw IllegalStateException("Unsupported Firebase ID token algorithm")
    val keyId = header.stringValue("kid", 256) ?: throw IllegalStateException("Firebase ID token key is missing")
    val key = fetchFirebaseSigningKey(keyId)
    val verifier = Signature.getInstance("SHA256withRSA")
    verifier.initVerify(key)
    verifier.update("${parts[0]}.${parts[1]}".toByteArray(StandardCharsets.US_ASCII))
    if (!verifier.verify(signatureBytes)) throw IllegalStateException("Firebase ID token signature is invalid")

    val expectedIssuer = "https://securetoken.google.com/$DESKTOP_FIREBASE_PROJECT_ID"
    if (claims.stringValue("iss", 256) != expectedIssuer ||
        claims.stringValue("aud", 256) != DESKTOP_FIREBASE_PROJECT_ID
    ) {
        throw IllegalStateException("Firebase ID token project is invalid")
    }
    val uid = claims.stringValue("sub", DESKTOP_AUTH_MAX_PROFILE_FIELD_BYTES)
        ?: throw IllegalStateException("Firebase ID token subject is missing")
    val email = claims.stringValue("email", DESKTOP_AUTH_MAX_PROFILE_FIELD_BYTES)
        ?: throw IllegalStateException("Firebase ID token email is missing")
    val issuedAt = claims.stringValue("iat", 32)?.toLongOrNull()
        ?: throw IllegalStateException("Firebase ID token issue time is missing")
    val authenticatedAt = claims.stringValue("auth_time", 32)?.toLongOrNull()
        ?: throw IllegalStateException("Firebase ID token auth time is missing")
    val expiresAt = claims.stringValue("exp", 32)?.toLongOrNull()
        ?: throw IllegalStateException("Firebase ID token expiry is missing")
    val nowSeconds = nowMillis / 1000L
    if (issuedAt > nowSeconds + DESKTOP_JWT_CLOCK_SKEW_MS / 1000L ||
        authenticatedAt > nowSeconds + DESKTOP_JWT_CLOCK_SKEW_MS / 1000L ||
        expiresAt <= nowSeconds
    ) {
        throw IllegalStateException("Firebase ID token is expired or not yet valid")
    }
    val provider = claims["firebase"]?.jsonObject?.stringValue("sign_in_provider", 128)
    if (provider != "google.com") throw IllegalStateException("Firebase ID token is not a Google sign-in")
    return FirebaseIdentity(
        uid = uid,
        email = email,
        displayName = claims.stringValue("name", DESKTOP_AUTH_MAX_PROFILE_FIELD_BYTES).orEmpty(),
    )
}

private fun fetchFirebaseSigningKey(keyId: String): java.security.PublicKey {
    val connection = URL(FIREBASE_SECURE_TOKEN_JWKS_URL).openConnection() as HttpURLConnection
    try {
        connection.requestMethod = "GET"
        connection.connectTimeout = 15_000
        connection.readTimeout = 15_000
        val response = readHttpResponse(connection, DESKTOP_JWKS_RESPONSE_MAX_BYTES)
        if (connection.responseCode !in 200..299) throw IllegalStateException("Firebase signing keys unavailable")
        val key = desktopJson.parseToJsonElement(response).jsonObject["keys"]?.jsonArray
            ?.firstOrNull { candidate -> candidate.jsonObject.stringValue("kid", 256) == keyId }
            ?.jsonObject
            ?: throw IllegalStateException("Firebase signing key is unavailable")
        if (key.stringValue("kty", 32) != "RSA") throw IllegalStateException("Firebase signing key is invalid")
        val modulusText = key.stringValue("n", DESKTOP_JWKS_RESPONSE_MAX_BYTES)
            ?: throw IllegalStateException("Firebase signing key is invalid")
        val exponentText = key.stringValue("e", 128)
            ?: throw IllegalStateException("Firebase signing key is invalid")
        val modulus = Base64.getUrlDecoder().decode(modulusText)
        val exponent = Base64.getUrlDecoder().decode(exponentText)
        return KeyFactory.getInstance("RSA").generatePublic(
            RSAPublicKeySpec(BigInteger(1, modulus), BigInteger(1, exponent)),
        )
    } catch (_: Exception) {
        throw IllegalStateException("Firebase signing key verification failed.")
    } finally {
        connection.disconnect()
    }
}

private fun validateGoogleAccessToken(
    accessToken: String,
    expectedEmail: String,
    requestDrive: Boolean,
    requestYouTube: Boolean,
): GoogleAccessTokenInfo {
    val endpoint = URL("https://oauth2.googleapis.com/tokeninfo")
    val encodedToken = URLEncoder.encode(accessToken, StandardCharsets.UTF_8)
    val body = "access_token=$encodedToken".toByteArray(StandardCharsets.UTF_8)
    val connection = endpoint.openConnection() as HttpURLConnection
    try {
        connection.requestMethod = "POST"
        connection.doOutput = true
        connection.connectTimeout = 15_000
        connection.readTimeout = 15_000
        connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        connection.setFixedLengthStreamingMode(body.size)
        connection.outputStream.use { it.write(body) }
        val response = readHttpResponse(connection)
        if (connection.responseCode !in 200..299) throw IllegalStateException("Google token lookup failed")
        val objectValue = desktopJson.parseToJsonElement(response).jsonObject
        val email = objectValue.stringValue("email", DESKTOP_AUTH_MAX_PROFILE_FIELD_BYTES)
            ?: throw IllegalStateException("Google token lookup failed")
        val audience = objectValue.stringValue("aud", DESKTOP_AUTH_MAX_PROFILE_FIELD_BYTES)
            ?: throw IllegalStateException("Google token lookup failed")
        if (!email.equals(expectedEmail, ignoreCase = true) || audience != DESKTOP_GOOGLE_OAUTH_CLIENT_ID) {
            throw IllegalStateException("Google token identity mismatch")
        }
        val grantedScopes = objectValue.stringValue("scope", 4096)?.split(' ')?.filter { it.isNotBlank() }?.toSet()
            ?: emptySet()
        val requiredScopes = buildSet {
            if (requestDrive) {
                add(GOOGLE_DRIVE_READ_SCOPE)
                add(GOOGLE_DRIVE_FILE_SCOPE)
            }
            if (requestYouTube) add(GOOGLE_YOUTUBE_SCOPE)
        }
        if (!grantedScopes.containsAll(requiredScopes)) throw IllegalStateException("Google scopes are incomplete")
        val expiresInSeconds = objectValue.stringValue("expires_in", 32)?.toLongOrNull()
            ?: throw IllegalStateException("Google token lookup failed")
        if (expiresInSeconds <= 0) throw IllegalStateException("Google token is expired")
        val lifetimeMillis = (expiresInSeconds * 1000L).coerceAtMost(DESKTOP_ACCESS_TOKEN_MAX_LIFETIME_MS)
        return GoogleAccessTokenInfo(System.currentTimeMillis() + lifetimeMillis)
    } catch (_: Exception) {
        throw IllegalStateException("Google access token verification failed.")
    } finally {
        connection.disconnect()
    }
}

private fun readHttpResponse(connection: HttpURLConnection, maxBytes: Int = DESKTOP_JWKS_RESPONSE_MAX_BYTES): String {
    val stream = if (connection.responseCode in 200..299) connection.inputStream else connection.errorStream
        ?: throw IllegalStateException("HTTP response was empty")
    val bytes = stream.use { it.readNBytes(maxBytes + 1) }
    if (bytes.size > maxBytes) throw IllegalStateException("HTTP response was too large")
    return bytes.toString(StandardCharsets.UTF_8)
}

class DesktopUrlOpener : PlatformUrlOpener {
    override fun openUrl(url: String) {
        if (!Desktop.isDesktopSupported() || !Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
            throw IllegalStateException("The system browser is unavailable")
        }
        Desktop.getDesktop().browse(URI(url))
    }
}
