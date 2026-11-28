@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
@file:JsModule("firebase/app-check")

package com.cratesync

import kotlin.js.JsAny

external interface FirebaseAppCheck : JsAny

external class ReCaptchaEnterpriseProvider(siteKey: String) : JsAny

external fun initializeAppCheck(app: FirebaseApp, options: JsAny): FirebaseAppCheck
