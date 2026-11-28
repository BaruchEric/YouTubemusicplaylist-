package com.cratesync.drive

import com.cratesync.core.BinaryAudioParser
import com.cratesync.core.ParsedAudioTags
import com.cratesync.core.isSupportedAudioFileName
import com.cratesync.platform.currentTimeMillis
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

data class DriveChildEntry(
    val id: String,
    val name: String,
    val parentId: String,
    val isFolder: Boolean,
    val isAudio: Boolean,
    val modifiedTime: String = "",
)

data class DriveChildrenPage(
    val entries: List<DriveChildEntry>,
    val nextPageToken: String? = null,
)

class DriveAuthException(message: String) : IllegalStateException(message)

interface DriveChildrenGateway {
    suspend fun listDirectChildren(parentId: String): Pair<List<DriveFolderItem>, Int>

    suspend fun listChildrenPage(
        parentIds: List<String>,
        pageToken: String? = null,
    ): DriveChildrenPage {
        val entries = mutableListOf<DriveChildEntry>()
        for (pid in parentIds) {
            val (folders, audioCount) = listDirectChildren(pid)
            for (folder in folders) {
                entries += DriveChildEntry(
                    id = folder.id,
                    name = folder.name,
                    parentId = pid,
                    isFolder = true,
                    isAudio = false,
                    modifiedTime = folder.modifiedTime,
                )
            }
            repeat(audioCount) { idx ->
                entries += DriveChildEntry(
                    id = "$pid::audio::$idx",
                    name = "track-$idx.mp3",
                    parentId = pid,
                    isFolder = false,
                    isAudio = true,
                )
            }
        }
        return DriveChildrenPage(entries = entries, nextPageToken = null)
    }
}

/**
 * Fair 3-phase concurrent batched DFS folder counter for Google Drive trees (including 10 TB+ Drives).
 * Never uses global mimeType/extension queries; strictly queries `'parentId' in parents` batches
 * with Depth-0 Batches -> Phase 1 Fast Fair Probe -> Phase 2 Full Audio Expansion -> Phase 3 Tail Probe
 * so deeply nested folders like `Music/Music/Artist/Album` discover audio in seconds without being
 * starved by giant sibling backup/photo trees, and caches rolled-up counts for every descendant folder.
 */
class DriveFairDfsFolderCounter(
    private val gateway: DriveChildrenGateway,
    private val clockMs: () -> Long = ::currentTimeMillis,
) {
    companion object {
        private const val DEPTH0_BATCH_SIZE = 8
        private const val PROBE_BATCH_SIZE = 10
        private const val SUBDIR_BATCH_SIZE = 18
        private const val CONCURRENCY = 4
        private const val FLOOD_BATCH_NON_AUDIO_THRESHOLD = 800
    }

    private val cache = mutableMapOf<String, DriveFolderCountStats>()

    fun getCachedStats(folderId: String): DriveFolderCountStats? = cache[folderId]

    fun clearCache() {
        cache.clear()
    }

    private data class ScanTask(
        val folderIds: List<String>,
        val singleRootOwner: String?,
        val isDepth0Batch: Boolean,
    )

    private fun hasMusicHint(name: String): Boolean {
        val lower = name.lowercase()
        return lower.contains("music") ||
            lower.contains("audio") ||
            lower.contains("songs") ||
            lower.contains("albums") ||
            lower.contains("flac") ||
            lower.contains("mp3")
    }

    suspend fun countFolderStats(
        roots: List<DriveFolderItem>,
        deadlineMs: Long = 60_000L,
        maxDepth: Int = 10,
        maxSubfoldersPerMusicRoot: Int = 4500,
        maxSubfoldersPerNonAudioRoot: Int? = null,
        maxNonAudioFilesBeforeCap: Int? = null,
        forceRecount: Boolean = false,
        onUpdate: (Map<String, DriveFolderCountStats>) -> Unit = {},
    ): Map<String, DriveFolderCountStats> {
        val uniqueRootItems = roots.filter { it.id.isNotBlank() }.distinctBy { it.id }
        if (uniqueRootItems.isEmpty()) {
            onUpdate(emptyMap())
            return emptyMap()
        }

        val startedAt = clockMs()
        val deadlineAt = startedAt + deadlineMs
        val results = LinkedHashMap<String, DriveFolderCountStats>()
        val uncachedRoots = mutableListOf<DriveFolderItem>()

        for (root in uniqueRootItems) {
            val cached = if (forceRecount) null else cache[root.id]
            if (cached != null && cached.isDone) {
                results[root.id] = cached
            } else {
                uncachedRoots += root
                results[root.id] = DriveFolderCountStats(0, 0, isPartial = true, isDone = false)
            }
        }
        onUpdate(results.toMap())

        if (uncachedRoots.isEmpty()) return results.toMap()

        // Prioritize likely music roots first so `Music` is always probed in the earliest wave
        val orderedUncached = uncachedRoots.sortedByDescending { if (hasMusicHint(it.name)) 1 else 0 }
        val uniqueRootIds = orderedUncached.map { it.id }

        val isSmallList = uniqueRootIds.size <= 8
        val nonAudioSubfolderCap = maxSubfoldersPerNonAudioRoot ?: if (isSmallList) 120 else 60
        val phase1ProbeLimit = minOf(nonAudioSubfolderCap, if (isSmallList) 60 else 32)
        val nonAudioFileCap = maxNonAudioFilesBeforeCap ?: if (isSmallList) 4000 else 2500

        val ownerByFolderId = mutableMapOf<String, String>()
        val depthByFolderId = mutableMapOf<String, Int>()
        val visitedFolders = mutableSetOf<String>()
        val queueByRoot = LinkedHashMap<String, MutableList<String>>()
        val inFlightByRoot = mutableMapOf<String, Int>()
        val enqueuedByRoot = mutableMapOf<String, Int>()
        val processedByRoot = mutableMapOf<String, Int>()
        val nonAudioByRoot = mutableMapOf<String, Int>()
        val audioFound = mutableMapOf<String, Int>()
        val folderFound = mutableMapOf<String, Int>()
        val cappedRoots = mutableSetOf<String>()
        val doneRoots = mutableSetOf<String>()

        // Per-folder tree tracking so completed uncapped roots roll up & cache every descendant subfolder
        val childrenByFolderId = mutableMapOf<String, MutableList<String>>()
        val directAudioByFolderId = mutableMapOf<String, Int>()
        val rolledUpRoots = mutableSetOf<String>()
        val timedOutRoots = mutableSetOf<String>()

        for (rootId in uniqueRootIds) {
            ownerByFolderId[rootId] = rootId
            depthByFolderId[rootId] = 0
            visitedFolders += rootId
            queueByRoot[rootId] = mutableListOf()
            inFlightByRoot[rootId] = 0
            enqueuedByRoot[rootId] = 0
            processedByRoot[rootId] = 0
            nonAudioByRoot[rootId] = 0
            audioFound[rootId] = 0
            folderFound[rootId] = 0
            childrenByFolderId[rootId] = mutableListOf()
            directAudioByFolderId[rootId] = 0
        }

        val unstartedDepth0 = ArrayDeque(uniqueRootIds)
        val retrySoloDepth0 = ArrayDeque<String>()
        var probeCursor = 0
        var audioCursor = 0
        var tailCursor = 0
        var activeWorkers = 0
        var fatalAuthError: DriveAuthException? = null

        val stateMutex = Mutex()
        var wakeSignal = CompletableDeferred<Unit>()

        fun wakeWaitersLocked() {
            if (!wakeSignal.isCompleted) wakeSignal.complete(Unit)
            wakeSignal = CompletableDeferred()
        }

        fun syncRootResultLocked(rootId: String) {
            val isDone = rootId in doneRoots
            val isPartial = !isDone || rootId in cappedRoots
            results[rootId] = DriveFolderCountStats(
                audioCount = audioFound[rootId] ?: 0,
                subfolderCount = folderFound[rootId] ?: 0,
                isPartial = isPartial,
                isDone = isDone,
            )
        }

        fun finalizeAndCacheRootLocked(rootId: String) {
            if (!rolledUpRoots.add(rootId)) return
            syncRootResultLocked(rootId)
            // Never poison cache with an incomplete result that was cut off by the deadline or transient error
            if (rootId in timedOutRoots) return

            val rootStat = results[rootId] ?: return
            cache[rootId] = rootStat

            if (rootId in cappedRoots) return

            // Root was scanned 100% completely: post-order rollup caches every single nested subfolder!
            val order = mutableListOf<String>()
            val stack = ArrayDeque<String>().apply { addLast(rootId) }
            val seen = mutableSetOf(rootId)
            while (stack.isNotEmpty()) {
                val curr = stack.removeLast()
                order += curr
                for (kid in childrenByFolderId[curr].orEmpty()) {
                    if (seen.add(kid)) stack.addLast(kid)
                }
            }

            val totalAudio = mutableMapOf<String, Int>()
            val totalSubfolders = mutableMapOf<String, Int>()
            for (i in order.size - 1 downTo 0) {
                val fid = order[i]
                var a = directAudioByFolderId[fid] ?: 0
                var s = 0
                for (kid in childrenByFolderId[fid].orEmpty()) {
                    a += totalAudio[kid] ?: 0
                    s += 1 + (totalSubfolders[kid] ?: 0)
                }
                totalAudio[fid] = a
                totalSubfolders[fid] = s
                cache[fid] = DriveFolderCountStats(
                    audioCount = a,
                    subfolderCount = s,
                    isPartial = false,
                    isDone = true,
                )
            }
        }

        fun checkMarkDoneLocked(rootId: String) {
            val inUnstarted = rootId in unstartedDepth0
            val inRetry = rootId in retrySoloDepth0
            val queueEmpty = queueByRoot[rootId].isNullOrEmpty()
            val noneInFlight = (inFlightByRoot[rootId] ?: 0) == 0
            if (!inUnstarted && !inRetry && queueEmpty && noneInFlight) {
                doneRoots += rootId
                finalizeAndCacheRootLocked(rootId)
            } else {
                syncRootResultLocked(rootId)
            }
        }

        fun popBatchDfsLocked(queue: MutableList<String>, maxCount: Int): List<String> {
            val take = minOf(maxCount, queue.size)
            val fromIndex = queue.size - take
            val batch = queue.subList(fromIndex, queue.size).toList()
            repeat(take) { queue.removeAt(queue.lastIndex) }
            return batch
        }

        fun pickNextTaskLocked(): ScanTask? {
            if (fatalAuthError != null) return null

            if (clockMs() >= deadlineAt) {
                for (rootId in unstartedDepth0) timedOutRoots += rootId
                for (rootId in retrySoloDepth0) timedOutRoots += rootId
                unstartedDepth0.clear()
                retrySoloDepth0.clear()
                for (rootId in uniqueRootIds) {
                    val q = queueByRoot[rootId]!!
                    if (q.isNotEmpty() || rootId !in doneRoots) {
                        if (q.isNotEmpty()) {
                            cappedRoots += rootId
                            timedOutRoots += rootId
                            q.clear()
                        }
                        checkMarkDoneLocked(rootId)
                    }
                }
                return null
            }

            if (retrySoloDepth0.isNotEmpty()) {
                val soloId = retrySoloDepth0.removeFirst()
                return ScanTask(listOf(soloId), singleRootOwner = soloId, isDepth0Batch = false)
            }

            if (unstartedDepth0.isNotEmpty()) {
                val batch = mutableListOf<String>()
                repeat(DEPTH0_BATCH_SIZE) {
                    if (unstartedDepth0.isNotEmpty()) batch += unstartedDepth0.removeFirst()
                }
                return ScanTask(
                    folderIds = batch,
                    singleRootOwner = if (batch.size == 1) batch.first() else null,
                    isDepth0Batch = batch.size > 1,
                )
            }

            // Phase 1 (Fast Fair Probe): probe EVERY 0-audio root up to 4-5 levels deep (DFS, batch 10)
            // in fair round-robin BEFORE any single audio root can hog workers and starve `Music`!
            for (offset in uniqueRootIds.indices) {
                val idx = (probeCursor + offset) % uniqueRootIds.size
                val rootId = uniqueRootIds[idx]
                if ((audioFound[rootId] ?: 0) > 0) continue
                val q = queueByRoot[rootId]!!
                if (q.isEmpty()) continue

                val processed = processedByRoot[rootId] ?: 0
                val nonAudio = nonAudioByRoot[rootId] ?: 0
                if (nonAudio >= nonAudioFileCap) {
                    cappedRoots += rootId
                    q.clear()
                    checkMarkDoneLocked(rootId)
                    continue
                }
                if (processed >= phase1ProbeLimit) continue

                probeCursor = (idx + 1) % uniqueRootIds.size
                val batch = popBatchDfsLocked(q, PROBE_BATCH_SIZE)
                processedByRoot[rootId] = processed + batch.size
                return ScanTask(batch, singleRootOwner = rootId, isDepth0Batch = false)
            }

            // Phase 2 (Full Audio Expansion): expand every confirmed audio root (`Music`, etc.)
            // in fair round-robin to reach exact final counts and cache all descendant subfolders!
            for (offset in uniqueRootIds.indices) {
                val idx = (audioCursor + offset) % uniqueRootIds.size
                val rootId = uniqueRootIds[idx]
                if ((audioFound[rootId] ?: 0) == 0) continue
                val q = queueByRoot[rootId]!!
                if (q.isEmpty()) continue

                audioCursor = (idx + 1) % uniqueRootIds.size
                val batch = popBatchDfsLocked(q, SUBDIR_BATCH_SIZE)
                processedByRoot[rootId] = (processedByRoot[rootId] ?: 0) + batch.size
                return ScanTask(batch, singleRootOwner = rootId, isDepth0Batch = false)
            }

            // Phase 3 (Tail Probe): finish confirming remaining 0-audio roots up to nonAudioSubfolderCap
            for (offset in uniqueRootIds.indices) {
                val idx = (tailCursor + offset) % uniqueRootIds.size
                val rootId = uniqueRootIds[idx]
                if ((audioFound[rootId] ?: 0) > 0) continue
                val q = queueByRoot[rootId]!!
                if (q.isEmpty()) continue

                val processed = processedByRoot[rootId] ?: 0
                val nonAudio = nonAudioByRoot[rootId] ?: 0
                if (processed >= nonAudioSubfolderCap || nonAudio >= nonAudioFileCap) {
                    cappedRoots += rootId
                    q.clear()
                    checkMarkDoneLocked(rootId)
                    continue
                }

                tailCursor = (idx + 1) % uniqueRootIds.size
                val batch = popBatchDfsLocked(q, PROBE_BATCH_SIZE)
                processedByRoot[rootId] = processed + batch.size
                return ScanTask(batch, singleRootOwner = rootId, isDepth0Batch = false)
            }

            return null
        }

        val workerCount = minOf(CONCURRENCY, maxOf(1, uniqueRootIds.size))
        coroutineScope {
            repeat(workerCount) {
                launch {
                    while (true) {
                        var task: ScanTask? = null
                        var waitDeferred: CompletableDeferred<Unit>? = null
                        val touchedRoots = mutableSetOf<String>()

                        stateMutex.withLock {
                            val picked = pickNextTaskLocked()
                            task = picked
                            if (picked == null) {
                                if (activeWorkers == 0) {
                                    wakeWaitersLocked()
                                    return@launch
                                }
                                waitDeferred = wakeSignal
                            } else {
                                activeWorkers += 1
                                for (fid in picked.folderIds) {
                                    val owner = ownerByFolderId[fid] ?: continue
                                    touchedRoots += owner
                                    inFlightByRoot[owner] = (inFlightByRoot[owner] ?: 0) + 1
                                }
                            }
                        }

                        val currentTask = task
                        if (currentTask == null) {
                            waitDeferred?.await()
                            continue
                        }
                        try {
                            var pageToken: String? = null
                            var pagesRead = 0
                            val batchNonAudioByRoot = mutableMapOf<String, Int>()

                            do {
                                if (clockMs() >= deadlineAt) {
                                    if (!pageToken.isNullOrBlank()) {
                                        stateMutex.withLock {
                                            for (owner in touchedRoots) {
                                                cappedRoots += owner
                                                timedOutRoots += owner
                                            }
                                        }
                                    }
                                    break
                                }

                                val page = gateway.listChildrenPage(currentTask.folderIds, pageToken)
                                pagesRead += 1
                                pageToken = page.nextPageToken

                                var shouldBreakPagination = false
                                stateMutex.withLock {
                                    if (fatalAuthError != null) {
                                        shouldBreakPagination = true
                                        return@withLock
                                    }
                                    for (entry in page.entries) {
                                        val rootOwner = ownerByFolderId[entry.parentId] ?: continue
                                        val parentDepth = depthByFolderId[entry.parentId] ?: 0
                                        if (entry.isFolder) {
                                            if (visitedFolders.add(entry.id)) {
                                                folderFound[rootOwner] = (folderFound[rootOwner] ?: 0) + 1
                                                childrenByFolderId.getOrPut(entry.parentId) { mutableListOf() }.add(entry.id)

                                                val enqueued = enqueuedByRoot[rootOwner] ?: 0
                                                if (parentDepth + 1 < maxDepth && enqueued < maxSubfoldersPerMusicRoot) {
                                                    ownerByFolderId[entry.id] = rootOwner
                                                    depthByFolderId[entry.id] = parentDepth + 1
                                                    enqueuedByRoot[rootOwner] = enqueued + 1
                                                    childrenByFolderId.getOrPut(entry.id) { mutableListOf() }
                                                    if (entry.id !in directAudioByFolderId) directAudioByFolderId[entry.id] = 0
                                                    queueByRoot[rootOwner]!!.add(entry.id)
                                                } else {
                                                    cappedRoots += rootOwner
                                                }
                                            }
                                        } else if (entry.isAudio) {
                                            audioFound[rootOwner] = (audioFound[rootOwner] ?: 0) + 1
                                            directAudioByFolderId[entry.parentId] =
                                                (directAudioByFolderId[entry.parentId] ?: 0) + 1
                                        } else {
                                            nonAudioByRoot[rootOwner] = (nonAudioByRoot[rootOwner] ?: 0) + 1
                                            batchNonAudioByRoot[rootOwner] =
                                                (batchNonAudioByRoot[rootOwner] ?: 0) + 1
                                        }
                                    }

                                    // If a shared depth-0 batch hits 2+ pages (e.g. Photos/Backups has 50k files),
                                    // cap flooded 0-audio folders immediately and re-query siblings solo so they aren't cut off!
                                    if (!pageToken.isNullOrBlank() && currentTask.isDepth0Batch && pagesRead >= 2) {
                                        for (rootId in currentTask.folderIds) {
                                            val flooded = (audioFound[rootId] ?: 0) == 0 &&
                                                (batchNonAudioByRoot[rootId] ?: 0) >= FLOOD_BATCH_NON_AUDIO_THRESHOLD
                                            if (flooded) {
                                                cappedRoots += rootId
                                                queueByRoot[rootId]!!.clear()
                                            } else {
                                                for (prevKid in childrenByFolderId[rootId].orEmpty()) {
                                                    visitedFolders.remove(prevKid)
                                                    ownerByFolderId.remove(prevKid)
                                                    depthByFolderId.remove(prevKid)
                                                    childrenByFolderId.remove(prevKid)
                                                    directAudioByFolderId.remove(prevKid)
                                                }
                                                audioFound[rootId] = 0
                                                folderFound[rootId] = 0
                                                cappedRoots.remove(rootId)
                                                queueByRoot[rootId]!!.clear()
                                                childrenByFolderId[rootId] = mutableListOf()
                                                directAudioByFolderId[rootId] = 0
                                                enqueuedByRoot[rootId] = 0
                                                nonAudioByRoot[rootId] = 0
                                                retrySoloDepth0.addLast(rootId)
                                            }
                                        }
                                        shouldBreakPagination = true
                                    } else if (!pageToken.isNullOrBlank() && currentTask.singleRootOwner != null) {
                                        val owner = currentTask.singleRootOwner
                                        if ((audioFound[owner] ?: 0) == 0 &&
                                            (nonAudioByRoot[owner] ?: 0) >= nonAudioFileCap &&
                                            pagesRead >= 2
                                        ) {
                                            cappedRoots += owner
                                            queueByRoot[owner]!!.clear()
                                            shouldBreakPagination = true
                                        }
                                    }
                                }
                                if (shouldBreakPagination) break
                            } while (!pageToken.isNullOrBlank())

                            stateMutex.withLock {
                                for (rootOwner in touchedRoots) {
                                    if ((audioFound[rootOwner] ?: 0) == 0 &&
                                        (nonAudioByRoot[rootOwner] ?: 0) >= nonAudioFileCap &&
                                        queueByRoot[rootOwner]!!.isNotEmpty()
                                    ) {
                                        cappedRoots += rootOwner
                                        queueByRoot[rootOwner]!!.clear()
                                    }
                                }
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (authErr: DriveAuthException) {
                            stateMutex.withLock {
                                fatalAuthError = authErr
                            }
                        } catch (_: Exception) {
                            stateMutex.withLock {
                                for (owner in touchedRoots) {
                                    cappedRoots += owner
                                    timedOutRoots += owner
                                }
                            }
                        } finally {
                            var snapshot: Map<String, DriveFolderCountStats>? = null
                            stateMutex.withLock {
                                for (fid in currentTask.folderIds) {
                                    val owner = ownerByFolderId[fid] ?: continue
                                    inFlightByRoot[owner] = maxOf(0, (inFlightByRoot[owner] ?: 1) - 1)
                                }
                                for (owner in touchedRoots) {
                                    checkMarkDoneLocked(owner)
                                }
                                activeWorkers -= 1
                                snapshot = results.toMap()
                                wakeWaitersLocked()
                            }
                            snapshot?.let(onUpdate)
                        }
                    }
                }
            }
        }

        fatalAuthError?.let { throw it }

        val finalSnapshot = stateMutex.withLock {
            for (rootId in uniqueRootIds) {
                if (queueByRoot[rootId]!!.isNotEmpty()) {
                    cappedRoots += rootId
                    timedOutRoots += rootId
                    queueByRoot[rootId]!!.clear()
                }
                if (rootId !in doneRoots) {
                    doneRoots += rootId
                    finalizeAndCacheRootLocked(rootId)
                } else {
                    syncRootResultLocked(rootId)
                }
            }
            results.toMap()
        }
        onUpdate(finalSnapshot)
        return finalSnapshot
    }
}

/**
 * Ktor multiplatform Google Drive v3 client supporting:
 * - Least-privilege scopes (`drive.readonly` + `drive.file`)
 * - 3-phase fair DFS folder browser
 * - Partial HTTP byte-range header reading (128 KB head + 128 B ID3v1 tail) without downloading full files
 * - Multipart (<= 5 MB) and Resumable chunked uploads (> 5 MB)
 * - Canonical `cratesync-source-of-truth.json` manifest sync
 */
class GoogleDriveApiClient(
    private val httpClient: HttpClient,
    private val accessTokenProvider: () -> String?,
) : DriveChildrenGateway {
    companion object {
        const val DRIVE_FILES_API = "https://www.googleapis.com/drive/v3/files"
        const val DRIVE_UPLOAD_API = "https://www.googleapis.com/upload/drive/v3/files"
        const val MANIFEST_FILE_NAME = "cratesync-source-of-truth.json"
        const val MULTIPART_THRESHOLD_BYTES = 5L * 1024L * 1024L
        const val BYTE_RANGE_HEAD_SIZE = 131_072L
    }

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private fun requireToken(): String =
        accessTokenProvider()?.takeIf { it.isNotBlank() }
            ?: error("Sign in to Google Drive first.")

    private fun escapeQueryLiteral(value: String): String =
        value.replace("\\", "\\\\").replace("'", "\\'")

    private fun isRetryableDriveError(statusCode: Int, responseText: String): Boolean {
        if (statusCode == 429 || statusCode in 500..599) return true
        if (statusCode == 403) {
            val lower = responseText.lowercase()
            return lower.contains("ratelimitexceeded") || lower.contains("userratelimitexceeded")
        }
        return false
    }

    private fun isAuthFailure(statusCode: Int, responseText: String): Boolean {
        if (statusCode == 401) return true
        if (statusCode == 403) {
            val lower = responseText.lowercase()
            return lower.contains("insufficientpermissions") ||
                lower.contains("insufficient authentication scopes") ||
                lower.contains("autherror")
        }
        return false
    }

    suspend fun listFolders(parentId: String = "root", scope: DriveFolderScope = DriveFolderScope.MY_DRIVE): List<DriveFolderItem> {
        val token = requireToken()
        val query = if (scope == DriveFolderScope.SHARED_WITH_ME && parentId == "root") {
            "mimeType='application/vnd.google-apps.folder' and sharedWithMe=true and trashed=false"
        } else {
            "'${escapeQueryLiteral(parentId)}' in parents and mimeType='application/vnd.google-apps.folder' and trashed=false"
        }
        val out = mutableListOf<DriveFolderItem>()
        var pageToken: String? = null
        do {
            val resp = httpClient.get(DRIVE_FILES_API) {
                header(HttpHeaders.Authorization, "Bearer $token")
                parameter("q", query)
                parameter("fields", "nextPageToken,files(id,name,modifiedTime,parents)")
                parameter("pageSize", 200)
                parameter("orderBy", "name_natural")
                parameter("includeItemsFromAllDrives", "true")
                parameter("supportsAllDrives", "true")
                if (!pageToken.isNullOrBlank()) parameter("pageToken", pageToken)
            }
            val text = resp.bodyAsText()
            if (!resp.status.isSuccess()) {
                if (isAuthFailure(resp.status.value, text)) {
                    throw DriveAuthException("Google Drive authorization expired (${resp.status.value}). Please reconnect Google Drive.")
                }
                error("Drive listFolders failed (${resp.status.value}): $text")
            }
            val root = json.parseToJsonElement(text).jsonObject
            for (el in root["files"]?.jsonArray.orEmpty()) {
                val obj = el.jsonObject
                out += DriveFolderItem(
                    id = obj["id"]?.jsonPrimitive?.contentOrNull ?: continue,
                    name = obj["name"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    modifiedTime = obj["modifiedTime"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    parents = obj["parents"]?.jsonArray.orEmpty().mapNotNull { it.jsonPrimitive.contentOrNull },
                )
            }
            pageToken = root["nextPageToken"]?.jsonPrimitive?.contentOrNull
        } while (!pageToken.isNullOrBlank())
        return out
    }

    override suspend fun listChildrenPage(
        parentIds: List<String>,
        pageToken: String?,
    ): DriveChildrenPage {
        if (parentIds.isEmpty()) return DriveChildrenPage(emptyList(), null)
        val token = requireToken()
        val parentSet = parentIds.toSet()
        val parentQuery = parentIds.joinToString(" or ") { "'${escapeQueryLiteral(it)}' in parents" }
        val query = "trashed = false and ($parentQuery)"

        var lastError: Exception? = null
        for (attempt in 0..2) {
            val resp = httpClient.get(DRIVE_FILES_API) {
                header(HttpHeaders.Authorization, "Bearer $token")
                parameter("q", query)
                parameter(
                    "fields",
                    "nextPageToken,files(id,name,mimeType,modifiedTime,parents,shortcutDetails(targetId,targetMimeType))",
                )
                parameter("pageSize", 1000)
                parameter("includeItemsFromAllDrives", "true")
                parameter("supportsAllDrives", "true")
                if (!pageToken.isNullOrBlank()) parameter("pageToken", pageToken)
            }
            val text = resp.bodyAsText()
            if (resp.status.isSuccess()) {
                val root = json.parseToJsonElement(text).jsonObject
                val entries = mutableListOf<DriveChildEntry>()
                for (el in root["files"]?.jsonArray.orEmpty()) {
                    val obj = el.jsonObject
                    val rawId = obj["id"]?.jsonPrimitive?.contentOrNull ?: continue
                    val name = obj["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val mime = obj["mimeType"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val modifiedTime = obj["modifiedTime"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val parents = obj["parents"]?.jsonArray.orEmpty().mapNotNull { it.jsonPrimitive.contentOrNull }
                    val matchedParent = parents.firstOrNull { it in parentSet }
                        ?: if (parentIds.size == 1) parentIds.first() else continue

                    if (mime == "application/vnd.google-apps.folder") {
                        entries += DriveChildEntry(
                            id = rawId,
                            name = name,
                            parentId = matchedParent,
                            isFolder = true,
                            isAudio = false,
                            modifiedTime = modifiedTime,
                        )
                    } else if (mime == "application/vnd.google-apps.shortcut") {
                        val shortcut = obj["shortcutDetails"]?.jsonObject
                        val targetId = shortcut?.get("targetId")?.jsonPrimitive?.contentOrNull
                        val targetMime = shortcut?.get("targetMimeType")?.jsonPrimitive?.contentOrNull.orEmpty()
                        if (targetMime == "application/vnd.google-apps.folder" && !targetId.isNullOrBlank()) {
                            entries += DriveChildEntry(
                                id = targetId,
                                name = name,
                                parentId = matchedParent,
                                isFolder = true,
                                isAudio = false,
                                modifiedTime = modifiedTime,
                            )
                        } else if (isSupportedAudioFileName(name, targetMime)) {
                            entries += DriveChildEntry(
                                id = targetId ?: rawId,
                                name = name,
                                parentId = matchedParent,
                                isFolder = false,
                                isAudio = true,
                                modifiedTime = modifiedTime,
                            )
                        } else {
                            entries += DriveChildEntry(
                                id = rawId,
                                name = name,
                                parentId = matchedParent,
                                isFolder = false,
                                isAudio = false,
                                modifiedTime = modifiedTime,
                            )
                        }
                    } else if (isSupportedAudioFileName(name, mime)) {
                        entries += DriveChildEntry(
                            id = rawId,
                            name = name,
                            parentId = matchedParent,
                            isFolder = false,
                            isAudio = true,
                            modifiedTime = modifiedTime,
                        )
                    } else {
                        entries += DriveChildEntry(
                            id = rawId,
                            name = name,
                            parentId = matchedParent,
                            isFolder = false,
                            isAudio = false,
                            modifiedTime = modifiedTime,
                        )
                    }
                }
                return DriveChildrenPage(
                    entries = entries,
                    nextPageToken = root["nextPageToken"]?.jsonPrimitive?.contentOrNull,
                )
            }

            if (isAuthFailure(resp.status.value, text)) {
                throw DriveAuthException("Google Drive authorization expired (${resp.status.value}). Please reconnect Google Drive.")
            }
            lastError = IllegalStateException("Drive listChildrenPage failed (${resp.status.value}): $text")
            if (attempt < 2 && isRetryableDriveError(resp.status.value, text)) {
                delay(250L * (attempt + 1))
                continue
            }
            throw lastError
        }
        throw lastError ?: IllegalStateException("Drive listChildrenPage failed.")
    }

    override suspend fun listDirectChildren(parentId: String): Pair<List<DriveFolderItem>, Int> {
        val subfolders = mutableListOf<DriveFolderItem>()
        var audioCount = 0
        var pageToken: String? = null
        do {
            val page = listChildrenPage(listOf(parentId), pageToken)
            for (entry in page.entries) {
                if (entry.isFolder) {
                    subfolders += DriveFolderItem(entry.id, entry.name, entry.modifiedTime)
                } else if (entry.isAudio) {
                    audioCount++
                }
            }
            pageToken = page.nextPageToken
        } while (!pageToken.isNullOrBlank())
        return subfolders to audioCount
    }

    suspend fun createFolder(name: String, parentId: String = "root"): DriveFolderItem {
        val token = requireToken()
        val payload = buildJsonObject {
            put("name", name.trim())
            put("mimeType", "application/vnd.google-apps.folder")
            putJsonArray("parents") { add(json.parseToJsonElement("\"$parentId\"")) }
        }
        val resp = httpClient.post(DRIVE_FILES_API) {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(payload.toString())
        }
        val text = resp.bodyAsText()
        if (!resp.status.isSuccess()) error("Create Drive folder failed: $text")
        val obj = json.parseToJsonElement(text).jsonObject
        return DriveFolderItem(
            id = obj["id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            name = obj["name"]?.jsonPrimitive?.contentOrNull ?: name.trim(),
        )
    }

    /**
     * Reads embedded audio tags & duration from a Drive file using HTTP Range headers (128 KB head + 128 B tail)
     * without downloading the full multi-megabyte song.
     */
    suspend fun readAudioTagsViaRange(fileId: String, fileName: String, fileSize: Long): ParsedAudioTags {
        val token = requireToken()
        val headEnd = (BYTE_RANGE_HEAD_SIZE - 1).coerceAtMost((fileSize - 1).coerceAtLeast(0L))
        val headResp = httpClient.get("$DRIVE_FILES_API/$fileId") {
            header(HttpHeaders.Authorization, "Bearer $token")
            header(HttpHeaders.Range, "bytes=0-$headEnd")
            parameter("alt", "media")
        }
        val headBytes = if (headResp.status.isSuccess()) headResp.bodyAsBytes() else ByteArray(0)
        val tailBytes = if (fileSize > BYTE_RANGE_HEAD_SIZE + 128L) {
            val tailStart = fileSize - 128L
            val tailResp = httpClient.get("$DRIVE_FILES_API/$fileId") {
                header(HttpHeaders.Authorization, "Bearer $token")
                header(HttpHeaders.Range, "bytes=$tailStart-${fileSize - 1}")
                parameter("alt", "media")
            }
            if (tailResp.status.isSuccess()) tailResp.bodyAsBytes() else null
        } else null

        return BinaryAudioParser.parseHeaderAndTail(headBytes, tailBytes, fileSize, fileName)
    }

    suspend fun downloadFileBytes(fileId: String): ByteArray {
        val token = requireToken()
        val resp = httpClient.get("$DRIVE_FILES_API/$fileId") {
            header(HttpHeaders.Authorization, "Bearer $token")
            parameter("alt", "media")
        }
        if (!resp.status.isSuccess()) error("Drive download failed (${resp.status.value})")
        return resp.bodyAsBytes()
    }

    suspend fun findManifestFileId(folderId: String = "root"): String? {
        val token = requireToken()
        val resp = httpClient.get(DRIVE_FILES_API) {
            header(HttpHeaders.Authorization, "Bearer $token")
            parameter("q", "'$folderId' in parents and name='$MANIFEST_FILE_NAME' and trashed=false")
            parameter("fields", "files(id)")
            parameter("pageSize", 1)
        }
        if (!resp.status.isSuccess()) return null
        val root = json.parseToJsonElement(resp.bodyAsText()).jsonObject
        return root["files"]?.jsonArray?.firstOrNull()?.jsonObject?.get("id")?.jsonPrimitive?.contentOrNull
    }

    suspend fun downloadManifest(fileId: String): DriveManifest {
        val bytes = downloadFileBytes(fileId)
        return json.decodeFromString(bytes.decodeToString())
    }

    suspend fun uploadManifest(manifest: DriveManifest, folderId: String = "root", existingFileId: String? = null): String {
        val payload = json.encodeToString(manifest).encodeToByteArray()
        return uploadBinaryFile(
            fileName = MANIFEST_FILE_NAME,
            mimeType = "application/json",
            bytes = payload,
            folderId = folderId,
            existingFileId = existingFileId,
        )
    }

    /**
     * Uploads audio or manifest files to Drive using multipart upload (<= 5 MB)
     * or Google Drive Resumable Upload session (> 5 MB).
     */
    suspend fun uploadBinaryFile(
        fileName: String,
        mimeType: String,
        bytes: ByteArray,
        folderId: String = "root",
        existingFileId: String? = null,
    ): String {
        val token = requireToken()
        if (bytes.size <= MULTIPART_THRESHOLD_BYTES) {
            val boundary = "cratesync_boundary_${currentTimeMillis()}"
            val meta = buildJsonObject {
                put("name", fileName)
                if (existingFileId == null) {
                    putJsonArray("parents") { add(json.parseToJsonElement("\"$folderId\"")) }
                }
            }.toString()
            val prefix = "--$boundary\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n$meta\r\n--$boundary\r\nContent-Type: $mimeType\r\n\r\n".encodeToByteArray()
            val suffix = "\r\n--$boundary--".encodeToByteArray()
            val body = ByteArray(prefix.size + bytes.size + suffix.size)
            prefix.copyInto(body, 0)
            bytes.copyInto(body, prefix.size)
            suffix.copyInto(body, prefix.size + bytes.size)

            val url = if (existingFileId != null) "$DRIVE_UPLOAD_API/$existingFileId" else DRIVE_UPLOAD_API
            val resp = if (existingFileId != null) {
                httpClient.patch(url) {
                    header(HttpHeaders.Authorization, "Bearer $token")
                    parameter("uploadType", "multipart")
                    header(HttpHeaders.ContentType, "multipart/related; boundary=$boundary")
                    setBody(body)
                }
            } else {
                httpClient.post(url) {
                    header(HttpHeaders.Authorization, "Bearer $token")
                    parameter("uploadType", "multipart")
                    header(HttpHeaders.ContentType, "multipart/related; boundary=$boundary")
                    setBody(body)
                }
            }
            val text = resp.bodyAsText()
            if (!resp.status.isSuccess()) error("Drive multipart upload failed: $text")
            return json.parseToJsonElement(text).jsonObject["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
        }

        // Resumable upload session for > 5 MB audio masters (FLAC / WAV / AIFF)
        val initUrl = if (existingFileId != null) "$DRIVE_UPLOAD_API/$existingFileId" else DRIVE_UPLOAD_API
        val meta = buildJsonObject {
            put("name", fileName)
            if (existingFileId == null) {
                putJsonArray("parents") { add(json.parseToJsonElement("\"$folderId\"")) }
            }
        }.toString()
        val initResp = if (existingFileId != null) {
            httpClient.patch(initUrl) {
                header(HttpHeaders.Authorization, "Bearer $token")
                parameter("uploadType", "resumable")
                header("X-Upload-Content-Type", mimeType)
                header("X-Upload-Content-Length", bytes.size.toString())
                contentType(ContentType.Application.Json)
                setBody(meta)
            }
        } else {
            httpClient.post(initUrl) {
                header(HttpHeaders.Authorization, "Bearer $token")
                parameter("uploadType", "resumable")
                header("X-Upload-Content-Type", mimeType)
                header("X-Upload-Content-Length", bytes.size.toString())
                contentType(ContentType.Application.Json)
                setBody(meta)
            }
        }
        val uploadUri = initResp.headers[HttpHeaders.Location]
            ?: error("Drive did not return resumable upload Location header.")
        val putResp = httpClient.put(uploadUri) {
            header(HttpHeaders.ContentType, mimeType)
            setBody(bytes)
        }
        val putText = putResp.bodyAsText()
        if (!putResp.status.isSuccess()) error("Drive resumable upload failed: $putText")
        return json.parseToJsonElement(putText).jsonObject["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
    }
}
