package com.lostf1sh.pixelplayeross.presentation.viewmodel

import com.lostf1sh.pixelplayeross.R
import com.lostf1sh.pixelplayeross.data.media.AudioMetadataReader
import com.lostf1sh.pixelplayeross.data.media.SongMetadataEditor
import com.lostf1sh.pixelplayeross.data.model.Lyrics
import com.lostf1sh.pixelplayeross.data.model.LyricsSourcePreference
import com.lostf1sh.pixelplayeross.data.model.Song
import com.lostf1sh.pixelplayeross.data.preferences.UserPreferencesRepository
import com.lostf1sh.pixelplayeross.data.repository.LyricsException
import com.lostf1sh.pixelplayeross.data.repository.LyricsSearchResult
import com.lostf1sh.pixelplayeross.data.repository.MusicRepository
import com.lostf1sh.pixelplayeross.data.repository.NoLyricsFoundException
import com.lostf1sh.pixelplayeross.utils.LyricsImportSecurity
import com.lostf1sh.pixelplayeross.utils.LyricsImportValidationResult
import com.lostf1sh.pixelplayeross.utils.LyricsUtils
import com.lostf1sh.pixelplayeross.utils.MultiLangRomanizer
import com.lostf1sh.pixelplayeross.utils.ValidatedLyricsImport
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.collections.immutable.toImmutableList

/**
 * Callback interface for lyrics loading results.
 * Used to update StablePlayerState in PlayerViewModel.
 */
interface LyricsLoadCallback {
    fun onLoadingStarted(songId: String)
    fun onLyricsLoaded(songId: String, lyrics: Lyrics?)
}

/**
 * Manages lyrics loading, search state, and sync offset.
 * Extracted from PlayerViewModel to improve modularity.
 */
@Singleton
class LyricsStateHolder @Inject constructor(
    private val musicRepository: MusicRepository,
    private val userPreferencesRepository: UserPreferencesRepository,
    private val songMetadataEditor: SongMetadataEditor
) {
    private var scope: CoroutineScope? = null
    private var loadingJob: Job? = null
    private var actionJob: Job? = null
    /** The scope [loadingJob] runs in. */
    private var loadingScope: CoroutineScope? = null
    /** The automatic load [loadingJob] is running, so a handover can restart it. */
    private var pendingLoad: Pair<Song, LyricsSourcePreference>? = null
    private var loadCallback: LyricsLoadCallback? = null
    private val owners = OwnerStack<Pair<CoroutineScope, LyricsLoadCallback>> { it.first }

    private val _currentSongSyncOffset = MutableStateFlow(0)
    val currentSongSyncOffset: StateFlow<Int> = _currentSongSyncOffset.asStateFlow()

    private val _searchUiState = MutableStateFlow<LyricsSearchUiState>(LyricsSearchUiState.Idle)
    val searchUiState: StateFlow<LyricsSearchUiState> = _searchUiState.asStateFlow()

    private val _songUpdates = kotlinx.coroutines.flow.MutableSharedFlow<Pair<Song, Lyrics?>>(
        extraBufferCapacity = 1,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST
    )
    val songUpdates = _songUpdates.asSharedFlow()

    private val _messageEvents = kotlinx.coroutines.flow.MutableSharedFlow<String>(
        extraBufferCapacity = 1,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST
    )
    val messageEvents = _messageEvents.asSharedFlow()

    /**
     * Initialize with coroutine scope and callback from ViewModel.
     */
    fun initialize(
        coroutineScope: CoroutineScope,
        callback: LyricsLoadCallback,
        stablePlayerState: StateFlow<com.lostf1sh.pixelplayeross.presentation.viewmodel.StablePlayerState>
    ) {
        owners.push(coroutineScope to callback)
        scope = coroutineScope
        loadCallback = callback

        coroutineScope.launch {
            stablePlayerState
                .map { it.currentSong?.id }
                .distinctUntilChanged()
                .collect { songId ->
                    if (songId != null) {
                        updateSyncOffsetForSong(songId)
                    }
                }
        }
    }

    /**
     * Load lyrics for a song.
     * @param song The song to load lyrics for
     * @param sourcePreference The preferred source for lyrics
     */
    fun loadLyricsForSong(song: Song, sourcePreference: LyricsSourcePreference) {
        if (actionJob?.isActive == true) {
            return
        }
        loadingJob?.cancel()
        val targetSongId = song.id
        val request = song to sourcePreference
        pendingLoad = request
        loadingScope = scope

        loadingJob = scope?.launch {
            loadCallback?.onLoadingStarted(targetSongId)

            val immediateLyrics = try {
                withTimeoutOrNull(5_000L) {
                    withContext(Dispatchers.IO) {
                        musicRepository.getLyricsImmediate(
                            song = song,
                            sourcePreference = sourcePreference
                        )
                    }
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                null
            }

            if (pendingLoad === request) pendingLoad = null
            loadCallback?.onLyricsLoaded(targetSongId, immediateLyrics)
        }
    }

    /**
     * Cancel any ongoing lyrics loading.
     */
    fun cancelLoading() {
        loadingJob?.cancel()
        pendingLoad = null
    }

    /**
     * Set sync offset for a song.
     */
    fun setSyncOffset(songId: String, offsetMs: Int) {
        scope?.launch {
            userPreferencesRepository.setLyricsSyncOffset(songId, offsetMs)
            _currentSongSyncOffset.value = offsetMs
        }
    }

    /**
     * Update sync offset from song ID (called when song changes).
     */
    suspend fun updateSyncOffsetForSong(songId: String) {
        val offset = userPreferencesRepository.getLyricsSyncOffset(songId)
        _currentSongSyncOffset.value = offset
    }

    /**
     * Reset the lyrics search state to idle.
     */
    fun resetSearchState() {
        _searchUiState.value = LyricsSearchUiState.Idle
    }

    /**
     * Fetch lyrics for the given song, respecting the user's source preference.
     */
    fun fetchLyricsForSong(
        song: Song,
        forcePickResults: Boolean,
        sourcePreference: LyricsSourcePreference,
        contextHelper: (Int) -> String
    ) {
        loadingJob?.cancel()
        actionJob?.cancel()
        pendingLoad = null
        loadingScope = scope
        actionJob = scope?.launch {
            _searchUiState.value = LyricsSearchUiState.Loading

            if (!forcePickResults) {
                val storedLyrics = withContext(Dispatchers.IO) {
                    musicRepository.getStoredLyrics(song)
                }
                if (storedLyrics != null) {
                    val (lyrics, rawLyrics) = storedLyrics
                    _searchUiState.value = LyricsSearchUiState.Success(lyrics)
                    _songUpdates.emit(song.withPersistedLyrics(rawLyrics, refreshedAlbumArtUri = null) to lyrics)
                    _messageEvents.emit(contextHelper(R.string.lyrics_already_available))
                    return@launch
                }
            }

            if (!forcePickResults) {
                val localSourceChecks: List<suspend () -> Pair<String, Int>?> = when (sourcePreference) {
                    LyricsSourcePreference.API_FIRST -> emptyList()
                    LyricsSourcePreference.EMBEDDED_FIRST -> listOf(
                        { readEmbeddedLyricsFromFile(song)?.let { it to R.string.lyrics_embedded_already_available } },
                        { readLocalLyricsFile(song)?.let { it to R.string.local_lrc_already_available } }
                    )
                    LyricsSourcePreference.LOCAL_FIRST -> listOf(
                        { readLocalLyricsFile(song)?.let { it to R.string.local_lrc_already_available } },
                        { readEmbeddedLyricsFromFile(song)?.let { it to R.string.lyrics_embedded_already_available } }
                    )
                }

                for (sourceCheck in localSourceChecks) {
                    val result = withContext(Dispatchers.IO) { sourceCheck() }
                    if (result != null) {
                        val (rawLyrics, messageResId) = result
                        val parsed = LyricsUtils.parseLyrics(rawLyrics)
                        if (hasValidLyrics(parsed)) {
                            val baseLyrics = parsed.copy(areFromRemote = false)
                            val songId = song.id.toLongOrNull()
                            if (songId != null) {
                                musicRepository.updateLyrics(songId, rawLyrics)
                            }
                            val optimisticSong = song.copy(lyrics = rawLyrics)
                            _songUpdates.emit(optimisticSong to baseLyrics)
                            _searchUiState.value = LyricsSearchUiState.Success(baseLyrics)
                            _messageEvents.emit(contextHelper(messageResId))
                            return@launch
                        }
                    }
                }
            }

            if (forcePickResults) {
                val searchResult = withTimeoutOrNull(9_500L) {
                    musicRepository.searchRemoteLyrics(song)
                } ?: Result.failure(LyricsException(contextHelper(R.string.lyrics_fetch_timeout)))
                searchResult
                    .onSuccess { (query, results) ->
                        _searchUiState.value = LyricsSearchUiState.PickResult(query, results.toImmutableList())
                    }
                    .onFailure { error ->
                        handleError(error)
                    }
            } else {
                val remoteResult = withTimeoutOrNull(9_500L) {
                    musicRepository.getLyricsFromRemote(song)
                } ?: Result.failure(LyricsException(contextHelper(R.string.lyrics_fetch_timeout)))
                remoteResult
                    .onSuccess { (lyrics, rawLyrics) ->
                        val optimisticSong = song.withPersistedLyrics(rawLyrics, refreshedAlbumArtUri = null)
                        _songUpdates.emit(optimisticSong to lyrics)
                        _searchUiState.value = LyricsSearchUiState.Success(lyrics)
                    }
                    .onFailure { error ->
                        if (error is NoLyricsFoundException) {
                            val searchResult = withTimeoutOrNull(9_500L) {
                                musicRepository.searchRemoteLyrics(song)
                            } ?: Result.failure(LyricsException(contextHelper(R.string.lyrics_fetch_timeout)))
                            searchResult
                                .onSuccess { (query, results) ->
                                    _searchUiState.value = LyricsSearchUiState.PickResult(query, results.toImmutableList())
                                }
                                .onFailure { searchError -> handleError(searchError) }
                        } else {
                            handleError(error)
                        }
                    }
            }
        }
    }

    /**
     * Manual search by query.
     */
    fun searchLyricsManually(title: String, artist: String?) {
        if (title.isBlank()) return
        loadingJob?.cancel()
        actionJob?.cancel()
        pendingLoad = null
        loadingScope = scope
        actionJob = scope?.launch {
            _searchUiState.value = LyricsSearchUiState.Loading
            val searchResult = withTimeoutOrNull(9_500L) {
                musicRepository.searchRemoteLyricsByQuery(title, artist)
            } ?: Result.failure(LyricsException("Lyrics search timed out"))
            searchResult
                .onSuccess { (q, results) ->
                    _searchUiState.value = LyricsSearchUiState.PickResult(q, results.toImmutableList())
                }
                .onFailure { error -> handleError(error) }
        }
    }

    /**
     * Accept a search result.
     */
    fun acceptLyricsSearchResult(result: LyricsSearchResult, currentSong: Song) {
        loadingJob?.cancel()
        actionJob?.cancel()
        pendingLoad = null
        loadingScope = scope
        actionJob = scope?.launch {
            val remoteLyrics = result.lyrics.copy(
                areFromRemote = true,
                remoteProvider = com.lostf1sh.pixelplayeross.utils.resolveLyricsProviderName(result.record.providerName)
            )
            val optimisticSong = currentSong.withPersistedLyrics(result.rawLyrics, refreshedAlbumArtUri = null)

            // Emit the picked lyrics and close the dialog immediately so Room hydration
            // or slow disk I/O can never leave FetchLyricsDialog stuck open.
            _songUpdates.emit(optimisticSong to remoteLyrics)
            _searchUiState.value = LyricsSearchUiState.Success(remoteLyrics)

            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                currentSong.id.toLongOrNull()?.let { songId ->
                    musicRepository.updateLyrics(songId, result.rawLyrics)
                }
                val finalLyrics = if (
                    MultiLangRomanizer.isScriptThatNeedsRomanization(result.rawLyrics) &&
                    remoteLyrics.synced?.any { !it.romanization.isNullOrBlank() } != true
                ) {
                    LyricsUtils.parseLyrics(result.rawLyrics, includeRomanization = true)
                        .takeIf(::hasValidLyrics)
                        ?.copy(
                            areFromRemote = true,
                            remoteProvider = remoteLyrics.remoteProvider
                        )
                        ?: remoteLyrics
                } else {
                    remoteLyrics
                }
                musicRepository.cacheLyrics(optimisticSong, finalLyrics)
                if (finalLyrics !== remoteLyrics) {
                    _songUpdates.emit(optimisticSong to finalLyrics)
                }
            }
        }
    }

    /**
     * Import from file.
     */
    fun importLyricsFromFile(songId: Long, validatedImport: ValidatedLyricsImport, currentSong: Song?) {
        loadingJob?.cancel()
        actionJob?.cancel()
        pendingLoad = null
        loadingScope = scope
        actionJob = scope?.launch {
            val sanitizedContent = validatedImport.sanitizedContent
            val parsedLyrics = validatedImport.parsedLyrics

            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                musicRepository.updateLyrics(songId, sanitizedContent)
            }

            if (currentSong != null && currentSong.id.toLongOrNull() == songId) {
                val validLyrics = parsedLyrics.takeIf(::hasValidLyrics)
                val optimisticSong = currentSong.withPersistedLyrics(sanitizedContent, refreshedAlbumArtUri = null)
                _songUpdates.emit(optimisticSong to validLyrics)
            }

            _messageEvents.emit("Lyrics imported successfully!")
        }
    }

    fun resetLyrics(songId: Long) {
        loadingJob?.cancel()
        actionJob?.cancel()
        pendingLoad = null
        resetSearchState()
        loadingScope = scope
        actionJob = scope?.launch {
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                musicRepository.resetLyrics(songId)
            }
            _songUpdates.emit(Song.emptySong().copy(id = songId.toString()) to null)
        }
    }

    fun resetAllLyrics() {
        resetSearchState()
        scope?.launch {
            musicRepository.resetAllLyrics()
        }
    }

    private fun handleError(error: Throwable) {
        _searchUiState.value = if (error is NoLyricsFoundException) {
            LyricsSearchUiState.NotFound("Lyrics not found")
        } else {
            LyricsSearchUiState.Error(error.message ?: "Unknown error")
        }
    }

    private fun hasValidLyrics(lyrics: Lyrics?): Boolean {
        if (lyrics == null) return false
        return !lyrics.synced.isNullOrEmpty() || !lyrics.plain.isNullOrEmpty()
    }

    private fun readEmbeddedLyricsFromFile(song: Song): String? {
        song.lyrics
            ?.trim()
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }

        return runCatching {
            AudioMetadataReader.read(File(song.path))
                ?.lyrics
                ?.trim()
                ?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    private fun readLocalLyricsFile(song: Song): String? {
        return runCatching {
            val songFile = File(song.path)
            val directory = songFile.parentFile ?: return@runCatching null
            for (extension in LyricsImportSecurity.supportedFileExtensions()) {
                val lyricsFile = File(directory, "${songFile.nameWithoutExtension}.$extension")
                if (!lyricsFile.exists() || !lyricsFile.canRead()) continue

                when (val validation = LyricsImportSecurity.validateLocalLyricsFile(lyricsFile)) {
                    is LyricsImportValidationResult.Valid -> return@runCatching validation.value.sanitizedContent
                    is LyricsImportValidationResult.Invalid -> continue
                }
            }
            null
        }.getOrNull()
    }

    /**
     * A stale PlayerViewModel clearing leaves the newer binding alone; the current one clearing
     * hands lyric loading back to the previous live PlayerViewModel. Its sync-offset collector
     * from [initialize] is still running in its own scope.
     */
    fun onCleared(owner: CoroutineScope) {
        owners.remove(owner) { next ->
            if (next == null) {
                loadingJob?.cancel()
                actionJob?.cancel()
            }
            scope = next?.first
            loadCallback = next?.second
        }
        // A load dies with the scope it was launched in. An interrupted automatic load would
        // leave the song's lyrics loading, and the survivor doesn't reload an unchanged song,
        // so restart it in the scope that is current now.
        if (loadingScope === owner) {
            val interrupted = pendingLoad
            loadingJob = null
            loadingScope = null
            pendingLoad = null
            if (interrupted != null && scope != null) {
                loadLyricsForSong(interrupted.first, interrupted.second)
            }
        }
    }
}

internal fun Song.withPersistedLyrics(rawLyrics: String, refreshedAlbumArtUri: String?): Song {
    return copy(
        lyrics = rawLyrics,
        albumArtUriString = refreshedAlbumArtUri ?: albumArtUriString
    )
}
