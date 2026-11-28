package com.cratesync.platform

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Parameters
import io.ktor.http.contentType
import io.ktor.http.formUrlEncode
import io.ktor.http.isSuccess
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

object GoogleScopes {
    val drive = setOf("https://www.googleapis.com/auth/drive.readonly", "https://www.googleapis.com/auth/drive.file")
    const val youtube = "https://www.googleapis.com/auth/youtube"
    fun forRequest(driveAccess: Boolean, youtubeAccess: Boolean) = buildSet {
        add("openid")
        add("email")
        add("profile")
        if (driveAccess) addAll(drive)
        if (youtubeAccess) add(youtube)
    }
}

/** Google access tokens are scoped separately from the Firebase session used by the AI server. */
class GoogleGrant(val accessToken: String, val scopes: Set<String>, val expiresInSeconds: Long)

class NativeGoogleAuth internal constructor(
    private val apiKey: String,
    private val appHeaders: Map<String, String>,
    private val appCheckToken: suspend () -> String,
    private val authorize: suspend (Set<String>) -> GoogleGrant,
    private val http: HttpClient,
    private val now: () -> Long,
) : PlatformAuth {
    constructor(
        apiKey: String,
        appHeaders: Map<String, String>,
        appCheckToken: suspend () -> String,
        authorize: suspend (Set<String>) -> GoogleGrant,
    ) : this(apiKey, appHeaders, appCheckToken, authorize, createPlatformHttpClient(), ::currentTimeMillis)

    private val lock = Mutex()
    private val profile = MutableStateFlow<AuthUserProfile?>(null)
    override val user = profile.asStateFlow()
    private var drive: TimedToken? = null
    private var youtube: TimedToken? = null
    private var firebase: TimedToken? = null
    private var refresh: String? = null

    private inner class TimedToken(val value: String, lifetime: Long) {
        private val expiresAt = now() + lifetime * 1000
        fun valid() = value.takeIf { now() + 60_000 < expiresAt }
    }

    override fun getDriveAccessToken() = drive?.valid()
    override fun getYouTubeAccessToken() = youtube?.valid()

    override suspend fun signInGoogle(requestDrive: Boolean, requestYouTube: Boolean) =
        connect(requestDrive, requestYouTube, requireSameUser = false)

    override suspend fun requestAdditionalScopes(drive: Boolean, youtube: Boolean) =
        connect(drive, youtube, requireSameUser = true)

    private suspend fun connect(wantDrive: Boolean, wantYoutube: Boolean, requireSameUser: Boolean) = lock.withLock {
        val grant = authorize(GoogleScopes.forRequest(wantDrive, wantYoutube))
        val grantedDrive = grant.scopes.containsAll(GoogleScopes.drive)
        val grantedYoutube = GoogleScopes.youtube in grant.scopes
        check((!wantDrive || grantedDrive) && (!wantYoutube || grantedYoutube)) {
            "The requested Google permissions were not granted."
        }
        val assertion = Parameters.build {
            append("providerId", "google.com")
            append("access_token", grant.accessToken)
        }.formUrlEncode()
        val result = firebaseRequest(
            "https://identitytoolkit.googleapis.com/v1/accounts:signInWithIdp",
            ContentType.Application.Json,
            buildJsonObject {
                put("requestUri", "http://localhost")
                put("postBody", assertion)
                put("returnSecureToken", true)
            }.toString(),
        )
        val uid = result.required("localId")
        val email = result.required("email")
        val idToken = TimedToken(result.required("idToken"), result.required("expiresIn").toLong())
        val refreshToken = result.required("refreshToken")
        val previous = profile.value
        check(!requireSameUser || previous == null || uid == previous.uid) {
            "Choose the Google account already connected to CrateSync."
        }
        if (uid != previous?.uid) {
            drive = null
            youtube = null
        }
        val token = TimedToken(grant.accessToken, grant.expiresInSeconds)
        if (grantedDrive) drive = token
        if (grantedYoutube) youtube = token
        firebase = idToken
        refresh = refreshToken
        AuthUserProfile(uid, email, result["displayName"]?.jsonPrimitive?.content ?: email,
            getDriveAccessToken() != null, getYouTubeAccessToken() != null).also { profile.value = it }
    }

    override suspend fun getFirebaseIdToken(): String? = lock.withLock {
        firebase?.valid()?.let { return@withLock it }
        val current = refresh ?: return@withLock null
        val result = firebaseRequest(
            "https://securetoken.googleapis.com/v1/token",
            ContentType.Application.FormUrlEncoded,
            Parameters.build {
                append("grant_type", "refresh_token")
                append("refresh_token", current)
            }.formUrlEncode(),
        )
        val token = TimedToken(result.required("id_token"), result.required("expires_in").toLong())
        refresh = result.required("refresh_token")
        firebase = token
        token.valid()
    }

    private suspend fun firebaseRequest(url: String, type: ContentType, body: String): JsonObject {
        val attestation = appCheckToken()
        val response = http.post(url) {
            url { parameters.append("key", apiKey) }
            appHeaders.forEach { (key, value) -> header(key, value) }
            header("X-Firebase-AppCheck", attestation)
            contentType(type)
            setBody(body)
        }
        check(response.status.isSuccess()) {
            "Firebase could not verify this sign-in (HTTP ${response.status.value})."
        }
        return Json.parseToJsonElement(response.bodyAsText()).jsonObject
    }

    private fun JsonObject.required(key: String) = this[key]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
        ?: error("Firebase returned an incomplete sign-in response.")

    override suspend fun signOut() = lock.withLock {
        drive = null
        youtube = null
        firebase = null
        refresh = null
        profile.value = null
    }
}
