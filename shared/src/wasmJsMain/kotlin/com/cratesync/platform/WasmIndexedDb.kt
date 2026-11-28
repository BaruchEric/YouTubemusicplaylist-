@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package com.cratesync.platform

import kotlinx.coroutines.await
import kotlinx.serialization.json.Json
import kotlin.js.JsAny
import kotlin.js.JsBoolean
import kotlin.js.JsString
import kotlin.js.Promise
import kotlin.js.toBoolean

internal const val CRATESYNC_IDB_NAME = "cratesync_kmp_v1"

@JsFun(
    """(dbName) => {
        globalThis.__cratesyncIdbCache = globalThis.__cratesyncIdbCache || Object.create(null);
        if (globalThis.__cratesyncIdbCache[dbName]) {
            return globalThis.__cratesyncIdbCache[dbName];
        }
        const promise = new Promise((resolve, reject) => {
            if (typeof indexedDB === 'undefined' || !indexedDB) {
                resolve(null);
                return;
            }
            const req = indexedDB.open(dbName, 1);
            req.onupgradeneeded = () => {
                const db = req.result;
                if (!db.objectStoreNames.contains('library_state')) {
                    db.createObjectStore('library_state');
                }
                if (!db.objectStoreNames.contains('offline_audio')) {
                    db.createObjectStore('offline_audio');
                }
                if (!db.objectStoreNames.contains('directory_handles')) {
                    db.createObjectStore('directory_handles');
                }
            };
            req.onsuccess = () => resolve(req.result);
            req.onerror = () => resolve(null);
        });
        globalThis.__cratesyncIdbCache[dbName] = promise;
        return promise;
    }"""
)
internal external fun idbOpenDatabase(dbName: String): Promise<JsAny?>

@JsFun(
    """async (dbName) => {
        const db = await globalThis.__cratesyncIdbCache?.[dbName];
        if (!db) return '{}';
        return await new Promise((resolve) => {
            try {
                const tx = db.transaction('library_state', 'readonly');
                const store = tx.objectStore('library_state');
                const out = Object.create(null);
                const req = store.openCursor();
                req.onsuccess = () => {
                    const cursor = req.result;
                    if (cursor) {
                        if (typeof cursor.key === 'string' && typeof cursor.value === 'string') {
                            out[cursor.key] = cursor.value;
                        }
                        cursor.continue();
                    } else {
                        resolve(JSON.stringify(out));
                    }
                };
                req.onerror = () => resolve('{}');
            } catch (_) {
                resolve('{}');
            }
        });
    }"""
)
private external fun idbLoadAllStateJson(dbName: String): Promise<JsString>

@JsFun(
    """async (dbName, storeName, key, value) => {
        const db = await globalThis.__cratesyncIdbCache?.[dbName];
        if (!db) return;
        await new Promise((resolve, reject) => {
            const tx = db.transaction(storeName, 'readwrite');
            tx.objectStore(storeName).put(value, key);
            tx.oncomplete = () => resolve();
            tx.onerror = () => reject(tx.error || new Error('IndexedDB put failed'));
        });
    }"""
)
private external fun idbPutString(dbName: String, storeName: String, key: String, value: String): Promise<JsAny?>

@JsFun(
    """async (dbName, storeName, key) => {
        const db = await globalThis.__cratesyncIdbCache?.[dbName];
        if (!db) return;
        await new Promise((resolve, reject) => {
            const tx = db.transaction(storeName, 'readwrite');
            tx.objectStore(storeName).delete(key);
            tx.oncomplete = () => resolve();
            tx.onerror = () => reject(tx.error || new Error('IndexedDB delete failed'));
        });
    }"""
)
internal external fun idbDeleteKey(dbName: String, storeName: String, key: String): Promise<JsAny?>

@JsFun(
    """async (dbName, key, base64Data) => {
        const db = await globalThis.__cratesyncIdbCache?.[dbName];
        if (!db) return;
        const bin = atob(base64Data);
        const bytes = new Uint8Array(bin.length);
        for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
        await new Promise((resolve, reject) => {
            const tx = db.transaction('offline_audio', 'readwrite');
            tx.objectStore('offline_audio').put(bytes, key);
            tx.oncomplete = () => resolve();
            tx.onerror = () => reject(tx.error || new Error('IndexedDB audio put failed'));
        });
    }"""
)
internal external fun idbPutOfflineAudioBase64(dbName: String, key: String, base64Data: String): Promise<JsAny?>

@JsFun(
    """async (dbName, key, maxBytes) => {
        const db = await globalThis.__cratesyncIdbCache?.[dbName];
        if (!db) return null;
        const raw = await new Promise((resolve) => {
            try {
                const tx = db.transaction('offline_audio', 'readonly');
                const req = tx.objectStore('offline_audio').get(key);
                req.onsuccess = () => resolve(req.result || null);
                req.onerror = () => resolve(null);
            } catch (_) {
                resolve(null);
            }
        });
        if (!raw) return null;
        let bytes = raw instanceof Uint8Array ? raw : new Uint8Array(raw);
        if (maxBytes > 0 && bytes.length > maxBytes) {
            bytes = bytes.subarray(0, maxBytes);
        }
        const CHUNK = 0x8000;
        let binary = '';
        for (let i = 0; i < bytes.length; i += CHUNK) {
            binary += String.fromCharCode.apply(null, bytes.subarray(i, i + CHUNK));
        }
        return btoa(binary);
    }"""
)
internal external fun idbGetOfflineAudioBase64(dbName: String, key: String, maxBytes: Int): Promise<JsString?>

@JsFun(
    """async (dbName, key) => {
        const db = await globalThis.__cratesyncIdbCache?.[dbName];
        if (!db) return false;
        return await new Promise((resolve) => {
            try {
                const tx = db.transaction('offline_audio', 'readonly');
                const req = tx.objectStore('offline_audio').count(key);
                req.onsuccess = () => resolve((req.result || 0) > 0);
                req.onerror = () => resolve(false);
            } catch (_) {
                resolve(false);
            }
        });
    }"""
)
internal external fun idbHasOfflineAudio(dbName: String, key: String): Promise<JsBoolean>

@JsFun(
    """async (dbName) => {
        const existing = globalThis.__cratesyncIdbCache?.[dbName];
        if (existing) {
            try {
                const db = await existing;
                if (db) db.close();
            } catch (_) {}
            delete globalThis.__cratesyncIdbCache[dbName];
        }
        if (typeof indexedDB === 'undefined' || !indexedDB) return;
        await new Promise((resolve) => {
            const req = indexedDB.deleteDatabase(dbName);
            req.onsuccess = () => resolve();
            req.onerror = () => resolve();
            req.onblocked = () => resolve();
        });
    }"""
)
internal external fun idbDeleteDatabase(dbName: String): Promise<JsAny?>

/**
 * IndexedDB-backed [LibraryPersistence] for Kotlin/WasmJs.
 * Falls back gracefully to an in-memory map if IndexedDB is unavailable in the browser context.
 */
class WasmIndexedDbPersistence(
    private val dbName: String = CRATESYNC_IDB_NAME,
) : LibraryPersistence {
    private val json = Json { ignoreUnknownKeys = true }
    private val fallback = mutableMapOf<String, String>()

    override suspend fun loadAll(): Map<String, String> {
        val db = runCatching { idbOpenDatabase(dbName).await<JsAny?>() }.getOrNull()
        if (db == null) return fallback.toMap()
        val raw = runCatching { idbLoadAllStateJson(dbName).await<JsString>().toString() }.getOrElse { "{}" }
        return runCatching { json.decodeFromString<Map<String, String>>(raw) }.getOrElse { emptyMap() }
    }

    override suspend fun put(key: String, value: String) {
        fallback[key] = value
        val db = runCatching { idbOpenDatabase(dbName).await<JsAny?>() }.getOrNull() ?: return
        runCatching { idbPutString(dbName, "library_state", key, value).await<JsAny?>() }
    }

    override suspend fun remove(key: String) {
        fallback.remove(key)
        val db = runCatching { idbOpenDatabase(dbName).await<JsAny?>() }.getOrNull() ?: return
        runCatching { idbDeleteKey(dbName, "library_state", key).await<JsAny?>() }
    }
}
