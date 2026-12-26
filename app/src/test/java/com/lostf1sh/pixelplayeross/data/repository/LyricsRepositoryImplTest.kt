package com.lostf1sh.pixelplayeross.data.repository

import android.content.Context
import com.google.common.truth.Truth.assertThat
import com.lostf1sh.pixelplayeross.data.database.LyricsEntity
import com.lostf1sh.pixelplayeross.data.database.LyricsDao
import com.lostf1sh.pixelplayeross.data.database.GeminiLyricsDao
import com.lostf1sh.pixelplayeross.data.database.GeminiLyricsCacheEntity
import com.lostf1sh.pixelplayeross.data.model.GeminiLyricItem
import com.lostf1sh.pixelplayeross.data.model.Lyrics
import com.lostf1sh.pixelplayeross.data.network.gemini.GeminiLyricsClient
import com.lostf1sh.pixelplayeross.data.model.LyricsSourcePreference
import com.lostf1sh.pixelplayeross.data.model.Song
import com.lostf1sh.pixelplayeross.data.model.SyncedLine
import com.lostf1sh.pixelplayeross.data.model.SyncedWord
import com.lostf1sh.pixelplayeross.data.model.hasDisplayableTranslation
import com.lostf1sh.pixelplayeross.data.network.lyrics.LrcLibApiService
import com.lostf1sh.pixelplayeross.data.network.lyrics.LrcLibResponse
import com.lostf1sh.pixelplayeross.data.preferences.UserPreferencesRepository
import com.lostf1sh.pixelplayeross.utils.LyricsUtils
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import java.io.File
import java.nio.file.Files
import org.junit.jupiter.api.Test

class LyricsRepositoryImplTest {

    @Test
    fun getLyrics_returnsSongLyricsBeforeNeedingStorageRead() = runTest {
        val repository = createRepository(
            context = mockk<Context>(relaxed = true),
            lrcLibApiService = mockk<LrcLibApiService>(relaxed = true),
            lyricsDao = mockk<LyricsDao>(relaxed = true),
            okHttpClient = mockk<OkHttpClient>(relaxed = true),
            userPreferencesRepository = userPreferencesRepository()
        )
        val song = Song(
            id = "12",
            title = "Track",
            artist = "Artist",
            artistId = 5L,
            album = "Album",
            albumId = 8L,
            path = "",
            contentUriString = "",
            albumArtUriString = null,
            duration = 180_000L,
            lyrics = "[00:01.00]Hello again",
            mimeType = "audio/mpeg",
            bitrate = 320_000,
            sampleRate = 44_100
        )

        val lyrics = repository.getLyrics(song, LyricsSourcePreference.EMBEDDED_FIRST)

        assertThat(lyrics).isNotNull()
        assertThat(lyrics!!.areFromRemote).isFalse()
        assertThat(lyrics.synced).isNotEmpty()
        assertThat(lyrics.synced!!.first().line).isEqualTo("Hello again")
    }

    @Test
    fun getLyrics_apiFirst_usesStoredLyricsBeforeCallingLrcLib() = runTest {
        val apiService = mockk<LrcLibApiService>(relaxed = true)
        val repository = createRepository(
            context = mockk<Context>(relaxed = true),
            lrcLibApiService = apiService,
            lyricsDao = mockk<LyricsDao>(relaxed = true),
            okHttpClient = mockk<OkHttpClient>(relaxed = true),
            userPreferencesRepository = userPreferencesRepository()
        )
        val song = Song(
            id = "45",
            title = "Already Here",
            artist = "Artist",
            artistId = 5L,
            album = "Album",
            albumId = 8L,
            path = "",
            contentUriString = "",
            albumArtUriString = null,
            duration = 180_000L,
            lyrics = "These lyrics are already saved",
            mimeType = "audio/mpeg",
            bitrate = 320_000,
            sampleRate = 44_100
        )

        val lyrics = repository.getLyrics(song, LyricsSourcePreference.API_FIRST)

        assertThat(lyrics).isNotNull()
        assertThat(lyrics!!.plain).containsExactly("These lyrics are already saved")
        assertThat(lyrics.areFromRemote).isFalse()
        coVerify(exactly = 0) { apiService.searchLyrics(any(), any(), any(), any()) }
        coVerify(exactly = 0) { apiService.getLyrics(any(), any(), any(), any()) }
    }

    @Test
    fun fetchFromRemote_returnsStoredLyricsWithoutCallingApi() = runTest {
        val apiService = mockk<LrcLibApiService>(relaxed = true)
        val lyricsDao = mockk<LyricsDao>(relaxed = true)
        coEvery { lyricsDao.getLyrics(77L) } returns LyricsEntity(
            songId = 77L,
            content = "[00:01.00]Stored line",
            isSynced = true,
            source = "manual"
        )
        val repository = createRepository(
            context = mockk<Context>(relaxed = true),
            lrcLibApiService = apiService,
            lyricsDao = lyricsDao,
            okHttpClient = mockk<OkHttpClient>(relaxed = true),
            userPreferencesRepository = userPreferencesRepository()
        )
        val song = Song(
            id = "77",
            title = "Stored Track",
            artist = "Artist",
            artistId = 5L,
            album = "Album",
            albumId = 8L,
            path = "",
            contentUriString = "",
            albumArtUriString = null,
            duration = 180_000L,
            lyrics = null,
            mimeType = "audio/mpeg",
            bitrate = 320_000,
            sampleRate = 44_100
        )

        val result = repository.fetchFromRemote(song)

        assertThat(result.isSuccess).isTrue()
        val (lyrics, rawLyrics) = result.getOrThrow()
        assertThat(rawLyrics).isEqualTo("[00:01.00]Stored line")
        assertThat(lyrics.synced).isNotEmpty()
        assertThat(lyrics.areFromRemote).isFalse()
        coVerify(exactly = 0) { apiService.searchLyrics(any(), any(), any(), any()) }
        coVerify(exactly = 0) { apiService.getLyrics(any(), any(), any(), any()) }
    }

    @Test
    fun fetchFromRemote_whenExternalLyricsDisabled_doesNotCallLrcLib() = runTest {
        val apiService = mockk<LrcLibApiService>(relaxed = true)
        val lyricsDao = mockk<LyricsDao>(relaxed = true)
        coEvery { lyricsDao.getLyrics(105L) } returns null
        val repository = createRepository(
            context = testContext(),
            lrcLibApiService = apiService,
            lyricsDao = lyricsDao,
            okHttpClient = mockk<OkHttpClient>(relaxed = true),
            userPreferencesRepository = userPreferencesRepository(externalLyricsEnabled = false)
        )
        val song = testSong(
            id = "105",
            title = "Remote Track",
            artist = "Remote Artist",
            duration = 180_000L
        )

        val result = repository.fetchFromRemote(song)

        assertThat(result.isFailure).isTrue()
        coVerify(exactly = 0) { apiService.searchLyrics(any(), any(), any(), any()) }
        coVerify(exactly = 0) { apiService.getLyrics(any(), any(), any(), any()) }
        coVerify(exactly = 0) { lyricsDao.insert(any()) }
    }

    @Test
    fun fetchFromRemote_rejectsDurationOnlySearchMatch() = runTest {
        val apiService = mockk<LrcLibApiService>(relaxed = true)
        val lyricsDao = mockk<LyricsDao>(relaxed = true)
        coEvery { lyricsDao.getLyrics(101L) } returns null
        coEvery { apiService.searchLyrics(any(), any(), any(), any()) } returns arrayOf(
            lrcResponse(
                name = "Completely Different Song",
                artistName = "Different Artist",
                duration = 180.0
            )
        )
        coEvery { apiService.getLyrics(any(), any(), any(), any()) } returns null

        val repository = createRepository(
            context = testContext(),
            lrcLibApiService = apiService,
            lyricsDao = lyricsDao,
            okHttpClient = mockk<OkHttpClient>(relaxed = true),
            userPreferencesRepository = userPreferencesRepository()
        )
        val song = testSong(
            id = "101",
            title = "Actual Song",
            artist = "Actual Artist",
            duration = 180_000L
        )

        val result = repository.fetchFromRemote(song)

        assertThat(result.isFailure).isTrue()
        coVerify(exactly = 0) { lyricsDao.insert(any()) }
    }

    @Test
    fun fetchFromRemote_rejectsOriginalLyricsForRemix() = runTest {
        val apiService = mockk<LrcLibApiService>(relaxed = true)
        val lyricsDao = mockk<LyricsDao>(relaxed = true)
        val originalSongLyrics = lrcResponse(
            name = "Midnight City",
            artistName = "M83",
            duration = 242.0
        )
        coEvery { lyricsDao.getLyrics(102L) } returns null
        coEvery { apiService.searchLyrics(any(), any(), any(), any()) } returns arrayOf(originalSongLyrics)
        coEvery { apiService.getLyrics(any(), any(), any(), any()) } returns originalSongLyrics

        val repository = createRepository(
            context = testContext(),
            lrcLibApiService = apiService,
            lyricsDao = lyricsDao,
            okHttpClient = mockk<OkHttpClient>(relaxed = true),
            userPreferencesRepository = userPreferencesRepository()
        )
        val song = testSong(
            id = "102",
            title = "Midnight City (Remix)",
            artist = "M83",
            path = "/music/Midnight City (Remix).mp3",
            duration = 242_000L
        )

        val result = repository.fetchFromRemote(song)

        assertThat(result.isFailure).isTrue()
        coVerify(exactly = 0) { lyricsDao.insert(any()) }
    }

    @Test
    fun fetchFromRemote_acceptsMatchingRemixVariant() = runTest {
        val apiService = mockk<LrcLibApiService>(relaxed = true)
        val lyricsDao = mockk<LyricsDao>(relaxed = true)
        val remixLyrics = lrcResponse(
            name = "Midnight City (Eric Prydz Remix)",
            artistName = "M83",
            duration = 242.0
        )
        coEvery { lyricsDao.getLyrics(103L) } returns null
        coEvery { apiService.searchLyrics(any(), any(), any(), any()) } returns arrayOf(remixLyrics)

        val repository = createRepository(
            context = testContext(),
            lrcLibApiService = apiService,
            lyricsDao = lyricsDao,
            okHttpClient = mockk<OkHttpClient>(relaxed = true),
            userPreferencesRepository = userPreferencesRepository()
        )
        val song = testSong(
            id = "103",
            title = "Midnight City (Eric Prydz Remix)",
            artist = "M83",
            path = "/music/Midnight City (Eric Prydz Remix).mp3",
            duration = 242_000L
        )

        val result = repository.fetchFromRemote(song)

        assertThat(result.isSuccess).isTrue()
        assertThat(result.getOrThrow().first.areFromRemote).isTrue()
        coVerify(exactly = 1) { lyricsDao.insert(any()) }
    }

    @Test
    fun fetchFromRemote_acceptsRomanizedTitleMatchForNonLatinSong() = runTest {
        val apiService = mockk<LrcLibApiService>(relaxed = true)
        val lyricsDao = mockk<LyricsDao>(relaxed = true)
        val romanizedLyrics = lrcResponse(
            name = "Nabi",
            artistName = "IU",
            duration = 200.0
        )
        coEvery { lyricsDao.getLyrics(107L) } returns null
        coEvery { apiService.searchLyrics(any(), any(), any(), any()) } returns arrayOf(romanizedLyrics)

        val repository = createRepository(
            context = testContext(),
            lrcLibApiService = apiService,
            lyricsDao = lyricsDao,
            okHttpClient = mockk<OkHttpClient>(relaxed = true),
            userPreferencesRepository = userPreferencesRepository()
        )
        val song = testSong(
            id = "107",
            title = "나비",
            artist = "IU",
            duration = 200_000L
        )

        val result = repository.fetchFromRemote(song)

        assertThat(result.isSuccess).isTrue()
        coVerify(exactly = 1) { lyricsDao.insert(any()) }
    }

    @Test
    fun fetchFromRemote_prefersLrclibWordSyncedLyricsfile() = runTest {
        val apiService = mockk<LrcLibApiService>(relaxed = true)
        val lyricsDao = mockk<LyricsDao>(relaxed = true)
        val wordSynced = lrcResponse(
            name = "Word Song",
            artistName = "Word Artist",
            duration = 180.0,
            lyricsfile = """
                version: '1.0'
                lines:
                  - text: 'Hello world'
                    start_ms: 1000
                    end_ms: 3000
                    words:
                      - text: 'Hello '
                        start_ms: 1000
                        end_ms: 1800
                      - text: 'world'
                        start_ms: 1800
                        end_ms: 3000
            """.trimIndent(),
        )
        coEvery { lyricsDao.getLyrics(106L) } returns null
        coEvery { apiService.searchLyrics(any(), any(), any(), any()) } returns arrayOf(wordSynced)

        val repository = createRepository(
            context = testContext(),
            lrcLibApiService = apiService,
            lyricsDao = lyricsDao,
            okHttpClient = mockk<OkHttpClient>(relaxed = true),
            userPreferencesRepository = userPreferencesRepository(),
        )
        val song = testSong(
            id = "106",
            title = "Word Song",
            artist = "Word Artist",
            duration = 180_000L,
        )

        val result = repository.fetchFromRemote(song)

        assertThat(result.isSuccess).isTrue()
        val (lyrics, rawLyrics) = result.getOrThrow()
        assertThat(lyrics.synced!!.single().words).hasSize(2)
        assertThat(lyrics.synced!!.single().words!!.map { it.time })
            .containsExactly(1000, 1800).inOrder()
        assertThat(rawLyrics).contains("<00:01.00>Hello ")
        coVerify(exactly = 1) {
            lyricsDao.insert(match { it.isSynced && it.content == rawLyrics })
        }
    }

    @Test
    fun fetchFromRemote_doesNotTreatArtistNameInFilePathAsVariant() = runTest {
        val apiService = mockk<LrcLibApiService>(relaxed = true)
        val lyricsDao = mockk<LyricsDao>(relaxed = true)
        val lyrics = lrcResponse(
            name = "Black Magic",
            artistName = "Little Mix",
            duration = 211.0
        )
        coEvery { lyricsDao.getLyrics(104L) } returns null
        coEvery { apiService.searchLyrics(any(), any(), any(), any()) } returns arrayOf(lyrics)

        val repository = createRepository(
            context = testContext(),
            lrcLibApiService = apiService,
            lyricsDao = lyricsDao,
            okHttpClient = mockk<OkHttpClient>(relaxed = true),
            userPreferencesRepository = userPreferencesRepository()
        )
        val song = testSong(
            id = "104",
            title = "Black Magic",
            artist = "Little Mix",
            path = "/music/Little Mix - Black Magic.mp3",
            duration = 211_000L
        )

        val result = repository.fetchFromRemote(song)

        assertThat(result.isSuccess).isTrue()
        coVerify(exactly = 1) { lyricsDao.insert(any()) }
    }

    @Test
    fun enrichLyricsWithGemini_whenDisabled_returnsOriginalWithoutNetworkCall() = runTest {
        val geminiClient = mockk<GeminiLyricsClient>(relaxed = true)
        val geminiDao = mockk<GeminiLyricsDao>(relaxed = true)
        val userPrefs = userPreferencesRepository(
            geminiLyricsEnabled = false,
            geminiApiKey = "test-key"
        )
        val repository = createRepository(
            userPreferencesRepository = userPrefs,
            geminiLyricsClient = geminiClient,
            geminiLyricsDao = geminiDao
        )
        val song = testSong("1", "Song", "Artist", duration = 180_000L)
        val lyrics = Lyrics(synced = listOf(SyncedLine(1000, "Line 1")))

        val enriched = repository.enrichLyricsWithGemini(song, lyrics)

        assertThat(enriched).isEqualTo(lyrics)
        coVerify(exactly = 0) { geminiClient.translateAndRomanize(any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { geminiDao.getCache(any()) }
    }

    @Test
    fun enrichLyricsWithGemini_whenEnabled_translatesAndCachesInDao() = runTest {
        val geminiClient = mockk<GeminiLyricsClient>(relaxed = true)
        val geminiDao = mockk<GeminiLyricsDao>(relaxed = true)
        coEvery { geminiDao.getCache(any()) } returns null
        coEvery { geminiClient.translateAndRomanize(any(), "test-key", any(), any(), any(), any()) } returns Result.success(
            listOf(
                GeminiLyricItem(
                    original = "日本語",
                    romanized = "Nihongo",
                    translated = "Japanese language"
                )
            )
        )
        val userPrefs = userPreferencesRepository(
            geminiLyricsEnabled = true,
            geminiApiKey = "test-key"
        )
        val repository = createRepository(
            context = englishContext(),
            userPreferencesRepository = userPrefs,
            geminiLyricsClient = geminiClient,
            geminiLyricsDao = geminiDao
        )
        val song = testSong("2", "Song", "Artist", duration = 180_000L)
        val lyrics = Lyrics(synced = listOf(SyncedLine(1000, "日本語")))

        val enriched = repository.enrichLyricsWithGemini(song, lyrics)

        assertThat(enriched.synced?.first()?.romanization).isEqualTo("Nihongo")
        assertThat(enriched.synced?.first()?.translation).isEqualTo("Japanese language")
        coVerify(exactly = 1) { geminiClient.translateAndRomanize(listOf("日本語"), "test-key", any(), any(), any(), any()) }
        coVerify(exactly = 1) { geminiDao.insertCache(any()) }
    }

    @Test
    fun enrichLyricsWithGemini_whenCached_returnsFromDaoWithoutNetworkCall() = runTest {
        val geminiClient = mockk<GeminiLyricsClient>(relaxed = true)
        val geminiDao = mockk<GeminiLyricsDao>(relaxed = true)
        val cachedJson = """[{"original":"Hello","romanized":"Hello","translated":"Bonjour"}]"""
        val md = java.security.MessageDigest.getInstance("SHA-256")
        val textHash = md.digest("Hello".toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

        coEvery { geminiDao.getCache(any()) } returns GeminiLyricsCacheEntity(
            trackKey = "gemini_mock",
            originalTextHash = textHash,
            structuredJson = cachedJson
        )

        val userPrefs = userPreferencesRepository(
            geminiLyricsEnabled = true,
            geminiApiKey = "test-key"
        )
        val repository = createRepository(
            context = englishContext(),
            userPreferencesRepository = userPrefs,
            geminiLyricsClient = geminiClient,
            geminiLyricsDao = geminiDao
        )
        val song = testSong("3", "Song", "Artist", duration = 180_000L)
        val lyrics = Lyrics(synced = listOf(SyncedLine(1000, "Hello")))

        val enriched = repository.enrichLyricsWithGemini(song, lyrics)

        assertThat(enriched.synced?.first()?.translation).isEqualTo("Bonjour")
        coVerify(exactly = 0) { geminiClient.translateAndRomanize(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun enrichLyricsWithGemini_onNetworkError_returnsOriginalGracefully() = runTest {
        val geminiClient = mockk<GeminiLyricsClient>(relaxed = true)
        val geminiDao = mockk<GeminiLyricsDao>(relaxed = true)
        coEvery { geminiDao.getCache(any()) } returns null
        coEvery { geminiClient.translateAndRomanize(any(), any(), any(), any(), any(), any()) } returns Result.failure(
            java.io.IOException("Network dropped")
        )

        val userPrefs = userPreferencesRepository(
            geminiLyricsEnabled = true,
            geminiApiKey = "test-key"
        )
        val repository = createRepository(
            userPreferencesRepository = userPrefs,
            geminiLyricsClient = geminiClient,
            geminiLyricsDao = geminiDao
        )
        val song = testSong("4", "Song", "Artist", duration = 180_000L)
        val lyrics = Lyrics(synced = listOf(SyncedLine(1000, "Original text")))

        val enriched = repository.enrichLyricsWithGemini(song, lyrics)

        assertThat(enriched).isEqualTo(lyrics)
        coVerify(exactly = 0) { geminiDao.insertCache(any()) }
    }

    @Test
    fun resetLyrics_deletesGeminiCacheForSongPrefix() = runTest {
        val geminiDao = mockk<GeminiLyricsDao>(relaxed = true)
        val lyricsDao = mockk<LyricsDao>(relaxed = true)
        val repository = createRepository(
            lyricsDao = lyricsDao,
            geminiLyricsDao = geminiDao
        )

        repository.resetLyrics(42L)

        coVerify(exactly = 1) { lyricsDao.deleteLyrics(42L) }
        coVerify(exactly = 1) { geminiDao.deleteCacheByPrefix(match { it.startsWith("gemini_") && it.endsWith("%") }) }
    }

    @Test
    fun enrichLyricsWithGemini_includesTargetLanguageAndModelInCacheKey() = runTest {
        val geminiClient = mockk<GeminiLyricsClient>(relaxed = true)
        val geminiDao = mockk<GeminiLyricsDao>(relaxed = true)
        coEvery { geminiDao.getCache(any()) } returns null
        coEvery { geminiClient.translateAndRomanize(any(), any(), any(), any(), any(), any()) } returns Result.success(
            listOf(GeminiLyricItem(original = "Hello", romanized = "Hello", translated = "Bonjour"))
        )
        val userPrefs = userPreferencesRepository(
            geminiLyricsEnabled = true,
            geminiApiKey = "test-key",
            geminiModel = "gemini-2.5-flash"
        )
        val repository = createRepository(
            userPreferencesRepository = userPrefs,
            geminiLyricsClient = geminiClient,
            geminiLyricsDao = geminiDao
        )
        val song = testSong("99", "Title", "Artist", duration = 180_000L)
        val lyrics = Lyrics(synced = listOf(SyncedLine(1000, "Hello")))

        repository.enrichLyricsWithGeminiResult(song, lyrics, targetLanguage = "French")

        val capturedEntity = io.mockk.slot<GeminiLyricsCacheEntity>()
        coVerify(exactly = 1) { geminiDao.insertCache(capture(capturedEntity)) }
        assertThat(capturedEntity.captured.trackKey).startsWith("gemini_")
    }

    @Test
    fun getLyrics_prefersACleanStoredCopyOverOneDamagedIntoReplacementCharacters() = runTest {
        // Builds before 0.3.0-alpha.19 could save Vietnamese lyrics back with U+FFFD in place
        // of letters; a clean copy elsewhere must win over the damaged one.
        val lyricsDao = mockk<LyricsDao>(relaxed = true)
        coEvery { lyricsDao.getLyrics(131L) } returns LyricsEntity(
            songId = 131L,
            content = "[00:01.00]Anh vẫn nhớ thân em",
            isSynced = true,
            source = "manual"
        )
        val repository = LyricsRepositoryImpl(
            context = testContext(),
            lrcLibApiService = mockk<LrcLibApiService>(relaxed = true),
            lyricsDao = lyricsDao,
            okHttpClient = mockk<OkHttpClient>(relaxed = true),
            userPreferencesRepository = userPreferencesRepository(externalLyricsEnabled = false)
        )
        val song = testSong(id = "131", title = "Mùa Thu", artist = "Sài Gòn Echo", duration = 180_000L)
            .copy(lyrics = "[00:01.00]Anh v\uFFFDn nh? th\uFFFDn em")

        val lyrics = repository.getLyrics(song, LyricsSourcePreference.EMBEDDED_FIRST)

        assertThat(lyrics!!.synced!!.single().line).isEqualTo("Anh vẫn nhớ thân em")
    }

    @Test
    fun getLyrics_replacesDamagedStoredLyricsWithACleanLrcFileNextToTheSong() = runTest {
        val musicDir = Files.createTempDirectory("pixelplayer-music").toFile()
        File(musicDir, "Mua Thu.lrc").writeText("[00:01.00]Anh vẫn nhớ thân em")
        val apiService = mockk<LrcLibApiService>(relaxed = true)
        val lyricsDao = mockk<LyricsDao>(relaxed = true)
        coEvery { lyricsDao.getLyrics(132L) } returns null
        val repository = LyricsRepositoryImpl(
            context = testContext(),
            lrcLibApiService = apiService,
            lyricsDao = lyricsDao,
            okHttpClient = mockk<OkHttpClient>(relaxed = true),
            userPreferencesRepository = userPreferencesRepository()
        )
        val song = testSong(
            id = "132",
            title = "Mùa Thu",
            artist = "Sài Gòn Echo",
            path = File(musicDir, "Mua Thu.flac").path,
            duration = 180_000L
        ).copy(lyrics = "[00:01.00]Anh v�n nh? th�n em")

        val lyrics = repository.getLyrics(song, LyricsSourcePreference.API_FIRST)

        assertThat(lyrics!!.synced!!.single().line).isEqualTo("Anh vẫn nhớ thân em")
        coVerify(exactly = 0) { apiService.searchLyrics(any(), any(), any(), any()) }
    }

    @Test
    fun getLyrics_keepsDamagedStoredLyricsWhenNoCleanCopyExists() = runTest {
        // Lyrics the user imported or picked stay visible, and no automatic search replaces them.
        val apiService = mockk<LrcLibApiService>(relaxed = true)
        val lyricsDao = mockk<LyricsDao>(relaxed = true)
        coEvery { lyricsDao.getLyrics(133L) } returns LyricsEntity(
            songId = 133L,
            content = "[00:01.00]Anh v�n nh� em",
            isSynced = true,
            source = "manual"
        )
        val repository = LyricsRepositoryImpl(
            context = testContext(),
            lrcLibApiService = apiService,
            lyricsDao = lyricsDao,
            okHttpClient = mockk<OkHttpClient>(relaxed = true),
            userPreferencesRepository = userPreferencesRepository(externalLyricsEnabled = true)
        )
        val song = testSong(id = "133", title = "Mùa Thu", artist = "Sài Gòn Echo", duration = 180_000L)

        val lyrics = repository.getLyrics(song, LyricsSourcePreference.API_FIRST)

        assertThat(lyrics!!.synced!!.single().line).isEqualTo("Anh v�n nh� em")
        coVerify(exactly = 0) { apiService.searchLyrics(any(), any(), any(), any()) }
        coVerify(exactly = 0) { lyricsDao.insert(any()) }
    }

    @Test
    fun containsReplacementCharacter_findsDamageInBackingVocalsUnderACleanLine() {
        val timedBacking = LyricsUtils.parseLyrics(
            "[00:01.00]<00:01.00>Anh <00:01.40>vẫn <00:01.80>nhớ\n[bg:<00:02.20>(v�n <00:02.60>nh�)]"
        )
        val untimedBacking = LyricsUtils.parseLyrics("[00:01.00]Anh vẫn nhớ\n[bg:(v�n nh�)]")

        assertThat(timedBacking.plain!!.single()).doesNotContain("�")
        assertThat(timedBacking.containsReplacementCharacter()).isTrue()
        assertThat(untimedBacking.containsReplacementCharacter()).isTrue()
    }

    @Test
    fun containsReplacementCharacter_findsDamageInTimedWordsAndTranslations() {
        val damagedWord = Lyrics(
            synced = listOf(
                SyncedLine(
                    time = 1_000,
                    line = "Anh vẫn nhớ",
                    words = listOf(SyncedWord(1_000, "Anh "), SyncedWord(1_400, "v�n"))
                )
            )
        )
        val damagedTranslation = LyricsUtils.parseLyrics("[00:01.00]Anh vẫn nhớ\n[00:01.00]I still rem�mber")

        assertThat(damagedWord.containsReplacementCharacter()).isTrue()
        assertThat(damagedTranslation.containsReplacementCharacter()).isTrue()
    }

    @Test
    fun containsReplacementCharacter_acceptsCleanLyricsWithBackingVocals() {
        val lyrics = LyricsUtils.parseLyrics(
            "[00:01.00]v1:<00:01.00>Anh <00:01.40>vẫn <00:01.80>nhớ\n[bg:<00:02.20>(vẫn <00:02.60>nhớ)]"
        )

        assertThat(lyrics.containsReplacementCharacter()).isFalse()
    }

    @Test
    fun getLyrics_doesNotTakeALrcFileWithDamagedBackingVocalsAsTheCleanCopy() = runTest {
        val musicDir = Files.createTempDirectory("pixelplayer-music").toFile()
        File(musicDir, "Mua Thu.lrc").writeText("[00:01.00]Anh vẫn nhớ thân em\n[bg:(th�n em)]")
        val lyricsDao = mockk<LyricsDao>(relaxed = true)
        coEvery { lyricsDao.getLyrics(134L) } returns null
        val repository = LyricsRepositoryImpl(
            context = testContext(),
            lrcLibApiService = mockk<LrcLibApiService>(relaxed = true),
            lyricsDao = lyricsDao,
            okHttpClient = mockk<OkHttpClient>(relaxed = true),
            userPreferencesRepository = userPreferencesRepository(externalLyricsEnabled = false)
        )
        val song = testSong(
            id = "134",
            title = "Mùa Thu",
            artist = "Sài Gòn Echo",
            path = File(musicDir, "Mua Thu.flac").path,
            duration = 180_000L
        ).copy(lyrics = "[00:01.00]Anh v�n nh� th�n em")

        val lyrics = repository.getLyrics(song, LyricsSourcePreference.LOCAL_FIRST)

        assertThat(lyrics!!.synced!!.single().line).isEqualTo("Anh v�n nh� th�n em")
    }

    @Test
    fun fetchFromRemote_diskCacheKeepsSingersAndBackgroundVocals() = runTest {
        val filesDir = Files.createTempDirectory("pixelplayer-lyrics-test").toFile()
        val apiService = mockk<LrcLibApiService>(relaxed = true)
        val lyricsDao = mockk<LyricsDao>(relaxed = true)
        coEvery { lyricsDao.getLyrics(107L) } returns null
        coEvery { apiService.searchLyrics(any(), any(), any(), any()) } returns arrayOf(
            lrcResponse(name = "Bones", artistName = "Neon Duo", duration = 180.0).copy(
                syncedLyrics = """
                    [00:02.00]v1:<00:02.00>There's <00:02.60>a <00:03.00>whis<00:03.40>per<00:04.00>
                    [bg:<00:04.20>(whis<00:04.60>per)]
                    [00:07.00]v2:<00:07.00>Kee<00:07.40>ping <00:07.90>me
                """.trimIndent()
            )
        )
        val song = testSong(id = "107", title = "Bones", artist = "Neon Duo", duration = 180_000L)
        LyricsRepositoryImpl(
            context = testContext(filesDir),
            lrcLibApiService = apiService,
            lyricsDao = lyricsDao,
            okHttpClient = mockk<OkHttpClient>(relaxed = true),
            userPreferencesRepository = userPreferencesRepository()
        ).fetchFromRemote(song).getOrThrow()

        // A fresh repository has no memory cache, so this reads the JSON written above.
        val cached = LyricsRepositoryImpl(
            context = testContext(filesDir),
            lrcLibApiService = mockk<LrcLibApiService>(relaxed = true),
            lyricsDao = mockk<LyricsDao>(relaxed = true),
            okHttpClient = mockk<OkHttpClient>(relaxed = true),
            userPreferencesRepository = userPreferencesRepository(externalLyricsEnabled = false)
        ).getLyrics(song, LyricsSourcePreference.EMBEDDED_FIRST)

        val lines = cached!!.synced!!
        assertThat(lines.map { it.voice }).containsExactly(1, 2).inOrder()
        assertThat(lines.first().words!!.map { it.word }).containsExactly("There's", "a", "whis", "per").inOrder()
        assertThat(lines.first().words!!.last().endTime).isEqualTo(4_000)
        assertThat(lines.first().background!!.text).isEqualTo("(whisper)")
        assertThat(lines[1].words!!.map { it.startsNewWord }).containsExactly(true, false, true).inOrder()
    }

    @Test
    fun fetchFromRemote_diskCacheKeepsABackingOnlyLinesTranslationApartFromALineSungWithIt() = runTest {
        val filesDir = Files.createTempDirectory("pixelplayer-lyrics-test").toFile()
        val apiService = mockk<LrcLibApiService>(relaxed = true)
        val lyricsDao = mockk<LyricsDao>(relaxed = true)
        coEvery { lyricsDao.getLyrics(108L) } returns null
        coEvery { apiService.searchLyrics(any(), any(), any(), any()) } returns arrayOf(
            lrcResponse(name = "Echoes", artistName = "Neon Duo", duration = 180.0).copy(
                syncedLyrics = """
                    [00:10.00]v2:
                    [bg:<00:10.00>(Ooh <00:10.50>ooh)]
                    [tr:(Uh uh)]
                    [00:10.00]v2:<00:10.00>Sung <00:10.50>line
                    [00:14.00]v2:
                    [bg:<00:14.00>(Aah)]
                    [00:14.00]v2:<00:14.00>Next <00:14.50>line
                """.trimIndent()
            )
        )
        val song = testSong(id = "108", title = "Echoes", artist = "Neon Duo", duration = 180_000L)
        LyricsRepositoryImpl(
            context = testContext(filesDir),
            lrcLibApiService = apiService,
            lyricsDao = lyricsDao,
            okHttpClient = mockk<OkHttpClient>(relaxed = true),
            userPreferencesRepository = userPreferencesRepository()
        ).fetchFromRemote(song).getOrThrow()

        // A fresh repository has no memory cache, so this reads the JSON written above.
        val cached = LyricsRepositoryImpl(
            context = testContext(filesDir),
            lrcLibApiService = mockk<LrcLibApiService>(relaxed = true),
            lyricsDao = mockk<LyricsDao>(relaxed = true),
            okHttpClient = mockk<OkHttpClient>(relaxed = true),
            userPreferencesRepository = userPreferencesRepository(externalLyricsEnabled = false)
        ).getLyrics(song, LyricsSourcePreference.EMBEDDED_FIRST)

        val lines = cached!!.synced!!
        assertThat(lines.map { it.line }).containsExactly("", "Sung line", "", "Next line").inOrder()
        assertThat(lines.map { it.translation }).containsExactly("(Uh uh)", null, null, null).inOrder()
        assertThat(lines.map { it.background?.text }).containsExactly("(Ooh ooh)", null, "(Aah)", null).inOrder()
    }

    private fun testContext(filesDir: File = Files.createTempDirectory("pixelplayer-lyrics-test").toFile()): Context {
        return mockk<Context>(relaxed = true) {
            every { this@mockk.filesDir } returns filesDir
        }
    }

    private fun englishContext(filesDir: File = Files.createTempDirectory("pixelplayer-lyrics-test").toFile()): Context {
        val localeList = mockk<android.os.LocaleList>(relaxed = true) {
            every { isEmpty } returns false
            every { get(0) } returns java.util.Locale.ENGLISH
        }
        val config = mockk<android.content.res.Configuration>(relaxed = true) {
            every { locales } returns localeList
        }
        val res = mockk<android.content.res.Resources>(relaxed = true) {
            every { configuration } returns config
        }
        return mockk<Context>(relaxed = true) {
            every { this@mockk.filesDir } returns filesDir
            every { resources } returns res
        }
    }

    private fun userPreferencesRepository(
        externalLyricsEnabled: Boolean = true,
        geminiLyricsEnabled: Boolean = false,
        geminiApiKey: String? = null,
        geminiModel: String = "gemini-3.5-flash-lite"
    ): UserPreferencesRepository {
        return mockk {
            every { this@mockk.externalLyricsEnabledFlow } returns flowOf(externalLyricsEnabled)
            every { this@mockk.geminiLyricsEnabledFlow } returns flowOf(geminiLyricsEnabled)
            every { this@mockk.geminiApiKeyFlow } returns flowOf(geminiApiKey)
            every { this@mockk.geminiModelFlow } returns flowOf(geminiModel)
            every { this@mockk.enabledOnlineLyricsProvidersFlow } returns
                flowOf(com.lostf1sh.pixelplayeross.data.network.lyrics.ExternalLyricsProvidersClient.DEFAULT_ENABLED_PROVIDER_IDS)
        }
    }

    private fun createRepository(
        context: Context = mockk<Context>(relaxed = true),
        lrcLibApiService: LrcLibApiService = mockk<LrcLibApiService>(relaxed = true),
        lyricsDao: LyricsDao = mockk<LyricsDao>(relaxed = true),
        okHttpClient: OkHttpClient = mockk<OkHttpClient>(relaxed = true),
        userPreferencesRepository: UserPreferencesRepository = userPreferencesRepository(),
        geminiLyricsClient: GeminiLyricsClient = mockk<GeminiLyricsClient>(relaxed = true),
        geminiLyricsDao: GeminiLyricsDao = mockk<GeminiLyricsDao>(relaxed = true)
    ): LyricsRepositoryImpl {
        return LyricsRepositoryImpl(
            context = context,
            lrcLibApiService = lrcLibApiService,
            lyricsDao = lyricsDao,
            okHttpClient = okHttpClient,
            userPreferencesRepository = userPreferencesRepository,
            geminiLyricsClient = geminiLyricsClient,
            geminiLyricsDao = geminiLyricsDao
        )
    }

    private fun testSong(
        id: String,
        title: String,
        artist: String,
        path: String = "",
        duration: Long
    ): Song {
        return Song(
            id = id,
            title = title,
            artist = artist,
            artistId = 5L,
            album = "Album",
            albumId = 8L,
            path = path,
            contentUriString = "",
            albumArtUriString = null,
            duration = duration,
            lyrics = null,
            mimeType = "audio/mpeg",
            bitrate = 320_000,
            sampleRate = 44_100
        )
    }

    private fun lrcResponse(
        name: String,
        artistName: String,
        duration: Double,
        lyricsfile: String? = null,
    ): LrcLibResponse {
        return LrcLibResponse(
            id = name.hashCode(),
            name = name,
            artistName = artistName,
            albumName = "Album",
            duration = duration,
            plainLyrics = null,
            syncedLyrics = "[00:01.00]First line\n[00:05.00]Second line",
            lyricsfile = lyricsfile,
        )
    }

    @Test
    fun getLyrics_reusesManualGeminiTranslationWhenAutoTranslateDisabled() = runTest {
        val geminiClient = mockk<GeminiLyricsClient>(relaxed = true)
        val geminiDao = mockk<GeminiLyricsDao>(relaxed = true)
        val lyricsDao = mockk<LyricsDao>(relaxed = true)
        val filesDir = Files.createTempDirectory("pixelplayer-gemini-manual").toFile()
        val context = testContext(filesDir)

        val userPrefs = userPreferencesRepository(
            externalLyricsEnabled = false,
            geminiLyricsEnabled = false,
            geminiApiKey = "test-key",
            geminiModel = "gemini-helium"
        )

        coEvery { lyricsDao.getLyrics(77L) } returns LyricsEntity(
            songId = 77L,
            content = "[00:01.00]Hello world",
            isSynced = true,
            source = "manual"
        )
        coEvery { geminiDao.getCache(any()) } returns null
        coEvery { geminiClient.translateAndRomanize(any(), "test-key", any(), any(), any(), any()) } returns Result.success(
            listOf(GeminiLyricItem(original = "Hello world", romanized = "Hello world", translated = "Привет мир"))
        )

        val repository = createRepository(
            context = context,
            lyricsDao = lyricsDao,
            userPreferencesRepository = userPrefs,
            geminiLyricsClient = geminiClient,
            geminiLyricsDao = geminiDao
        )
        val song = testSong("77", "Title", "Artist", path = "/music/song.mp3", duration = 180_000L)
        val baseLyrics = Lyrics(synced = listOf(SyncedLine(1000, "Hello world")))

        val expectedLanguage = java.util.Locale.getDefault().displayLanguage.ifBlank { "English" }
        // User manually triggers translation while auto-translate is off
        val translatedResult = repository.enrichLyricsWithGeminiResult(song, baseLyrics, targetLanguage = expectedLanguage)
        assertThat(translatedResult.isSuccess).isTrue()

        // Simulate app restart (new repository instance with empty RAM cache, auto-translate still false)
        val freshRepo = createRepository(
            context = context,
            lyricsDao = lyricsDao,
            userPreferencesRepository = userPrefs,
            geminiLyricsClient = geminiClient,
            geminiLyricsDao = geminiDao
        )
        val loadedAfterRestart = freshRepo.getLyrics(song, LyricsSourcePreference.API_FIRST)

        assertThat(loadedAfterRestart).isNotNull()
        assertThat(loadedAfterRestart!!.synced!!.first().translation).isEqualTo("Привет мир")
        // Should not hit network again when auto-translate is off
        coVerify(exactly = 1) { geminiClient.translateAndRomanize(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun getLyrics_doesNotPoisonMemoryCacheWhenAutoTranslateFails() = runTest {
        val geminiClient = mockk<GeminiLyricsClient>(relaxed = true)
        val geminiDao = mockk<GeminiLyricsDao>(relaxed = true)
        val lyricsDao = mockk<LyricsDao>(relaxed = true)
        val userPrefs = userPreferencesRepository(
            externalLyricsEnabled = false,
            geminiLyricsEnabled = true,
            geminiApiKey = "test-key",
            geminiModel = "gemini-helium"
        )
        coEvery { lyricsDao.getLyrics(88L) } returns LyricsEntity(
            songId = 88L,
            content = "[00:01.00]Hello",
            isSynced = true,
            source = "manual"
        )
        coEvery { geminiDao.getCache(any()) } returns null
        coEvery { geminiClient.translateAndRomanize(any(), any(), any(), any(), any(), any()) } returns Result.success(
            listOf(GeminiLyricItem(original = "Hello", romanized = "Hello", translated = "Привет"))
        )

        val repository = createRepository(
            context = testContext(),
            lyricsDao = lyricsDao,
            userPreferencesRepository = userPrefs,
            geminiLyricsClient = geminiClient,
            geminiLyricsDao = geminiDao
        )
        val song = testSong("88", "Title", "Artist", duration = 180_000L)

        val expectedLanguage = java.util.Locale.getDefault().displayLanguage.ifBlank { "English" }
        // Even with auto-translate enabled, getLyrics must never call Gemini automatically.
        val firstLoad = repository.getLyrics(song, LyricsSourcePreference.API_FIRST)
        assertThat(firstLoad!!.synced!!.first().translation).isNull()
        coVerify(exactly = 0) { geminiClient.translateAndRomanize(any(), any(), any(), any(), any(), any()) }

        // Manual translation populates cache, and a fresh repository reuses it without calling Gemini again.
        val manualResult = repository.enrichLyricsWithGeminiResult(song, firstLoad, targetLanguage = expectedLanguage)
        assertThat(manualResult.isSuccess).isTrue()
        assertThat(manualResult.getOrThrow().synced!!.first().translation).isEqualTo("Привет")

        val freshRepo = createRepository(
            context = testContext(),
            lyricsDao = lyricsDao,
            userPreferencesRepository = userPrefs,
            geminiLyricsClient = geminiClient,
            geminiLyricsDao = geminiDao
        )
        coEvery { geminiDao.getCache(any()) } returns GeminiLyricsCacheEntity(
            trackKey = "cached",
            originalTextHash = java.security.MessageDigest.getInstance("SHA-256")
                .digest("Hello".toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) },
            structuredJson = """[{"original":"Hello","romanized":"Hello","translated":"Привет"}]"""
        )
        val reloaded = freshRepo.getLyrics(song, LyricsSourcePreference.API_FIRST)
        assertThat(reloaded!!.synced!!.first().translation).isEqualTo("Привет")
        coVerify(exactly = 1) { geminiClient.translateAndRomanize(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun getLyrics_keepsJsonCacheForSingleLongWordLines() = runTest {
        val filesDir = Files.createTempDirectory("pixelplayer-singleword").toFile()
        val context = testContext(filesDir)
        val lyricsDao = mockk<LyricsDao>(relaxed = true)
        coEvery { lyricsDao.getLyrics(95L) } returns null
        val lyricsDir = File(filesDir, "lyrics").apply { mkdirs() }
        File(lyricsDir, "95.json").writeText(
            """{"plainLyrics":null,"syncedLyrics":"[00:01.00]Hallelujah\n[00:05.00]Everything"}"""
        )

        val repository = createRepository(
            context = context,
            lyricsDao = lyricsDao,
            userPreferencesRepository = userPreferencesRepository(externalLyricsEnabled = false)
        )
        val song = testSong("95", "Track", "Artist", duration = 180_000L)

        val loaded = repository.getLyrics(song, LyricsSourcePreference.API_FIRST)

        assertThat(loaded).isNotNull()
        assertThat(loaded!!.synced!!.map { it.line }).containsExactly("Hallelujah", "Everything").inOrder()
    }

    @Test
    fun enrichLyricsWithGeminiResult_rejectsUntranslatedItemsWithoutCachingOrFlagging() = runTest {
        val geminiClient = mockk<GeminiLyricsClient>(relaxed = true)
        val geminiDao = mockk<GeminiLyricsDao>(relaxed = true)
        val lyricsDao = mockk<LyricsDao>(relaxed = true)
        val userPrefs = userPreferencesRepository(
            externalLyricsEnabled = false,
            geminiLyricsEnabled = false,
            geminiApiKey = "test-key",
            geminiModel = "gemini-helium"
        )
        coEvery { geminiDao.getCache(any()) } returns null
        coEvery { geminiClient.translateAndRomanize(any(), "test-key", "Russian", any(), any(), any()) } returns Result.success(
            listOf(
                GeminiLyricItem(
                    original = "Put your money where your mouth be",
                    romanized = "Put your money where your mouth be",
                    translated = "Put your money where your mouth be"
                )
            )
        )
        val repository = createRepository(
            context = testContext(),
            lyricsDao = lyricsDao,
            userPreferencesRepository = userPrefs,
            geminiLyricsClient = geminiClient,
            geminiLyricsDao = geminiDao
        )
        val song = testSong("201", "jeans", "2hollis", duration = 150_000L)
        val baseLyrics = Lyrics(synced = listOf(SyncedLine(1000, "Put your money where your mouth be")))

        val result = repository.enrichLyricsWithGeminiResult(song, baseLyrics, targetLanguage = "Russian")

        assertThat(result.isFailure).isTrue()
        coVerify(exactly = 0) { geminiDao.insertCache(any()) }
        coVerify(exactly = 0) { lyricsDao.insert(any()) }
    }

    @Test
    fun enrichLyricsWithGeminiResult_forceRefreshBypassesPoisonedCacheAndKeepsDbClean() = runTest {
        val geminiClient = mockk<GeminiLyricsClient>(relaxed = true)
        val geminiDao = mockk<GeminiLyricsDao>(relaxed = true)
        val lyricsDao = mockk<LyricsDao>(relaxed = true)
        val userPrefs = userPreferencesRepository(
            externalLyricsEnabled = false,
            geminiLyricsEnabled = false,
            geminiApiKey = "test-key",
            geminiModel = "gemini-helium"
        )
        val textHash = java.security.MessageDigest.getInstance("SHA-256")
            .digest("Put your money where your mouth be".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        coEvery { geminiDao.getCache(any()) } returns GeminiLyricsCacheEntity(
            trackKey = "gemini_poisoned",
            originalTextHash = textHash,
            structuredJson = """[{"original":"Put your money where your mouth be","romanized":"Put your money where your mouth be","translated":"Put your money where your mouth be"}]"""
        )
        coEvery { geminiClient.translateAndRomanize(any(), "test-key", "Russian", any(), any(), any()) } returns Result.success(
            listOf(
                GeminiLyricItem(
                    original = "Put your money where your mouth be",
                    romanized = "Put your money where your mouth be",
                    translated = "Отвечай за свои слова"
                )
            )
        )
        val repository = createRepository(
            context = testContext(),
            lyricsDao = lyricsDao,
            userPreferencesRepository = userPrefs,
            geminiLyricsClient = geminiClient,
            geminiLyricsDao = geminiDao
        )
        val song = testSong("202", "jeans", "2hollis", duration = 150_000L)
        val baseLyrics = Lyrics(
            synced = listOf(SyncedLine(1000, "Put your money where your mouth be")),
            plain = listOf("Put your money where your mouth be")
        )

        val result = repository.enrichLyricsWithGeminiResult(
            song = song,
            lyrics = baseLyrics,
            targetLanguage = "Russian",
            forceRefresh = true
        )

        assertThat(result.isSuccess).isTrue()
        val enriched = result.getOrThrow()
        assertThat(enriched.isAiTranslated).isTrue()
        assertThat(enriched.synced!!.single().translation).isEqualTo("Отвечай за свои слова")
        assertThat(enriched.plain!!.single()).isEqualTo("Put your money where your mouth be\nОтвечай за свои слова")
        coVerify(exactly = 1) { geminiClient.translateAndRomanize(any(), "test-key", "Russian", any(), any(), any()) }
        coVerify(exactly = 1) { geminiDao.insertCache(any()) }
        coVerify(exactly = 0) { lyricsDao.insert(any()) }
    }

    @Test
    fun updateLyrics_syncsMusicDaoClearsStaleCachesAndOverridesSongLyrics() = runTest {
        val filesDir = Files.createTempDirectory("pixelplayer-update-lyrics").toFile()
        val lyricsDir = File(filesDir, "lyrics").apply { mkdirs() }
        val staleJson = File(lyricsDir, "301.json").apply {
            writeText("""{"plainLyrics":"Old cached","syncedLyrics":"[00:01.00]Old cached","providerName":"OldProvider"}""")
        }
        val lyricsDao = mockk<LyricsDao>(relaxed = true)
        val geminiDao = mockk<GeminiLyricsDao>(relaxed = true)
        val musicDao = mockk<com.lostf1sh.pixelplayeross.data.database.MusicDao>(relaxed = true)
        coEvery { lyricsDao.getLyrics(301L) } returns LyricsEntity(
            songId = 301L,
            content = "[00:01.00]New picked lyrics",
            isSynced = true,
            source = "manual"
        )
        val repository = LyricsRepositoryImpl(
            context = testContext(filesDir),
            lrcLibApiService = mockk<LrcLibApiService>(relaxed = true),
            lyricsDao = lyricsDao,
            okHttpClient = mockk<OkHttpClient>(relaxed = true),
            userPreferencesRepository = userPreferencesRepository(externalLyricsEnabled = false),
            geminiLyricsClient = mockk<GeminiLyricsClient>(relaxed = true),
            geminiLyricsDao = geminiDao,
            musicDao = musicDao
        )

        repository.updateLyrics(301L, "[00:01.00]New picked lyrics")

        assertThat(staleJson.exists()).isFalse()
        coVerify(exactly = 1) { musicDao.updateLyrics(301L, "[00:01.00]New picked lyrics") }
        coVerify(exactly = 1) { geminiDao.deleteCacheByPrefix(match { it.startsWith("gemini_") && it.endsWith("%") }) }

        // Even when a fresh repository sees a SongEntity snapshot with old lyrics, lyricsDao manual entry wins.
        val freshRepository = LyricsRepositoryImpl(
            context = testContext(filesDir),
            lrcLibApiService = mockk<LrcLibApiService>(relaxed = true),
            lyricsDao = lyricsDao,
            okHttpClient = mockk<OkHttpClient>(relaxed = true),
            userPreferencesRepository = userPreferencesRepository(externalLyricsEnabled = false),
            geminiLyricsClient = mockk<GeminiLyricsClient>(relaxed = true),
            geminiLyricsDao = geminiDao,
            musicDao = musicDao
        )
        val staleSong = testSong("301", "Track", "Artist", duration = 180_000L)
            .copy(lyrics = "[00:01.00]Stale embedded lyrics")
        val loaded = freshRepository.getLyrics(staleSong, LyricsSourcePreference.API_FIRST, forceRefresh = false)
        assertThat(loaded!!.synced!!.single().line).isEqualTo("New picked lyrics")
    }

    @Test
    fun resetLyrics_resetsMusicDaoAlongsideLyricsDaoAndGeminiCache() = runTest {
        val geminiDao = mockk<GeminiLyricsDao>(relaxed = true)
        val lyricsDao = mockk<LyricsDao>(relaxed = true)
        val musicDao = mockk<com.lostf1sh.pixelplayeross.data.database.MusicDao>(relaxed = true)
        val repository = LyricsRepositoryImpl(
            context = testContext(),
            lrcLibApiService = mockk<LrcLibApiService>(relaxed = true),
            lyricsDao = lyricsDao,
            okHttpClient = mockk<OkHttpClient>(relaxed = true),
            userPreferencesRepository = userPreferencesRepository(externalLyricsEnabled = false),
            geminiLyricsClient = mockk<GeminiLyricsClient>(relaxed = true),
            geminiLyricsDao = geminiDao,
            musicDao = musicDao
        )

        repository.resetLyrics(42L)

        coVerify(exactly = 1) { lyricsDao.deleteLyrics(42L) }
        coVerify(exactly = 1) { musicDao.resetLyrics(42L) }
        coVerify(exactly = 1) { geminiDao.deleteCacheByPrefix(match { it.startsWith("gemini_") && it.endsWith("%") }) }
    }

    @Test
    fun resetLyrics_preventsGetLyricsFromReloadingStaleSongLyricsUntilUpdated() = runTest {
        val lyricsDao = mockk<LyricsDao>(relaxed = true)
        val musicDao = mockk<com.lostf1sh.pixelplayeross.data.database.MusicDao>(relaxed = true)
        coEvery { lyricsDao.getLyrics(42L) } returns null
        val repository = LyricsRepositoryImpl(
            context = testContext(),
            lrcLibApiService = mockk<LrcLibApiService>(relaxed = true),
            lyricsDao = lyricsDao,
            okHttpClient = mockk<OkHttpClient>(relaxed = true),
            userPreferencesRepository = userPreferencesRepository(externalLyricsEnabled = false),
            musicDao = musicDao
        )
        val staleSong = testSong("42", "Track", "Artist", duration = 180_000L)
            .copy(lyrics = "[00:01.00]Stale queue lyrics")

        repository.resetLyrics(42L)
        val afterReset = repository.getLyrics(staleSong, LyricsSourcePreference.API_FIRST, forceRefresh = false)
        assertThat(afterReset).isNull()

        coEvery { lyricsDao.getLyrics(42L) } returns LyricsEntity(
            songId = 42L,
            content = "[00:01.00]Fresh lyrics",
            isSynced = true,
            source = "manual"
        )
        repository.updateLyrics(42L, "[00:01.00]Fresh lyrics")
        val afterUpdate = repository.getLyrics(staleSong, LyricsSourcePreference.API_FIRST, forceRefresh = false)
        assertThat(afterUpdate!!.synced!!.single().line).isEqualTo("Fresh lyrics")
    }

    @Test
    fun enrichLyricsWithGeminiResult_translatesBackingOnlyAndInlineBackgroundVocals() = runTest {
        val geminiClient = mockk<GeminiLyricsClient>(relaxed = true)
        val geminiDao = mockk<GeminiLyricsDao>(relaxed = true)
        val lyricsDao = mockk<LyricsDao>(relaxed = true)
        val userPrefs = userPreferencesRepository(
            externalLyricsEnabled = false,
            geminiLyricsEnabled = false,
            geminiApiKey = "test-key",
            geminiModel = "gemini-helium"
        )
        coEvery { geminiDao.getCache(any()) } returns null
        coEvery {
            geminiClient.translateAndRomanize(
                lines = listOf("Main line", "(ooh)", "(yeah)"),
                apiKey = "test-key",
                targetLanguage = "Russian",
                preferredModel = any(),
                trackContext = any(),
                sendAudio = any()
            )
        } returns Result.success(
            listOf(
                GeminiLyricItem(original = "Main line", romanized = null, translated = "Основная строка"),
                GeminiLyricItem(original = "(ooh)", romanized = null, translated = "(уу)"),
                GeminiLyricItem(original = "(yeah)", romanized = null, translated = "(да)")
            )
        )

        val repository = createRepository(
            context = testContext(),
            lyricsDao = lyricsDao,
            userPreferencesRepository = userPrefs,
            geminiLyricsClient = geminiClient,
            geminiLyricsDao = geminiDao
        )
        val song = testSong("501", "Track", "Artist", duration = 180_000L)
        val baseLyrics = Lyrics(
            synced = listOf(
                SyncedLine(
                    time = 1000,
                    line = "Main line",
                    background = com.lostf1sh.pixelplayeross.data.model.BackgroundVocals(text = "(ooh)")
                ),
                SyncedLine(
                    time = 3000,
                    line = "",
                    background = com.lostf1sh.pixelplayeross.data.model.BackgroundVocals(text = "(yeah)")
                )
            )
        )

        val result = repository.enrichLyricsWithGeminiResult(song, baseLyrics, targetLanguage = "Russian")

        assertThat(result.isSuccess).isTrue()
        val enriched = result.getOrThrow()
        assertThat(enriched.synced!![0].translation).isEqualTo("Основная строка")
        assertThat(enriched.synced!![0].background?.translation).isEqualTo("(уу)")
        assertThat(enriched.synced!![1].background?.translation).isEqualTo("(да)")
        assertThat(enriched.synced!![1].translation).isEqualTo("(да)")
    }

    @Test
    fun searchRemote_ordersEqualScoreProvidersDeterministically() = runTest {
        val apiService = mockk<LrcLibApiService>(relaxed = true)
        val externalClient = mockk<com.lostf1sh.pixelplayeross.data.network.lyrics.ExternalLyricsProvidersClient>(relaxed = true)
        val lrclibItem = LrcLibResponse(
            id = 10,
            name = "Song",
            artistName = "Artist",
            albumName = "Album",
            duration = 180.0,
            plainLyrics = null,
            syncedLyrics = "[00:01.00]<00:01.00>One <00:02.00>two",
            providerName = "LRCLIB"
        )
        val paxsenixItem = LrcLibResponse(
            id = 20,
            name = "Song",
            artistName = "Artist",
            albumName = "Album",
            duration = 180.0,
            plainLyrics = null,
            syncedLyrics = "[00:01.00]<00:01.00>One <00:02.00>two",
            providerName = "Apple Music · Paxsenix"
        )
        coEvery { apiService.searchLyrics(any(), any(), any(), any()) } returns arrayOf(lrclibItem)
        coEvery { externalClient.searchForSong(any(), any(), any()) } returns listOf(paxsenixItem)

        val repository = LyricsRepositoryImpl(
            context = testContext(),
            lrcLibApiService = apiService,
            lyricsDao = mockk<LyricsDao>(relaxed = true),
            okHttpClient = mockk<OkHttpClient>(relaxed = true),
            userPreferencesRepository = userPreferencesRepository(externalLyricsEnabled = true),
            externalLyricsClient = externalClient
        )
        val song = testSong("601", "Song", "Artist", duration = 180_000L)

        val results = repository.searchRemote(song).getOrThrow().second

        assertThat(results.map { it.record.providerName }).containsExactly("Apple Music · Paxsenix", "LRCLIB").inOrder()
    }

    @Test
    fun searchRemote_pickerSearchCacheKeepsResultsMonotonicAcrossFlakyProviderRetry() = runTest {
        val apiService = mockk<LrcLibApiService>(relaxed = true)
        val externalClient = mockk<com.lostf1sh.pixelplayeross.data.network.lyrics.ExternalLyricsProvidersClient>(relaxed = true)
        val lrclibItem = LrcLibResponse(
            id = 10,
            name = "Song",
            artistName = "Artist",
            albumName = "Album",
            duration = 180.0,
            plainLyrics = null,
            syncedLyrics = "[00:01.00]<00:01.00>One <00:02.00>two",
            providerName = "LRCLIB"
        )
        val paxsenixItem = LrcLibResponse(
            id = 20,
            name = "Song",
            artistName = "Artist",
            albumName = "Album",
            duration = 180.0,
            plainLyrics = null,
            syncedLyrics = "[00:01.00]<00:01.00>One <00:02.00>two",
            providerName = "Apple Music · Paxsenix"
        )
        coEvery { apiService.searchLyrics(any(), any(), any(), any()) } returns arrayOf(lrclibItem)
        coEvery { externalClient.searchForSong(any(), any(), any()) } returnsMany listOf(
            listOf(paxsenixItem),
            emptyList()
        )

        val repository = LyricsRepositoryImpl(
            context = testContext(),
            lrcLibApiService = apiService,
            lyricsDao = mockk<LyricsDao>(relaxed = true),
            okHttpClient = mockk<OkHttpClient>(relaxed = true),
            userPreferencesRepository = userPreferencesRepository(externalLyricsEnabled = true),
            externalLyricsClient = externalClient
        )
        val song = testSong("602", "Song", "Artist", duration = 180_000L)

        val first = repository.searchRemote(song).getOrThrow().second
        val second = repository.searchRemote(song).getOrThrow().second

        assertThat(first.map { it.record.providerName }).containsExactly("Apple Music · Paxsenix", "LRCLIB").inOrder()
        assertThat(second.map { it.record.providerName }).containsExactly("Apple Music · Paxsenix", "LRCLIB").inOrder()
    }

    @Test
    fun enrichLyricsWithGeminiResult_forwardsTrackContextAndSendAudioPreference() = runTest {
        val geminiClient = mockk<GeminiLyricsClient>(relaxed = true)
        val geminiDao = mockk<GeminiLyricsDao>(relaxed = true)
        val userPrefs = userPreferencesRepository(
            externalLyricsEnabled = false,
            geminiLyricsEnabled = false,
            geminiApiKey = "test-key",
            geminiModel = "gemini-helium"
        )
        every { userPrefs.geminiLyricsSendAudioFlow } returns flowOf(true)
        coEvery { geminiDao.getCache(any()) } returns null
        coEvery {
            geminiClient.translateAndRomanize(
                lines = listOf("Hello"),
                apiKey = "test-key",
                targetLanguage = "Russian",
                preferredModel = any(),
                trackContext = any(),
                sendAudio = true
            )
        } returns Result.success(
            listOf(GeminiLyricItem(original = "Hello", romanized = null, translated = "Привет"))
        )

        val repository = createRepository(
            context = testContext(),
            lyricsDao = mockk<LyricsDao>(relaxed = true),
            userPreferencesRepository = userPrefs,
            geminiLyricsClient = geminiClient,
            geminiLyricsDao = geminiDao
        )
        val song = testSong("603", "Mirage", "Creepy Nuts", path = "/music/mirage.flac", duration = 180_000L)
        val baseLyrics = Lyrics(synced = listOf(SyncedLine(1000, "Hello")))

        val result = repository.enrichLyricsWithGeminiResult(song, baseLyrics, targetLanguage = "Russian")

        assertThat(result.isSuccess).isTrue()
        coVerify(exactly = 1) {
            geminiClient.translateAndRomanize(
                lines = listOf("Hello"),
                apiKey = "test-key",
                targetLanguage = "Russian",
                preferredModel = any(),
                trackContext = match {
                    it.title == "Mirage" && it.artist == "Creepy Nuts" && it.audioFilePath == "/music/mirage.flac"
                },
                sendAudio = true
            )
        }
    }

    @Test
    fun clearGeminiTranslation_removesOnlyTranslationAndClearsGeminiCaches() = runTest {
        val lyricsDao = mockk<LyricsDao>(relaxed = true)
        val geminiDao = mockk<GeminiLyricsDao>(relaxed = true)
        val repository = createRepository(
            context = testContext(),
            lyricsDao = lyricsDao,
            geminiLyricsDao = geminiDao
        )
        val song = testSong("604", "jeans", "2hollis", duration = 181_000L)
        val translated = Lyrics(
            synced = listOf(
                SyncedLine(
                    time = 1000,
                    line = "鏡よ鏡",
                    romanization = "Kagami yo kagami",
                    translation = "Зеркало, зеркало",
                    background = com.lostf1sh.pixelplayeross.data.model.BackgroundVocals(
                        text = "(listen)",
                        translation = "(слушай)"
                    )
                )
            ),
            plain = listOf("鏡よ鏡\nKagami yo kagami\nЗеркало, зеркало\n(слушай)"),
            areFromRemote = true,
            remoteProvider = "LRCLIB",
            isAiTranslated = true
        )

        val stripped = repository.clearGeminiTranslation(song, translated)

        assertThat(stripped.isAiTranslated).isFalse()
        assertThat(stripped.areFromRemote).isTrue()
        assertThat(stripped.remoteProvider).isEqualTo("LRCLIB")
        assertThat(stripped.synced).hasSize(1)
        val line = stripped.synced!!.single()
        assertThat(line.line).isEqualTo("鏡よ鏡")
        assertThat(line.romanization).isEqualTo("Kagami yo kagami")
        assertThat(line.translation).isNull()
        assertThat(line.background?.text).isEqualTo("(listen)")
        assertThat(line.background?.translation).isNull()
        assertThat(stripped.plain).containsExactly("鏡よ鏡\nKagami yo kagami")
        coVerify(atLeast = 1) { geminiDao.deleteCacheByPrefix(any()) }
        coVerify(exactly = 0) { lyricsDao.deleteLyrics(any()) }
    }

    @Test
    fun enrichLyricsWithGeminiResult_forceRefreshStripsStaleLineTranslationsBeforeApplyingNewResult() = runTest {
        val geminiClient = mockk<GeminiLyricsClient>(relaxed = true)
        val geminiDao = mockk<GeminiLyricsDao>(relaxed = true)
        val userPrefs = userPreferencesRepository(
            externalLyricsEnabled = false,
            geminiLyricsEnabled = false,
            geminiApiKey = "test-key",
            geminiModel = "gemini-helium"
        )
        coEvery {
            geminiClient.translateAndRomanize(
                lines = listOf("Hello", "2hollis"),
                apiKey = "test-key",
                targetLanguage = "Russian",
                preferredModel = any(),
                trackContext = any(),
                sendAudio = any(),
                useGoogleSearch = any()
            )
        } returns Result.success(
            listOf(
                GeminiLyricItem(original = "Hello", romanized = null, translated = "Новый перевод"),
                GeminiLyricItem(original = "2hollis", romanized = null, translated = "2hollis")
            )
        )

        val repository = createRepository(
            context = testContext(),
            lyricsDao = mockk<LyricsDao>(relaxed = true),
            userPreferencesRepository = userPrefs,
            geminiLyricsClient = geminiClient,
            geminiLyricsDao = geminiDao
        )
        val song = testSong("605", "jeans", "2hollis", duration = 181_000L)
        val existingTranslated = Lyrics(
            synced = listOf(
                SyncedLine(1000, "Hello", translation = "Старый перевод"),
                SyncedLine(2000, "2hollis", translation = "Старый хвост")
            ),
            isAiTranslated = true
        )

        val result = repository.enrichLyricsWithGeminiResult(
            song = song,
            lyrics = existingTranslated,
            targetLanguage = "Russian",
            forceRefresh = true
        )

        assertThat(result.isSuccess).isTrue()
        val updated = result.getOrThrow()
        assertThat(updated.synced!![0].translation).isEqualTo("Новый перевод")
        assertThat(updated.synced!![1].translation).isNull()
        coVerify(atLeast = 1) { geminiDao.deleteCacheByPrefix(any()) }
    }

    @Test
    fun hasDisplayableTranslation_ignoresSyncedRomanizationOnly() {
        val romanizedOnly = Lyrics(
            synced = listOf(
                SyncedLine(
                    time = 1000,
                    line = "鏡よ鏡",
                    romanization = "Kagami yo kagami",
                    translation = null
                )
            ),
            plain = listOf("鏡よ鏡\nKagami yo kagami"),
            isAiTranslated = false
        )
        assertThat(romanizedOnly.hasDisplayableTranslation()).isFalse()

        val withTranslation = romanizedOnly.copy(
            synced = listOf(romanizedOnly.synced!!.single().copy(translation = "Зеркало, зеркало"))
        )
        assertThat(withTranslation.hasDisplayableTranslation()).isTrue()
    }
}
