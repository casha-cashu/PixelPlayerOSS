package com.lostf1sh.pixelplayeross.data.repository

import com.lostf1sh.pixelplayeross.data.model.Lyrics
import com.lostf1sh.pixelplayeross.data.model.LyricsSourcePreference
import com.lostf1sh.pixelplayeross.data.model.Song

interface LyricsRepository {
    /**
     * Returns already-persisted lyrics without performing any network request.
     */
    suspend fun getStoredLyrics(song: Song): Pair<Lyrics, String>?

    /**
     * Get lyrics for a song with source preference support.
     * 
     * @param song The song to get lyrics for
     * @param sourcePreference The preferred order of sources to try (API, Embedded, Local)
     * @param forceRefresh If true, bypasses in-memory cache
     * @return Lyrics object or null if not found
     */
    suspend fun getLyrics(
        song: Song,
        sourcePreference: LyricsSourcePreference = LyricsSourcePreference.EMBEDDED_FIRST,
        forceRefresh: Boolean = false
    ): Lyrics?

    /**
     * Loads lyrics as fast as possible using only locally cached AI translations without blocking
     * on a network Gemini call. Callers can enrich in the background afterwards.
     */
    suspend fun getLyricsImmediate(
        song: Song,
        sourcePreference: LyricsSourcePreference = LyricsSourcePreference.EMBEDDED_FIRST,
        forceRefresh: Boolean = false
    ): Lyrics? = getLyrics(song, sourcePreference, forceRefresh)
    
    /**
     * Fetch lyrics from remote API and save to database.
     */
    suspend fun fetchFromRemote(song: Song): Result<Pair<Lyrics, String>>
    
    /**
     * Search for lyrics on remote API and return multiple results.
     */
    suspend fun searchRemote(song: Song): Result<Pair<String, List<LyricsSearchResult>>>
  
    /**
     * Search for lyrics on remote API using query title and artist, and return multiple results.
     */
    suspend fun searchRemoteByQuery(title: String, artist: String? = null): Result<Pair<String, List<LyricsSearchResult>>>
    
    /**
     * Update lyrics for a song in the database.
     */
    suspend fun updateLyrics(songId: Long, lyricsContent: String)
    
    /**
     * Reset lyrics for a song (remove from database and cache).
     */
    suspend fun resetLyrics(songId: Long)
    
    /**
     * Reset all lyrics (clear database and cache).
     */
    suspend fun resetAllLyrics()
    
    /**
     * Synchronously returns cached lyrics for a song from in-memory cache, or null if not cached.
     */
    fun getCachedLyrics(song: Song): Lyrics?

    /**
     * Updates in-memory and persistent cache with enriched lyrics.
     */
    fun cacheLyrics(song: Song, lyrics: Lyrics)

    /**
     * Clear in-memory cache only.
     */
    fun clearCache()

    /**
     * Scans local .lrc files for the provided songs and updates the database if found.
     * 
     * @param songs List of songs to scan for
     * @param onProgress Callback for progress updates (current, total)
     * @return Number of songs updated
     */
    suspend fun scanAndAssignLocalLrcFiles(
        songs: List<Song>,
        onProgress: suspend (current: Int, total: Int) -> Unit
    ): Int

    /**
     * Enriches lyrics with Gemini-powered translation and romanization, utilizing local Room cache.
     */
    suspend fun enrichLyricsWithGemini(song: Song, lyrics: Lyrics): Lyrics

    /**
     * Enriches lyrics with Gemini-powered translation and romanization, utilizing local Room cache.
     * Returns a [Result] propagating failures (such as missing API key or network error) for explicit reporting.
     */
    suspend fun enrichLyricsWithGeminiResult(
        song: Song,
        lyrics: Lyrics,
        targetLanguage: String = "English",
        forceRefresh: Boolean = false
    ): Result<Lyrics>

    /**
     * Deletes cached Gemini translations for [song] while keeping original lyrics intact,
     * and returns [currentLyrics] with translations stripped.
     */
    suspend fun clearGeminiTranslation(song: Song, currentLyrics: Lyrics): Lyrics
}
