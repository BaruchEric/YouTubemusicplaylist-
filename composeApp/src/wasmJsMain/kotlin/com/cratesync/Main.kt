package com.cratesync

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.window.ComposeViewport
import com.cratesync.platform.PlatformDatabaseDriverFactory
import com.cratesync.platform.WasmFileSystem
import com.cratesync.platform.WasmIndexedDbPersistence
import com.cratesync.platform.WasmUrlOpener
import com.cratesync.platform.WasmWebAudioEngine
import com.cratesync.state.createCrateSyncStore
import com.cratesync.ui.CrateSyncApp
import kotlinx.browser.document
import kotlinx.browser.window
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@OptIn(ExperimentalComposeUiApi::class)
fun main() {
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    val auth = WasmFirebaseAuth()
    val origin = window.location.origin.ifBlank { "http://127.0.0.1:3000" }
    val store = createCrateSyncStore(
        scope = appScope,
        driverFactory = PlatformDatabaseDriverFactory(),
        audioEngine = WasmWebAudioEngine(),
        fileSystem = WasmFileSystem(),
        auth = auth,
        urlOpener = WasmUrlOpener(),
        apiBaseUrl = origin,
        persistence = WasmIndexedDbPersistence(),
    )

    // Hydrate saved tracks, playlists, watched folders, and settings from IndexedDB.
    appScope.launch {
        runCatching { store.hydratePersistence() }
    }

    // Firebase is optional for the local-first dashboard. Initialize it in the
    // background and retry transient config/network failures; a sign-in click while
    // it is unavailable gets a retryable toast from WasmFirebaseAuth instead of a
    // blank app.
    appScope.launch {
        while (!auth.isReady) {
            runCatching { auth.initialize() }
            if (!auth.isReady) delay(5_000L)
        }
    }
    // Firebase App Check attaches its reCAPTCHA widget to the document body.
    ComposeViewport(document.getElementById("studio") as org.w3c.dom.HTMLElement) {
        CrateSyncApp(store = store)
    }
}
