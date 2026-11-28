@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package com.cratesync.platform

import com.cratesync.core.ReplayGainEngine
import com.cratesync.model.CrossfadeCurve
import com.cratesync.model.DriveFolderMapping
import com.cratesync.model.LibraryTombstone
import com.cratesync.model.LocalTrack
import com.cratesync.model.MatchStatus
import com.cratesync.model.PlayEventOutcome
import com.cratesync.model.PlayHistoryEntry
import com.cratesync.model.PlaybackTransitionSettings
import com.cratesync.model.Playlist
import com.cratesync.model.ReplayGainMode
import com.cratesync.model.ReplayGainSettings
import com.cratesync.model.SavedDashboardFilter
import com.cratesync.model.SmartPlaylist
import com.cratesync.model.TrackLoudnessData
import com.cratesync.model.TrackPlayStats
import com.cratesync.model.WatchedFolderRecord
import com.cratesync.state.LibraryRepository
import kotlinx.coroutines.test.runTest
import kotlin.js.JsAny
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@JsFun(
    """() => {
        const makeFile = (name, bytes, type) => {
            const u8 = new Uint8Array(bytes);
            return new File([u8], name, { type: type || '' });
        };
        const wavBytes = Array.from({ length: 256 }, (_, i) => (i * 7) & 0xff);
        const accentBytes = Array.from({ length: 192 }, (_, i) => (i * 13) & 0xff);
        const fileEntry = (name, bytes, type) => ({
            kind: 'file',
            name,
            getFile: async () => makeFile(name, bytes, type),
        });
        const subDir = {
            kind: 'directory',
            name: 'Album',
            _entries: [
                ['01 Intro.wav', fileEntry('01 Intro.wav', wavBytes, 'audio/wav')],
                // Decomposed NFD e + combining acute accent (matches macOS HFS+/APFS)
                ['Cafe\u0301.wav', fileEntry('Cafe\u0301.wav', accentBytes, 'audio/wav')],
                ['cover.jpg', fileEntry('cover.jpg', [1, 2, 3, 4], 'image/jpeg')],
            ],
            async getFileHandle(name) {
                const hit = this._entries.find(([n, e]) => n === name && e.kind === 'file');
                if (!hit) { const err = new Error('NotFound'); err.name = 'NotFoundError'; throw err; }
                return hit[1];
            },
            async getDirectoryHandle() {
                const err = new Error('NotFound'); err.name = 'NotFoundError'; throw err;
            },
            async *entries() {
                for (const pair of this._entries) yield pair;
            },
        };
        return {
            kind: 'directory',
            name: 'TestCrate',
            _entries: [
                ['Album', subDir],
                ['notes.txt', fileEntry('notes.txt', [65, 66, 67], 'text/plain')],
            ],
            async queryPermission() { return 'granted'; },
            async requestPermission() { return 'granted'; },
            async isSameEntry(other) { return other === this; },
            async getDirectoryHandle(name) {
                const hit = this._entries.find(([n, e]) => n === name && e.kind === 'directory');
                if (!hit) { const err = new Error('NotFound'); err.name = 'NotFoundError'; throw err; }
                return hit[1];
            },
            async getFileHandle() {
                const err = new Error('NotFound'); err.name = 'NotFoundError'; throw err;
            },
            async *entries() {
                for (const pair of this._entries) yield pair;
            },
        };
    }"""
)
private external fun createMockDirectoryHandle(): JsAny

private fun generateSineWav(durationSec: Double = 0.5, sampleRate: Int = 44_100, freqHz: Double = 440.0): ByteArray {
    val numSamples = (durationSec * sampleRate).toInt()
    val dataSize = numSamples * 2 // mono 16-bit PCM
    val totalSize = 44 + dataSize
    val out = ByteArray(totalSize)

    fun putAscii(offset: Int, text: String) {
        for (i in text.indices) out[offset + i] = text[i].code.toByte()
    }
    fun putIntLE(offset: Int, value: Int) {
        out[offset] = (value and 0xFF).toByte()
        out[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        out[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        out[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }
    fun putShortLE(offset: Int, value: Int) {
        out[offset] = (value and 0xFF).toByte()
        out[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    putAscii(0, "RIFF")
    putIntLE(4, totalSize - 8)
    putAscii(8, "WAVE")
    putAscii(12, "fmt ")
    putIntLE(16, 16)
    putShortLE(20, 1) // PCM
    putShortLE(22, 1) // mono
    putIntLE(24, sampleRate)
    putIntLE(28, sampleRate * 2)
    putShortLE(32, 2)
    putShortLE(34, 16)
    putAscii(36, "data")
    putIntLE(40, dataSize)

    var offset = 44
    for (i in 0 until numSamples) {
        val sample = (sin(2.0 * PI * freqHz * i / sampleRate) * 0.5 * 32767.0).toInt().coerceIn(-32768, 32767)
        putShortLE(offset, sample)
        offset += 2
    }
    return out
}

class WasmPlatformAdaptersTest {
    @Test
    fun indexedDbPersistenceSurvivesRepositoryReload() = runTest {
        val dbName = "cratesync_test_repo_${randomUuid()}"
        try {
            val persistence = WasmIndexedDbPersistence(dbName)
            val writer = LibraryRepository(PlatformDatabaseDriverFactory(), persistence, this)
            val track = LocalTrack(
                id = "trk-1",
                fileKey = "crate/song.flac::1024",
                fileName = "song.flac",
                relativePath = "Crate/song.flac",
                folderName = "Crate",
                title = "Midnight Signal",
                artist = "Test Artist",
                album = "Test Album",
                genre = "Electronic",
                year = "2026",
                duration = 215.0,
                format = "FLAC",
                fileSize = 1024L,
                addedAt = 10_000L,
                lastSeenAt = 10_000L,
                matchStatus = MatchStatus.MATCHED,
                youtubeVideoId = "dQw4w9WgXcQ",
            )
            val playlist = Playlist(
                id = "pl-1",
                name = "Late Night",
                description = "Saved in IndexedDB",
                createdAt = 10_000L,
                updatedAt = 10_500L,
                trackIds = listOf(track.id),
            )
            val smart = SmartPlaylist(
                id = "sp-1",
                name = "Electronic Crate",
                createdAt = 10_000L,
                updatedAt = 10_000L,
            )
            val folder = WatchedFolderRecord(
                name = "Crate",
                nativePathOrUri = "fsa:test-folder-1",
                lastScannedAt = 11_000L,
                fileKeys = setOf(track.fileKey),
                hasLiveAccess = true,
            )
            val mapping = DriveFolderMapping(
                id = "map-1",
                driveFolderId = "drive-folder-1",
                driveFolderName = "Music",
                createdAt = 10_000L,
                updatedAt = 11_000L,
            )

            writer.setTracks(listOf(track), now = 10_000L)
            writer.setPlaylists(listOf(playlist), now = 10_500L)
            writer.setSmartPlaylists(listOf(smart))
            writer.upsertWatchedFolder(folder)
            writer.setFolderMappings(listOf(mapping))
            writer.setLibraryTombstones(listOf(LibraryTombstone.PlaylistTombstone("deleted-pl", 12_000L)))
            writer.recordPlayEvent(
                PlayHistoryEntry("ev-1", track.id, track.title, track.artist, track.album, null, 13_000L, PlayEventOutcome.COMPLETED, 200.0, 215.0),
                TrackPlayStats(playCount = 3, completedCount = 2, skipCount = 1, lastPlayedAt = 13_000L),
            )
            writer.saveLoudness(track.fileKey, TrackLoudnessData(-13.8, 0.92, 13_500L, track.album))
            writer.updateTransitionSettings(PlaybackTransitionSettings(crossfadeSeconds = 6.0, crossfadeCurve = CrossfadeCurve.SMOOTH_S))
            writer.updateReplayGainSettings(ReplayGainSettings(mode = ReplayGainMode.ALBUM, targetLufs = -16))
            writer.saveDashboardFilter(SavedDashboardFilter("f-1", "Matched", "status:matched", 14_000L))
            writer.recordSearchedTracks(listOf(track.id), now = 14_500L)
            writer.renameCurrentDevice("Studio Browser")
            writer.awaitPendingWrites()

            val reader = LibraryRepository(PlatformDatabaseDriverFactory(), WasmIndexedDbPersistence(dbName), this)
            reader.hydrateFromPersistence()

            assertEquals(1, reader.tracks.value.size)
            assertEquals("Midnight Signal", reader.tracks.value.first().title)
            assertEquals(listOf("pl-1"), reader.playlists.value.map { it.id })
            assertEquals(listOf("sp-1"), reader.smartPlaylists.value.map { it.id })
            assertEquals(listOf("Crate"), reader.watchedFolders.value.map { it.name })
            assertEquals(listOf("drive-folder-1"), reader.folderMappings.value.map { it.driveFolderId })
            assertEquals(1, reader.libraryTombstones.value.size)
            assertEquals(3, reader.playStats.value[track.id]?.playCount)
            assertEquals(1, reader.playHistory.value.size)
            assertEquals(-13.8, reader.loudnessCache.value[track.fileKey]?.integratedLufs)
            assertEquals(6.0, reader.transitionSettings.value.crossfadeSeconds)
            assertEquals(ReplayGainMode.ALBUM, reader.replayGainSettings.value.mode)
            assertEquals(listOf("f-1"), reader.savedDashboardFilters.value.map { it.id })
            assertEquals(14_500L, reader.bulkSearchMemory.value[track.id])
            assertEquals("Studio Browser", reader.currentDevice.value.name)
        } finally {
            idbDeleteDatabase(dbName)
        }
    }

    @Test
    fun wasmFileSystemScansHandlesReadsUnicodePathsAndPersistsOfflineAudio() = runTest {
        val dbName = "cratesync_test_fs_${randomUuid()}"
        try {
            val fs = WasmFileSystem(dbName)
            val batch = fs.registerAndScanDirectoryHandleForTest("fsa:crate-1", createMockDirectoryHandle())
            assertNotNull(batch)
            assertEquals("TestCrate", batch.folderName)
            assertEquals("fsa:crate-1", batch.nativePathOrUri)
            assertEquals(4, batch.totalFilesEncountered)
            assertEquals(2, batch.skippedNonAudioCount)
            assertEquals(2, batch.audioFiles.size)
            assertTrue(batch.errors.isEmpty())

            val intro = batch.audioFiles.first { it.name == "01 Intro.wav" }
            assertEquals(256L, intro.size)
            assertEquals(256, intro.headBytes?.size)
            assertEquals(128, intro.tailBytes?.size)

            // Read full bytes and head slice from the scanned handle
            val fullIntro = fs.readAudioBytes("TestCrate", "TestCrate/Album/01 Intro.wav", "intro-key")
            assertNotNull(fullIntro)
            assertEquals(256, fullIntro.size)

            val headSlice = fs.readHeadBytes("TestCrate", "TestCrate/Album/01 Intro.wav", "intro-key", maxBytes = 64)
            assertNotNull(headSlice)
            assertEquals(64, headSlice.size)
            assertContentEquals(fullIntro.copyOf(64), headSlice)

            // Read NFC-composed lookup against NFD-decomposed disk filename
            val accented = fs.readAudioBytes("TestCrate", "TestCrate/Album/Caf\u00e9.wav", "cafe-key")
            assertNotNull(accented)
            assertEquals(192, accented.size)

            // Path traversal attempts must be rejected
            assertNull(fs.readAudioBytes("TestCrate", "../etc/passwd", "bad-key"))
            assertNull(fs.readAudioBytes("TestCrate", "/absolute/song.mp3", "bad-key"))

            // Rescan persisted handle from memory
            val rescanned = fs.rescanFolder("TestCrate", "fsa:crate-1")
            assertNotNull(rescanned)
            assertEquals(2, rescanned.audioFiles.size)

            // Offline audio cache persists in IndexedDB across WasmFileSystem instances
            val offlinePayload = byteArrayOf(10, 20, 30, 40, 50, 60)
            assertFalse(fs.hasOfflineAudio("drive-cached-1"))
            fs.saveOfflineAudio("drive-cached-1", offlinePayload)
            assertTrue(fs.hasOfflineAudio("drive-cached-1"))

            val reloadedFs = WasmFileSystem(dbName)
            assertTrue(reloadedFs.hasOfflineAudio("drive-cached-1"))
            val reloadedBytes = reloadedFs.readAudioBytes("MissingFolder", "MissingFolder/track.mp3", "drive-cached-1")
            assertContentEquals(offlinePayload, reloadedBytes)
            val reloadedHead = reloadedFs.readHeadBytes("MissingFolder", "MissingFolder/track.mp3", "drive-cached-1", maxBytes = 3)
            assertContentEquals(byteArrayOf(10, 20, 30), reloadedHead)

            reloadedFs.deleteOfflineAudio("drive-cached-1")
            assertFalse(reloadedFs.hasOfflineAudio("drive-cached-1"))

            assertTrue(reloadedFs.exportTextFile("scan-logs.json", """{"ok":true}""", "application/json"))
        } finally {
            idbDeleteDatabase(dbName)
        }
    }

    @Test
    fun wasmWebAudioEngineDecodesLoudnessAndPlaysDualDeck() = runTest {
        val engine = WasmWebAudioEngine()
        try {
            val wav = generateSineWav(durationSec = 0.5, sampleRate = 44_100, freqHz = 440.0)
            val decoded = engine.decodeForLoudness(wav)
            assertNotNull(decoded)
            assertEquals(44_100, decoded.sampleRate)
            assertTrue(decoded.channels.isNotEmpty())
            assertTrue(decoded.channels.first().size >= 20_000)

            val loudness = ReplayGainEngine.analyzePcmLoudness(decoded.channels, decoded.sampleRate, 1_000L, "Test Album")
            assertTrue(loudness.integratedLufs.isFinite())
            assertTrue(loudness.integratedLufs in -25.0..-1.0)
            assertTrue(loudness.peak > 0.4)

            engine.loadAndPlay(wav, "audio/wav", linearGain = 0.9)
            assertTrue(engine.deckState.value.isPlaying)
            assertTrue(engine.deckState.value.durationSec >= 0.45)

            engine.setVolume(0.6f)
            engine.setReplayGainLinear(0.8)
            engine.seekTo(0.2)
            assertTrue(engine.deckState.value.positionSec >= 0.15)

            engine.pause()
            assertFalse(engine.deckState.value.isPlaying)

            engine.play()
            assertTrue(engine.deckState.value.isPlaying)

            engine.preloadNext(wav, "audio/wav", linearGain = 1.0)
            engine.crossfadeToNext(durationSec = 0.1, curve = CrossfadeCurve.EQUAL_POWER)
            assertFalse(engine.deckState.value.isCrossfading)
            assertTrue(engine.deckState.value.isPlaying)
            assertTrue(engine.deckState.value.durationSec >= 0.45)
        } finally {
            engine.release()
            assertFalse(engine.deckState.value.isPlaying)
        }
    }
}
