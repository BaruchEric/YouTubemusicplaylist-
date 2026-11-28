@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
@file:JsModule("firebase/auth")

package com.cratesync

import kotlin.js.JsAny
import kotlin.js.Promise

external interface FirebaseAuth : JsAny {
    val currentUser: FirebaseUser?
    fun authStateReady(): Promise<JsAny?>
}

external interface FirebaseUser : JsAny {
    val uid: String
    val email: String?
    val displayName: String?
    fun getIdToken(forceRefresh: Boolean): Promise<JsAny?>
}

external interface FirebaseOAuthCredential : JsAny {
    val accessToken: String?
}

external interface FirebaseUserCredential : JsAny {
    val user: FirebaseUser
}

external interface FirebasePersistence : JsAny

external val inMemoryPersistence: FirebasePersistence

external val browserPopupRedirectResolver: JsAny

external fun initializeAuth(app: FirebaseApp, options: JsAny): FirebaseAuth

external class GoogleAuthProvider : JsAny {
    constructor()
    fun addScope(scope: String)
    fun setCustomParameters(parameters: JsAny)

    companion object {
        fun credentialFromResult(result: FirebaseUserCredential): FirebaseOAuthCredential?
    }
}

external fun signInWithPopup(auth: FirebaseAuth, provider: GoogleAuthProvider): Promise<FirebaseUserCredential>

external fun reauthenticateWithPopup(user: FirebaseUser, provider: GoogleAuthProvider): Promise<FirebaseUserCredential>

external fun signOut(auth: FirebaseAuth): Promise<JsAny?>
