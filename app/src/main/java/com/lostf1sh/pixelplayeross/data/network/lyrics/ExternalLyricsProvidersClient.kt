package com.lostf1sh.pixelplayeross.data.network.lyrics

import android.content.Context
import android.net.Uri
import com.google.gson.Gson
import com.lostf1sh.pixelplayeross.data.model.Song
import com.lostf1sh.pixelplayeross.di.FastOkHttpClient
import com.lostf1sh.pixelplayeross.utils.TtmlLyricsParser
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs

/**
 * Fetches online synced/word-synced lyrics from multiple community providers
 * (Better Lyrics, Apple Music via Paxsenix, LRCMUX, Binimum, LyricsPlus),
 * adapting all payloads into [LrcLibResponse] for unified ranking and picker display.
 */
@Singleton
class ExternalLyricsProvidersClient @Inject constructor(
    @ApplicationContext private val context: Context,
    @FastOkHttpClient private val okHttpClient: OkHttpClient,
    @Suppress("unused") private val gson: Gson
) {
    companion object {
        private const val TAG = "ExternalLyricsProviders"
        private const val BETTER_LYRICS_URL = "https://lyrics-api.boidu.dev/getLyrics"
        private const val PAXSENIX_URL = "https://lyrics.paxsenix.org/apple-music/lyrics"
        private const val LRCMUX_URL = "https://api.lrcmux.dev/get"
        private const val BINIMUM_URL = "https://lyrics-api.binimum.org/"
        private const val LYRICS_PLUS_URL = "https://lyricsplus.binimum.org/v2/lyrics/get"
        private const val APPLE_WEB_URL = "https://beta.music.apple.com"
        private const val APPLE_SEARCH_URL = "https://amp-api.music.apple.com/v1/catalog/us/search"
        private const val BROWSER_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/141.0.0.0 Safari/537.36"
        private const val APP_USER_AGENT = "PixelPlayerExtended/1.0 (https://github.com/casha-cashu/PixelPlayerExtended)"

        private const val MAX_BODY_BYTES = 2 * 1024 * 1024
        private const val MAX_SCRIPT_BYTES = 8 * 1024 * 1024
        private const val MAX_DURATION_DIFF_SEC = 5.0
        private const val MAX_APPLE_CANDIDATES = 2
        private const val AUTO_PROVIDER_BATCH_TIMEOUT_MS = 1_800L
        private const val PICKER_PROVIDER_BATCH_TIMEOUT_MS = 6_500L
        private const val SYNCED_HEDGE_WAIT_MS = 450L

        const val PROVIDER_ID_LRCLIB = "lrclib"
        const val PROVIDER_ID_BETTER_LYRICS = "better_lyrics"
        const val PROVIDER_ID_LYRICS_PLUS = "lyricsplus"
        const val PROVIDER_ID_BINIMUM = "binimum"
        const val PROVIDER_ID_LRCMUX = "lrcmux"
        const val PROVIDER_ID_PAXSENIX = "paxsenix"

        val DEFAULT_ENABLED_PROVIDER_IDS = setOf(
            PROVIDER_ID_LRCLIB,
            PROVIDER_ID_BETTER_LYRICS,
            PROVIDER_ID_LYRICS_PLUS,
            PROVIDER_ID_BINIMUM,
            PROVIDER_ID_LRCMUX,
            PROVIDER_ID_PAXSENIX
        )

        private val AUDIO_EXT_REGEX = Regex("""\.(mp3|m4a|flac|ogg|oga|opus|wav|aac|alac|wma)$""", RegexOption.IGNORE_CASE)
        private val DECORATION_REGEX = Regex(
            """\s*[(\[][^)\]]*(official|lyric|video|audio|visualizer|remaster|hq|hd)[^)\]]*[)\]]""",
            RegexOption.IGNORE_CASE
        )
        private val PARENTHESES_REGEX = Regex("""\s*[(\[][^)\]]*[)\]]""")
        private val APPLE_SCRIPT_REGEX = Regex("""/assets/index[^/"']+\.js""")
        private val JWT_REGEX = Regex("""eyJ[A-Za-z0-9_=-]+\.[A-Za-z0-9_=-]+\.[A-Za-z0-9_=-]+""")
    }

    private val client: OkHttpClient by lazy {
        okHttpClient.newBuilder()
            .connectTimeout(3_000, TimeUnit.MILLISECONDS)
            .readTimeout(5_000, TimeUnit.MILLISECONDS)
            .callTimeout(6_000, TimeUnit.MILLISECONDS)
            .build()
    }

    private val tokenClient: OkHttpClient by lazy {
        okHttpClient.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(12, TimeUnit.SECONDS)
            .build()
    }

    private val warmupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var cachedAppleToken: String? = null
    @Volatile
    private var appleTokenWarmupStarted: Boolean = false
    private val appleTokenMutex = Mutex()

    fun warmUpAppleToken() {
        if (cachedAppleToken != null || appleTokenWarmupStarted) return
        appleTokenWarmupStarted = true
        warmupScope.launch {
            runCatching { getAppleToken(forceRefresh = false, allowNetworkFetch = true) }
        }
    }

    internal data class CleanQuery(
        val title: String,
        val artist: String,
        val album: String,
        val durationSec: Int
    )

    suspend fun searchForSong(
        song: Song,
        fastAutoMode: Boolean = false,
        enabledProviderIds: Set<String> = DEFAULT_ENABLED_PROVIDER_IDS
    ): List<LrcLibResponse> = withContext(Dispatchers.IO) {
        val query = buildQuery(
            rawTitle = song.title,
            rawArtist = song.displayArtist,
            rawAlbum = song.album,
            durationMs = song.duration
        ) ?: return@withContext emptyList()

        fetchFromAllProviders(query, fastAutoMode = fastAutoMode, enabledProviderIds = enabledProviderIds)
    }

    suspend fun searchByQuery(
        title: String,
        artist: String?,
        enabledProviderIds: Set<String> = DEFAULT_ENABLED_PROVIDER_IDS
    ): List<LrcLibResponse> = withContext(Dispatchers.IO) {
        val query = buildQuery(
            rawTitle = title,
            rawArtist = artist.orEmpty(),
            rawAlbum = "",
            durationMs = 0L
        ) ?: return@withContext emptyList()

        fetchFromAllProviders(query, fastAutoMode = false, enabledProviderIds = enabledProviderIds)
    }

    private suspend fun fetchFromAllProviders(
        query: CleanQuery,
        fastAutoMode: Boolean,
        enabledProviderIds: Set<String>
    ): List<LrcLibResponse> = coroutineScope {
        val allFetchers: List<Triple<String, String, suspend () -> LrcLibResponse?>> = listOf(
            Triple(PROVIDER_ID_BETTER_LYRICS, "Better Lyrics") { fetchBetterLyrics(query) },
            Triple(PROVIDER_ID_LYRICS_PLUS, "LyricsPlus") { fetchLyricsPlus(query) },
            Triple(PROVIDER_ID_BINIMUM, "Binimum") { fetchBinimum(query) },
            Triple(PROVIDER_ID_LRCMUX, "LRCMUX") { fetchLrcmux(query) },
            Triple(PROVIDER_ID_PAXSENIX, "Paxsenix") { fetchPaxsenix(query, allowHeavyTokenFetch = !fastAutoMode) }
        )
        val fetchers = allFetchers
            .filter { (id, _, _) -> id in enabledProviderIds }
            .map { (_, name, block) -> name to block }
        if (fetchers.isEmpty()) return@coroutineScope emptyList()

        val channel = Channel<LrcLibResponse?>(capacity = fetchers.size)
        val jobs = fetchers.map { (name, block) ->
            launch(Dispatchers.IO) {
                channel.trySend(safeFetch(name, block))
            }
        }

        val collected = ArrayList<LrcLibResponse>(fetchers.size)
        val deadline = System.currentTimeMillis() + if (fastAutoMode) AUTO_PROVIDER_BATCH_TIMEOUT_MS else PICKER_PROVIDER_BATCH_TIMEOUT_MS
        var syncedDeadline: Long? = null

        var completed = 0
        while (completed < fetchers.size) {
            val activeDeadline = listOfNotNull(deadline, syncedDeadline).min()
            val remainingMs = activeDeadline - System.currentTimeMillis()
            if (remainingMs <= 0L) break

            val received = withTimeoutOrNull(remainingMs) { channel.receiveCatching() } ?: break
            completed++
            val item = received.getOrNull()
            if (item != null) {
                collected.add(item)
                if (fastAutoMode) {
                    if (item.hasWordSyncedContent) {
                        // Fast path already has a verified word-synced track; wait at most a tiny window
                        // for any sibling already finishing in flight.
                        syncedDeadline = minOf(deadline, System.currentTimeMillis() + 200L)
                    } else if (item.hasSyncedContent && syncedDeadline == null) {
                        syncedDeadline = minOf(deadline, System.currentTimeMillis() + SYNCED_HEDGE_WAIT_MS)
                    }
                }
            }
        }

        jobs.forEach { it.cancel() }
        channel.close()
        collected
    }

    private suspend inline fun safeFetch(provider: String, block: suspend () -> LrcLibResponse?): LrcLibResponse? {
        return try {
            block()
        } catch (cancellation: kotlinx.coroutines.CancellationException) {
            throw cancellation
        } catch (e: Exception) {
            Timber.tag(TAG).d("Provider $provider skipped: ${e.message}")
            null
        }
    }

    internal fun buildQuery(
        rawTitle: String,
        rawArtist: String,
        rawAlbum: String,
        durationMs: Long
    ): CleanQuery? {
        var artist = rawArtist.trim()
        if (artist.equals("<unknown>", ignoreCase = true) || artist.equals("unknown artist", ignoreCase = true)) {
            artist = ""
        }
        var title = rawTitle.trim()
            .replace(AUDIO_EXT_REGEX, "")
            .replace('_', ' ')
            .trim()
        if (artist.isEmpty()) {
            val dash = title.indexOf(" - ")
            if (dash > 0) {
                artist = title.substring(0, dash).trim()
                title = title.substring(dash + 3).trim()
            }
        }
        val stripped = title.replace(DECORATION_REGEX, "").trim()
        title = stripped.ifEmpty { title }
        if (title.isBlank()) return null

        val album = rawAlbum.trim()
            .takeUnless { it.equals("<unknown>", ignoreCase = true) }
            .orEmpty()
        val durationSec = if (durationMs > 0L) (durationMs / 1000L).toInt() else 0
        return CleanQuery(title = title, artist = artist, album = album, durationSec = durationSec)
    }

    // region Providers

    internal fun buildBetterLyricsCandidateUrls(query: CleanQuery): List<String> {
        fun buildUrl(includeDuration: Boolean, includeAlbum: Boolean): String =
            BETTER_LYRICS_URL.toHttpUrl().newBuilder()
                .addQueryParameter("s", query.title)
                .addQueryParameter("a", query.artist)
                .apply {
                    if (includeDuration && query.durationSec > 0) {
                        addQueryParameter("d", query.durationSec.toString())
                    }
                    if (includeAlbum && query.album.isNotBlank()) {
                        addQueryParameter("al", query.album)
                    }
                }
                .build()
                .toString()

        return buildList {
            if (query.durationSec > 0) {
                // Better Lyrics' public cache is keyed on YouTube Music's `s+a+d` query (without `al`).
                add(buildUrl(includeDuration = true, includeAlbum = false))
                if (query.album.isNotBlank()) {
                    add(buildUrl(includeDuration = true, includeAlbum = true))
                }
                add(buildUrl(includeDuration = false, includeAlbum = false))
            } else {
                add(buildUrl(includeDuration = false, includeAlbum = false))
                if (query.album.isNotBlank()) {
                    add(buildUrl(includeDuration = false, includeAlbum = true))
                }
            }
        }.distinct()
    }

    private suspend fun fetchBetterLyrics(query: CleanQuery): LrcLibResponse? {
        if (query.artist.isBlank()) return null
        for (url in buildBetterLyricsCandidateUrls(query)) {
            val body = httpGetText(url, accept = "application/json") ?: continue
            val ttml = runCatching { JSONObject(body).optNonNullString("ttml") }.getOrNull() ?: continue
            val enhancedLrc = TtmlLyricsParser.parseToEnhancedLrc(ttml) ?: continue
            return buildSyncedResponse(
                provider = "Better Lyrics",
                title = query.title,
                artist = query.artist,
                album = query.album,
                durationSec = query.durationSec.toDouble(),
                syncedLrc = enhancedLrc
            )
        }
        return null
    }

    private suspend fun fetchBinimum(query: CleanQuery): LrcLibResponse? {
        if (query.artist.isBlank()) return null
        val url = Uri.parse(BINIMUM_URL).buildUpon()
            .appendQueryParameter("track", query.title)
            .appendQueryParameter("artist", query.artist)
            .apply {
                if (query.album.isNotBlank()) appendQueryParameter("album", query.album)
                if (query.durationSec > 0) appendQueryParameter("duration", query.durationSec.toString())
            }
            .build()
            .toString()

        val body = httpGetText(url, accept = "application/json") ?: return null
        val results = JSONObject(body).optJSONArray("results") ?: return null

        var wordUrl: String? = null
        var lineUrl: String? = null
        var matchedDuration = query.durationSec.toDouble()
        var matchedTitle = query.title
        var matchedArtist = query.artist

        for (i in 0 until results.length()) {
            val item = results.optJSONObject(i) ?: continue
            val lyricsUrl = item.optNonNullString("lyricsUrl")?.takeIf { it.startsWith("https://") } ?: continue
            val trackName = item.optNonNullString("track_name").orEmpty()
            val artistName = item.optNonNullString("artist_name").orEmpty()
            val duration = item.optInt("duration", 0)
            if (!isSameTrack(query, trackName, artistName, duration)) continue

            val timing = item.optNonNullString("timing_type").orEmpty()
            if (wordUrl == null && timing.equals("word", ignoreCase = true)) {
                wordUrl = lyricsUrl
                matchedTitle = trackName.ifBlank { query.title }
                matchedArtist = artistName.ifBlank { query.artist }
                if (duration > 0) matchedDuration = duration.toDouble()
            } else if (lineUrl == null && timing.equals("line", ignoreCase = true)) {
                lineUrl = lyricsUrl
                if (wordUrl == null) {
                    matchedTitle = trackName.ifBlank { query.title }
                    matchedArtist = artistName.ifBlank { query.artist }
                    if (duration > 0) matchedDuration = duration.toDouble()
                }
            }
        }

        val targetUrl = wordUrl ?: lineUrl ?: return null
        val ttml = httpGetText(targetUrl, accept = "application/ttml+xml") ?: return null
        val enhancedLrc = TtmlLyricsParser.parseToEnhancedLrc(ttml) ?: return null
        return buildSyncedResponse(
            provider = "Binimum",
            title = matchedTitle,
            artist = matchedArtist,
            album = query.album,
            durationSec = matchedDuration,
            syncedLrc = enhancedLrc
        )
    }

    internal fun parseLyricsPlusPayload(
        body: String,
        fallbackTitle: String,
        fallbackArtist: String,
        fallbackAlbum: String,
        durationSec: Double
    ): LrcLibResponse? {
        val obj = JSONObject(body)
        val rows = obj.optJSONArray("lyrics") ?: return null
        val type = obj.optNonNullString("type").orEmpty()
        val isWord = type.equals("Word", ignoreCase = true)
        if (!isWord && !type.equals("Line", ignoreCase = true)) return null

        val lrcLines = mutableListOf<String>()
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            val lineTimeMs = row.optLong("time", -1L).coerceAtLeast(0L).toInt()
            val timestamp = "[${formatLrcTimestamp(lineTimeMs)}]"

            if (isWord) {
                val syllables = row.optJSONArray("syllabus")
                val mainBuilder = StringBuilder()
                val bgBuilder = StringBuilder()
                var mainWordCount = 0

                if (syllables != null) {
                    for (j in 0 until syllables.length()) {
                        val syl = syllables.optJSONObject(j) ?: continue
                        if (syl.isNull("text")) continue
                        val text = syl.optString("text", "")
                        if (text.isEmpty()) continue
                        val startMs = syl.optLong("time", lineTimeMs.toLong()).coerceAtLeast(0L).toInt()
                        val duration = syl.optLong("duration", 0L).coerceAtLeast(0L).toInt()
                        val endMs = if (duration > 0) startMs + duration else startMs
                        val isBg = syl.optBoolean("isBackground", false)

                        val nextStartMs = findNextStartMs(syllables, j + 1, isBg)
                        val endTag = if (endMs > startMs && (nextStartMs == null || nextStartMs > endMs)) {
                            "<${formatLrcTimestamp(endMs)}>"
                        } else {
                            ""
                        }
                        val tagged = "<${formatLrcTimestamp(startMs)}>$text$endTag"
                        if (isBg) {
                            bgBuilder.append(tagged)
                        } else {
                            mainBuilder.append(tagged)
                            mainWordCount++
                        }
                    }
                }

                val mainText = mainBuilder.toString().trim()
                val bgText = bgBuilder.toString().trim()
                if (mainText.isNotEmpty() || bgText.isNotEmpty()) {
                    lrcLines.add(timestamp + mainText)
                    if (bgText.isNotEmpty()) {
                        lrcLines.add("[bg:$bgText]")
                    }
                } else {
                    val plainRow = row.optNonNullString("text")?.trim().orEmpty()
                    if (plainRow.isNotEmpty()) lrcLines.add(timestamp + plainRow)
                }
            } else {
                val lineText = row.optNonNullString("text")?.trim().orEmpty()
                if (lineText.isNotEmpty()) {
                    lrcLines.add(timestamp + lineText)
                }
            }
        }

        val lrc = lrcLines.joinToString("\n").takeIf { it.isNotBlank() } ?: return null
        return buildSyncedResponse(
            provider = "LyricsPlus",
            title = fallbackTitle,
            artist = fallbackArtist,
            album = fallbackAlbum,
            durationSec = durationSec,
            syncedLrc = lrc
        )
    }

    private fun findNextStartMs(syllables: JSONArray, fromIndex: Int, matchBackground: Boolean): Int? {
        for (k in fromIndex until syllables.length()) {
            val item = syllables.optJSONObject(k) ?: continue
            if (item.optBoolean("isBackground", false) != matchBackground) continue
            if (item.isNull("text") || item.optString("text", "").isEmpty()) continue
            return item.optLong("time", -1L).takeIf { it >= 0L }?.toInt()
        }
        return null
    }

    private suspend fun fetchLyricsPlus(query: CleanQuery): LrcLibResponse? {
        if (query.artist.isBlank()) return null
        val url = Uri.parse(LYRICS_PLUS_URL).buildUpon()
            .appendQueryParameter("title", query.title)
            .appendQueryParameter("artist", query.artist)
            .apply {
                if (query.durationSec > 0) appendQueryParameter("duration", query.durationSec.toString())
                if (query.album.isNotBlank()) appendQueryParameter("album", query.album)
            }
            .build()
            .toString()

        val body = httpGetText(url, accept = "application/json") ?: return null
        return parseLyricsPlusPayload(
            body = body,
            fallbackTitle = query.title,
            fallbackArtist = query.artist,
            fallbackAlbum = query.album,
            durationSec = query.durationSec.toDouble()
        )
    }

    internal fun parseLrcmuxPayload(
        body: String,
        fallbackTitle: String,
        fallbackArtist: String,
        fallbackAlbum: String,
        fallbackDurationSec: Int
    ): LrcLibResponse? {
        val obj = JSONObject(body)
        val track = obj.optJSONObject("track")
        val meta = obj.optJSONObject("meta")

        val trackDuration = track?.optInt("duration", 0) ?: 0
        if (fallbackDurationSec > 0 && trackDuration > 0 && abs(trackDuration - fallbackDurationSec) > MAX_DURATION_DIFF_SEC) {
            return null
        }

        if (meta?.optBoolean("instrumental", false) == true) {
            return null
        }

        val lines = obj.optJSONArray("lines") ?: return null
        if (lines.length() == 0) return null

        val sourceName = meta?.optJSONObject("source")?.optNonNullString("name")
        val provider = if (sourceName != null) "LRCMUX · $sourceName" else "LRCMUX"
        val resolvedTitle = track?.optNonNullString("title") ?: fallbackTitle
        val resolvedArtist = track?.optNonNullString("artist") ?: fallbackArtist
        val resolvedDuration = if (trackDuration > 0) trackDuration.toDouble() else fallbackDurationSec.toDouble()

        val isSynced = meta == null || !meta.optNonNullString("level").equals("none", ignoreCase = true)
        if (!isSynced) {
            val plain = buildString {
                for (i in 0 until lines.length()) {
                    val line = lines.optJSONObject(i) ?: continue
                    val text = line.optNonNullString("text")?.trim().orEmpty()
                    if (text.isNotEmpty()) {
                        if (isNotEmpty()) append('\n')
                        append(text)
                    }
                }
            }.takeIf { it.isNotBlank() } ?: return null

            return buildPlainResponse(
                provider = provider,
                title = resolvedTitle,
                artist = resolvedArtist,
                album = fallbackAlbum,
                durationSec = resolvedDuration,
                plainText = plain
            )
        }

        val syncedLines = mutableListOf<String>()
        for (i in 0 until lines.length()) {
            val line = lines.optJSONObject(i) ?: continue
            val startMs = line.optLong("start", 0L).coerceAtLeast(0L).toInt()
            val timestamp = "[${formatLrcTimestamp(startMs)}]"
            val words = line.optJSONArray("words")
            if (words == null || words.length() == 0) {
                val text = line.optNonNullString("text")?.trim().orEmpty()
                syncedLines.add(timestamp + text)
            } else {
                val wordBuilder = StringBuilder()
                var prevWordText: String? = null
                for (j in 0 until words.length()) {
                    val word = words.optJSONObject(j) ?: continue
                    if (word.isNull("text")) continue
                    val rawWordText = word.optString("text", "")
                    val trimmed = rawWordText.trim()
                    if (trimmed.isEmpty()) continue
                    val wStart = word.optLong("start", startMs.toLong()).coerceAtLeast(0L).toInt()
                    val wEnd = word.optLong("end", 0L).coerceAtLeast(0L).toInt()
                    val nextWStart = words.optJSONObject(j + 1)?.optLong("start", -1L)?.takeIf { it >= 0L }?.toInt()

                    if (prevWordText != null && shouldInsertSpaceBetweenTokens(prevWordText, trimmed)) {
                        wordBuilder.append(' ')
                    }
                    wordBuilder.append('<').append(formatLrcTimestamp(wStart)).append('>').append(trimmed)
                    if (wEnd > wStart && (nextWStart == null || nextWStart > wEnd)) {
                        wordBuilder.append('<').append(formatLrcTimestamp(wEnd)).append('>')
                    }
                    prevWordText = trimmed
                }
                val content = wordBuilder.toString().ifEmpty { line.optNonNullString("text")?.trim().orEmpty() }
                syncedLines.add(timestamp + content)
            }
        }

        val lrc = syncedLines.joinToString("\n").takeIf { it.isNotBlank() } ?: return null
        return buildSyncedResponse(
            provider = provider,
            title = resolvedTitle,
            artist = resolvedArtist,
            album = fallbackAlbum,
            durationSec = resolvedDuration,
            syncedLrc = lrc
        )
    }

    private suspend fun fetchLrcmux(query: CleanQuery): LrcLibResponse? {
        val url = Uri.parse(LRCMUX_URL).buildUpon()
            .appendQueryParameter("title", query.title)
            .appendQueryParameter("level", "word")
            .appendQueryParameter("format", "json")
            .apply {
                if (query.artist.isNotBlank()) appendQueryParameter("artist", query.artist)
                if (query.album.isNotBlank()) appendQueryParameter("album", query.album)
                if (query.durationSec > 0) appendQueryParameter("duration", query.durationSec.toString())
            }
            .build()
            .toString()

        val body = httpGetText(url, accept = "application/json") ?: return null
        return parseLrcmuxPayload(
            body = body,
            fallbackTitle = query.title,
            fallbackArtist = query.artist,
            fallbackAlbum = query.album,
            fallbackDurationSec = query.durationSec
        )
    }

    private suspend fun fetchPaxsenix(query: CleanQuery, allowHeavyTokenFetch: Boolean = true): LrcLibResponse? {
        if (query.artist.isBlank()) return null
        val searchTerm = "${query.title.replace(PARENTHESES_REGEX, "")} ${query.artist}".trim()
        val songs = searchAppleCatalog(searchTerm, allowHeavyTokenFetch = allowHeavyTokenFetch) ?: return null

        var best: LrcLibResponse? = null
        var tried = 0
        for (i in 0 until songs.length()) {
            if (tried >= MAX_APPLE_CANDIDATES) break
            val song = songs.optJSONObject(i) ?: continue
            val attrs = song.optJSONObject("attributes") ?: continue
            val trackName = attrs.optNonNullString("name").orEmpty()
            val artistName = attrs.optNonNullString("artistName").orEmpty()
            val durationSec = (attrs.optLong("durationInMillis", 0L) / 1000L).toInt()
            if (!isSameTrack(query, trackName, artistName, durationSec)) continue

            tried++
            val appleId = song.optNonNullString("id") ?: continue
            val lyricsUrl = Uri.parse(PAXSENIX_URL).buildUpon()
                .appendQueryParameter("id", appleId)
                .build()
                .toString()
            val body = httpGetText(lyricsUrl, accept = "application/json") ?: continue
            val parsed = parsePaxsenixPayload(
                body = body,
                title = trackName.ifBlank { query.title },
                artist = artistName.ifBlank { query.artist },
                album = attrs.optNonNullString("albumName") ?: query.album,
                durationSec = if (durationSec > 0) durationSec.toDouble() else query.durationSec.toDouble()
            ) ?: continue

            if (best == null || (parsed.hasWordSyncedContent && !best.hasWordSyncedContent) ||
                (parsed.hasSyncedContent && !best.hasSyncedContent)
            ) {
                best = parsed
            }
            if (best.hasWordSyncedContent) break
        }
        return best
    }

    internal fun parsePaxsenixPayload(
        body: String,
        title: String,
        artist: String,
        album: String,
        durationSec: Double
    ): LrcLibResponse? {
        val obj = JSONObject(body)
        val provider = "Apple Music · Paxsenix"

        val ttml = obj.optNonNullString("ttmlContent")
        if (ttml != null) {
            TtmlLyricsParser.parseToEnhancedLrc(ttml)?.let { enhancedLrc ->
                return buildSyncedResponse(provider, title, artist, album, durationSec, enhancedLrc)
            }
        }

        val elrc = obj.optNonNullString("elrc")
        if (elrc != null) {
            return buildSyncedResponse(provider, title, artist, album, durationSec, elrc)
        }

        val content = obj.optJSONArray("content")
        if (obj.optNonNullString("type").equals("Syllable", ignoreCase = true) && content != null) {
            val lrcLines = mutableListOf<String>()
            for (i in 0 until content.length()) {
                val line = content.optJSONObject(i) ?: continue
                val lineTimeMs = line.optLong("timestamp", 0L).coerceAtLeast(0L).toInt()
                val isBgLine = line.optBoolean("background", false)
                val mainFormatted = line.optJSONArray("text")
                    ?.let { formatPaxsenixParts(it, lineTimeMs) }
                    .orEmpty()
                val bgFormatted = line.optJSONArray("backgroundText")
                    ?.let { formatPaxsenixParts(it, lineTimeMs) }
                    .orEmpty()

                if (isBgLine) {
                    if (mainFormatted.isNotEmpty()) {
                        lrcLines.add("[${formatLrcTimestamp(lineTimeMs)}]")
                        lrcLines.add("[bg:$mainFormatted]")
                    }
                    continue
                }

                if (mainFormatted.isNotEmpty() || bgFormatted.isNotEmpty()) {
                    lrcLines.add("[${formatLrcTimestamp(lineTimeMs)}]$mainFormatted")
                    if (bgFormatted.isNotEmpty()) {
                        lrcLines.add("[bg:$bgFormatted]")
                    }
                }
            }
            if (lrcLines.isNotEmpty()) {
                return buildSyncedResponse(provider, title, artist, album, durationSec, lrcLines.joinToString("\n"))
            }
        }

        val lrc = obj.optNonNullString("lrc")
        if (lrc != null) {
            return buildSyncedResponse(provider, title, artist, album, durationSec, lrc)
        }

        val plain = obj.optNonNullString("plain")
        if (plain != null) {
            return buildPlainResponse(provider, title, artist, album, durationSec, plain)
        }
        return null
    }

    private fun formatPaxsenixParts(parts: JSONArray, fallbackLineTimeMs: Int): String {
        val builder = StringBuilder()
        var prevText: String? = null
        var prevIsPart = false

        for (j in 0 until parts.length()) {
            val part = parts.optJSONObject(j) ?: continue
            if (part.isNull("text")) continue
            val wordText = part.optString("text", "")
            if (wordText.isEmpty()) continue
            val startMs = part.optLong("timestamp", fallbackLineTimeMs.toLong()).coerceAtLeast(0L).toInt()
            val endMs = part.optLong("endtime", 0L).coerceAtLeast(0L).toInt()
            val nextPart = parts.optJSONObject(j + 1)
            val nextStartMs = nextPart?.optLong("timestamp", -1L)?.takeIf { it >= 0L }?.toInt()

            if (prevText != null && !prevIsPart && shouldInsertSpaceBetweenTokens(prevText, wordText)) {
                builder.append(' ')
            }
            builder.append('<').append(formatLrcTimestamp(startMs)).append('>').append(wordText)
            if (endMs > startMs && (nextStartMs == null || nextStartMs > endMs)) {
                builder.append('<').append(formatLrcTimestamp(endMs)).append('>')
            }
            prevText = wordText
            prevIsPart = part.optBoolean("part", false)
        }
        return builder.toString().trim()
    }

    // endregion

    // region Apple Music Token & HTTP helpers

    private suspend fun searchAppleCatalog(term: String, allowHeavyTokenFetch: Boolean = true): JSONArray? {
        val url = Uri.parse(APPLE_SEARCH_URL).buildUpon()
            .appendQueryParameter("term", term)
            .appendQueryParameter("types", "songs")
            .appendQueryParameter("limit", "10")
            .appendQueryParameter("l", "en-US")
            .appendQueryParameter("platform", "web")
            .build()
            .toString()

        val token = getAppleToken(forceRefresh = false, allowNetworkFetch = allowHeavyTokenFetch) ?: return null
        val headers = arrayOf(
            "Authorization" to "Bearer $token",
            "Origin" to "https://music.apple.com",
            "Referer" to "https://music.apple.com/"
        )

        var body = httpGetTextOrNullOnUnauthorized(url, accept = "application/json", userAgent = BROWSER_USER_AGENT, extraHeaders = headers)
        if (body == null) {
            if (!allowHeavyTokenFetch) return null
            val refreshed = getAppleToken(forceRefresh = true, allowNetworkFetch = true) ?: return null
            val retryHeaders = arrayOf(
                "Authorization" to "Bearer $refreshed",
                "Origin" to "https://music.apple.com",
                "Referer" to "https://music.apple.com/"
            )
            body = httpGetText(url, accept = "application/json", userAgent = BROWSER_USER_AGENT, extraHeaders = retryHeaders)
        }
        if (body == null) return null
        return JSONObject(body)
            .optJSONObject("results")
            ?.optJSONObject("songs")
            ?.optJSONArray("data")
    }

    private suspend fun getAppleToken(forceRefresh: Boolean, allowNetworkFetch: Boolean = true): String? {
        val existing = cachedAppleToken
        if (!forceRefresh && existing != null) return existing

        return appleTokenMutex.withLock {
            if (forceRefresh && existing != null && existing != cachedAppleToken) {
                return@withLock cachedAppleToken
            }
            val tokenFile = File(context.cacheDir, "lyrics_apple_token")
            if (!forceRefresh) {
                cachedAppleToken?.let { return@withLock it }
                if (tokenFile.exists()) {
                    val saved = runCatching { tokenFile.readText().trim() }.getOrNull()
                    if (!saved.isNullOrEmpty()) {
                        cachedAppleToken = saved
                        return@withLock saved
                    }
                }
            }

            if (!allowNetworkFetch) {
                if (!appleTokenWarmupStarted) {
                    appleTokenWarmupStarted = true
                    warmupScope.launch {
                        runCatching { getAppleToken(forceRefresh = false, allowNetworkFetch = true) }
                    }
                }
                return@withLock null
            }

            val html = httpGetText(
                APPLE_WEB_URL,
                accept = "text/html",
                userAgent = BROWSER_USER_AGENT,
                httpClient = tokenClient
            ) ?: return@withLock null
            val scriptPath = APPLE_SCRIPT_REGEX.find(html)?.value ?: return@withLock null
            val jsCode = httpGetText(
                APPLE_WEB_URL + scriptPath,
                accept = "*/*",
                userAgent = BROWSER_USER_AGENT,
                maxBytes = MAX_SCRIPT_BYTES,
                httpClient = tokenClient
            ) ?: return@withLock null
            val jwt = JWT_REGEX.find(jsCode)?.value ?: return@withLock null
            cachedAppleToken = jwt
            runCatching { tokenFile.writeText(jwt) }
            jwt
        }
    }

    private suspend fun httpGetTextOrNullOnUnauthorized(
        url: String,
        accept: String,
        userAgent: String,
        extraHeaders: Array<Pair<String, String>>
    ): String? = httpGetText(
        url = url,
        accept = accept,
        userAgent = userAgent,
        extraHeaders = extraHeaders
    )

    private suspend fun httpGetText(
        url: String,
        accept: String,
        userAgent: String = APP_USER_AGENT,
        extraHeaders: Array<Pair<String, String>> = emptyArray(),
        maxBytes: Int = MAX_BODY_BYTES,
        httpClient: OkHttpClient = client
    ): String? {
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", userAgent)
            .header("Accept", accept)
        extraHeaders.forEach { (k, v) -> builder.header(k, v) }
        val call = httpClient.newCall(builder.build())
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(e)
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        response.use { res ->
                            if (res.code == 401 || res.code == 403 || res.code == 404 || res.code == 429) {
                                if (continuation.isActive) continuation.resume(null)
                                return
                            }
                            if (!res.isSuccessful) {
                                throw IOException("HTTP ${res.code} for $url")
                            }
                            val text = readBoundedBody(res.body, maxBytes)
                            if (continuation.isActive) continuation.resume(text)
                        }
                    } catch (e: Exception) {
                        if (continuation.isActive) {
                            continuation.resumeWithException(e)
                        }
                    }
                }
            })
        }
    }

    private fun JSONObject.optNonNullString(key: String): String? {
        if (isNull(key)) return null
        val value = optString(key, "")
        if (value.isBlank() || value.equals("null", ignoreCase = true)) return null
        return value
    }

    internal fun shouldInsertSpaceBetweenTokens(prevText: String, nextText: String): Boolean {
        if (prevText.isEmpty() || nextText.isEmpty()) return false
        val prevLast = prevText.last()
        val nextFirst = nextText.first()
        if (prevLast.isWhitespace() || nextFirst.isWhitespace()) return false
        if (isClosingOrTrailingPunctuation(nextFirst)) return false
        if (isOpeningPunctuation(prevLast)) return false
        if (isCjkChar(prevLast) && isCjkChar(nextFirst)) return false
        return true
    }

    private fun isCjkChar(ch: Char): Boolean {
        val block = Character.UnicodeBlock.of(ch)
        return block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS ||
            block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A ||
            block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_B ||
            block == Character.UnicodeBlock.CJK_COMPATIBILITY_IDEOGRAPHS ||
            block == Character.UnicodeBlock.HIRAGANA ||
            block == Character.UnicodeBlock.KATAKANA ||
            block == Character.UnicodeBlock.KATAKANA_PHONETIC_EXTENSIONS ||
            block == Character.UnicodeBlock.HANGUL_SYLLABLES ||
            block == Character.UnicodeBlock.HANGUL_JAMO ||
            block == Character.UnicodeBlock.CJK_SYMBOLS_AND_PUNCTUATION ||
            block == Character.UnicodeBlock.HALFWIDTH_AND_FULLWIDTH_FORMS
    }

    private fun isClosingOrTrailingPunctuation(ch: Char): Boolean =
        ch in ".,!?;:)]}»”’、。！？；：・…〜～—–-%"

    private fun isOpeningPunctuation(ch: Char): Boolean =
        ch in "([{«“‘「『（【《〈"

    private fun readBoundedBody(body: okhttp3.ResponseBody, maxBytes: Int): String? {
        val contentLength = body.contentLength()
        if (contentLength > maxBytes) {
            throw IOException("Lyrics response exceeds limit ($contentLength bytes)")
        }
        val bytes = body.byteStream().use { input ->
            val buffer = ByteArray(8192)
            val out = java.io.ByteArrayOutputStream()
            var read: Int
            while (input.read(buffer).also { read = it } != -1) {
                if (out.size() + read > maxBytes) {
                    throw IOException("Lyrics response exceeds limit ($maxBytes bytes)")
                }
                out.write(buffer, 0, read)
            }
            out.toByteArray()
        }
        return bytes.toString(Charsets.UTF_8).takeIf { it.isNotBlank() }
    }

    // endregion

    // region Formatting & Track Matching

    private fun buildSyncedResponse(
        provider: String,
        title: String,
        artist: String,
        album: String,
        durationSec: Double,
        syncedLrc: String
    ): LrcLibResponse {
        val id = -(((provider + title + artist + syncedLrc.length).hashCode() and 0x7FFFFFFF).coerceAtLeast(1))
        val displayAlbum = if (album.isNotBlank()) "$album · $provider" else provider
        return LrcLibResponse(
            id = id,
            name = title,
            artistName = artist,
            albumName = displayAlbum,
            duration = durationSec,
            plainLyrics = null,
            syncedLyrics = syncedLrc,
            providerName = provider
        )
    }

    private fun buildPlainResponse(
        provider: String,
        title: String,
        artist: String,
        album: String,
        durationSec: Double,
        plainText: String
    ): LrcLibResponse {
        val id = -(((provider + title + artist + plainText.length).hashCode() and 0x7FFFFFFF).coerceAtLeast(1))
        val displayAlbum = if (album.isNotBlank()) "$album · $provider" else provider
        return LrcLibResponse(
            id = id,
            name = title,
            artistName = artist,
            albumName = displayAlbum,
            duration = durationSec,
            plainLyrics = plainText,
            syncedLyrics = null,
            providerName = provider
        )
    }

    private fun isSameTrack(query: CleanQuery, title: String, artist: String, durationSec: Int): Boolean {
        if (title.isBlank() || artist.isBlank() || query.artist.isBlank()) return false
        if (query.durationSec > 0 && durationSec > 0 && abs(query.durationSec - durationSec) > MAX_DURATION_DIFF_SEC) {
            return false
        }
        val wantedTitle = normalizeWordKey(query.title.replace(PARENTHESES_REGEX, ""))
        val actualTitle = normalizeWordKey(title.replace(PARENTHESES_REGEX, ""))
        if (wantedTitle.isEmpty() || actualTitle.isEmpty()) return false
        if (!wantedTitle.contains(actualTitle) && !actualTitle.contains(wantedTitle)) return false

        val wantedArtist = normalizeWordKey(query.artist)
        val actualArtist = normalizeWordKey(artist)
        return wantedArtist.isNotEmpty() && actualArtist.isNotEmpty() &&
            (wantedArtist.contains(actualArtist) || actualArtist.contains(wantedArtist))
    }

    private fun normalizeWordKey(value: String): String {
        val nfd = Normalizer.normalize(value.lowercase(Locale.ROOT), Normalizer.Form.NFD)
            .replace(Regex("""\p{Mn}+"""), "")
        return nfd.replace(Regex("""[^\p{L}\p{N}]+"""), "")
    }

    private fun formatLrcTimestamp(timeMs: Int): String {
        val safe = timeMs.coerceAtLeast(0)
        val totalSeconds = safe / 1000
        val hundredths = (safe % 1000) / 10
        return String.format(Locale.US, "%02d:%02d.%02d", totalSeconds / 60, totalSeconds % 60, hundredths)
    }

    // endregion
}
