package com.lostf1sh.pixelplayeross.presentation.viewmodel

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import com.lostf1sh.pixelplayeross.data.media.SongMetadataEditor
import com.lostf1sh.pixelplayeross.data.model.Lyrics
import com.lostf1sh.pixelplayeross.data.model.LyricsSourcePreference
import com.lostf1sh.pixelplayeross.data.model.Song
import com.lostf1sh.pixelplayeross.data.model.SyncedLine
import com.lostf1sh.pixelplayeross.data.network.lyrics.LrcLibResponse
import com.lostf1sh.pixelplayeross.data.preferences.UserPreferencesRepository
import com.lostf1sh.pixelplayeross.data.repository.LyricsSearchResult
import com.lostf1sh.pixelplayeross.data.repository.MusicRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LyricsStateHolderTest {

    @Test
    fun withPersistedLyrics_replacesAlbumArtUriWhenMetadataWriteRefreshesArtworkPath() {
        val originalSong = testSong(albumArtUriString = "file:///cache/song_art_1_old.jpg")

        val updatedSong = originalSong.withPersistedLyrics(
            rawLyrics = "New lyrics",
            refreshedAlbumArtUri = "file:///cache/song_art_1_new.jpg"
        )

        assertThat(updatedSong.lyrics).isEqualTo("New lyrics")
        assertThat(updatedSong.albumArtUriString).isEqualTo("file:///cache/song_art_1_new.jpg")
    }

    @Test
    fun withPersistedLyrics_keepsExistingAlbumArtUriWhenMetadataWriteDoesNotReturnOne() {
        val originalSong = testSong(albumArtUriString = "content://art/song_art_1.jpg")

        val updatedSong = originalSong.withPersistedLyrics(
            rawLyrics = "Imported lyrics",
            refreshedAlbumArtUri = null
        )

        assertThat(updatedSong.lyrics).isEqualTo("Imported lyrics")
        assertThat(updatedSong.albumArtUriString).isEqualTo("content://art/song_art_1.jpg")
    }

    @Test
    fun fetchLyricsForSong_usesStoredLyricsWithoutRemoteFetch() = runTest {
        val musicRepository = mockk<MusicRepository>(relaxed = true)
        val userPreferencesRepository = mockk<UserPreferencesRepository>(relaxed = true)
        val songMetadataEditor = mockk<SongMetadataEditor>(relaxed = true)
        val holder = LyricsStateHolder(
            musicRepository = musicRepository,
            userPreferencesRepository = userPreferencesRepository,
            songMetadataEditor = songMetadataEditor
        )
        val callback = RecordingLyricsLoadCallback()
        val state = MutableStateFlow(StablePlayerState())
        val song = testSong(albumArtUriString = "content://art/song_art_1.jpg").copy(
            lyrics = "Stored lyrics"
        )
        val storedLyrics = Lyrics(plain = listOf("Stored lyrics"), areFromRemote = false)

        holder.initialize(backgroundScope, callback, state)
        coEvery { musicRepository.getStoredLyrics(song) } returns (storedLyrics to "Stored lyrics")

        holder.searchUiState.test {
            assertThat(awaitItem()).isEqualTo(LyricsSearchUiState.Idle)

            holder.fetchLyricsForSong(
                song = song,
                forcePickResults = false,
                sourcePreference = com.lostf1sh.pixelplayeross.data.model.LyricsSourcePreference.API_FIRST
            ) { "Lyrics already available" }

            assertThat(awaitItem()).isEqualTo(LyricsSearchUiState.Loading)
            assertThat(awaitItem()).isEqualTo(LyricsSearchUiState.Success(storedLyrics))
            cancelAndIgnoreRemainingEvents()
        }

        assertThat(holder.searchUiState.value).isEqualTo(LyricsSearchUiState.Success(storedLyrics))
        coVerify(exactly = 1) { musicRepository.getStoredLyrics(song) }
        coVerify(exactly = 0) { musicRepository.getLyricsFromRemote(any()) }
        coVerify(exactly = 0) { musicRepository.searchRemoteLyrics(any()) }
    }

    @Test
    fun acceptLyricsSearchResult_cancelsInFlightLoadAndEmitsSongUpdateBeforeSuccess() = runTest {
        val musicRepository = mockk<MusicRepository>(relaxed = true)
        val userPreferencesRepository = mockk<UserPreferencesRepository>(relaxed = true)
        val songMetadataEditor = mockk<SongMetadataEditor>(relaxed = true)
        val holder = LyricsStateHolder(
            musicRepository = musicRepository,
            userPreferencesRepository = userPreferencesRepository,
            songMetadataEditor = songMetadataEditor
        )
        val loadedEvents = mutableListOf<Lyrics?>()
        val callback = object : LyricsLoadCallback {
            override fun onLoadingStarted(songId: String) = Unit
            override fun onLyricsLoaded(songId: String, lyrics: Lyrics?) {
                loadedEvents.add(lyrics)
            }
        }
        val state = MutableStateFlow(StablePlayerState())
        val song = testSong(albumArtUriString = "content://art/song_art_1.jpg")
        val inFlightGate = CompletableDeferred<Lyrics?>()
        coEvery { musicRepository.getLyricsImmediate(song, any(), any()) } coAnswers { inFlightGate.await() }
        every { userPreferencesRepository.geminiLyricsEnabledFlow } returns flowOf(false)

        val pickedLyrics = Lyrics(synced = listOf(SyncedLine(1000, "Picked line")))
        val searchResult = LyricsSearchResult(
            record = LrcLibResponse(
                id = 123,
                name = "Indian Summer",
                artistName = "Blood Cultures",
                albumName = "Happy Birthday",
                duration = 295.0,
                plainLyrics = null,
                syncedLyrics = "[00:01.00]Picked line",
                providerName = "Better Lyrics"
            ),
            lyrics = pickedLyrics,
            rawLyrics = "[00:01.00]Picked line"
        )

        val eventOrder = mutableListOf<String>()
        val ownerScope = CoroutineScope(coroutineContext + SupervisorJob())
        holder.initialize(ownerScope, callback, state)

        val songUpdateJob = launch(UnconfinedTestDispatcher(testScheduler)) {
            holder.songUpdates.collect {
                eventOrder.add("songUpdate:${it.second?.synced?.firstOrNull()?.line}")
            }
        }
        val uiStateJob = launch(UnconfinedTestDispatcher(testScheduler)) {
            holder.searchUiState.collect {
                if (it is LyricsSearchUiState.Success) {
                    eventOrder.add("success:${it.lyrics.synced?.firstOrNull()?.line}")
                }
            }
        }
        runCurrent()

        holder.loadLyricsForSong(song, LyricsSourcePreference.API_FIRST)
        runCurrent()

        holder.acceptLyricsSearchResult(searchResult, song)
        runCurrent()

        // Complete the old gate after cancellation; it must never overwrite with old lyrics.
        inFlightGate.complete(Lyrics(synced = listOf(SyncedLine(1000, "Old auto lyrics"))))
        advanceUntilIdle()

        songUpdateJob.cancel()
        uiStateJob.cancel()
        ownerScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()

        assertThat(loadedEvents).isEmpty()
        assertThat(eventOrder).containsExactly("songUpdate:Picked line", "success:Picked line").inOrder()
    }

    @Test
    fun fetchLyricsForSong_forcePickResultsSkipsLocalChecksAndSearchesRemote() = runTest {
        val musicRepository = mockk<MusicRepository>(relaxed = true)
        val userPreferencesRepository = mockk<UserPreferencesRepository>(relaxed = true)
        val songMetadataEditor = mockk<SongMetadataEditor>(relaxed = true)
        val holder = LyricsStateHolder(
            musicRepository = musicRepository,
            userPreferencesRepository = userPreferencesRepository,
            songMetadataEditor = songMetadataEditor
        )
        val callback = RecordingLyricsLoadCallback()
        val state = MutableStateFlow(StablePlayerState())
        val song = testSong(albumArtUriString = "content://art/song_art_1.jpg")
            .copy(lyrics = "[00:01.00]Embedded line")
        val remoteMatch = LyricsSearchResult(
            record = LrcLibResponse(
                id = 55,
                name = "Indian Summer",
                artistName = "Blood Cultures",
                albumName = "Happy Birthday",
                duration = 295.0,
                plainLyrics = null,
                syncedLyrics = "[00:01.00]Remote line",
                providerName = "LRCLIB"
            ),
            lyrics = Lyrics(synced = listOf(SyncedLine(1000, "Remote line"))),
            rawLyrics = "[00:01.00]Remote line"
        )
        coEvery { musicRepository.searchRemoteLyrics(song) } returns Result.success("Indian Summer" to listOf(remoteMatch))

        val ownerScope = CoroutineScope(coroutineContext + SupervisorJob())
        holder.initialize(ownerScope, callback, state)
        holder.fetchLyricsForSong(
            song = song,
            forcePickResults = true,
            sourcePreference = LyricsSourcePreference.EMBEDDED_FIRST
        ) { "Already available" }
        advanceUntilIdle()
        ownerScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()

        assertThat(holder.searchUiState.value).isInstanceOf(LyricsSearchUiState.PickResult::class.java)
        coVerify(exactly = 0) { musicRepository.getStoredLyrics(any()) }
        coVerify(exactly = 0) { musicRepository.updateLyrics(any(), any()) }
        coVerify(exactly = 1) { musicRepository.searchRemoteLyrics(song) }
    }

    @Test
    fun acceptLyricsSearchResult_survivesConcurrentLoadLyricsForSongWhilePersistenceSuspended() = runTest {
        val musicRepository = mockk<MusicRepository>(relaxed = true)
        val userPreferencesRepository = mockk<UserPreferencesRepository>(relaxed = true)
        val songMetadataEditor = mockk<SongMetadataEditor>(relaxed = true)
        val holder = LyricsStateHolder(
            musicRepository = musicRepository,
            userPreferencesRepository = userPreferencesRepository,
            songMetadataEditor = songMetadataEditor
        )
        val persistGate = CompletableDeferred<Unit>()
        coEvery { musicRepository.updateLyrics(1L, any()) } coAnswers { persistGate.await() }
        val loadedEvents = mutableListOf<Lyrics?>()
        val callback = object : LyricsLoadCallback {
            override fun onLoadingStarted(songId: String) = Unit
            override fun onLyricsLoaded(songId: String, lyrics: Lyrics?) {
                loadedEvents.add(lyrics)
            }
        }
        val state = MutableStateFlow(StablePlayerState())
        val song = testSong(albumArtUriString = "content://art/song_art_1.jpg")
        val pickedLyrics = Lyrics(synced = listOf(SyncedLine(1000, "Picked line")))
        val searchResult = LyricsSearchResult(
            record = LrcLibResponse(
                id = 777,
                name = "Indian Summer",
                artistName = "Blood Cultures",
                albumName = "Happy Birthday",
                duration = 295.0,
                plainLyrics = null,
                syncedLyrics = "[00:01.00]Picked line",
                providerName = "Better Lyrics"
            ),
            lyrics = pickedLyrics,
            rawLyrics = "[00:01.00]Picked line"
        )

        val ownerScope = CoroutineScope(coroutineContext + SupervisorJob())
        holder.initialize(ownerScope, callback, state)

        val emittedSongs = mutableListOf<String?>()
        val songUpdateJob = launch(UnconfinedTestDispatcher(testScheduler)) {
            holder.songUpdates.collect { emittedSongs.add(it.second?.synced?.firstOrNull()?.line) }
        }
        runCurrent()

        holder.acceptLyricsSearchResult(searchResult, song)
        runCurrent()

        // Dialog must already see Success & songUpdate BEFORE slow DB persistence finishes.
        assertThat(emittedSongs).containsExactly("Picked line")
        assertThat(holder.searchUiState.value).isInstanceOf(LyricsSearchUiState.Success::class.java)

        // Concurrent Room hydration load must NOT cancel actionJob or overwrite picked state.
        holder.loadLyricsForSong(song, LyricsSourcePreference.API_FIRST)
        runCurrent()

        persistGate.complete(Unit)
        advanceUntilIdle()

        songUpdateJob.cancel()
        ownerScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()

        assertThat(loadedEvents).isEmpty()
        assertThat(holder.searchUiState.value).isInstanceOf(LyricsSearchUiState.Success::class.java)
        coVerify(exactly = 1) { musicRepository.updateLyrics(1L, "[00:01.00]Picked line") }
        coVerify(exactly = 1) { musicRepository.cacheLyrics(any(), any()) }
    }

    private fun testSong(albumArtUriString: String?): Song {
        return Song(
            id = "1",
            title = "Indian Summer",
            artist = "Blood Cultures",
            album = "Happy Birthday",
            path = "/music/indian-summer.mp3",
            contentUriString = "content://media/external/audio/media/1",
            albumArtUriString = albumArtUriString,
            duration = 295_000L,
            mimeType = "audio/mpeg",
            bitrate = 320_000,
            sampleRate = 44_100,
            artistId = 1L,
            albumId = 1L
        )
    }

    private class RecordingLyricsLoadCallback : LyricsLoadCallback {
        override fun onLoadingStarted(songId: String) = Unit

        override fun onLyricsLoaded(songId: String, lyrics: Lyrics?) = Unit
    }
}
