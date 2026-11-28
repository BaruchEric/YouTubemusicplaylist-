package com.cratesync

import com.cratesync.drive.DriveChildEntry
import com.cratesync.drive.DriveChildrenGateway
import com.cratesync.drive.DriveChildrenPage
import com.cratesync.drive.DriveFairDfsFolderCounter
import com.cratesync.drive.DriveFolderItem
import com.cratesync.drive.GoogleDriveApiClient
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DriveFolderCounterTest {

    @Test
    fun findsDeeplyNestedMusicAudioAcrossManySiblingFoldersWithBatching() = runTest {
        val childrenByParent = mutableMapOf<String, List<DriveChildEntry>>()

        // 30 sibling non-audio folders (each with 2 nested subfolders)
        val roots = mutableListOf<DriveFolderItem>()
        for (i in 1..30) {
            val id = "other-$i"
            roots += DriveFolderItem(id, "Folder-$i")
            val sub1 = "$id-sub1"
            val sub2 = "$id-sub2"
            childrenByParent[id] = listOf(
                DriveChildEntry(sub1, "sub1", id, isFolder = true, isAudio = false),
                DriveChildEntry(sub2, "sub2", id, isFolder = true, isAudio = false),
            )
            childrenByParent[sub1] = listOf(
                DriveChildEntry("$sub1-doc", "notes.pdf", sub1, isFolder = false, isAudio = false),
            )
            childrenByParent[sub2] = emptyList()
        }

        // Music folder placed late alphabetically with 0 direct audio and 4-level nested audio:
        // Music -> Music/Library -> Artist -> Album -> audio tracks
        roots += DriveFolderItem("music", "Music")
        childrenByParent["music"] = listOf(
            DriveChildEntry("m-empty1", "Artwork", "music", isFolder = true, isAudio = false),
            DriveChildEntry("m-empty2", "Playlists", "music", isFolder = true, isAudio = false),
            DriveChildEntry("m-empty3", "Docs", "music", isFolder = true, isAudio = false),
            DriveChildEntry("m-lib", "Library", "music", isFolder = true, isAudio = false),
        )
        childrenByParent["m-lib"] = listOf(
            DriveChildEntry("m-artist1", "Daft Punk", "m-lib", isFolder = true, isAudio = false),
            DriveChildEntry("m-artist2", "Aphex Twin", "m-lib", isFolder = true, isAudio = false),
        )
        childrenByParent["m-artist1"] = listOf(
            DriveChildEntry("m-album1", "Discovery", "m-artist1", isFolder = true, isAudio = false),
        )
        childrenByParent["m-artist2"] = listOf(
            DriveChildEntry("m-album2", "Selected Ambient Works", "m-artist2", isFolder = true, isAudio = false),
        )
        childrenByParent["m-album1"] = (1..14).map { idx ->
            DriveChildEntry("dp-$idx", "0$idx.flac", "m-album1", isFolder = false, isAudio = true)
        }
        childrenByParent["m-album2"] = (1..10).map { idx ->
            DriveChildEntry("at-$idx", "0$idx.mp3", "m-album2", isFolder = false, isAudio = true)
        }

        var pageCalls = 0
        val gateway = object : DriveChildrenGateway {
            override suspend fun listDirectChildren(parentId: String): Pair<List<DriveFolderItem>, Int> =
                error("Expected batched listChildrenPage to be used")

            override suspend fun listChildrenPage(parentIds: List<String>, pageToken: String?): DriveChildrenPage {
                pageCalls++
                val entries = parentIds.flatMap { pid -> childrenByParent[pid].orEmpty() }
                return DriveChildrenPage(entries = entries, nextPageToken = null)
            }
        }

        val counter = DriveFairDfsFolderCounter(gateway)
        val stats = counter.countFolderStats(roots = roots, deadlineMs = 30_000L)

        val musicStat = stats["music"]!!
        assertEquals(24, musicStat.audioCount)
        assertEquals(8, musicStat.subfolderCount)
        assertFalse(musicStat.isPartial)
        assertTrue(musicStat.isDone)

        // Batched queries should dramatically undercut 1-call-per-folder (which would be > 95 calls)
        assertTrue(pageCalls < 50, "Expected batched API calls (< 50), got $pageCalls")

        // Post-order rollup must cache all descendant subfolders so drilling into Music costs 0 API calls
        val callsBeforeDrillDown = pageCalls
        val drilledStats = counter.countFolderStats(
            roots = listOf(
                DriveFolderItem("m-empty1", "Artwork"),
                DriveFolderItem("m-lib", "Library"),
            ),
        )
        assertEquals(callsBeforeDrillDown, pageCalls, "Drilling into completed Music subfolders should hit cache with 0 API calls")
        assertEquals(0, drilledStats["m-empty1"]?.audioCount)
        assertEquals(24, drilledStats["m-lib"]?.audioCount)
        assertEquals(4, drilledStats["m-lib"]?.subfolderCount)
        assertFalse(drilledStats["m-lib"]!!.isPartial)
    }

    @Test
    fun isolatesFloodedNonAudioSiblingInDepth0BatchWithoutCuttingOffMusic() = runTest {
        val roots = listOf(
            DriveFolderItem("photos", "Photos"),
            DriveFolderItem("music", "Music"),
        )

        val gateway = object : DriveChildrenGateway {
            override suspend fun listDirectChildren(parentId: String): Pair<List<DriveFolderItem>, Int> =
                error("Expected batched listChildrenPage")

            override suspend fun listChildrenPage(parentIds: List<String>, pageToken: String?): DriveChildrenPage {
                // Shared depth-0 batch flooded by Photos across 3 pages; Music's subfolder only appears on page 3 or solo
                if ("photos" in parentIds && "music" in parentIds) {
                    return when (pageToken) {
                        null -> DriveChildrenPage(
                            entries = (1..500).map { i ->
                                DriveChildEntry("img-1-$i", "IMG_$i.jpg", "photos", isFolder = false, isAudio = false)
                            },
                            nextPageToken = "p2",
                        )
                        "p2" -> DriveChildrenPage(
                            entries = (501..1000).map { i ->
                                DriveChildEntry("img-2-$i", "IMG_$i.jpg", "photos", isFolder = false, isAudio = false)
                            },
                            nextPageToken = "p3",
                        )
                        else -> DriveChildrenPage(
                            entries = listOf(
                                DriveChildEntry("m-sub", "Albums", "music", isFolder = true, isAudio = false),
                            ),
                            nextPageToken = null,
                        )
                    }
                }
                if (parentIds == listOf("music")) {
                    return DriveChildrenPage(
                        entries = listOf(
                            DriveChildEntry("m-sub", "Albums", "music", isFolder = true, isAudio = false),
                        ),
                        nextPageToken = null,
                    )
                }
                if (parentIds == listOf("m-sub")) {
                    return DriveChildrenPage(
                        entries = (1..7).map { i ->
                            DriveChildEntry("track-$i", "song-$i.flac", "m-sub", isFolder = false, isAudio = true)
                        },
                        nextPageToken = null,
                    )
                }
                return DriveChildrenPage(emptyList(), null)
            }
        }

        val counter = DriveFairDfsFolderCounter(gateway)
        val stats = counter.countFolderStats(roots = roots, deadlineMs = 30_000L)

        // Photos is capped as a flooded 0-audio folder, while Music is retried solo and finds all 7 nested tracks
        assertEquals(0, stats["photos"]?.audioCount)
        assertTrue(stats["photos"]!!.isPartial)
        assertTrue(stats["photos"]!!.isDone)

        assertEquals(7, stats["music"]?.audioCount)
        assertEquals(1, stats["music"]?.subfolderCount)
        assertFalse(stats["music"]!!.isPartial)
        assertTrue(stats["music"]!!.isDone)
    }

    @Test
    fun driveClientBatchedChildrenPageHandlesShortcutsAnd429Retry() = runTest {
        var attempts = 0
        var capturedQuery = ""
        var capturedAllDrives = ""
        val mockEngine = MockEngine { request ->
            attempts++
            capturedQuery = request.url.parameters["q"].orEmpty()
            capturedAllDrives = request.url.parameters["includeItemsFromAllDrives"].orEmpty()
            if (attempts == 1) {
                respond(
                    content = """{"error":{"code":429,"message":"Rate limit exceeded"}}""",
                    status = HttpStatusCode.TooManyRequests,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            } else {
                respond(
                    content = """
                        {
                          "nextPageToken": "next-2",
                          "files": [
                            {
                              "id": "sub-1",
                              "name": "Albums",
                              "mimeType": "application/vnd.google-apps.folder",
                              "parents": ["music"]
                            },
                            {
                              "id": "sc-1",
                              "name": "Shared Vinyl",
                              "mimeType": "application/vnd.google-apps.shortcut",
                              "parents": ["music"],
                              "shortcutDetails": {
                                "targetId": "target-folder-99",
                                "targetMimeType": "application/vnd.google-apps.folder"
                              }
                            },
                            {
                              "id": "aud-1",
                              "name": "01 Strobe.flac",
                              "mimeType": "application/octet-stream",
                              "parents": ["other"]
                            },
                            {
                              "id": "doc-1",
                              "name": "cover.jpg",
                              "mimeType": "image/jpeg",
                              "parents": ["other"]
                            }
                          ]
                        }
                    """.trimIndent(),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            }
        }

        val client = GoogleDriveApiClient(HttpClient(mockEngine)) { "fake-token" }
        val page = client.listChildrenPage(listOf("music", "other"))

        assertEquals(2, attempts)
        assertEquals("trashed = false and ('music' in parents or 'other' in parents)", capturedQuery)
        assertEquals("true", capturedAllDrives)
        assertEquals("next-2", page.nextPageToken)
        assertEquals(4, page.entries.size)

        val folder = page.entries.first { it.id == "sub-1" }
        assertTrue(folder.isFolder && !folder.isAudio && folder.parentId == "music")

        val shortcutFolder = page.entries.first { it.id == "target-folder-99" }
        assertTrue(shortcutFolder.isFolder && !shortcutFolder.isAudio && shortcutFolder.parentId == "music")

        val audio = page.entries.first { it.id == "aud-1" }
        assertTrue(!audio.isFolder && audio.isAudio && audio.parentId == "other")

        val image = page.entries.first { it.id == "doc-1" }
        assertTrue(!image.isFolder && !image.isAudio && image.parentId == "other")
    }
}
