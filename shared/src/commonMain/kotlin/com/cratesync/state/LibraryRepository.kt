package com.cratesync.state

import com.cratesync.core.LibraryMerge
import com.cratesync.db.CrateSyncDatabase
import com.cratesync.model.DriveFolderMapping
import com.cratesync.model.FolderMappingTombstone
import com.cratesync.model.LibraryTombstone
import com.cratesync.model.LocalTrack
import com.cratesync.model.PlayHistoryEntry
import com.cratesync.model.PlaybackTransitionSettings
import com.cratesync.model.Playlist
import com.cratesync.model.ReplayGainSettings
import com.cratesync.model.SavedDashboardFilter
import com.cratesync.model.ScanLogEntry
import com.cratesync.model.SmartPlaylist
import com.cratesync.model.SyncDeviceProfile
import com.cratesync.model.SyncEvent
import com.cratesync.model.TrackLoudnessData
import com.cratesync.model.TrackPlayStats
import com.cratesync.model.WatchedFolderRecord
import com.cratesync.platform.LibraryPersistence
import com.cratesync.platform.PlatformDatabaseDriverFactory
import com.cratesync.platform.currentTimeMillis
import com.cratesync.platform.detectPlatformName
import com.cratesync.platform.randomUuid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Local-first SQLDelight repository exposing unidirectional StateFlows and automatically
 * stamping `updatedAt` on every track or playlist edit for conflict-free Drive sync.
 *
 * When a platform does not provide a synchronous SQLite driver (Web/Wasm), an optional
 * [LibraryPersistence] backend mirrors every section asynchronously (e.g. to IndexedDB).
 */
class LibraryRepository(
    driverFactory: PlatformDatabaseDriverFactory,
    private val persistence: LibraryPersistence? = null,
    private val persistenceScope: CoroutineScope? = null,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val database: CrateSyncDatabase? = driverFactory.createDriver()?.let { CrateSyncDatabase(it) }
    private val queries get() = database?.crateSyncDatabaseQueries
    private val writeMutex = Mutex()
    private val mutatedKeys = mutableSetOf<String>()
    private var lastWriteJob: Job? = null

    private val _tracks = MutableStateFlow<List<LocalTrack>>(emptyList())
    val tracks: StateFlow<List<LocalTrack>> = _tracks.asStateFlow()

    private val _playlists = MutableStateFlow<List<Playlist>>(emptyList())
    val playlists: StateFlow<List<Playlist>> = _playlists.asStateFlow()

    private val _smartPlaylists = MutableStateFlow<List<SmartPlaylist>>(emptyList())
    val smartPlaylists: StateFlow<List<SmartPlaylist>> = _smartPlaylists.asStateFlow()

    private val _syncHistory = MutableStateFlow<List<SyncEvent>>(emptyList())
    val syncHistory: StateFlow<List<SyncEvent>> = _syncHistory.asStateFlow()

    private val _scanLogs = MutableStateFlow<List<ScanLogEntry>>(emptyList())
    val scanLogs: StateFlow<List<ScanLogEntry>> = _scanLogs.asStateFlow()

    private val _watchedFolders = MutableStateFlow<List<WatchedFolderRecord>>(emptyList())
    val watchedFolders: StateFlow<List<WatchedFolderRecord>> = _watchedFolders.asStateFlow()

    private val _folderMappings = MutableStateFlow<List<DriveFolderMapping>>(emptyList())
    val folderMappings: StateFlow<List<DriveFolderMapping>> = _folderMappings.asStateFlow()

    private val _libraryTombstones = MutableStateFlow<List<LibraryTombstone>>(emptyList())
    val libraryTombstones: StateFlow<List<LibraryTombstone>> = _libraryTombstones.asStateFlow()

    private val _folderMappingTombstones = MutableStateFlow<List<FolderMappingTombstone>>(emptyList())
    val folderMappingTombstones: StateFlow<List<FolderMappingTombstone>> = _folderMappingTombstones.asStateFlow()

    private val _playStats = MutableStateFlow<Map<String, TrackPlayStats>>(emptyMap())
    val playStats: StateFlow<Map<String, TrackPlayStats>> = _playStats.asStateFlow()

    private val _playHistory = MutableStateFlow<List<PlayHistoryEntry>>(emptyList())
    val playHistory: StateFlow<List<PlayHistoryEntry>> = _playHistory.asStateFlow()

    private val _loudnessCache = MutableStateFlow<Map<String, TrackLoudnessData>>(emptyMap())
    val loudnessCache: StateFlow<Map<String, TrackLoudnessData>> = _loudnessCache.asStateFlow()

    private val _transitionSettings = MutableStateFlow(PlaybackTransitionSettings())
    val transitionSettings: StateFlow<PlaybackTransitionSettings> = _transitionSettings.asStateFlow()

    private val _replayGainSettings = MutableStateFlow(ReplayGainSettings())
    val replayGainSettings: StateFlow<ReplayGainSettings> = _replayGainSettings.asStateFlow()

    private val _savedDashboardFilters = MutableStateFlow<List<SavedDashboardFilter>>(emptyList())
    val savedDashboardFilters: StateFlow<List<SavedDashboardFilter>> = _savedDashboardFilters.asStateFlow()

    private val _bulkSearchMemory = MutableStateFlow<Map<String, Long>>(emptyMap())
    val bulkSearchMemory: StateFlow<Map<String, Long>> = _bulkSearchMemory.asStateFlow()

    private val _currentDevice = MutableStateFlow(
        SyncDeviceProfile(
            id = randomUuid(),
            name = "${detectPlatformName()} Player",
            platform = detectPlatformName(),
            lastSeenAt = currentTimeMillis(),
        )
    )
    val currentDevice: StateFlow<SyncDeviceProfile> = _currentDevice.asStateFlow()

    private val _knownDevices = MutableStateFlow<List<SyncDeviceProfile>>(listOf(_currentDevice.value))
    val knownDevices: StateFlow<List<SyncDeviceProfile>> = _knownDevices.asStateFlow()

    init {
        hydrateFromDatabase()
    }

    suspend fun hydrateFromPersistence() {
        val backend = persistence ?: return
        val stored = runCatching { backend.loadAll() }.getOrElse { return }
        if (stored.isEmpty()) return

        if (KEY_TRACKS !in mutatedKeys) {
            stored[KEY_TRACKS]?.let { runCatching { _tracks.value = json.decodeFromString(it) } }
        }
        if (KEY_PLAYLISTS !in mutatedKeys) {
            stored[KEY_PLAYLISTS]?.let { runCatching { _playlists.value = json.decodeFromString(it) } }
        }
        if (KEY_SMART_PLAYLISTS !in mutatedKeys) {
            stored[KEY_SMART_PLAYLISTS]?.let { runCatching { _smartPlaylists.value = json.decodeFromString(it) } }
        }
        if (KEY_SYNC_HISTORY !in mutatedKeys) {
            stored[KEY_SYNC_HISTORY]?.let { runCatching { _syncHistory.value = json.decodeFromString(it) } }
        }
        if (KEY_SCAN_LOGS !in mutatedKeys) {
            stored[KEY_SCAN_LOGS]?.let { runCatching { _scanLogs.value = json.decodeFromString(it) } }
        }
        if (KEY_WATCHED_FOLDERS !in mutatedKeys) {
            stored[KEY_WATCHED_FOLDERS]?.let { runCatching { _watchedFolders.value = json.decodeFromString(it) } }
        }
        if (KEY_FOLDER_MAPPINGS !in mutatedKeys) {
            stored[KEY_FOLDER_MAPPINGS]?.let { runCatching { _folderMappings.value = json.decodeFromString(it) } }
        }
        if (KEY_LIBRARY_TOMBSTONES !in mutatedKeys) {
            stored[KEY_LIBRARY_TOMBSTONES]?.let { runCatching { _libraryTombstones.value = json.decodeFromString(it) } }
        }
        if (KEY_FOLDER_MAPPING_TOMBSTONES !in mutatedKeys) {
            stored[KEY_FOLDER_MAPPING_TOMBSTONES]?.let { runCatching { _folderMappingTombstones.value = json.decodeFromString(it) } }
        }
        if (KEY_PLAY_STATS !in mutatedKeys) {
            stored[KEY_PLAY_STATS]?.let { runCatching { _playStats.value = json.decodeFromString(it) } }
        }
        if (KEY_PLAY_HISTORY !in mutatedKeys) {
            stored[KEY_PLAY_HISTORY]?.let { runCatching { _playHistory.value = json.decodeFromString(it) } }
        }
        if (KEY_LOUDNESS_CACHE !in mutatedKeys) {
            stored[KEY_LOUDNESS_CACHE]?.let { runCatching { _loudnessCache.value = json.decodeFromString(it) } }
        }
        if (KEY_TRANSITION_SETTINGS !in mutatedKeys) {
            stored[KEY_TRANSITION_SETTINGS]?.let { runCatching { _transitionSettings.value = json.decodeFromString(it) } }
        }
        if (KEY_REPLAYGAIN_SETTINGS !in mutatedKeys) {
            stored[KEY_REPLAYGAIN_SETTINGS]?.let { runCatching { _replayGainSettings.value = json.decodeFromString(it) } }
        }
        if (KEY_DASHBOARD_FILTERS !in mutatedKeys) {
            stored[KEY_DASHBOARD_FILTERS]?.let { runCatching { _savedDashboardFilters.value = json.decodeFromString(it) } }
        }
        if (KEY_BULK_SEARCH_MEMORY !in mutatedKeys) {
            stored[KEY_BULK_SEARCH_MEMORY]?.let { runCatching { _bulkSearchMemory.value = json.decodeFromString(it) } }
        }
        if (KEY_DEVICE_PROFILE !in mutatedKeys) {
            stored[KEY_DEVICE_PROFILE]?.let { raw ->
                runCatching {
                    val restored = json.decodeFromString<SyncDeviceProfile>(raw).copy(lastSeenAt = currentTimeMillis())
                    _currentDevice.value = restored
                    if (KEY_KNOWN_DEVICES !in mutatedKeys && stored[KEY_KNOWN_DEVICES] == null) {
                        _knownDevices.value = listOf(restored)
                    }
                }
            }
        }
        if (KEY_KNOWN_DEVICES !in mutatedKeys) {
            stored[KEY_KNOWN_DEVICES]?.let { runCatching { _knownDevices.value = json.decodeFromString(it) } }
        }
    }

    suspend fun awaitPendingWrites() {
        lastWriteJob?.join()
    }

    private fun persistAsync(key: String, encoded: String?) {
        mutatedKeys += key
        val backend = persistence ?: return
        val scope = persistenceScope ?: return
        val previous = lastWriteJob
        lastWriteJob = scope.launch {
            previous?.join()
            writeMutex.withLock {
                runCatching {
                    if (encoded == null) backend.remove(key) else backend.put(key, encoded)
                }
            }
        }
    }

    private fun hydrateFromDatabase() {
        val q = queries ?: return
        runCatching {
            _tracks.value = q.selectAllTracks().executeAsList().map { json.decodeFromString<LocalTrack>(it) }
            _playlists.value = q.selectAllPlaylists().executeAsList().map { json.decodeFromString<Playlist>(it) }
            _smartPlaylists.value = q.selectAllSmartPlaylists().executeAsList().map { json.decodeFromString<SmartPlaylist>(it) }
            _syncHistory.value = q.selectSyncEvents().executeAsList().map { json.decodeFromString<SyncEvent>(it) }
            _scanLogs.value = q.selectScanLogs().executeAsList().map { json.decodeFromString<ScanLogEntry>(it) }
            _watchedFolders.value = q.selectWatchedFolders().executeAsList().map { json.decodeFromString<WatchedFolderRecord>(it) }
            _folderMappings.value = q.selectFolderMappings().executeAsList().map { json.decodeFromString<DriveFolderMapping>(it) }
            _libraryTombstones.value = q.selectTombstonesByCategory("library").executeAsList().map { json.decodeFromString<LibraryTombstone>(it) }
            _folderMappingTombstones.value = q.selectTombstonesByCategory("folder-mapping").executeAsList().map { json.decodeFromString<FolderMappingTombstone>(it) }
            _playStats.value = q.selectAllPlayStats().executeAsList().associate { row ->
                row.track_id to TrackPlayStats(
                    playCount = row.play_count.toInt(),
                    completedCount = row.completed_count.toInt(),
                    skipCount = row.skip_count.toInt(),
                    lastPlayedAt = row.last_played_at,
                )
            }
            _playHistory.value = q.selectPlayHistory().executeAsList().map { json.decodeFromString<PlayHistoryEntry>(it) }
            _loudnessCache.value = q.selectAllLoudness().executeAsList().associate { row ->
                row.track_key to TrackLoudnessData(row.integrated_lufs, row.peak, row.analyzed_at, row.album)
            }
            q.selectKv("transition_settings").executeAsOneOrNull()?.let { _transitionSettings.value = json.decodeFromString(it) }
            q.selectKv("replaygain_settings").executeAsOneOrNull()?.let { _replayGainSettings.value = json.decodeFromString(it) }
            q.selectKv("dashboard_filters").executeAsOneOrNull()?.let { _savedDashboardFilters.value = json.decodeFromString(it) }
            q.selectKv("bulk_search_memory").executeAsOneOrNull()?.let { _bulkSearchMemory.value = json.decodeFromString(it) }
            q.selectKv("device_profile").executeAsOneOrNull()?.let {
                val restored = json.decodeFromString<SyncDeviceProfile>(it).copy(lastSeenAt = currentTimeMillis())
                _currentDevice.value = restored
                _knownDevices.value = listOf(restored)
            }
        }
    }

    fun setTracks(next: List<LocalTrack>, now: Long = currentTimeMillis()) {
        val stamped = LibraryMerge.stampEditedTracks(_tracks.value, next, now)
        _tracks.value = stamped
        persistAsync(KEY_TRACKS, json.encodeToString(stamped))
        queries?.transaction {
            queries?.deleteAllTracks()
            for (t in stamped) {
                queries?.upsertTrack(
                    id = t.id,
                    file_key = t.fileKey,
                    drive_file_id = t.driveFileId,
                    folder_name = t.folderName,
                    relative_path = t.relativePath,
                    is_missing = if (t.isMissingOnDevice) 1L else 0L,
                    updated_at = t.updatedAt ?: 0L,
                    added_at = t.addedAt,
                    payload_json = json.encodeToString(t),
                )
            }
        }
    }

    fun setPlaylists(next: List<Playlist>, now: Long = currentTimeMillis()) {
        val stamped = LibraryMerge.stampEditedPlaylists(_playlists.value, next, now)
        _playlists.value = stamped
        persistAsync(KEY_PLAYLISTS, json.encodeToString(stamped))
        queries?.transaction {
            queries?.deleteAllPlaylists()
            for (p in stamped) {
                queries?.upsertPlaylist(p.id, p.updatedAt, json.encodeToString(p))
            }
        }
    }

    fun setSmartPlaylists(next: List<SmartPlaylist>) {
        _smartPlaylists.value = next
        persistAsync(KEY_SMART_PLAYLISTS, json.encodeToString(next))
        queries?.transaction {
            queries?.deleteAllSmartPlaylists()
            for (s in next) queries?.upsertSmartPlaylist(s.id, s.updatedAt, json.encodeToString(s))
        }
    }

    fun appendSyncEvent(event: SyncEvent) {
        val next = (listOf(event) + _syncHistory.value).take(LibraryMerge.SYNC_HISTORY_LIMIT)
        _syncHistory.value = next
        persistAsync(KEY_SYNC_HISTORY, json.encodeToString(next))
        queries?.upsertSyncEvent(event.id, event.timestamp, json.encodeToString(event))
    }

    fun appendScanLog(entry: ScanLogEntry) {
        val next = (listOf(entry) + _scanLogs.value).take(200)
        _scanLogs.value = next
        persistAsync(KEY_SCAN_LOGS, json.encodeToString(next))
        queries?.upsertScanLog(entry.id, entry.startedAt, json.encodeToString(entry))
    }

    fun clearScanLogs() {
        _scanLogs.value = emptyList()
        persistAsync(KEY_SCAN_LOGS, null)
        queries?.deleteAllScanLogs()
    }

    fun upsertWatchedFolder(record: WatchedFolderRecord) {
        val next = (_watchedFolders.value.filterNot { it.name == record.name } + record).sortedBy { it.name.lowercase() }
        _watchedFolders.value = next
        persistAsync(KEY_WATCHED_FOLDERS, json.encodeToString(next))
        queries?.upsertWatchedFolder(record.name, record.lastScannedAt, json.encodeToString(record))
    }

    fun removeWatchedFolder(name: String) {
        val next = _watchedFolders.value.filterNot { it.name == name }
        _watchedFolders.value = next
        persistAsync(KEY_WATCHED_FOLDERS, json.encodeToString(next))
        queries?.deleteWatchedFolder(name)
    }

    fun setFolderMappings(mappings: List<DriveFolderMapping>, tombstones: List<FolderMappingTombstone> = _folderMappingTombstones.value) {
        _folderMappings.value = mappings
        _folderMappingTombstones.value = tombstones
        persistAsync(KEY_FOLDER_MAPPINGS, json.encodeToString(mappings))
        persistAsync(KEY_FOLDER_MAPPING_TOMBSTONES, json.encodeToString(tombstones))
        queries?.transaction {
            queries?.deleteAllFolderMappings()
            for (m in mappings) queries?.upsertFolderMapping(m.driveFolderId, m.updatedAt, json.encodeToString(m))
            queries?.deleteTombstonesByCategory("folder-mapping")
            for (t in tombstones) {
                queries?.upsertTombstone("${t.driveFolderId}::${t.deviceId ?: "*"}", "folder-mapping", t.deletedAt, json.encodeToString(t))
            }
        }
    }

    fun setLibraryTombstones(tombstones: List<LibraryTombstone>) {
        _libraryTombstones.value = tombstones
        persistAsync(KEY_LIBRARY_TOMBSTONES, json.encodeToString(tombstones))
        queries?.transaction {
            queries?.deleteTombstonesByCategory("library")
            for (t in tombstones) {
                val prefix = when (t) {
                    is LibraryTombstone.Track -> "track"
                    is LibraryTombstone.PlaylistTombstone -> "playlist"
                    is LibraryTombstone.SmartPlaylistTombstone -> "smart-playlist"
                }
                queries?.upsertTombstone("$prefix:${t.id}", "library", t.deletedAt, json.encodeToString(t))
            }
        }
    }

    fun recordPlayEvent(entry: PlayHistoryEntry, updatedStats: TrackPlayStats) {
        val nextStats = _playStats.value + (entry.trackId to updatedStats)
        val nextHistory = (listOf(entry) + _playHistory.value).take(2000)
        _playStats.value = nextStats
        _playHistory.value = nextHistory
        persistAsync(KEY_PLAY_STATS, json.encodeToString(nextStats))
        persistAsync(KEY_PLAY_HISTORY, json.encodeToString(nextHistory))
        queries?.upsertPlayStats(
            entry.trackId,
            updatedStats.playCount.toLong(),
            updatedStats.completedCount.toLong(),
            updatedStats.skipCount.toLong(),
            updatedStats.lastPlayedAt,
        )
        queries?.upsertPlayHistory(entry.id, entry.playedAt, json.encodeToString(entry))
    }

    fun saveLoudness(trackKey: String, data: TrackLoudnessData) {
        val next = (_loudnessCache.value + (trackKey to data))
            .entries.sortedByDescending { it.value.analyzedAt }.take(600)
            .associate { it.key to it.value }
        _loudnessCache.value = next
        persistAsync(KEY_LOUDNESS_CACHE, json.encodeToString(next))
        queries?.upsertLoudness(trackKey, data.integratedLufs, data.peak, data.analyzedAt, data.album)
    }

    fun updateTransitionSettings(settings: PlaybackTransitionSettings) {
        _transitionSettings.value = settings
        persistAsync(KEY_TRANSITION_SETTINGS, json.encodeToString(settings))
        queries?.upsertKv("transition_settings", json.encodeToString(settings))
    }

    fun updateReplayGainSettings(settings: ReplayGainSettings) {
        _replayGainSettings.value = settings
        persistAsync(KEY_REPLAYGAIN_SETTINGS, json.encodeToString(settings))
        queries?.upsertKv("replaygain_settings", json.encodeToString(settings))
    }

    fun saveDashboardFilter(filter: SavedDashboardFilter) {
        val next = listOf(filter) + _savedDashboardFilters.value.filterNot { it.id == filter.id }
        _savedDashboardFilters.value = next
        persistAsync(KEY_DASHBOARD_FILTERS, json.encodeToString(next))
        queries?.upsertKv("dashboard_filters", json.encodeToString(next))
    }

    fun deleteDashboardFilter(id: String) {
        val next = _savedDashboardFilters.value.filterNot { it.id == id }
        _savedDashboardFilters.value = next
        persistAsync(KEY_DASHBOARD_FILTERS, json.encodeToString(next))
        queries?.upsertKv("dashboard_filters", json.encodeToString(next))
    }

    fun recordSearchedTracks(trackIds: List<String>, now: Long = currentTimeMillis()) {
        val next = _bulkSearchMemory.value.toMutableMap()
        for (id in trackIds) next[id] = now
        _bulkSearchMemory.value = next
        persistAsync(KEY_BULK_SEARCH_MEMORY, json.encodeToString(next))
        queries?.upsertKv("bulk_search_memory", json.encodeToString(next))
    }

    fun renameCurrentDevice(newName: String) {
        val updated = _currentDevice.value.copy(name = newName.trim().ifEmpty { "${_currentDevice.value.platform} Player" }, lastSeenAt = currentTimeMillis())
        _currentDevice.value = updated
        val nextKnown = listOf(updated) + _knownDevices.value.filterNot { it.id == updated.id }
        _knownDevices.value = nextKnown
        persistAsync(KEY_DEVICE_PROFILE, json.encodeToString(updated))
        persistAsync(KEY_KNOWN_DEVICES, json.encodeToString(nextKnown))
        queries?.upsertKv("device_profile", json.encodeToString(updated))
    }

    fun setKnownDevices(devices: List<SyncDeviceProfile>) {
        _knownDevices.value = devices
        persistAsync(KEY_KNOWN_DEVICES, json.encodeToString(devices))
    }

    private companion object {
        const val KEY_TRACKS = "tracks"
        const val KEY_PLAYLISTS = "playlists"
        const val KEY_SMART_PLAYLISTS = "smart_playlists"
        const val KEY_SYNC_HISTORY = "sync_history"
        const val KEY_SCAN_LOGS = "scan_logs"
        const val KEY_WATCHED_FOLDERS = "watched_folders"
        const val KEY_FOLDER_MAPPINGS = "folder_mappings"
        const val KEY_LIBRARY_TOMBSTONES = "library_tombstones"
        const val KEY_FOLDER_MAPPING_TOMBSTONES = "folder_mapping_tombstones"
        const val KEY_PLAY_STATS = "play_stats"
        const val KEY_PLAY_HISTORY = "play_history"
        const val KEY_LOUDNESS_CACHE = "loudness_cache"
        const val KEY_TRANSITION_SETTINGS = "transition_settings"
        const val KEY_REPLAYGAIN_SETTINGS = "replaygain_settings"
        const val KEY_DASHBOARD_FILTERS = "dashboard_filters"
        const val KEY_BULK_SEARCH_MEMORY = "bulk_search_memory"
        const val KEY_DEVICE_PROFILE = "device_profile"
        const val KEY_KNOWN_DEVICES = "known_devices"
    }
}
