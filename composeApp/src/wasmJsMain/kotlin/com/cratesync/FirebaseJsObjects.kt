@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package com.cratesync

import kotlin.js.JsAny

external interface FirebaseFetchResult : JsAny {
    val ok: Boolean
    val status: Int
    val text: String
}

@JsFun("(apiKey, authDomain, projectId, storageBucket, messagingSenderId, appId, measurementId) => ({ apiKey, authDomain, projectId, storageBucket, messagingSenderId, appId, measurementId })")
external fun firebaseOptions(
    apiKey: String,
    authDomain: String,
    projectId: String,
    storageBucket: String,
    messagingSenderId: String,
    appId: String,
    measurementId: String,
): FirebaseOptions

@JsFun("(provider) => ({ provider, isTokenAutoRefreshEnabled: true })")
external fun firebaseAppCheckOptions(provider: ReCaptchaEnterpriseProvider): JsAny

@JsFun("(persistence, popupRedirectResolver) => ({ persistence, popupRedirectResolver })")
external fun firebaseAuthOptions(persistence: FirebasePersistence, popupRedirectResolver: JsAny): JsAny

@JsFun("(email) => ({ login_hint: email })")
external fun firebaseLoginHintParameters(email: String): JsAny

@JsFun("() => ({ prompt: 'select_account' })")
external fun firebaseSelectAccountParameters(): JsAny

@JsFun("(value) => encodeURIComponent(value)")
external fun firebaseUrlEncode(value: String): String

@JsFun("(url) => fetch(url).then(async response => ({ ok: response.ok, status: response.status, text: await response.text() }))")
external fun firebaseFetchText(url: String): kotlin.js.Promise<FirebaseFetchResult>

@JsFun("(url, body) => fetch(url, { method: 'POST', headers: { 'Content-Type': 'application/x-www-form-urlencoded' }, body }).then(async response => ({ ok: response.ok, status: response.status, text: await response.text() }))")
external fun firebaseFetchTextPost(url: String, body: String): kotlin.js.Promise<FirebaseFetchResult>
