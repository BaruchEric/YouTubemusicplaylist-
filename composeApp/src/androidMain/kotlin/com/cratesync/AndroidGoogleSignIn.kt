package com.cratesync

import android.app.Activity
import android.content.pm.PackageManager
import androidx.activity.ComponentActivity
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import com.google.firebase.FirebaseApp
import com.google.firebase.appcheck.FirebaseAppCheck
import com.cratesync.platform.GoogleGrant
import com.cratesync.platform.NativeGoogleAuth
import java.security.MessageDigest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.tasks.await

internal class AndroidGoogleSignIn(private val activity: ComponentActivity) {
    private val client = Identity.getAuthorizationClient(activity)
    private var pending: CompletableDeferred<AuthorizationResult>? = null
    private val consent = activity.registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        val request = pending ?: return@registerForActivityResult
        if (result.resultCode != Activity.RESULT_OK) {
            request.completeExceptionally(IllegalStateException("Google sign-in was cancelled."))
        } else {
            runCatching { client.getAuthorizationResultFromIntent(result.data) }
                .onSuccess(request::complete).onFailure(request::completeExceptionally)
        }
    }

    @Suppress("DEPRECATION")
    fun createAuth(): NativeGoogleAuth {
        configureAppAttestation()
        val signature = activity.packageManager.getPackageInfo(activity.packageName, PackageManager.GET_SIGNATURES).signatures!!.first()
        val sha1 = MessageDigest.getInstance("SHA-1").digest(signature.toByteArray()).joinToString("") { "%02X".format(it) }
        return NativeGoogleAuth(
            apiKey = FirebaseApp.getInstance().options.apiKey,
            appHeaders = mapOf("X-Android-Package" to activity.packageName, "X-Android-Cert" to sha1),
            appCheckToken = { FirebaseAppCheck.getInstance().getAppCheckToken(false).await().token },
            authorize = ::authorize,
        )
    }

    private suspend fun authorize(scopes: Set<String>): GoogleGrant {
        val request = AuthorizationRequest.builder().setRequestedScopes(scopes.map(::Scope)).build()
        val result = client.authorize(request).await()
        val resolved = if (result.hasResolution()) {
            val deferred = CompletableDeferred<AuthorizationResult>()
            pending = deferred
            try {
                consent.launch(IntentSenderRequest.Builder(checkNotNull(result.pendingIntent)).build())
                deferred.await()
            } finally {
                pending = null
            }
        } else result
        return GoogleGrant(checkNotNull(resolved.accessToken) { "Google returned no access token." },
            resolved.grantedScopes.toSet(), 3600)
    }
}
