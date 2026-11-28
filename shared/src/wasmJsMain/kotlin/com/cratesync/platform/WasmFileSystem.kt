@file:OptIn(
    kotlin.js.ExperimentalWasmJsInterop::class,
    kotlin.io.encoding.ExperimentalEncodingApi::class,
)

package com.cratesync.platform

import com.cratesync.model.ScanErrorCode
import com.cratesync.model.ScanErrorEntry
import kotlinx.coroutines.await
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.io.encoding.Base64
import kotlin.js.JsAny
import kotlin.js.JsBoolean
import kotlin.js.JsString
import kotlin.js.Promise
import kotlin.js.toBoolean

@Serializable
private data class WasmScannedFileDto(
    val name: String,
    val relativePath: String,
    val size: Long,
    val headBase64: String? = null,
    val tailBase64: String? = null,
)

@Serializable
private data class WasmScanErrorDto(
    val path: String,
    val message: String,
    val code: String = "unreadable-file",
)

@Serializable
private data class WasmFolderScanBatchDto(
    val folderName: String,
    val nativePathOrUri: String,
    val totalFilesEncountered: Int,
    val skippedNonAudioCount: Int,
    val audioFiles: List<WasmScannedFileDto> = emptyList(),
    val errors: List<WasmScanErrorDto> = emptyList(),
)

@JsFun(
    """() => {
        const AUDIO_EXTS = new Set([
            'mp3', 'flac', 'm4a', 'mp4', 'aac', 'wav', 'ogg', 'oga',
            'opus', 'aiff', 'aif', 'aifc', 'alac', 'wma', 'webm',
        ]);
        const fold = (s) => String(s || '').normalize('NFC').toLowerCase();
        const isAudio = (name, type) => {
            if (typeof type === 'string' && type.toLowerCase().startsWith('audio/')) return true;
            const dot = name.lastIndexOf('.');
            if (dot < 0 || dot === name.length - 1) return false;
            return AUDIO_EXTS.has(name.slice(dot + 1).toLowerCase());
        };
        const bytesToBase64 = (u8) => {
            const CHUNK = 0x8000;
            let bin = '';
            for (let i = 0; i < u8.length; i += CHUNK) {
                bin += String.fromCharCode.apply(null, u8.subarray(i, i + CHUNK));
            }
            return btoa(bin);
        };
        const readSliceBase64 = async (file, start, end) => {
            const slice = end === undefined ? file.slice(start) : file.slice(start, end);
            const buf = await slice.arrayBuffer();
            return bytesToBase64(new Uint8Array(buf));
        };
        const ensurePermission = async (handle, mayPrompt) => {
            if (!handle) return 'denied';
            try {
                if (typeof handle.queryPermission === 'function') {
                    const current = await handle.queryPermission({ mode: 'read' });
                    if (current === 'granted') return 'granted';
                    if (!mayPrompt) return current;
                }
                if (mayPrompt && typeof handle.requestPermission === 'function') {
                    return await handle.requestPermission({ mode: 'read' });
                }
                return 'granted';
            } catch (_) {
                return 'denied';
            }
        };
        const findEntryFolded = async (dir, wantedName, kind) => {
            const target = fold(wantedName);
            if (typeof dir.entries !== 'function') return null;
            for await (const [name, entry] of dir.entries()) {
                if ((!kind || entry.kind === kind) && fold(name) === target) return entry;
            }
            return null;
        };
        const resolveFileFromHandle = async (root, relativePath) => {
            const parts = relativePath.replace(/\\/g, '/').split('/').filter(Boolean);
            if (parts.length < 2) return null;
            if (fold(parts[0]) !== fold(root.name)) return null;
            let dir = root;
            for (let i = 1; i < parts.length - 1; i++) {
                const seg = parts[i];
                let next = null;
                try {
                    next = await dir.getDirectoryHandle(seg);
                } catch (_) {
                    next = await findEntryFolded(dir, seg, 'directory');
                }
                if (!next) return null;
                dir = next;
            }
            const fileName = parts[parts.length - 1];
            let fileHandle = null;
            try {
                fileHandle = await dir.getFileHandle(fileName);
            } catch (_) {
                fileHandle = await findEntryFolded(dir, fileName, 'file');
            }
            return fileHandle ? await fileHandle.getFile() : null;
        };
        return {
            handlesById: Object.create(null),
            filesByRelPath: Object.create(null),
            filesByFoldedRelPath: Object.create(null),
            fold,
            isAudio,
            bytesToBase64,
            readSliceBase64,
            ensurePermission,
            resolveFileFromHandle,
            rememberFile(relPath, file) {
                this.filesByRelPath[relPath] = file;
                this.filesByFoldedRelPath[fold(relPath)] = file;
            },
            findSessionFile(relPath) {
                return this.filesByRelPath[relPath] || this.filesByFoldedRelPath[fold(relPath)] || null;
            },
            async loadStoredHandles(dbName) {
                const db = await globalThis.__cratesyncIdbCache?.[dbName];
                if (!db) return [];
                return await new Promise((resolve) => {
                    try {
                        const tx = db.transaction('directory_handles', 'readonly');
                        const out = [];
                        const req = tx.objectStore('directory_handles').openCursor();
                        req.onsuccess = () => {
                            const cursor = req.result;
                            if (cursor) {
                                const val = cursor.value;
                                if (val && val.id && val.handle) {
                                    out.push(val);
                                    this.handlesById[val.id] = val.handle;
                                }
                                cursor.continue();
                            } else {
                                resolve(out);
                            }
                        };
                        req.onerror = () => resolve([]);
                    } catch (_) {
                        resolve([]);
                    }
                });
            },
            async persistHandle(dbName, id, handle) {
                this.handlesById[id] = handle;
                const db = await globalThis.__cratesyncIdbCache?.[dbName];
                if (!db) return;
                await new Promise((resolve) => {
                    try {
                        const tx = db.transaction('directory_handles', 'readwrite');
                        tx.objectStore('directory_handles').put({ id, name: handle.name, handle }, id);
                        tx.oncomplete = () => resolve();
                        tx.onerror = () => resolve();
                    } catch (_) {
                        resolve();
                    }
                });
            },
            async scanHandle(handle, handleId) {
                const audioFiles = [];
                const errors = [];
                let totalFilesEncountered = 0;
                let skippedNonAudioCount = 0;
                const rootName = handle.name || 'Local Music';
                const walk = async (dir, prefix) => {
                    for await (const [name, entry] of dir.entries()) {
                        const rel = prefix ? prefix + '/' + name : rootName + '/' + name;
                        if (entry.kind === 'directory') {
                            try {
                                await walk(entry, rel);
                            } catch (err) {
                                errors.push({
                                    path: rel,
                                    message: (err && err.message) ? String(err.message) : 'Unable to read subfolder',
                                    code: 'inaccessible-folder',
                                });
                            }
                        } else if (entry.kind === 'file') {
                            totalFilesEncountered += 1;
                            try {
                                const file = await entry.getFile();
                                if (!isAudio(file.name || name, file.type)) {
                                    skippedNonAudioCount += 1;
                                    continue;
                                }
                                this.rememberFile(rel, file);
                                const headLen = Math.min(file.size, 131072);
                                const headBase64 = headLen > 0 ? await readSliceBase64(file, 0, headLen) : null;
                                const tailBase64 = file.size > 128 ? await readSliceBase64(file, file.size - 128, file.size) : null;
                                audioFiles.push({
                                    name: file.name || name,
                                    relativePath: rel,
                                    size: file.size,
                                    headBase64,
                                    tailBase64,
                                });
                            } catch (err) {
                                errors.push({
                                    path: rel,
                                    message: (err && err.message) ? String(err.message) : 'Unable to read file',
                                    code: 'unreadable-file',
                                });
                            }
                        }
                    }
                };
                await walk(handle, rootName);
                return JSON.stringify({
                    folderName: rootName,
                    nativePathOrUri: handleId,
                    totalFilesEncountered,
                    skippedNonAudioCount,
                    audioFiles,
                    errors,
                });
            },
        };
    }"""
)
private external fun createWasmFsBridge(): JsAny

@JsFun(
    """async (bridge, dbName, newHandleId) => {
        if (typeof globalThis.showDirectoryPicker === 'function') {
            let handle;
            try {
                // Keep showDirectoryPicker before any await so browser user activation is preserved.
                handle = await globalThis.showDirectoryPicker({ mode: 'read' });
            } catch (err) {
                if (err && (err.name === 'AbortError' || err.name === 'NotAllowedError')) return null;
                throw err;
            }
            let handleId = newHandleId;
            try {
                const stored = await bridge.loadStoredHandles(dbName);
                for (const entry of stored) {
                    if (entry.handle && typeof entry.handle.isSameEntry === 'function') {
                        try {
                            if (await entry.handle.isSameEntry(handle)) {
                                handleId = entry.id;
                                break;
                            }
                        } catch (_) {}
                    }
                }
            } catch (_) {}
            await bridge.persistHandle(dbName, handleId, handle);
            return await bridge.scanHandle(handle, handleId);
        }

        if (typeof document === 'undefined' || !document.body) return null;
        const pickedFiles = await new Promise((resolve) => {
            const input = document.createElement('input');
            input.type = 'file';
            input.multiple = true;
            input.setAttribute('webkitdirectory', '');
            input.setAttribute('directory', '');
            input.style.display = 'none';
            let settled = false;
            const finish = (files) => {
                if (settled) return;
                settled = true;
                input.remove();
                resolve(files);
            };
            input.addEventListener('change', () => finish(Array.from(input.files || [])));
            input.addEventListener('cancel', () => finish([]));
            document.body.appendChild(input);
            input.click();
        });
        if (!pickedFiles || pickedFiles.length === 0) return null;

        let folderName = 'Local Music';
        for (const f of pickedFiles) {
            const rel = (f.webkitRelativePath || '').replace(/\\/g, '/');
            const first = rel.split('/').filter(Boolean)[0];
            if (first) {
                folderName = first;
                break;
            }
        }
        const audioFiles = [];
        const errors = [];
        let totalFilesEncountered = 0;
        let skippedNonAudioCount = 0;
        for (const file of pickedFiles) {
            totalFilesEncountered += 1;
            const rawRel = (file.webkitRelativePath || '').replace(/\\/g, '/');
            const rel = rawRel && rawRel.includes('/') ? rawRel : folderName + '/' + file.name;
            if (!bridge.isAudio(file.name, file.type)) {
                skippedNonAudioCount += 1;
                continue;
            }
            try {
                bridge.rememberFile(rel, file);
                const headLen = Math.min(file.size, 131072);
                const headBase64 = headLen > 0 ? await bridge.readSliceBase64(file, 0, headLen) : null;
                const tailBase64 = file.size > 128 ? await bridge.readSliceBase64(file, file.size - 128, file.size) : null;
                audioFiles.push({
                    name: file.name,
                    relativePath: rel,
                    size: file.size,
                    headBase64,
                    tailBase64,
                });
            } catch (err) {
                errors.push({
                    path: rel,
                    message: (err && err.message) ? String(err.message) : 'Unable to read file',
                    code: 'unreadable-file',
                });
            }
        }
        return JSON.stringify({
            folderName,
            nativePathOrUri: 'input:' + folderName,
            totalFilesEncountered,
            skippedNonAudioCount,
            audioFiles,
            errors,
        });
    }"""
)
private external fun wasmFsPickAndScan(bridge: JsAny, dbName: String, newHandleId: String): Promise<JsString?>

@JsFun(
    """async (bridge, dbName, folderName, nativePathOrUri) => {
        let handle = bridge.handlesById[nativePathOrUri] || null;
        if (!handle) {
            const stored = await bridge.loadStoredHandles(dbName);
            const exact = stored.find((e) => e.id === nativePathOrUri);
            if (exact) handle = exact.handle;
            if (!handle) {
                const byName = stored.find((e) => bridge.fold(e.name) === bridge.fold(folderName));
                if (byName) {
                    handle = byName.handle;
                    nativePathOrUri = byName.id;
                }
            }
        }
        if (handle) {
            const perm = await bridge.ensurePermission(handle, true);
            if (perm !== 'granted') return null;
            return await bridge.scanHandle(handle, nativePathOrUri);
        }

        // Fallback for session-only <input webkitdirectory> picks
        const prefix = bridge.fold(folderName) + '/';
        const matched = Object.entries(bridge.filesByRelPath).filter(([rel]) =>
            bridge.fold(rel).startsWith(prefix)
        );
        if (matched.length === 0) return null;
        const audioFiles = [];
        const errors = [];
        for (const [rel, file] of matched) {
            try {
                const headLen = Math.min(file.size, 131072);
                const headBase64 = headLen > 0 ? await bridge.readSliceBase64(file, 0, headLen) : null;
                const tailBase64 = file.size > 128 ? await bridge.readSliceBase64(file, file.size - 128, file.size) : null;
                audioFiles.push({
                    name: file.name,
                    relativePath: rel,
                    size: file.size,
                    headBase64,
                    tailBase64,
                });
            } catch (err) {
                errors.push({
                    path: rel,
                    message: (err && err.message) ? String(err.message) : 'Unable to read file',
                    code: 'unreadable-file',
                });
            }
        }
        return JSON.stringify({
            folderName,
            nativePathOrUri,
            totalFilesEncountered: matched.length,
            skippedNonAudioCount: 0,
            audioFiles,
            errors,
        });
    }"""
)
private external fun wasmFsRescan(
    bridge: JsAny,
    dbName: String,
    folderName: String,
    nativePathOrUri: String,
): Promise<JsString?>

@JsFun(
    """async (bridge, dbName, folderName, relativePath, maxBytes) => {
        const sessionFile = bridge.findSessionFile(relativePath);
        if (sessionFile) {
            try {
                const end = maxBytes > 0 ? Math.min(sessionFile.size, maxBytes) : sessionFile.size;
                return await bridge.readSliceBase64(sessionFile, 0, end);
            } catch (_) {}
        }

        const stored = await bridge.loadStoredHandles(dbName);
        const candidates = [];
        for (const [id, handle] of Object.entries(bridge.handlesById)) {
            if (handle && bridge.fold(handle.name) === bridge.fold(folderName)) {
                candidates.push(handle);
            }
        }
        for (const entry of stored) {
            if (entry.handle && bridge.fold(entry.name) === bridge.fold(folderName) && !candidates.includes(entry.handle)) {
                candidates.push(entry.handle);
            }
        }
        for (const handle of candidates) {
            const perm = await bridge.ensurePermission(handle, true);
            if (perm !== 'granted') continue;
            try {
                const file = await bridge.resolveFileFromHandle(handle, relativePath);
                if (!file) continue;
                bridge.rememberFile(relativePath, file);
                const end = maxBytes > 0 ? Math.min(file.size, maxBytes) : file.size;
                return await bridge.readSliceBase64(file, 0, end);
            } catch (_) {}
        }
        return null;
    }"""
)
private external fun wasmFsReadFromFolder(
    bridge: JsAny,
    dbName: String,
    folderName: String,
    relativePath: String,
    maxBytes: Int,
): Promise<JsString?>

@JsFun(
    """async (bridge, dbName, handleId, handle) => {
        await bridge.persistHandle(dbName, handleId, handle);
        return await bridge.scanHandle(handle, handleId);
    }"""
)
private external fun wasmFsRegisterAndScanHandle(
    bridge: JsAny,
    dbName: String,
    handleId: String,
    handle: JsAny,
): Promise<JsString?>

@JsFun(
    """(suggestedFileName, content, mimeType) => {
        if (typeof document === 'undefined' || typeof Blob === 'undefined' || typeof URL === 'undefined') {
            return false;
        }
        try {
            const blob = new Blob([content], { type: mimeType || 'text/plain;charset=utf-8' });
            const url = URL.createObjectURL(blob);
            const anchor = document.createElement('a');
            anchor.href = url;
            anchor.download = suggestedFileName || 'cratesync-export.txt';
            anchor.style.display = 'none';
            (document.body || document.documentElement).appendChild(anchor);
            anchor.click();
            anchor.remove();
            setTimeout(() => { try { URL.revokeObjectURL(url); } catch (_) {} }, 1000);
            return true;
        } catch (_) {
            return false;
        }
    }"""
)
private external fun wasmFsExportTextFile(suggestedFileName: String, content: String, mimeType: String): Boolean

/**
 * Browser [PlatformFileSystem] for Kotlin/WasmJs.
 *
 * Uses the File System Access API (`showDirectoryPicker`) with IndexedDB handle persistence
 * and Unicode NFC/NFD path lookup, falling back to `<input type="file" webkitdirectory>`
 * in browsers without File System Access support. Offline Drive caches are stored in IndexedDB.
 */
class WasmFileSystem(
    private val dbName: String = CRATESYNC_IDB_NAME,
) : PlatformFileSystem {
    private val json = Json { ignoreUnknownKeys = true }
    private val bridge: JsAny = createWasmFsBridge()
    private val fallbackOfflineBlobs = mutableMapOf<String, ByteArray>()

    private suspend fun ensureDbOpened(): Boolean =
        runCatching { idbOpenDatabase(dbName).await<JsAny?>() != null }.getOrDefault(false)

    private fun decodeBatch(rawJson: String?): FolderScanBatch? {
        if (rawJson.isNullOrBlank()) return null
        val dto = runCatching { json.decodeFromString<WasmFolderScanBatchDto>(rawJson) }.getOrNull() ?: return null
        return FolderScanBatch(
            folderName = dto.folderName,
            nativePathOrUri = dto.nativePathOrUri,
            totalFilesEncountered = dto.totalFilesEncountered,
            skippedNonAudioCount = dto.skippedNonAudioCount,
            audioFiles = dto.audioFiles.map { file ->
                ScannedPlatformFile(
                    name = file.name,
                    relativePath = file.relativePath,
                    size = file.size,
                    headBytes = file.headBase64?.let { runCatching { Base64.decode(it) }.getOrNull() },
                    tailBytes = file.tailBase64?.let { runCatching { Base64.decode(it) }.getOrNull() },
                )
            },
            errors = dto.errors.map { err ->
                val code = when (err.code) {
                    "permission" -> ScanErrorCode.PERMISSION
                    "inaccessible-folder" -> ScanErrorCode.INACCESSIBLE_FOLDER
                    "metadata-parse" -> ScanErrorCode.METADATA_PARSE
                    "unreadable-file" -> ScanErrorCode.UNREADABLE_FILE
                    else -> ScanErrorCode.UNKNOWN
                }
                ScanErrorEntry(err.path, err.message, code)
            },
        )
    }

    override suspend fun pickAndScanFolder(): FolderScanBatch? {
        // Trigger picker immediately to keep browser user activation intact, then persist handle.
        val handleId = "fsa:${randomUuid()}"
        // Warm DB open promise without suspending before showDirectoryPicker().
        idbOpenDatabase(dbName)
        val raw = runCatching { wasmFsPickAndScan(bridge, dbName, handleId).await<JsString?>()?.toString() }
            .getOrNull()
        return decodeBatch(raw)
    }

    override suspend fun rescanFolder(folderName: String, nativePathOrUri: String): FolderScanBatch? {
        ensureDbOpened()
        val raw = runCatching { wasmFsRescan(bridge, dbName, folderName, nativePathOrUri).await<JsString?>()?.toString() }
            .getOrNull()
        return decodeBatch(raw)
    }

    internal suspend fun registerAndScanDirectoryHandleForTest(handleId: String, handle: JsAny): FolderScanBatch? {
        ensureDbOpened()
        val raw = runCatching { wasmFsRegisterAndScanHandle(bridge, dbName, handleId, handle).await<JsString?>()?.toString() }
            .getOrNull()
        return decodeBatch(raw)
    }

    override suspend fun readAudioBytes(folderName: String, relativePath: String, fileKey: String): ByteArray? {
        if (!isSafeRelativePath(relativePath)) return null
        readOfflineAudio(fileKey, maxBytes = 0)?.let { return it }
        ensureDbOpened()
        val b64 = runCatching {
            wasmFsReadFromFolder(bridge, dbName, folderName, relativePath, 0).await<JsString?>()?.toString()
        }.getOrNull() ?: return null
        return runCatching { Base64.decode(b64) }.getOrNull()
    }

    override suspend fun readHeadBytes(
        folderName: String,
        relativePath: String,
        fileKey: String,
        maxBytes: Int,
    ): ByteArray? {
        if (!isSafeRelativePath(relativePath)) return null
        readOfflineAudio(fileKey, maxBytes = maxBytes)?.let { return it }
        ensureDbOpened()
        val b64 = runCatching {
            wasmFsReadFromFolder(bridge, dbName, folderName, relativePath, maxBytes).await<JsString?>()?.toString()
        }.getOrNull() ?: return null
        return runCatching { Base64.decode(b64) }.getOrNull()
    }

    private suspend fun readOfflineAudio(fileKey: String, maxBytes: Int): ByteArray? {
        fallbackOfflineBlobs[fileKey]?.let { bytes ->
            return if (maxBytes > 0 && bytes.size > maxBytes) bytes.copyOf(maxBytes) else bytes
        }
        if (!ensureDbOpened()) return null
        val b64 = runCatching { idbGetOfflineAudioBase64(dbName, fileKey, maxBytes).await<JsString?>()?.toString() }
            .getOrNull() ?: return null
        return runCatching { Base64.decode(b64) }.getOrNull()
    }

    override suspend fun saveOfflineAudio(fileKey: String, bytes: ByteArray) {
        if (ensureDbOpened()) {
            val saved = runCatching {
                idbPutOfflineAudioBase64(dbName, fileKey, Base64.encode(bytes)).await<JsAny?>()
                true
            }.getOrDefault(false)
            if (saved) {
                fallbackOfflineBlobs.remove(fileKey)
                return
            }
        }
        fallbackOfflineBlobs[fileKey] = bytes
    }

    override suspend fun hasOfflineAudio(fileKey: String): Boolean {
        if (fileKey in fallbackOfflineBlobs) return true
        if (!ensureDbOpened()) return false
        return runCatching { idbHasOfflineAudio(dbName, fileKey).await<JsBoolean>().toBoolean() }.getOrDefault(false)
    }

    override suspend fun deleteOfflineAudio(fileKey: String) {
        fallbackOfflineBlobs.remove(fileKey)
        if (!ensureDbOpened()) return
        runCatching { idbDeleteKey(dbName, "offline_audio", fileKey).await<JsAny?>() }
    }

    override suspend fun exportTextFile(suggestedFileName: String, content: String, mimeType: String): Boolean =
        wasmFsExportTextFile(suggestedFileName, content, mimeType)
}
