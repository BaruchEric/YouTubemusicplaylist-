@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package com.cratesync

import com.cratesync.platform.AuthUserProfile
import com.cratesync.platform.PlatformAuth
import com.cratesync.platform.currentTimeMillis
import kotlinx.coroutines.await
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.js.JsAny

private const val POPUP_CANCELLED_MESSAGE = "Google sign-in was cancelled."
private const val POPUP_BLOCKED_MESSAGE = "Google sign-in was blocked. Allow pop-ups for this site and try again."
private const val UNAUTHORIZED_DOMAIN_MESSAGE = "This web address is not authorized for Google sign-in."
private const val NETWORK_FAILURE_MESSAGE = "Google sign-in could not reach Firebase. Check your connection and try again."

@Serializable
private data class FirebaseWebConfig(
    val apiKey: String,
    val authDomain: String,
    val projectId: String,
    val appId: String,
    val messagingSenderId: String,
    val storageBucket: String = "",
    val measurementId: String = "",
    val recaptchaSiteKey: String = "",
)

/**
 * Firebase's official Web SDK bridge for the Wasm target.
 *
 * Firebase Auth is configured with in-memory persistence. Google access tokens and
 * the Firebase ID token therefore live only for this page session and are cleared on
 * logout or token expiry.
 */
class WasmFirebaseAuth : PlatformAuth {
    private val _user = MutableStateFlow<AuthUserProfile?>(null)
    override val user: StateFlow<AuthUserProfile?> = _user.asStateFlow()

    private val tokens = WasmAuthTokenState()
    private var firebaseApp: FirebaseApp? = null
    private var firebaseAuth: FirebaseAuth? = null
    private var firebaseUser: FirebaseUser? = null
    private var firebaseIdToken: String? = null

    val isReady: Boolean
        get() = firebaseAuth != null

    /**
     * Starts Firebase independently of dashboard creation. A transient config or
     * network failure leaves the local-first UI usable; Main retries this method and
     * sign-in reports a retryable message until the bridge is ready.
     */
    suspend fun initialize() {
        if (firebaseAuth != null) return

        val response = firebaseFetchText("./firebase-applet-config.json").await<FirebaseFetchResult>()
        check(response.ok) {
            "Firebase configuration could not be loaded (${response.status})."
        }
        val config = Json { ignoreUnknownKeys = true }
            .decodeFromString<FirebaseWebConfig>(response.text)

        val app = firebaseApp ?: initializeApp(
            firebaseOptions(
                apiKey = config.apiKey,
                authDomain = config.authDomain,
                projectId = config.projectId,
                storageBucket = config.storageBucket,
                messagingSenderId = config.messagingSenderId,
                appId = config.appId,
                measurementId = config.measurementId,
            ),
            "CrateSyncStudio",
        ).also { firebaseApp = it }

        if (config.recaptchaSiteKey.isNotBlank()) {
            initializeAppCheck(
                app,
                firebaseAppCheckOptions(ReCaptchaEnterpriseProvider(config.recaptchaSiteKey)),
            )
        }

        val readyAuth = initializeAuth(
            app,
            firebaseAuthOptions(inMemoryPersistence, browserPopupRedirectResolver),
        )
        firebaseAuth = readyAuth
        restoreCurrentUser(readyAuth)
    }

    private fun requireFirebaseAuth(): FirebaseAuth = firebaseAuth
        ?: throw IllegalStateException("Google sign-in is still initializing. Please try again in a moment.")

    override suspend fun signInGoogle(requestDrive: Boolean, requestYouTube: Boolean): AuthUserProfile {
        val auth = requireFirebaseAuth()
        val provider = googleProvider(requestDrive, requestYouTube)

        // Keep this call before the first suspension. The UI invokes this method from
        // its click handler, and Firebase requires signInWithPopup to retain that
        // direct browser user gesture.
        val popup = signInWithPopup(auth, provider)
        val result = try {
            popup.await<FirebaseUserCredential>()
        } catch (failure: Throwable) {
            throw friendlyPopupFailure(failure)
        }

        return finishGoogleSignIn(result, requestDrive, requestYouTube)
    }

    override suspend fun requestAdditionalScopes(drive: Boolean, youtube: Boolean): AuthUserProfile {
        val auth = requireFirebaseAuth()
        val existingUser = firebaseUser ?: auth.currentUser
        if (existingUser == null) return signInGoogle(requestDrive = drive, requestYouTube = youtube)

        val provider = googleProvider(drive, youtube)
        // Additional permissions must reauthenticate the current Firebase user. A
        // login_hint on signInWithPopup alone does not enforce account identity.
        val popup = reauthenticateWithPopup(existingUser, provider)
        val result = try {
            popup.await<FirebaseUserCredential>()
        } catch (failure: Throwable) {
            throw friendlyPopupFailure(failure)
        }
        return finishGoogleSignIn(result, drive, youtube)
    }

    internal suspend fun finishGoogleSignIn(
        result: FirebaseUserCredential,
        requestDrive: Boolean,
        requestYouTube: Boolean,
    ): AuthUserProfile {
        val signedInUser = result.user
        val accessToken = GoogleAuthProvider.credentialFromResult(result)?.accessToken
        val grantedScopes = if (requestDrive || requestYouTube) {
            require(!accessToken.isNullOrBlank()) {
                "Google did not return an OAuth access token. Try signing in again."
            }
            googleGrantedScopes(accessToken)
        } else {
            emptySet()
        }
        val missingScopes = missingGoogleScopes(grantedScopes, requestDrive, requestYouTube)
        require(missingScopes.isEmpty()) {
            "Google sign-in did not grant the requested permission(s): ${missingScopes.joinToString()}."
        }

        if (firebaseUser?.uid != signedInUser.uid) tokens.clear()

        // Fetch the Firebase ID token from the signed-in Firebase user rather than
        // treating the Google OAuth access token as an API credential for Firebase.
        val idToken = try {
            signedInUser.firebaseIdToken()
        } catch (failure: Throwable) {
            firebaseIdToken = null
            tokens.clear()
            throw IllegalStateException("Firebase could not issue an ID token. Try signing in again.", failure)
        }

        val issuedAt = currentTimeMillis()
        if (requestDrive) tokens.setDriveToken(accessToken!!, issuedAt)
        if (requestYouTube) tokens.setYouTubeToken(accessToken!!, issuedAt)
        firebaseUser = signedInUser
        firebaseIdToken = idToken
        return publishUser() ?: error("Firebase sign-in returned no user.")
    }

    override suspend fun getFirebaseIdToken(): String? {
        val user = firebaseUser ?: return null
        return try {
            user.firebaseIdToken().also { firebaseIdToken = it }
        } catch (_: Throwable) {
            firebaseIdToken = null
            null
        }
    }

    override fun getDriveAccessToken(): String? = tokens.driveAccessToken(currentTimeMillis()).also {
        publishUser()
    }

    override fun getYouTubeAccessToken(): String? = tokens.youtubeAccessToken(currentTimeMillis()).also {
        publishUser()
    }

    override suspend fun signOut() {
        try {
            firebaseAuth?.let { signOut(it).await<JsAny?>() }
        } finally {
            firebaseUser = null
            firebaseIdToken = null
            tokens.clear()
            _user.value = null
        }
    }

    private suspend fun restoreCurrentUser(auth: FirebaseAuth) {
        auth.authStateReady().await<JsAny?>()
        firebaseUser = auth.currentUser
        firebaseIdToken = firebaseUser?.let { user ->
            runCatching { user.firebaseIdToken() }.getOrNull()
        }
        if (firebaseUser != null) publishUser()
    }

    private fun googleProvider(drive: Boolean, youtube: Boolean): GoogleAuthProvider =
        GoogleAuthProvider().also { provider ->
            if (drive) {
                provider.addScope(DRIVE_READ_ONLY_SCOPE)
                provider.addScope(DRIVE_FILE_SCOPE)
            }
            if (youtube) provider.addScope(YOUTUBE_SCOPE)

            val existingEmail = firebaseUser?.email
            if (existingEmail.isNullOrBlank()) {
                provider.setCustomParameters(firebaseSelectAccountParameters())
            } else {
                provider.setCustomParameters(firebaseLoginHintParameters(existingEmail))
            }
        }

    private suspend fun googleGrantedScopes(accessToken: String): Set<String> {
        val response = firebaseFetchTextPost(
            "https://oauth2.googleapis.com/tokeninfo",
            "access_token=${firebaseUrlEncode(accessToken)}",
        ).await<FirebaseFetchResult>()
        check(response.ok) { "Google did not return the OAuth grant details (${response.status})." }
        val body = Json.parseToJsonElement(response.text).jsonObject
        return body["scope"]?.jsonPrimitive?.content
            .orEmpty()
            .split(' ')
            .filter(String::isNotBlank)
            .toSet()
    }

    private suspend fun FirebaseUser.firebaseIdToken(): String {
        val token = getIdToken(false).await<JsAny?>()?.toString().orEmpty()
        require(token.isNotBlank()) { "Firebase returned an empty ID token." }
        return token
    }

    private fun publishUser(): AuthUserProfile? {
        val user = firebaseUser ?: run {
            _user.value = null
            return null
        }
        val now = currentTimeMillis()
        return AuthUserProfile(
            uid = user.uid,
            email = user.email.orEmpty(),
            displayName = user.displayName.orEmpty(),
            hasDriveScope = tokens.hasDriveToken(now),
            hasYouTubeScope = tokens.hasYouTubeToken(now),
        ).also { _user.value = it }
    }

    private fun friendlyPopupFailure(failure: Throwable): Throwable {
        val details = failure.message.orEmpty().lowercase()
        return when {
            "popup-closed-by-user" in details || "cancelled-popup-request" in details ->
                IllegalStateException(POPUP_CANCELLED_MESSAGE, failure)
            "popup-blocked" in details ->
                IllegalStateException(POPUP_BLOCKED_MESSAGE, failure)
            "unauthorized-domain" in details ->
                IllegalStateException(UNAUTHORIZED_DOMAIN_MESSAGE, failure)
            "network-request-failed" in details ->
                IllegalStateException(NETWORK_FAILURE_MESSAGE, failure)
            else -> IllegalStateException(failure.message ?: "Google sign-in failed.", failure)
        }
    }

}
