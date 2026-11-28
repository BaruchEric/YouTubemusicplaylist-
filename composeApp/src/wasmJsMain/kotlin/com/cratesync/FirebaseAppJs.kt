@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
@file:JsModule("firebase/app")

package com.cratesync

import kotlin.js.JsAny

external interface FirebaseOptions : JsAny

external interface FirebaseApp : JsAny

external fun initializeApp(options: FirebaseOptions, name: String): FirebaseApp
