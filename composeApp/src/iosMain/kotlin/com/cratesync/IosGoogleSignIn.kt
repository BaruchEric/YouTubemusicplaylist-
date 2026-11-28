package com.cratesync

import com.cratesync.platform.GoogleGrant
import com.cratesync.platform.NativeGoogleAuth
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

interface IosGoogleProvider {
    fun authorize(scopes: List<String>, callback: IosGoogleCallback)
    fun attest(callback: IosAttestationCallback)
    fun cancelAuthorization()
}

interface IosGoogleCallback {
    fun granted(accessToken: String, scopes: List<String>, expiresIn: Long)
    fun failed(message: String)
}

interface IosAttestationCallback {
    fun succeeded(token: String)
    fun failed(message: String)
}

internal fun iosGoogleAuth(provider: IosGoogleProvider, apiKey: String, bundleId: String) = NativeGoogleAuth(
    apiKey = apiKey,
    appHeaders = mapOf("X-Ios-Bundle-Identifier" to bundleId),
    appCheckToken = {
        suspendCancellableCoroutine { continuation ->
            provider.attest(object : IosAttestationCallback {
                override fun succeeded(token: String) { if (continuation.isActive) continuation.resume(token) }
                override fun failed(message: String) {
                    if (continuation.isActive) continuation.resumeWithException(IllegalStateException(message))
                }
            })
        }
    },
    authorize = { scopes ->
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { provider.cancelAuthorization() }
            provider.authorize(scopes.toList(), object : IosGoogleCallback {
                override fun granted(accessToken: String, scopes: List<String>, expiresIn: Long) {
                    if (continuation.isActive) continuation.resume(GoogleGrant(accessToken, scopes.toSet(), expiresIn))
                }
                override fun failed(message: String) {
                    if (continuation.isActive) continuation.resumeWithException(IllegalStateException(message))
                }
            })
        }
    },
)
