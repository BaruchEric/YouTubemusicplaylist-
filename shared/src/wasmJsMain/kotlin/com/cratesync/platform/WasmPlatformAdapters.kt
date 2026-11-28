@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package com.cratesync.platform

import app.cash.sqldelight.db.SqlDriver
import io.ktor.client.HttpClient
import io.ktor.client.engine.js.Js
import kotlin.random.Random

@JsFun("() => Date.now()")
private external fun jsDateNow(): Double

@JsFun("(str) => str.normalize('NFC')")
private external fun jsNormalizeNfc(str: String): String

@JsFun("(str) => str.normalize('NFKD').replace(/\\p{M}+/gu, '')")
private external fun jsNormalizeNfkdStrip(str: String): String

@JsFun("(url) => { window.open(url, '_blank', 'noopener,noreferrer'); }")
private external fun jsOpenExternalUrl(url: String)

actual fun currentTimeMillis(): Long = jsDateNow().toLong()

actual fun randomUuid(): String {
    val hex = "0123456789abcdef"
    return buildString(36) {
        for (i in 0 until 36) {
            when (i) {
                8, 13, 18, 23 -> append('-')
                14 -> append('4')
                19 -> append(hex[8 + Random.nextInt(4)])
                else -> append(hex[Random.nextInt(16)])
            }
        }
    }
}

actual fun normalizeUnicodeNfc(input: String): String = jsNormalizeNfc(input)
actual fun normalizeUnicodeNfkdStripMarks(input: String): String = jsNormalizeNfkdStrip(input)
actual fun detectPlatformName(): String = "Web (Wasm)"
actual fun createPlatformHttpClient(): HttpClient = HttpClient(Js)

actual class PlatformDatabaseDriverFactory {
    // Web Wasm persists library state asynchronously through WasmIndexedDbPersistence.
    actual fun createDriver(): SqlDriver? = null
}

class WasmUrlOpener : PlatformUrlOpener {
    override fun openUrl(url: String) = jsOpenExternalUrl(url)
}
