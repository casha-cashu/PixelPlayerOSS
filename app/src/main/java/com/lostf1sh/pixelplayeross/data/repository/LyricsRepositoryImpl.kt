package com.lostf1sh.pixelplayeross.data.repository

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.LruCache
import androidx.core.net.toUri
import com.google.gson.Gson
import com.kyant.taglib.TagLib
import com.lostf1sh.pixelplayeross.R
import com.lostf1sh.pixelplayeross.data.database.MusicDao
import com.lostf1sh.pixelplayeross.data.model.Lyrics
import com.lostf1sh.pixelplayeross.data.model.SyncedLine
import com.lostf1sh.pixelplayeross.data.model.LyricsSourcePreference
import com.lostf1sh.pixelplayeross.data.model.Song
import com.lostf1sh.pixelplayeross.data.model.hasRealWordTimings
import com.lostf1sh.pixelplayeross.data.model.matchesTargetLanguageScript
import com.lostf1sh.pixelplayeross.data.model.requiresNonLatinTargetScript
import com.lostf1sh.pixelplayeross.data.model.resolveTargetLanguageCode
import com.lostf1sh.pixelplayeross.data.model.withoutTranslations
import com.lostf1sh.pixelplayeross.data.network.gemini.GeminiTrackContext
import com.lostf1sh.pixelplayeross.data.network.lyrics.ExternalLyricsProvidersClient
import com.lostf1sh.pixelplayeross.data.network.lyrics.LrcLibApiService
import com.lostf1sh.pixelplayeross.data.network.lyrics.LrcLibResponse
import com.lostf1sh.pixelplayeross.data.preferences.UserPreferencesRepository
import com.lostf1sh.pixelplayeross.utils.LyricsImportSecurity
import com.lostf1sh.pixelplayeross.utils.LyricsImportValidationResult
import com.lostf1sh.pixelplayeross.utils.LogUtils
import com.lostf1sh.pixelplayeross.utils.LyricsUtils
import com.lostf1sh.pixelplayeross.utils.MultiLangRomanizer
import com.lostf1sh.pixelplayeross.utils.NetworkRetryUtils
import com.lostf1sh.pixelplayeross.utils.resolveLyricsProviderName
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.first
import retrofit2.HttpException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import androidx.annotation.Keep
import com.google.gson.annotations.SerializedName
import com.lostf1sh.pixelplayeross.data.database.GeminiLyricsCacheEntity
import com.lostf1sh.pixelplayeross.data.database.GeminiLyricsDao
import com.lostf1sh.pixelplayeross.data.model.GeminiLyricItem
import com.lostf1sh.pixelplayeross.data.network.gemini.GeminiLyricsClient
import java.security.MessageDigest
import kotlin.math.abs
import okhttp3.OkHttpClient
import okhttp3.Request
import timber.log.Timber

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

private val EMBEDDED_LYRICS_KEYS = listOf("LYRICS", "SYNCEDLYRICS", "TTML", "UNSYNCEDLYRICS")

private fun Lyrics.isValid(): Boolean = !synced.isNullOrEmpty() || !plain.isNullOrEmpty()

private fun Lyrics.hasAnyTranslationOrRomanization(): Boolean =
    synced?.any { !it.translation.isNullOrBlank() || !it.romanization.isNullOrBlank() } == true ||
        plain?.any { '\n' in it } == true

private const val REPLACEMENT_CHARACTER = '\uFFFD'

/**
 * Whether any text these lyrics show was damaged into U+FFFD: a line, its timed words, its
 * translation or its backing vocals, which [Lyrics.plain] leaves out when the main line is sung.
 */
internal fun Lyrics.containsReplacementCharacter(): Boolean =
    plain.orEmpty().any { REPLACEMENT_CHARACTER in it } ||
        synced.orEmpty().any { it.containsReplacementCharacter() }

private fun SyncedLine.containsReplacementCharacter(): Boolean =
    REPLACEMENT_CHARACTER in line ||
        translation.orEmpty().contains(REPLACEMENT_CHARACTER) ||
        words.orEmpty().any { REPLACEMENT_CHARACTER in it.word } ||
        background?.let { backing ->
            REPLACEMENT_CHARACTER in backing.text ||
                backing.words.orEmpty().any { REPLACEMENT_CHARACTER in it.word }
        } == true

internal fun parseBestEmbeddedLyricsField(propertyMap: Map<String, Array<String>>?): Lyrics? {
    var firstPlainLyrics: Lyrics? = null

    EMBEDDED_LYRICS_KEYS.forEach { key ->
        propertyMap?.get(key).orEmpty().forEach { field ->
            if (field.isBlank()) return@forEach

            val parsedLyrics = LyricsUtils.parseLyrics(field)
            if (!parsedLyrics.isValid()) return@forEach

            val localLyrics = parsedLyrics.copy(areFromRemote = false)
            if (!localLyrics.synced.isNullOrEmpty()) return localLyrics
            if (firstPlainLyrics == null) firstPlainLyrics = localLyrics
        }
    }

    return firstPlainLyrics
}

/**
 * LyricsData for JSON disk cache (matches Rhythm's format)
 */
@Keep
private data class LyricsData(
    @SerializedName("plainLyrics") val plainLyrics: String?,
    @SerializedName("syncedLyrics") val syncedLyrics: String?,
    @SerializedName("wordByWordLyrics") val wordByWordLyrics: String? = null,
    @SerializedName("providerName") val providerName: String? = null
) {
    fun hasLyrics(): Boolean =
        !plainLyrics.isNullOrBlank() ||
            !syncedLyrics.isNullOrBlank() ||
            !wordByWordLyrics.isNullOrBlank()
}

private data class RemoteSearchStrategy(
    val name: String,
    val request: suspend () -> Array<LrcLibResponse>?
)

private data class RemoteSearchBatch(
    val strategyName: String,
    val responses: List<LrcLibResponse>
)

private enum class RemoteLyricsMatchMode {
    AUTOMATIC,
    CANDIDATE
}

private data class RemoteLyricsMatch(
    val response: LrcLibResponse,
    val score: Int
)

@Singleton
class LyricsRepositoryImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    private val lrcLibApiService: LrcLibApiService,
    private val lyricsDao: com.lostf1sh.pixelplayeross.data.database.LyricsDao,
    private val okHttpClient: OkHttpClient,
    private val userPreferencesRepository: UserPreferencesRepository,
    private val geminiLyricsClient: GeminiLyricsClient? = null,
    private val geminiLyricsDao: GeminiLyricsDao? = null,
    private val externalLyricsClient: ExternalLyricsProvidersClient? = null,
    private val musicDao: MusicDao? = null
) : LyricsRepository {


    companion object {
        private const val TAG = "LyricsRepository"
        private const val MAX_PICKER_RESULTS = 25
        
        private const val MAX_LYRICS_CACHE_SIZE = 150
        
        private const val LRCLIB_MIN_DELAY = 100L
        private const val MAX_CALLS_PER_MINUTE = 30
        private const val NETWORK_RETRY_ATTEMPTS = 3
        private const val NETWORK_RETRY_INITIAL_DELAY_MS = 500L
        private const val AUTO_REMOTE_TIMEOUT_MS = 2_000L
        private const val AUTO_SYNCED_HEDGE_MS = 500L
        private const val PICKER_SEARCH_CACHE_TTL_MS = 10 * 60 * 1000L

        private val BRACKETED_QUALIFIER_REGEX = Regex("""[\(\[\{\uFF08\uFF3B\uFF5B\u3010\u300E\u300C\u3014\u3008\u300A]([^)\]\}\uFF09\uFF3D\uFF5D\u3011\u300F\u300D\u3015\u3009\u300B]*)[\)\]\}\uFF09\uFF3D\uFF5D\u3011\u300F\u300D\u3015\u3009\u300B]""")
        private val FEATURE_QUALIFIER_REGEX = Regex("""\b(feat(?:uring)?|ft)\.?\b""", RegexOption.IGNORE_CASE)
        private val TITLE_SEPARATOR_REGEX = Regex("""\s*[-\u2013\u2014:\uFF0D\u00B7\u30FB]\s*""")
        private val CAMEL_CASE_GLUED_REGEX = Regex("""[a-z][A-Z]""")
        private val VERY_LONG_LATIN_RUN_REGEX = Regex("""[A-Za-z]{20,}""")
        private val TIMING_VARIANT_KEYWORDS = setOf(
            "remix",
            "mix",
            "mashup",
            "bootleg",
            "edit",
            "extended",
            "radio",
            "club",
            "vip",
            "dub",
            "live",
            "acoustic",
            "unplugged",
            "sped",
            "slowed",
            "nightcore",
            "instrumental",
            "karaoke",
            "cover",
            "demo",
            "version",
            "rework",
            "flip",
            "refix"
        )
        private val TITLE_DROP_QUALIFIERS = setOf(
            "explicit",
            "clean",
            "mono",
            "stereo",
            "official audio",
            "official video"
        )
        private val UNKNOWN_ARTISTS = setOf(
            "",
            "<unknown>",
            "unknown",
            "unknown artist",
            "various artists",
            "various"
        )
        private val ARTIST_CONNECTOR_TOKENS = setOf(
            "feat",
            "featuring",
            "ft",
            "and",
            "with",
            "x",
            "vs",
            "the"
        )
    }

    private data class CachedPickerSearch(
        val timestampMs: Long,
        val responses: List<LrcLibResponse>
    )

    private val repositoryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val lyricsCache = LruCache<String, Lyrics>(MAX_LYRICS_CACHE_SIZE)
    private val manuallyResetSongIds = ConcurrentHashMap.newKeySet<String>()
    private val pickerSearchCache = ConcurrentHashMap<String, CachedPickerSearch>()

    init {
        runCatching { externalLyricsClient?.warmUpAppleToken() }
    }

    private val lastApiCalls = ConcurrentHashMap<String, Long>()
    private val apiCallCounts = ConcurrentHashMap<String, RateLimitWindow>()

    private val gson = Gson()

    private suspend fun isExternalLyricsEnabled(): Boolean =
        userPreferencesRepository.externalLyricsEnabledFlow.first()

    private suspend fun resolveEnabledOnlineProviders(): Set<String> =
        runCatching { userPreferencesRepository.enabledOnlineLyricsProvidersFlow.first() }
            .getOrNull()
            ?.takeIf { it.isNotEmpty() }
            ?: ExternalLyricsProvidersClient.DEFAULT_ENABLED_PROVIDER_IDS

    /**
     * Executes multiple remote search strategies in parallel and returns the first non-empty result set.
     * This keeps search responsive while preserving the existing "first useful strategy wins" behavior.
     */
    private suspend fun runSearchStrategiesFast(
        strategies: List<RemoteSearchStrategy>,
        maxAttempts: Int = NETWORK_RETRY_ATTEMPTS
    ): List<LrcLibResponse> = coroutineScope {
        if (strategies.isEmpty()) return@coroutineScope emptyList()

        val channel = Channel<RemoteSearchBatch>(capacity = strategies.size)
        val jobs = strategies.map { strategy ->
            launch {
                val responses = runCatching {
                    withNetworkRetry(
                        operationName = "lrclib_strategy:${strategy.name}",
                        maxAttempts = maxAttempts
                    ) {
                        strategy.request()
                    }
                }.getOrElse { error ->
                    Timber.tag(TAG).d(
                        "Strategy ${strategy.name} failed after retries: ${error.message}"
                    )
                    null
                }
                    ?.toList()
                    .orEmpty()
                channel.trySend(
                    RemoteSearchBatch(
                        strategyName = strategy.name,
                        responses = responses
                    )
                )
            }
        }

        repeat(strategies.size) {
            val batch = channel.receive()
            if (batch.responses.isNotEmpty()) {
                Timber.tag(TAG).d("Fast search hit from strategy: ${batch.strategyName} (${batch.responses.size} results)")
                jobs.forEach { it.cancel() }
                channel.close()
                return@coroutineScope batch.responses.distinctBy { it.id }
            }
        }

        channel.close()
        emptyList()
    }

    private fun pickerSearchCacheKey(
        mode: String,
        title: String,
        artist: String?,
        durationMs: Long,
        enabledProviders: Set<String>
    ): String {
        val normTitle = title.trim().lowercase(Locale.ROOT)
        val normArtist = artist.orEmpty().trim().lowercase(Locale.ROOT)
        val durationBucket = if (durationMs > 0L) (durationMs / 5_000L) else 0L
        val providersKey = enabledProviders.sorted().joinToString(",")
        return "$mode|$normTitle|$normArtist|$durationBucket|$providersKey"
    }

    private fun readPickerSearchCache(key: String): List<LrcLibResponse> {
        val entry = pickerSearchCache[key] ?: return emptyList()
        val ageMs = android.os.SystemClock.elapsedRealtime() - entry.timestampMs
        if (ageMs in 0..PICKER_SEARCH_CACHE_TTL_MS) {
            return entry.responses
        }
        pickerSearchCache.remove(key)
        return emptyList()
    }

    private fun writePickerSearchCache(key: String, responses: List<LrcLibResponse>) {
        if (responses.isEmpty()) return
        pickerSearchCache[key] = CachedPickerSearch(
            timestampMs = android.os.SystemClock.elapsedRealtime(),
            responses = responses
        )
    }

    private suspend fun runSearchStrategiesMerged(
        strategies: List<RemoteSearchStrategy>,
        timeoutMs: Long = 6_000L
    ): List<LrcLibResponse> = coroutineScope {
        if (strategies.isEmpty()) return@coroutineScope emptyList()

        val channel = Channel<RemoteSearchBatch>(capacity = strategies.size)
        val jobs = strategies.map { strategy ->
            launch {
                val responses = runCatching {
                    withNetworkRetry(
                        operationName = "lrclib_strategy:${strategy.name}",
                        maxAttempts = 2,
                        initialDelayMs = 250L
                    ) {
                        strategy.request()
                    }
                }.getOrElse { error ->
                    Timber.tag(TAG).d(
                        "Strategy ${strategy.name} failed: ${error.message}"
                    )
                    null
                }
                    ?.toList()
                    .orEmpty()
                channel.trySend(
                    RemoteSearchBatch(
                        strategyName = strategy.name,
                        responses = responses
                    )
                )
            }
        }

        val collected = mutableListOf<LrcLibResponse>()
        val deadline = System.currentTimeMillis() + timeoutMs
        var receivedCount = 0
        while (receivedCount < strategies.size) {
            val remainingMs = deadline - System.currentTimeMillis()
            if (remainingMs <= 0L) break
            val batch = withTimeoutOrNull(remainingMs) { channel.receiveCatching() }?.getOrNull() ?: break
            receivedCount++
            if (batch.responses.isNotEmpty()) {
                collected.addAll(batch.responses)
            }
        }

        jobs.forEach { it.cancel() }
        channel.close()
        collected.distinctBy { it.id }
    }

    private fun providerSortPriority(providerName: String?): Int {
        val resolved = resolveLyricsProviderName(providerName)
        return when {
            resolved == "Apple Music · Paxsenix" -> 0
            resolved == "Better Lyrics" -> 1
            resolved == "LyricsPlus" -> 2
            resolved == "Binimum" -> 3
            resolved.startsWith("LRCMUX") -> 4
            resolved == "LRCLIB" -> 5
            else -> 6
        }
    }

    private suspend fun <T> withNetworkRetry(
        operationName: String,
        maxAttempts: Int = NETWORK_RETRY_ATTEMPTS,
        initialDelayMs: Long = NETWORK_RETRY_INITIAL_DELAY_MS,
        shouldRetry: (Throwable) -> Boolean = { it is IOException || (it is HttpException && (it.code() == 429 || it.code() >= 500)) },
        block: suspend () -> T
    ): T {
        return NetworkRetryUtils.withNetworkRetry(
            operationName = operationName,
            maxAttempts = maxAttempts,
            initialDelayMs = initialDelayMs,
            shouldRetry = shouldRetry,
            onRetry = { attempt, attempts, throwable ->
                Timber.tag(TAG).d(
                    "Retrying $operationName after failure ($attempt/$attempts): ${throwable.message}"
                )
            },
            block = block
        )
    }

    private fun Int.isRetryableHttpStatusCode(): Boolean {
        return this == 429 || this in 500..599
    }

    /**
     * Calculate delay needed before next API call (matching Rhythm)
     */
    private data class RateLimitWindow(
        val windowStartMillis: Long,
        val count: Int
    )

    private fun calculateApiDelay(apiName: String, currentTime: Long): Long {
        val lastCall = lastApiCalls[apiName] ?: 0L
        val minDelay = when (apiName.lowercase()) {
            "lrclib" -> LRCLIB_MIN_DELAY
            else -> 250L
        }

        val timeSinceLastCall = currentTime - lastCall
        if (timeSinceLastCall < minDelay) {
            return minDelay - timeSinceLastCall
        }

        // Check if we're making too many calls in the current fixed 60s window
        val window = apiCallCounts[apiName]
        val callsInLastMinute = if (window != null && (currentTime - window.windowStartMillis) < 60000L) {
            window.count
        } else {
            0
        }
        if (callsInLastMinute >= MAX_CALLS_PER_MINUTE) {
            // Exponential backoff
            return minDelay * 2
        }

        return 0L
    }

    /**
     * Update last API call timestamp (matching Rhythm)
     */
    private fun updateLastApiCall(apiName: String, timestamp: Long) {
        lastApiCalls[apiName] = timestamp

        val currentWindow = apiCallCounts[apiName]
        val updatedWindow = if (currentWindow == null || (timestamp - currentWindow.windowStartMillis) >= 60000L) {
            RateLimitWindow(
                windowStartMillis = timestamp,
                count = 1
            )
        } else {
            currentWindow.copy(count = currentWindow.count + 1)
        }
        apiCallCounts[apiName] = updatedWindow
    }

    /**
     * Main lyrics fetching method with source preference support (matching Rhythm)
     */
    override suspend fun getLyrics(
        song: Song,
        sourcePreference: LyricsSourcePreference,
        forceRefresh: Boolean
    ): Lyrics? = getLyricsInternal(
        song = song,
        sourcePreference = sourcePreference,
        forceRefresh = forceRefresh,
        applyOnlineGemini = true
    )

    override suspend fun getLyricsImmediate(
        song: Song,
        sourcePreference: LyricsSourcePreference,
        forceRefresh: Boolean
    ): Lyrics? = getLyricsInternal(
        song = song,
        sourcePreference = sourcePreference,
        forceRefresh = forceRefresh,
        applyOnlineGemini = false
    )

    private suspend fun getLyricsInternal(
        song: Song,
        sourcePreference: LyricsSourcePreference,
        forceRefresh: Boolean,
        applyOnlineGemini: Boolean
    ): Lyrics? = withContext(Dispatchers.IO) {
        val cacheKey = generateCacheKey(song.id)
        
        Timber.tag(TAG).d("===== FETCH LYRICS START: ${song.displayArtist} - ${song.title} (forceRefresh=$forceRefresh, source=$sourcePreference) =====")

        if (!forceRefresh && song.id in manuallyResetSongIds) {
            Timber.tag(TAG).d("===== SKIPPING LYRICS LOAD FOR MANUALLY RESET SONG: ${song.id} =====")
            return@withContext null
        }

        if (!forceRefresh) {
            lyricsCache.get(cacheKey)?.let { cached ->
                Timber.tag(TAG).d("===== RETURNING IN-MEMORY CACHED LYRICS =====")
                return@withContext cached
            }
            Timber.tag(TAG).d("===== NO IN-MEMORY CACHE HIT, proceeding to fetch =====")
        } else {
            Timber.tag(TAG).d("===== FORCE REFRESH - BYPASSING IN-MEMORY CACHE =====")
        }

        if (!forceRefresh) {
            loadStoredLyrics(song, cacheKey, includeMemoryCache = false)?.let { (storedLyrics, rawLyrics) ->
                // A copy damaged by an old build yields to a clean embedded tag or .lrc file, but
                // is still shown when there is none: it never starts a remote search that could
                // replace lyrics the user picked.
                val lyrics = if (rawLyrics.contains(REPLACEMENT_CHARACTER)) {
                    (findCleanLocalLyrics(song, sourcePreference) ?: storedLyrics).also { clean ->
                        if (clean !== storedLyrics) {
                            persistFetchedLyricsToDiskAndDb(song, clean, source = "local_clean")
                        }
                    }
                } else {
                    storedLyrics
                }
                val (enriched, cacheInMemory) = if (applyOnlineGemini) {
                    applyStoredAndAutoGemini(song, lyrics)
                } else {
                    applyCachedGeminiOnly(song, lyrics, getDefaultTargetLanguage()) to false
                }
                if (cacheInMemory || !applyOnlineGemini) {
                    if (enriched.hasAnyTranslationOrRomanization()) {
                        lyricsCache.put(cacheKey, enriched)
                    } else if (cacheInMemory) {
                        lyricsCache.put(cacheKey, enriched)
                    }
                }
                Timber.tag(TAG).d("===== RETURNING STORED LYRICS WITHOUT REMOTE FETCH =====")
                return@withContext enriched
            }
        }

        val remoteLyricsEnabled = isExternalLyricsEnabled()
        val fetchFromApi: Pair<String, suspend () -> Lyrics?> = "API" to { fetchLyricsFromAPI(song) }
        val fetchFromEmbedded: Pair<String, suspend () -> Lyrics?> = "Embedded" to { loadEmbeddedLyricsFromMetadata(song) }
        val fetchFromLocal: Pair<String, suspend () -> Lyrics?> = "Local" to { findLocalLyricsFile(song) }

        val sourceFetchers = when (sourcePreference) {
            LyricsSourcePreference.API_FIRST -> buildList {
                if (remoteLyricsEnabled) add(fetchFromApi)
                add(fetchFromEmbedded)
                add(fetchFromLocal)
            }
            LyricsSourcePreference.EMBEDDED_FIRST -> buildList {
                add(fetchFromEmbedded)
                if (remoteLyricsEnabled) add(fetchFromApi)
                add(fetchFromLocal)
            }
            LyricsSourcePreference.LOCAL_FIRST -> buildList {
                add(fetchFromLocal)
                add(fetchFromEmbedded)
                if (remoteLyricsEnabled) add(fetchFromApi)
            }
        }

        for ((sourceName, fetcher) in sourceFetchers) {
            try {
                val lyrics = fetcher()
                if (lyrics != null && lyrics.isValid()) {
                    Timber.tag(TAG).d("Found lyrics from $sourceName for: ${song.displayArtist} - ${song.title}")

                    persistFetchedLyricsToDiskAndDb(song, lyrics, sourceName.lowercase(Locale.ROOT))

                    val (enriched, cacheInMemory) = if (applyOnlineGemini) {
                        applyStoredAndAutoGemini(song, lyrics)
                    } else {
                        applyCachedGeminiOnly(song, lyrics, getDefaultTargetLanguage()) to false
                    }
                    if (cacheInMemory || enriched.hasAnyTranslationOrRomanization()) {
                        lyricsCache.put(cacheKey, enriched)
                    }

                    return@withContext enriched
                }
            } catch (e: Exception) {
                Timber.tag(TAG).w("Error fetching from source $sourceName: ${e.message}")
            }
        }

        Timber.tag(TAG).d("No lyrics found from any source for: ${song.displayArtist} - ${song.title}")
        return@withContext null
    }

    override suspend fun getStoredLyrics(song: Song): Pair<Lyrics, String>? = withContext(Dispatchers.IO) {
        val cacheKey = generateCacheKey(song.id)
        loadStoredLyrics(song, cacheKey, includeMemoryCache = true)?.let { stored ->
            val (enriched, cacheInMemory) = applyStoredAndAutoGemini(song, stored.first)
            if (cacheInMemory) {
                lyricsCache.put(cacheKey, enriched)
            }
            enriched to stored.second
        }
    }

    /**
     * Fetches lyrics from LRCLIB API with rate limiting (matching Rhythm)
     */
    private suspend fun fetchLyricsFromAPI(song: Song): Lyrics? = withContext(Dispatchers.IO) {
        val cachedJson = loadLocalLyricsJson(song)
        if (cachedJson != null) {
            Timber.tag(TAG).d("===== LOADED LYRICS FROM JSON DISK CACHE =====")
            return@withContext cachedJson
        }

        val currentTime = System.currentTimeMillis()
        val delayNeeded = calculateApiDelay("lrclib", currentTime)
        if (delayNeeded > 0) {
            Timber.tag(TAG).d("Rate limiting: waiting ${delayNeeded}ms before API call")
            delay(delayNeeded)
        }
        updateLastApiCall("lrclib", System.currentTimeMillis())

        try {
            val enabledProviders = resolveEnabledOnlineProviders()
            val useLrclib = ExternalLyricsProvidersClient.PROVIDER_ID_LRCLIB in enabledProviders
            val cleanArtist = song.displayArtist.trim().replace(BRACKETED_QUALIFIER_REGEX, "").trim()
            val cleanTitle = song.title.trim().replace(BRACKETED_QUALIFIER_REGEX, "").trim()
            val simplifiedArtist = cleanArtist.split(" feat.", " ft.", " featuring", " & ", " , ").first().trim()
            val simplifiedTitle = cleanTitle.split(" feat.", " ft.", " featuring", " (").first().trim()
            val useSimplifiedStrategy =
                simplifiedArtist != cleanArtist || simplifiedTitle != cleanTitle

            val searchStrategies = buildList {
                add(
                    RemoteSearchStrategy("track+artist") {
                        lrcLibApiService.searchLyrics(trackName = cleanTitle, artistName = cleanArtist)
                    }
                )
                add(
                    RemoteSearchStrategy("combined_query") {
                        lrcLibApiService.searchLyrics(query = "$cleanArtist $cleanTitle")
                    }
                )
                if (useSimplifiedStrategy) {
                    add(
                        RemoteSearchStrategy("simplified_track+artist") {
                            lrcLibApiService.searchLyrics(trackName = simplifiedTitle, artistName = simplifiedArtist)
                        }
                    )
                }

                // Romanized search strategy for non-Latin titles
                if (MultiLangRomanizer.isScriptThatNeedsRomanization(cleanTitle)) {
                    val romanTitle = romanizeForMatch(cleanTitle)
                    if (romanTitle != cleanTitle) {
                        add(RemoteSearchStrategy("romanized_track") {
                            lrcLibApiService.searchLyrics(trackName = romanTitle, artistName = cleanArtist)
                        })
                    }
                }

                val smartTitle = cleanTitleSmart(cleanTitle)
                if (smartTitle != cleanTitle && smartTitle.isNotBlank()) {
                    Timber.tag(TAG).d("Adding smart search strategy for: '$smartTitle' (orig: '$cleanTitle')")
                    add(RemoteSearchStrategy("smart_track_only") {
                        lrcLibApiService.searchLyrics(trackName = smartTitle)
                    })
                }
            }

            val results = coroutineScope {
                val batchChannel = Channel<List<LrcLibResponse>>(capacity = 2)
                val lrclibJob = launch {
                    var lrclib = if (useLrclib) {
                        runSearchStrategiesFast(searchStrategies, maxAttempts = 1)
                    } else {
                        emptyList()
                    }
                    if (useLrclib && lrclib.isEmpty()) {
                        val separators = charArrayOf('-', ',', '(', ')', ':', '\uFF0D', '\u00B7', '\u30FB')
                        val index = cleanTitle.indexOfAny(separators)
                        if (index != -1) {
                            val superCleanTitle = cleanTitle.substring(0, index).trim()
                            if (superCleanTitle.isNotEmpty()) {
                                Timber.tag(TAG).d("Strategy 4: Searching with super simplified title: '$superCleanTitle' (no artist)")
                                val fallbackResults = runCatching {
                                    withNetworkRetry(
                                        operationName = "lrclib_super_clean_search",
                                        maxAttempts = 1
                                    ) {
                                        lrcLibApiService.searchLyrics(trackName = superCleanTitle)
                                    }
                                }.getOrNull()
                                if (!fallbackResults.isNullOrEmpty()) {
                                    lrclib = fallbackResults.toList()
                                }
                            }
                        }
                    }
                    batchChannel.trySend(lrclib)
                }
                val externalJob = launch {
                    val external = runCatching {
                        externalLyricsClient?.searchForSong(
                            song = song,
                            fastAutoMode = true,
                            enabledProviderIds = enabledProviders
                        ).orEmpty()
                    }
                        .onFailure { Timber.tag(TAG).d("External lyrics providers failed: ${it.message}") }
                        .getOrDefault(emptyList())
                    batchChannel.trySend(external)
                }

                val collected = mutableListOf<LrcLibResponse>()
                val hardDeadline = System.currentTimeMillis() + AUTO_REMOTE_TIMEOUT_MS
                var hedgeDeadline: Long? = null
                var batchesReceived = 0
                while (batchesReceived < 2) {
                    val activeDeadline = listOfNotNull(hardDeadline, hedgeDeadline).min()
                    val remainingMs = activeDeadline - System.currentTimeMillis()
                    if (remainingMs <= 0L) break
                    val received = withTimeoutOrNull(remainingMs) { batchChannel.receiveCatching() } ?: break
                    batchesReceived++
                    val batch = received.getOrNull().orEmpty()
                    if (batch.isNotEmpty()) {
                        collected.addAll(batch)
                        val provisionalBest = rankRemoteLyricsMatches(
                            song = song,
                            responses = collected,
                            mode = RemoteLyricsMatchMode.AUTOMATIC
                        ).firstOrNull()?.response
                        if (provisionalBest != null) {
                            if (provisionalBest.hasWordSyncedContent) {
                                break
                            }
                            if (hedgeDeadline == null) {
                                hedgeDeadline = minOf(hardDeadline, System.currentTimeMillis() + AUTO_SYNCED_HEDGE_MS)
                            }
                        }
                    }
                }
                lrclibJob.cancel()
                externalJob.cancel()
                batchChannel.close()
                collected.distinctBy {
                    "${it.providerName.orEmpty()}:${it.id}:${it.rawContentFingerprint()}"
                }
            }

            if (results.isEmpty()) {
                Timber.tag(TAG).d("No results from online lyrics providers")
                return@withContext null
            }

            val bestMatch = rankRemoteLyricsMatches(
                song = song,
                responses = results,
                mode = RemoteLyricsMatchMode.AUTOMATIC
            ).firstOrNull()?.response

            if (bestMatch != null) {
                val rawLyrics = bestMatch.preferredLyricsContent()
                if (!rawLyrics.isNullOrBlank()) {
                    val providerName = resolveLyricsProviderName(bestMatch.providerName)
                    val parsedLyrics = LyricsUtils.parseLyrics(rawLyrics).copy(
                        areFromRemote = true,
                        remoteProvider = providerName
                    )
                    if (parsedLyrics.isValid()) {
                        Timber.tag(TAG).d(
                            "Online lyrics found ($providerName) - Word synced: ${bestMatch.hasWordSyncedContent}, " +
                                "Synced: ${bestMatch.hasSyncedContent}, " +
                                "Plain: ${!bestMatch.plainLyrics.isNullOrBlank()}"
                        )
                        
                        try {
                            lyricsDao.insert(
                                com.lostf1sh.pixelplayeross.data.database.LyricsEntity(
                                    songId = song.id.toLong(),
                                    content = rawLyrics,
                                    isSynced = !parsedLyrics.synced.isNullOrEmpty(),
                                    source = "remote"
                                )
                            )
                        } catch (e: NumberFormatException) {
                            Timber.tag(TAG).w("Skipping database save for non-numeric song ID: ${song.id}. Lyrics will be cached in JSON.")
                        }
                        
                        return@withContext parsedLyrics
                    }
                }
            }

            return@withContext null
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "LRCLIB lyrics fetch failed: ${e.message}")
            return@withContext null
        }
    }

    private fun hasLyrics(response: LrcLibResponse): Boolean =
        !response.plainLyrics.isNullOrBlank() || response.hasSyncedContent

    private fun hasSyncedLyrics(response: LrcLibResponse): Boolean =
        response.hasSyncedContent

    private fun rankRemoteLyricsMatches(
        song: Song,
        responses: List<LrcLibResponse>,
        mode: RemoteLyricsMatchMode
    ): List<RemoteLyricsMatch> {
        val songDurationSeconds = song.duration / 1000.0
        if (songDurationSeconds <= 0.0) return emptyList()

        return responses
            .mapNotNull { response ->
                val score = remoteLyricsMatchScore(
                    song = song,
                    response = response,
                    mode = mode,
                    songDurationSeconds = songDurationSeconds
                ) ?: return@mapNotNull null
                RemoteLyricsMatch(response, score)
            }
            .sortedWith(
                compareByDescending<RemoteLyricsMatch> { it.score }
                    .thenByDescending { it.response.hasWordSyncedContent }
                    .thenByDescending { hasSyncedLyrics(it.response) }
                    .thenBy { abs(it.response.duration - songDurationSeconds) }
                    .thenBy { providerSortPriority(it.response.providerName) }
                    .thenBy { it.response.name.lowercase(Locale.ROOT) }
                    .thenBy { it.response.artistName.lowercase(Locale.ROOT) }
                    .thenBy { it.response.id }
            )
    }

    private fun remoteLyricsMatchScore(
        song: Song,
        response: LrcLibResponse,
        mode: RemoteLyricsMatchMode,
        songDurationSeconds: Double
    ): Int? {
        if (!hasLyrics(response) || response.duration <= 0.0) return null
        if (!variantDescriptorsCompatible(song, response)) return null

        val hasSynced = hasSyncedLyrics(response)
        val durationTolerance = remoteDurationToleranceSeconds(songDurationSeconds, hasSynced, mode)
        val durationDiff = abs(response.duration - songDurationSeconds)
        if (durationDiff > durationTolerance) return null

        val titleScore = titleMatchScore(song.title, response.name, mode) ?: return null
        val artistScore = artistMatchScore(song.displayArtist, response.artistName)
        if (!isUnknownArtist(song.displayArtist) && artistScore == null) return null

        val hasWordSynced = response.hasWordSyncedContent
        val durationScore = (durationTolerance - durationDiff).coerceAtLeast(0.0).toInt()
        val syncedScore = when {
            hasWordSynced -> 25
            hasSynced -> 10
            else -> 0
        }
        return titleScore + (artistScore ?: 0) + durationScore + syncedScore
    }

    private fun remoteDurationToleranceSeconds(
        songDurationSeconds: Double,
        hasSyncedLyrics: Boolean,
        mode: RemoteLyricsMatchMode
    ): Double {
        return when (mode) {
            RemoteLyricsMatchMode.AUTOMATIC -> {
                if (hasSyncedLyrics) {
                    (songDurationSeconds * 0.02).coerceIn(5.0, 8.0)
                } else {
                    (songDurationSeconds * 0.04).coerceIn(8.0, 15.0)
                }
            }
            RemoteLyricsMatchMode.CANDIDATE -> 15.0
        }
    }

    private fun titleMatchScore(songTitle: String, responseTitle: String, mode: RemoteLyricsMatchMode): Int? {
        val songRaw = rawBaseTitleForMatching(songTitle)
        val responseRaw = rawBaseTitleForMatching(responseTitle)
        val songBase = normalizeForMatch(songRaw)
        val responseBase = normalizeForMatch(responseRaw)
        if (songBase.isBlank() || responseBase.isBlank()) return null

        if (songBase == responseBase) return 70

        // Attempt Romanized match for non-Latin scripts. Script detection and romanization run on the
        // raw text: normalizeForMatch applies NFD, which splits Hangul syllables into jamo and strips
        // kana voicing marks, so the normalized form no longer romanizes correctly.
        val needsRomanization = MultiLangRomanizer.isScriptThatNeedsRomanization(songRaw) ||
            MultiLangRomanizer.isScriptThatNeedsRomanization(responseRaw)
        if (needsRomanization) {
            val songRoman = romanizedMatchKey(songRaw)
            val responseRoman = romanizedMatchKey(responseRaw)
            if (songRoman == responseRoman && songRoman.isNotBlank()) return 65
        }

        val songTokens = matchTokens(songBase)
        val responseTokens = matchTokens(responseBase)
        if (songTokens.isEmpty() || responseTokens.isEmpty()) return null

        if (songTokens.size == 1 || responseTokens.size == 1) {
            if (songTokens == responseTokens) return 60

            // Fuzzy match for single-token CJK titles, which carry no word separators.
            if (needsRomanization) {
                val s1 = songBase.replace(" ", "")
                val s2 = responseBase.replace(" ", "")
                if (s1.isNotBlank() && s2.isNotBlank() && (s1.contains(s2) || s2.contains(s1))) return 55
            }

            return null
        }

        if (containsWholePhrase(responseBase, songBase) || containsWholePhrase(songBase, responseBase)) {
            return if (mode == RemoteLyricsMatchMode.AUTOMATIC) 58 else 54
        }

        val overlap = songTokens.intersect(responseTokens).size
        val songCoverage = overlap.toDouble() / songTokens.size
        val responseCoverage = overlap.toDouble() / responseTokens.size
        val requiredSongCoverage = if (mode == RemoteLyricsMatchMode.AUTOMATIC) 0.85 else 0.75
        val requiredResponseCoverage = if (mode == RemoteLyricsMatchMode.AUTOMATIC) 0.70 else 0.55

        return if (songCoverage >= requiredSongCoverage && responseCoverage >= requiredResponseCoverage) {
            45
        } else {
            null
        }
    }

    private fun artistMatchScore(songArtist: String, responseArtist: String): Int? {
        if (isUnknownArtist(songArtist)) return 0

        val songBase = normalizeForMatch(songArtist)
        val responseBase = normalizeForMatch(responseArtist)
        if (songBase.isBlank() || responseBase.isBlank()) return null

        if (songBase == responseBase) return 30
        if (containsWholePhrase(responseBase, songBase) || containsWholePhrase(songBase, responseBase)) {
            return 22
        }

        // Attempt Romanized match (on raw text, see titleMatchScore)
        if (MultiLangRomanizer.isScriptThatNeedsRomanization(songArtist) ||
            MultiLangRomanizer.isScriptThatNeedsRomanization(responseArtist)
        ) {
            val songRoman = romanizedMatchKey(songArtist)
            val responseRoman = romanizedMatchKey(responseArtist)
            if (songRoman == responseRoman && songRoman.isNotBlank()) return 28
        }

        val songTokens = artistTokens(songBase)
        val responseTokens = artistTokens(responseBase)
        if (songTokens.isEmpty() || responseTokens.isEmpty()) return null

        val overlap = songTokens.intersect(responseTokens).size
        val smallerArtistCoverage = overlap.toDouble() / minOf(songTokens.size, responseTokens.size)
        return if (smallerArtistCoverage >= 0.5) 12 else null
    }

    private fun variantDescriptorsCompatible(song: Song, response: LrcLibResponse): Boolean {
        val songVariants = timingVariantTokens(song.title) + timingVariantTokensFromFileName(song)
        val responseVariants = timingVariantTokens(response.name)

        if (songVariants.isEmpty()) {
            return responseVariants.isEmpty()
        }

        return responseVariants == songVariants
    }

    private fun baseTitleForMatching(title: String): String =
        normalizeForMatch(rawBaseTitleForMatching(title))

    /** Strips track numbers and droppable qualifiers but keeps the original script and composition. */
    private fun rawBaseTitleForMatching(title: String): String {
        var base = title.replace(Regex("""^\s*\d{1,3}\s*[\._-]\s+"""), "")

        base = BRACKETED_QUALIFIER_REGEX.replace(base) { match ->
            val qualifier = match.groupValues.getOrNull(1).orEmpty()
            if (shouldDropTitleQualifier(qualifier)) " " else " $qualifier "
        }

        var parts = TITLE_SEPARATOR_REGEX.split(base)
        while (parts.size > 1 && shouldDropTitleQualifier(parts.last())) {
            parts = parts.dropLast(1)
        }

        return parts.joinToString(" ")
    }

    private fun romanizedMatchKey(rawValue: String): String =
        normalizeForMatch(romanizeForMatch(rawValue))

    private fun shouldDropTitleQualifier(value: String): Boolean {
        val normalized = normalizeForMatch(value)
        if (normalized.isBlank()) return true
        return FEATURE_QUALIFIER_REGEX.containsMatchIn(value) ||
            timingVariantTokens(value).isNotEmpty() ||
            normalized in TITLE_DROP_QUALIFIERS
    }

    private fun timingVariantTokens(value: String): Set<String> {
        val normalized = normalizeForMatch(value)
        if (normalized.isBlank()) return emptySet()

        val tokens = matchTokens(normalized)
        val variants = tokens
            .filter { it in TIMING_VARIANT_KEYWORDS }
            .toMutableSet()

        if (Regex("""\bmash\s+up\b""").containsMatchIn(normalized)) {
            variants += "mashup"
        }
        if ("versus" in tokens || "vs" in tokens) {
            variants += "mashup"
        }

        return variants
    }

    private fun timingVariantTokensFromFileName(song: Song): Set<String> {
        val fileName = songFileName(song)
        if (fileName.isBlank()) return emptySet()

        val variants = BRACKETED_QUALIFIER_REGEX
            .findAll(fileName)
            .flatMap { match -> timingVariantTokens(match.groupValues.getOrNull(1).orEmpty()) }
            .toMutableSet()

        val titleBase = baseTitleForMatching(song.title)
        if (titleBase.isBlank()) return variants

        TITLE_SEPARATOR_REGEX.split(fileName).forEach { part ->
            val normalizedPart = normalizeForMatch(part)
            if (normalizedPart.startsWith("$titleBase ")) {
                variants += timingVariantTokens(normalizedPart.removePrefix(titleBase).trim())
            }
        }

        return variants
    }

    private fun songFileName(song: Song): String {
        if (song.path.isBlank()) return ""
        return runCatching { File(song.path).nameWithoutExtension }.getOrDefault("")
    }

    private fun artistTokens(normalizedArtist: String): Set<String> =
        matchTokens(normalizedArtist)
            .filterNot { it in ARTIST_CONNECTOR_TOKENS }
            .toSet()

    private fun matchTokens(normalizedValue: String): Set<String> =
        normalizedValue
            .split(' ')
            .filter { it.isNotBlank() }
            .toSet()

    private fun containsWholePhrase(haystack: String, needle: String): Boolean {
        if (needle.isBlank()) return false
        return Regex("""(?:^|\s)${Regex.escape(needle)}(?:\s|$)""").containsMatchIn(haystack)
    }

    private fun normalizeForMatch(value: String): String {
        val withoutDiacritics = Normalizer.normalize(value.lowercase(Locale.ROOT), Normalizer.Form.NFD)
            .replace(Regex("""\p{Mn}+"""), "")

        return withoutDiacritics
            .replace("&", " and ")
            .replace(Regex("""[\u2019'`]"""), "")
            .replace(Regex("""[^\p{L}\p{N}]+"""), " ")
            .trim()
            .replace(Regex("""\s+"""), " ")
    }

    private fun isUnknownArtist(value: String): Boolean =
        normalizeForMatch(value) in UNKNOWN_ARTISTS

    private fun parseTtmlTimeToMs(value: String): Long? {
        val raw = value.trim()
        if (raw.isEmpty()) return null

        if (raw.endsWith("s")) {
            val seconds = raw.removeSuffix("s").toDoubleOrNull() ?: return null
            return (seconds * 1000.0).toLong()
        }

        val parts = raw.split(":")
        val secondsPart = parts.lastOrNull()?.toDoubleOrNull() ?: return null
        return when (parts.size) {
            3 -> {
                val hours = parts[0].toLongOrNull() ?: return null
                val minutes = parts[1].toLongOrNull() ?: return null
                (hours * 3_600_000L) + (minutes * 60_000L) + (secondsPart * 1000.0).toLong()
            }
            2 -> {
                val minutes = parts[0].toLongOrNull() ?: return null
                (minutes * 60_000L) + (secondsPart * 1000.0).toLong()
            }
            1 -> (secondsPart * 1000.0).toLong()
            else -> null
        }
    }

    private fun decodeXmlEntities(value: String): String =
        value
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&#39;", "'")

    /**
     * Find local .lrc file next to the music file (matching Rhythm)
     */
    private suspend fun findLocalLyricsFile(song: Song): Lyrics? = withContext(Dispatchers.IO) {
        try {
            val songFile = File(song.path)
            val directory = songFile.parentFile ?: return@withContext null
            val songNameWithoutExt = songFile.nameWithoutExtension

            if (directory.exists()) {
                for (extension in LyricsImportSecurity.supportedFileExtensions()) {
                    val lyricsFile = File(directory, "$songNameWithoutExt.$extension")
                    if (!lyricsFile.exists() || !lyricsFile.canRead()) continue

                    val validated = readValidatedLocalLyrics(lyricsFile)
                    if (validated != null) {
                        Timber.tag(TAG).d("===== FOUND LOCAL LYRICS FILE: ${lyricsFile.name} =====")
                        return@withContext validated.parsedLyrics
                    }
                }

                val cleanArtist = song.displayArtist.replace(Regex("[^a-zA-Z0-9]"), "_")
                val cleanTitle = song.title.replace(Regex("[^a-zA-Z0-9]"), "_")

                for (extension in LyricsImportSecurity.supportedFileExtensions()) {
                    val alternativeLyricsFile = File(directory, "${cleanArtist}_${cleanTitle}.$extension")
                    if (!alternativeLyricsFile.exists() || !alternativeLyricsFile.canRead()) continue

                    val validated = readValidatedLocalLyrics(alternativeLyricsFile)
                    if (validated != null) {
                        Timber.tag(TAG).d("===== FOUND LOCAL LYRICS FILE (alt pattern): ${alternativeLyricsFile.name} =====")
                        return@withContext validated.parsedLyrics
                    }
                }
            }
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Error searching for local lyrics file")
        }
        return@withContext null
    }

    private fun readValidatedLocalLyrics(file: File): com.lostf1sh.pixelplayeross.utils.ValidatedLyricsImport? {
        return when (val validation = LyricsImportSecurity.validateLocalLyricsFile(file)) {
            is LyricsImportValidationResult.Valid -> validation.value
            is LyricsImportValidationResult.Invalid -> null
        }
    }

    /**
     * Save lyrics to JSON disk cache (matching Rhythm)
     */
    private fun lyricsCacheDir(): File? {
        val baseDir = runCatching { context.filesDir }.getOrNull() ?: return null
        val path = runCatching { baseDir.path }.getOrNull()
        if (path.isNullOrBlank()) return null
        return File(baseDir, "lyrics")
    }

    private fun saveLocalLyricsJson(song: Song, lyrics: Lyrics) {
        try {
            val lyricsDir = lyricsCacheDir() ?: return
            lyricsDir.mkdirs()

            val wordByWordLyrics = lyrics.synced
                ?.takeIf { it.hasWordTimings() }
                ?.let { LyricsUtils.toEnhancedLrc(it) }

            val lyricsData = LyricsData(
                plainLyrics = lyrics.plain?.let(LyricsUtils::plainToString)?.takeIf { it.isNotBlank() },
                syncedLyrics = lyrics.synced?.let { LyricsUtils.toEnhancedLrc(it, includeWordTimings = false) },
                wordByWordLyrics = wordByWordLyrics,
                providerName = lyrics.remoteProvider?.takeIf { it.isNotBlank() }
            )

            val json = gson.toJson(lyricsData)
            val idFile = File(lyricsDir, "${song.id}.json")
            idFile.writeText(json)

            val stableHash = stableSongKeyHash(song)
            if (stableHash != null) {
                File(lyricsDir, "stable_$stableHash.json").writeText(json)
                if (song.id.isNotBlank()) {
                    File(lyricsDir, "idx_${song.id}").writeText(stableHash)
                }
            }
            Timber.tag(TAG).d("Saved lyrics to JSON cache: ${idFile.absolutePath}")
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Error saving lyrics to JSON cache: ${e.message}")
        }
    }

    /**
     * Load lyrics from JSON disk cache (matching Rhythm)
     */
    private suspend fun loadLocalLyricsJson(song: Song): Lyrics? {
        try {
            val data = readLyricsJsonCache(song) ?: return null
            if (data.hasLyrics()) {
                val rawLyrics = data.wordByWordLyrics ?: data.syncedLyrics ?: data.plainLyrics
                val parsed = LyricsUtils.parseLyrics(rawLyrics)
                if (parsed.isValid()) {
                    val cachedProvider = data.providerName?.takeIf { it.isNotBlank() }
                    val hydrated = parsed.copy(
                        areFromRemote = cachedProvider != null,
                        remoteProvider = cachedProvider
                    )
                    val hasWordTimestamps = hydrated.synced?.hasRealWordTimings() == true
                    if (!hasWordTimestamps && data.wordByWordLyrics.isNullOrBlank()) {
                        val persistedContent = song.id.toLongOrNull()
                            ?.let { lyricsDao.getLyrics(it)?.content }
                            ?.takeIf { it.isNotBlank() }
                        if (persistedContent != null) {
                            val recovered = LyricsUtils.parseLyrics(persistedContent).copy(
                                areFromRemote = cachedProvider != null,
                                remoteProvider = cachedProvider
                            )
                            val recoveredHasWords = recovered.synced?.hasRealWordTimings() == true
                            val sameLyricsText =
                                recovered.synced?.map { it.line.trim() } == hydrated.synced?.map { it.line.trim() }
                            if (recovered.isValid() && recoveredHasWords && sameLyricsText) {
                                saveLocalLyricsJson(song, recovered)
                                return recovered
                            }
                        }

                        if (looksLikeFlattenedWordByWordCache(hydrated)) {
                            return null
                        }
                    }
                    return hydrated
                }
            }
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Error reading JSON cache: ${e.message}")
        }
        return null
    }

    private fun List<SyncedLine>.hasWordTimings(): Boolean =
        hasRealWordTimings()

    private fun looksLikeFlattenedWordByWordCache(lyrics: Lyrics): Boolean {
        val synced = lyrics.synced ?: return false
        var suspiciousLines = 0

        for (line in synced) {
            val text = line.line
            if (text.isBlank() || text.any { it.isWhitespace() }) continue

            val hasGluedCamelCase = CAMEL_CASE_GLUED_REGEX.containsMatchIn(text)
            val hasVeryLongLatinRun = VERY_LONG_LATIN_RUN_REGEX.containsMatchIn(text)
            if (hasGluedCamelCase || hasVeryLongLatinRun) {
                suspiciousLines += 1
                if (suspiciousLines >= 2) return true
            }
        }

        return false
    }

    /**
     * Load embedded lyrics from audio file metadata
     */
    private suspend fun loadEmbeddedLyricsFromMetadata(song: Song): Lyrics? = withContext(Dispatchers.IO) {
        if (song.contentUriString.isEmpty()) {
            return@withContext null
        }

        return@withContext try {
            val uri = song.contentUriString.toUri()
            val tempFile = createTempFileFromUri(uri)
            if (tempFile == null) {
                LogUtils.w(this@LyricsRepositoryImpl, "Could not create temp file from URI: ${song.contentUriString}")
                return@withContext null
            }

            try {
                ParcelFileDescriptor.open(tempFile, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                    val metadata = TagLib.getMetadata(fd.detachFd())
                    val propertyMap = metadata?.propertyMap
                    val parsedLyrics = parseBestEmbeddedLyricsField(propertyMap)
                    if (parsedLyrics != null) {
                        Timber.tag(TAG).d("===== FOUND EMBEDDED LYRICS =====")
                    }
                    parsedLyrics
                }
            } finally {
                tempFile.delete()
            }
        } catch (e: Exception) {
            LogUtils.e(this@LyricsRepositoryImpl, e, "Error reading lyrics from file metadata")
            null
        }
    }

    private suspend fun loadStoredLyrics(
        song: Song,
        cacheKey: String,
        includeMemoryCache: Boolean
    ): Pair<Lyrics, String>? = withContext(Dispatchers.IO) {
        // Builds before 0.3.0-alpha.19 "repaired" accented text such as Vietnamese into U+FFFD
        // and could save it back. Such a copy is only used when no clean one is stored.
        var damagedCopy: Pair<Lyrics, String>? = null
        fun storedCopy(rawLyrics: String): Pair<Lyrics, String>? {
            val parsed = parseStoredLyrics(rawLyrics) ?: return null
            if (!rawLyrics.contains(REPLACEMENT_CHARACTER)) return parsed to rawLyrics
            Timber.tag(TAG).w("Stored lyrics contain U+FFFD replacement characters; looking for a clean copy")
            if (damagedCopy == null) damagedCopy = parsed to rawLyrics
            return null
        }

        song.id.toLongOrNull()
            ?.let { lyricsDao.getLyrics(it) }
            ?.takeIf { !it.content.isNullOrBlank() }
            ?.let { entity ->
                val rawLyrics = entity.content.trim()
                val jsonProvider = readLyricsJsonCache(song)?.providerName?.takeIf { it.isNotBlank() }
                val storedProvider = if (entity.source == "remote") {
                    jsonProvider ?: "LRCLIB"
                } else {
                    jsonProvider
                }
                storedCopy(rawLyrics)?.let { (lyrics, raw) ->
                    val withProvider = if (storedProvider != null) {
                        lyrics.copy(areFromRemote = true, remoteProvider = storedProvider)
                    } else {
                        lyrics
                    }
                    return@withContext withProvider to raw
                }
            }

        song.lyrics
            ?.trim()
            ?.takeIf { it.isNotBlank() }
            ?.let { rawLyrics ->
                storedCopy(rawLyrics)?.let { return@withContext it }
            }

        readLyricsJsonCache(song)
            ?.takeIf { it.hasLyrics() }
            ?.let { data ->
                val rawLyrics = data.wordByWordLyrics ?: data.syncedLyrics ?: data.plainLyrics
                if (!rawLyrics.isNullOrBlank()) {
                    storedCopy(rawLyrics)?.let { (lyrics, raw) ->
                        val cachedProvider = data.providerName?.takeIf { it.isNotBlank() }
                        val withProvider = if (cachedProvider != null) {
                            lyrics.copy(areFromRemote = true, remoteProvider = cachedProvider)
                        } else {
                            lyrics
                        }
                        return@withContext withProvider to raw
                    }
                }
            }

        if (includeMemoryCache) {
            lyricsCache.get(cacheKey)?.let { cached ->
                lyricsToRawContent(cached)?.let { rawLyrics ->
                    return@withContext cached to rawLyrics
                }
            }
        }

        damagedCopy
    }

    /**
     * A clean copy of the lyrics from the song's own tag or `.lrc` file, read in the user's
     * source order, to stand in for a stored copy damaged into U+FFFD.
     */
    private suspend fun findCleanLocalLyrics(
        song: Song,
        sourcePreference: LyricsSourcePreference
    ): Lyrics? {
        val localFetchers: List<suspend () -> Lyrics?> =
            if (sourcePreference == LyricsSourcePreference.LOCAL_FIRST) {
                listOf({ findLocalLyricsFile(song) }, { loadEmbeddedLyricsFromMetadata(song) })
            } else {
                listOf({ loadEmbeddedLyricsFromMetadata(song) }, { findLocalLyricsFile(song) })
            }
        for (fetcher in localFetchers) {
            val lyrics = try {
                fetcher()
            } catch (e: Exception) {
                Timber.tag(TAG).w("Error reading local lyrics: ${e.message}")
                null
            }
            if (lyrics != null && lyrics.isValid() && !lyrics.containsReplacementCharacter()) {
                return lyrics
            }
        }
        return null
    }

    private fun parseStoredLyrics(rawLyrics: String): Lyrics? {
        val parsedLyrics = LyricsUtils.parseLyrics(rawLyrics)
        return parsedLyrics
            .takeIf { it.isValid() }
            ?.copy(areFromRemote = false)
    }

    private fun lyricsToRawContent(lyrics: Lyrics): String? {
        val syncedLyrics = lyrics.synced
        if (!syncedLyrics.isNullOrEmpty()) {
            return LyricsUtils.toEnhancedLrc(syncedLyrics, includeWordTimings = syncedLyrics.hasWordTimings())
        }

        return lyrics.plain
            ?.takeIf { it.isNotEmpty() }
            ?.let(LyricsUtils::plainToString)
            ?.takeIf { it.isNotBlank() }
    }

    private fun readLyricsJsonCache(song: Song): LyricsData? {
        val lyricsDir = lyricsCacheDir() ?: return null
        val idFile = File(lyricsDir, "${song.id}.json")
        if (idFile.exists()) {
            val parsed = runCatching { gson.fromJson(idFile.readText(), LyricsData::class.java) }.getOrNull()
            if (parsed != null && parsed.hasLyrics()) return parsed
        }
        val stableHash = stableSongKeyHash(song) ?: return null
        val stableFile = File(lyricsDir, "stable_$stableHash.json")
        if (!stableFile.exists()) return null
        val parsed = runCatching { gson.fromJson(stableFile.readText(), LyricsData::class.java) }.getOrNull()
        if (parsed != null && parsed.hasLyrics() && song.id.isNotBlank()) {
            runCatching {
                idFile.parentFile?.mkdirs()
                idFile.writeText(gson.toJson(parsed))
                File(lyricsDir, "idx_${song.id}").writeText(stableHash)
            }
        }
        return parsed
    }

    private fun persistFetchedLyricsToDiskAndDb(song: Song, lyrics: Lyrics, source: String) {
        if (!lyrics.isValid() || lyrics.containsReplacementCharacter()) return
        saveLocalLyricsJson(song, lyrics)
        if (source == "api") return
        val songIdLong = song.id.toLongOrNull() ?: return
        val rawContent = lyricsToRawContent(lyrics) ?: return
        repositoryScope.launch {
            try {
                val existing = lyricsDao.getLyrics(songIdLong)
                if (existing == null || existing.source != "manual") {
                    lyricsDao.insert(
                        com.lostf1sh.pixelplayeross.data.database.LyricsEntity(
                            songId = songIdLong,
                            content = rawContent,
                            isSynced = !lyrics.synced.isNullOrEmpty(),
                            source = source
                        )
                    )
                }
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Error saving fetched lyrics to DB for songId=${song.id}")
            }
        }
    }

    override suspend fun fetchFromRemote(song: Song): Result<Pair<Lyrics, String>> = withContext(Dispatchers.IO) {
        try {
            LogUtils.d(this@LyricsRepositoryImpl, "Fetching lyrics from remote for: ${song.title}")

            val cacheKey = generateCacheKey(song.id)
            loadStoredLyrics(song, cacheKey, includeMemoryCache = true)?.let { stored ->
                lyricsCache.put(cacheKey, stored.first)
                LogUtils.d(
                    this@LyricsRepositoryImpl,
                    "Skipping remote lyrics fetch because stored lyrics already exist for: ${song.title}"
                )
                return@withContext Result.success(stored)
            }

            if (!isExternalLyricsEnabled()) {
                return@withContext Result.failure(LyricsException(context.getString(R.string.lyrics_remote_disabled)))
            }

            val searchResult = searchRemote(song)
            if (searchResult.isSuccess) {
                val (_, results) = searchResult.getOrThrow()
                if (results.isNotEmpty()) {
                    val best = results.first()
                    val rawLyricsToSave = best.rawLyrics

                    try {
                        val songIdLong = song.id.toLong()
                        manuallyResetSongIds.remove(song.id)
                        lyricsDao.insert(
                             com.lostf1sh.pixelplayeross.data.database.LyricsEntity(
                                 songId = songIdLong,
                                 content = rawLyricsToSave,
                                 isSynced = !best.lyrics.synced.isNullOrEmpty(),
                                 source = "remote"
                             )
                        )
                        runCatching { musicDao?.updateLyrics(songIdLong, rawLyricsToSave) }
                    } catch (e: NumberFormatException) {
                        Timber.tag(TAG).w("Skipping DB update for non-numeric ID: ${song.id}")
                    }

                    saveLocalLyricsJson(song, best.lyrics)
                    val (enriched, cacheInMemory) = applyStoredAndAutoGemini(song, best.lyrics)
                    if (cacheInMemory) {
                        lyricsCache.put(cacheKey, enriched)
                    }
                    LogUtils.d(this@LyricsRepositoryImpl, "Fetched and cached remote lyrics for: ${song.title}")

                    return@withContext Result.success(Pair(enriched, rawLyricsToSave))
                }
            }

            val response = withNetworkRetry(operationName = "lrclib_get_lyrics") {
                lrcLibApiService.getLyrics(
                    trackName = song.title,
                    artistName = song.displayArtist,
                    albumName = song.album,
                    duration = (song.duration / 1000).toInt()
                )
            }

            val exactMatch = response
                ?.let { rankRemoteLyricsMatches(song, listOf(it), RemoteLyricsMatchMode.AUTOMATIC).firstOrNull()?.response }

            if (exactMatch != null) {
                val rawLyricsToSave = exactMatch.preferredLyricsContent()
                    ?: return@withContext Result.failure(NoLyricsFoundException())

                val parsedLyrics = LyricsUtils.parseLyrics(rawLyricsToSave).copy(
                    areFromRemote = true,
                    remoteProvider = resolveLyricsProviderName(exactMatch.providerName)
                )
                if (!parsedLyrics.isValid()) {
                    return@withContext Result.failure(LyricsException("Parsed lyrics are empty"))
                }

                try {
                    val songIdLong = song.id.toLong()
                    manuallyResetSongIds.remove(song.id)
                    lyricsDao.insert(
                        com.lostf1sh.pixelplayeross.data.database.LyricsEntity(
                            songId = songIdLong,
                            content = rawLyricsToSave,
                            isSynced = !parsedLyrics.synced.isNullOrEmpty(),
                            source = "remote"
                        )
                    )
                    runCatching { musicDao?.updateLyrics(songIdLong, rawLyricsToSave) }
                } catch (e: NumberFormatException) {
                    Timber.tag(TAG).w("Skipping DB update for non-numeric ID in fallback: ${song.id}")
                }

                saveLocalLyricsJson(song, parsedLyrics)
                val (enriched, cacheInMemory) = applyStoredAndAutoGemini(song, parsedLyrics)
                if (cacheInMemory) {
                    lyricsCache.put(cacheKey, enriched)
                }
                LogUtils.d(this@LyricsRepositoryImpl, "Fetched and cached remote lyrics (exact match) for: ${song.title}")

                Result.success(Pair(enriched, rawLyricsToSave))
            } else {
                LogUtils.d(this@LyricsRepositoryImpl, "No lyrics found remotely for: ${song.title}")
                Result.failure(NoLyricsFoundException())
            }
        } catch (e: Exception) {
            LogUtils.e(this@LyricsRepositoryImpl, e, "Error fetching lyrics from remote")
            when {
                e is HttpException && e.code() == 404 -> Result.failure(NoLyricsFoundException())
                e is SocketTimeoutException -> Result.failure(LyricsException(context.getString(R.string.lyrics_fetch_timeout), e))
                e is UnknownHostException -> Result.failure(LyricsException(context.getString(R.string.lyrics_network_error), e))
                e is IOException -> Result.failure(LyricsException(context.getString(R.string.lyrics_network_error), e))
                e is HttpException -> Result.failure(LyricsException(context.getString(R.string.lyrics_server_error, e.code()), e))
                else -> Result.failure(LyricsException(context.getString(R.string.failed_to_fetch_lyrics_from_remote), e))
            }
        }
    }

    override suspend fun searchRemote(song: Song): Result<Pair<String, List<LyricsSearchResult>>> = withContext(Dispatchers.IO) {
        try {
            if (!isExternalLyricsEnabled()) {
                return@withContext Result.failure(LyricsException(context.getString(R.string.lyrics_remote_disabled)))
            }

            LogUtils.d(this@LyricsRepositoryImpl, "Searching remote for lyrics for: ${song.title} by ${song.displayArtist}")

            val combinedQuery = "${song.title} ${song.displayArtist}"
            val cleanTitle = song.title.trim()
            val cleanArtist = song.displayArtist.trim()

            val strategies = buildList {
                add(RemoteSearchStrategy("track+artist") {
                    lrcLibApiService.searchLyrics(trackName = cleanTitle, artistName = cleanArtist)
                })
                add(RemoteSearchStrategy("query+artist") {
                    lrcLibApiService.searchLyrics(query = combinedQuery, artistName = cleanArtist)
                })

                val smartTitle = cleanTitleSmart(cleanTitle)
                if (smartTitle != cleanTitle && smartTitle.isNotBlank()) {
                    LogUtils.d(this@LyricsRepositoryImpl, "Adding smart search strategy for: '$smartTitle' (orig: '$cleanTitle')")
                    add(RemoteSearchStrategy("smart_track_only") {
                        lrcLibApiService.searchLyrics(trackName = smartTitle)
                    })
                } else {
                    add(RemoteSearchStrategy("track_only") {
                        lrcLibApiService.searchLyrics(trackName = cleanTitle)
                    })
                }
            }

            val enabledProviders = resolveEnabledOnlineProviders()
            val useLrclib = ExternalLyricsProvidersClient.PROVIDER_ID_LRCLIB in enabledProviders
            val cacheKey = pickerSearchCacheKey("song", cleanTitle, cleanArtist, song.duration, enabledProviders)
            val cachedResponses = readPickerSearchCache(cacheKey)

            val (lrclibResults, externalResults) = withTimeoutOrNull(8_000L) {
                coroutineScope {
                    val lrclibDeferred = async {
                        if (useLrclib) runSearchStrategiesMerged(strategies) else emptyList()
                    }
                    val externalDeferred = async {
                        runCatching {
                            externalLyricsClient?.searchForSong(
                                song = song,
                                fastAutoMode = false,
                                enabledProviderIds = enabledProviders
                            ).orEmpty()
                        }
                            .onFailure { Timber.tag(TAG).d("External search failed: ${it.message}") }
                            .getOrDefault(emptyList())
                    }
                    lrclibDeferred.await() to externalDeferred.await()
                }
            } ?: (emptyList<LrcLibResponse>() to emptyList<LrcLibResponse>())

            val uniqueResults = (lrclibResults + externalResults + cachedResponses).distinctBy {
                "${it.providerName.orEmpty()}:${it.id}:${it.rawContentFingerprint()}"
            }
            if (uniqueResults.isNotEmpty()) {
                writePickerSearchCache(cacheKey, uniqueResults)
            }

            if (uniqueResults.isNotEmpty()) {
                val rankedMatches = rankRemoteLyricsMatches(
                    song = song,
                    responses = uniqueResults,
                    mode = RemoteLyricsMatchMode.CANDIDATE
                )
                val results = rankedMatches.take(MAX_PICKER_RESULTS).mapNotNull { match ->
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    val response = match.response
                    val rawLyrics = response.preferredLyricsContent() ?: return@mapNotNull null
                    val parsedLyrics = LyricsUtils.parseLyrics(rawLyrics, includeRomanization = false).copy(
                        areFromRemote = true,
                        remoteProvider = resolveLyricsProviderName(response.providerName)
                    )
                    if (!parsedLyrics.isValid()) {
                        LogUtils.w(this@LyricsRepositoryImpl, "Parsed lyrics are empty for: ${song.title}")
                        return@mapNotNull null
                    }
                    val hasSynced = response.hasSyncedContent
                    LogUtils.d(this@LyricsRepositoryImpl, "  Found: ${response.name} by ${response.artistName} (synced: $hasSynced)")
                    LyricsSearchResult(response, parsedLyrics, rawLyrics)
                }

                if (results.isNotEmpty()) {
                    val syncedCount = results.count { it.record.hasSyncedContent }
                    LogUtils.d(this@LyricsRepositoryImpl, "Found ${results.size} lyrics for: ${song.title} ($syncedCount with synced)")
                    Result.success(Pair(combinedQuery, results))
                } else {
                    LogUtils.d(this@LyricsRepositoryImpl, "No matching lyrics found for: ${song.title}")
                    Result.failure(NoLyricsFoundException(combinedQuery))
                }
            } else {
                LogUtils.d(this@LyricsRepositoryImpl, "No lyrics found remotely for: ${song.title}")
                Result.failure(NoLyricsFoundException(combinedQuery))
            }
        } catch (e: Exception) {
            LogUtils.e(this@LyricsRepositoryImpl, e, "Error searching remote for lyrics")
            when {
                e is SocketTimeoutException -> Result.failure(LyricsException(context.getString(R.string.lyrics_fetch_timeout), e))
                e is UnknownHostException -> Result.failure(LyricsException(context.getString(R.string.lyrics_network_error), e))
                e is IOException -> Result.failure(LyricsException(context.getString(R.string.lyrics_network_error), e))
                e is HttpException -> Result.failure(LyricsException(context.getString(R.string.lyrics_server_error, e.code()), e))
                else -> Result.failure(LyricsException(context.getString(R.string.failed_to_search_for_lyrics), e))
            }
        }
    }

    override suspend fun searchRemoteByQuery(title: String, artist: String?): Result<Pair<String, List<LyricsSearchResult>>> = withContext(Dispatchers.IO) {
        try {
            if (!isExternalLyricsEnabled()) {
                return@withContext Result.failure(LyricsException(context.getString(R.string.lyrics_remote_disabled)))
            }

            val cleanTitle = title.trim()
            val cleanArtist = artist?.trim()?.takeIf { it.isNotBlank() }
            val query = listOfNotNull(
                cleanTitle.takeIf { it.isNotBlank() },
                cleanArtist
            ).joinToString(" ")

            LogUtils.d(this@LyricsRepositoryImpl, "Manual lyrics search: title=$title, artist=$artist")

            val strategies = buildList {
                add(RemoteSearchStrategy("manual_query") { lrcLibApiService.searchLyrics(query = query) })
                if (!cleanArtist.isNullOrBlank()) {
                    add(
                        RemoteSearchStrategy("manual_track+artist") {
                            lrcLibApiService.searchLyrics(trackName = cleanTitle, artistName = cleanArtist)
                        }
                    )
                }
            }

            val enabledProviders = resolveEnabledOnlineProviders()
            val useLrclib = ExternalLyricsProvidersClient.PROVIDER_ID_LRCLIB in enabledProviders
            val cacheKey = pickerSearchCacheKey("query", cleanTitle, cleanArtist, 0L, enabledProviders)
            val cachedResponses = readPickerSearchCache(cacheKey)

            val (lrclibResponses, externalResponses) = withTimeoutOrNull(8_000L) {
                coroutineScope {
                    val lrclibDeferred = async {
                        if (useLrclib) runSearchStrategiesMerged(strategies) else emptyList()
                    }
                    val externalDeferred = async {
                        runCatching {
                            externalLyricsClient?.searchByQuery(
                                title = cleanTitle,
                                artist = cleanArtist,
                                enabledProviderIds = enabledProviders
                            ).orEmpty()
                        }
                            .onFailure { Timber.tag(TAG).d("External manual search failed: ${it.message}") }
                            .getOrDefault(emptyList())
                    }
                    lrclibDeferred.await() to externalDeferred.await()
                }
            } ?: (emptyList<LrcLibResponse>() to emptyList<LrcLibResponse>())

            val responses = (lrclibResponses + externalResponses + cachedResponses).distinctBy {
                "${it.providerName.orEmpty()}:${it.id}:${it.rawContentFingerprint()}"
            }
            if (responses.isNotEmpty()) {
                writePickerSearchCache(cacheKey, responses)
            }

            if (responses.isEmpty()) {
                return@withContext Result.failure(NoLyricsFoundException(query))
            }

            val sortedResponses = responses.sortedWith(
                compareByDescending<LrcLibResponse> { it.hasWordSyncedContent }
                    .thenByDescending { it.hasSyncedContent }
                    .thenBy { providerSortPriority(it.providerName) }
                    .thenBy { it.name.lowercase(Locale.ROOT) }
                    .thenBy { it.artistName.lowercase(Locale.ROOT) }
                    .thenBy { it.id }
            )

            val results = sortedResponses.take(MAX_PICKER_RESULTS).mapNotNull { response ->
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                val rawLyrics = response.preferredLyricsContent() ?: return@mapNotNull null
                val parsed = LyricsUtils.parseLyrics(rawLyrics, includeRomanization = false).copy(
                    areFromRemote = true,
                    remoteProvider = resolveLyricsProviderName(response.providerName)
                )
                if (!parsed.isValid()) return@mapNotNull null

                LyricsSearchResult(response, parsed, rawLyrics)
            }

            if (results.isEmpty()) {
                Result.failure(NoLyricsFoundException(query))
            } else {
                Result.success(Pair(query, results))
            }
        } catch (e: Exception) {
            LogUtils.e(this@LyricsRepositoryImpl, e, "Manual search failed")
            Result.failure(LyricsException(context.getString(R.string.failed_to_search_for_lyrics), e)
            )
        }
    }

    override suspend fun updateLyrics(songId: Long, lyricsContent: String): Unit = withContext(Dispatchers.IO) {
        LogUtils.d(this@LyricsRepositoryImpl, "Updating lyrics for songId: $songId")

        val parsedLyrics = LyricsUtils.parseLyrics(lyricsContent)
        if (!parsedLyrics.isValid()) {
            LogUtils.w(this@LyricsRepositoryImpl, "Attempted to save empty lyrics for songId: $songId")
            return@withContext
        }

        manuallyResetSongIds.remove(songId.toString())
        lyricsDao.insert(
             com.lostf1sh.pixelplayeross.data.database.LyricsEntity(
                 songId = songId,
                 content = lyricsContent,
                 isSynced = parsedLyrics.synced?.isNotEmpty() == true,
                 source = "manual"
             )
        )
        runCatching { musicDao?.updateLyrics(songId, lyricsContent) }
            .onFailure { Timber.tag(TAG).w(it, "Error updating SongEntity lyrics for ID: $songId") }

        clearDiskAndGeminiCachesForSong(songId)

        val cacheKey = generateCacheKey(songId.toString())
        lyricsCache.put(cacheKey, parsedLyrics)
        LogUtils.d(this@LyricsRepositoryImpl, "Updated and cached lyrics for songId: $songId")
    }

    override suspend fun resetLyrics(songId: Long): Unit = withContext(Dispatchers.IO) {
        LogUtils.d(this, "Resetting lyrics for songId: $songId")
        manuallyResetSongIds.add(songId.toString())
        val cacheKey = generateCacheKey(songId.toString())
        lyricsCache.remove(cacheKey)
        try {
            lyricsDao.deleteLyrics(songId)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Error removing lyrics from DB for ID: $songId")
        }
        runCatching { musicDao?.resetLyrics(songId) }
            .onFailure { Timber.tag(TAG).w(it, "Error resetting SongEntity lyrics for ID: $songId") }
        clearDiskAndGeminiCachesForSong(songId)
    }

    private suspend fun clearDiskAndGeminiCachesForSong(songId: Long) {
        val songIdStr = songId.toString()
        try {
            val prefix = getGeminiSongPrefix(songIdStr)
            geminiLyricsDao?.deleteCacheByPrefix("$prefix%")
            val legacyHash = MessageDigest.getInstance("SHA-256")
                .digest(songIdStr.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            geminiLyricsDao?.deleteCache("gemini_$legacyHash")
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Error removing Gemini cache for ID: $songId")
        }

        try {
            val lyricsDir = lyricsCacheDir()
            if (lyricsDir != null) {
                val file = File(lyricsDir, "${songId}.json")
                if (file.exists()) file.delete()
                val idxFile = File(lyricsDir, "idx_$songId")
                if (idxFile.exists()) {
                    val stableHash = runCatching { idxFile.readText().trim() }.getOrNull()
                    if (!stableHash.isNullOrBlank()) {
                        File(lyricsDir, "stable_$stableHash.json").delete()
                        lyricsDir.listFiles { _, name -> name.startsWith("gemini_${stableHash}_") }
                            ?.forEach { it.delete() }
                    }
                    idxFile.delete()
                }
            }
        } catch (e: Exception) {
            Timber.tag(TAG).w("Error deleting JSON cache: ${e.message}")
        }
    }

    override suspend fun clearGeminiTranslation(song: Song, currentLyrics: Lyrics): Lyrics =
        withContext(Dispatchers.IO) {
            clearGeminiCachesOnly(song)
            val stripped = currentLyrics.withoutTranslations()
            lyricsCache.put(generateCacheKey(song.id), stripped)
            stripped
        }

    private suspend fun clearGeminiCachesOnly(song: Song) {
        val songIdentifier = song.id.ifBlank { song.contentUriString.ifBlank { song.path } }
        val identifiers = listOf(song.id, songIdentifier).filter { it.isNotBlank() }.distinct()
        for (id in identifiers) {
            try {
                val prefix = getGeminiSongPrefix(id)
                geminiLyricsDao?.deleteCacheByPrefix("$prefix%")
                geminiLyricsDao?.deleteCache("gemini_${sha256Hex(id)}")
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Error removing Gemini cache for ID: %s", id)
            }
        }

        try {
            val lyricsDir = lyricsCacheDir() ?: return
            val stableHashes = buildSet {
                stableSongKeyHash(song)?.let(::add)
                if (song.id.isNotBlank()) {
                    val idxFile = File(lyricsDir, "idx_${song.id}")
                    if (idxFile.exists()) {
                        runCatching { idxFile.readText().trim() }
                            .getOrNull()
                            ?.takeIf { it.isNotBlank() }
                            ?.let(::add)
                    }
                }
            }
            for (stableHash in stableHashes) {
                lyricsDir.listFiles { _, name -> name.startsWith("gemini_${stableHash}_") }
                    ?.forEach { it.delete() }
            }
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Error deleting Gemini disk cache files")
        }
    }

    override suspend fun resetAllLyrics(): Unit = withContext(Dispatchers.IO) {
        LogUtils.d(this, "Resetting all lyrics")
        lyricsCache.evictAll()
        pickerSearchCache.clear()
        lyricsDao.deleteAll()
        runCatching { musicDao?.resetAllLyrics() }
            .onFailure { Timber.tag(TAG).w(it, "Error resetting all SongEntity lyrics") }
        try {
            geminiLyricsDao?.clearAll()
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Error clearing Gemini lyrics cache")
        }
        
        try {
            val lyricsDir = lyricsCacheDir()
            if (lyricsDir != null && lyricsDir.exists()) {
                lyricsDir.listFiles()?.forEach { it.delete() }
            }
        } catch (e: Exception) {
            Timber.tag(TAG).w("Error clearing JSON cache: ${e.message}")
        }
    }

    override suspend fun scanAndAssignLocalLrcFiles(
        songs: List<Song>,
        onProgress: suspend (current: Int, total: Int) -> Unit
    ): Int = withContext(Dispatchers.IO) {
        LogUtils.d(this@LyricsRepositoryImpl, "Starting bulk scan for .lrc files for ${songs.size} songs")
        val updatedCount = AtomicInteger(0)
        val processedCount = AtomicInteger(0)
        val total = songs.size

        val idsWithPersistedLyrics = songs
            .mapNotNull { it.id.toLongOrNull() }
            .chunked(900)
            .flatMap { chunk -> lyricsDao.getSongIdsWithLyrics(chunk) }
            .toHashSet()

        val songsToScan = songs.filter { song ->
            val songId = song.id.toLongOrNull()
            song.lyrics.isNullOrBlank() && (songId == null || songId !in idsWithPersistedLyrics)
        }
        val skippedCount = total - songsToScan.size
        processedCount.addAndGet(skippedCount)
        
        LogUtils.d(this@LyricsRepositoryImpl, "Skipping $skippedCount songs that already have lyrics. Scanning ${songsToScan.size} songs.")
        
        onProgress(processedCount.get(), total)
        
        if (songsToScan.isEmpty()) {
            return@withContext 0
        }

        val semaphore = Semaphore(8)

        coroutineScope {
            songsToScan.map { song ->
                async {
                    semaphore.withPermit {
                        try {
                            val songFile = File(song.path)
                            val directory = songFile.parentFile
                            
                            if (directory != null && directory.exists()) {
                                var foundFile: File? = null
                                
                                for (extension in LyricsImportSecurity.supportedFileExtensions()) {
                                    val exactMatch = File(directory, "${songFile.nameWithoutExtension}.$extension")
                                    if (exactMatch.exists() && exactMatch.canRead()) {
                                        foundFile = exactMatch
                                        break
                                    }
                                }
                                
                                if (foundFile == null) {
                                    val cleanArtist = song.displayArtist.replace(Regex("[^a-zA-Z0-9]"), "_")
                                    val cleanTitle = song.title.replace(Regex("[^a-zA-Z0-9]"), "_")
                                    for (extension in LyricsImportSecurity.supportedFileExtensions()) {
                                        val altMatch = File(directory, "${cleanArtist}_${cleanTitle}.$extension")
                                        if (altMatch.exists() && altMatch.canRead()) {
                                            foundFile = altMatch
                                            break
                                        }
                                    }
                                }
                                
                                if (foundFile != null) {
                                    val validated = readValidatedLocalLyrics(foundFile)
                                    if (validated != null) {
                                        try {
                                            lyricsDao.insert(
                                                 com.lostf1sh.pixelplayeross.data.database.LyricsEntity(
                                                     songId = song.id.toLong(),
                                                     content = validated.sanitizedContent,
                                                     isSynced = validated.parsedLyrics.synced?.isNotEmpty() == true,
                                                     source = "local_file"
                                                 )
                                            )
                                            updatedCount.incrementAndGet()
                                            LogUtils.d(this@LyricsRepositoryImpl, "Auto-assigned lyrics from ${foundFile.name}")
                                        } catch (e: Exception) {
                                            Timber.tag(TAG).w(e, "Skipping DB update for ID in scanner: ${song.id}")
                                        }
                                    }
                                }
                            }
                        } catch (e: Exception) {
                            Timber.tag(TAG).w("Error scanning lyrics for ${song.title}: ${e.message}")
                        }
                        
                        val current = processedCount.incrementAndGet()
                        if (current % 20 == 0 || current == total) {
                            onProgress(current, total)
                        }
                    }
                }
            }.awaitAll()
        }
        
        LogUtils.d(this@LyricsRepositoryImpl, "Bulk scan complete. Updated ${updatedCount.get()} songs.")
        return@withContext updatedCount.get()
    }

    private fun getDefaultTargetLocale(): Locale {
        return try {
            val locales = context.resources?.configuration?.locales
            val candidate = if (locales != null && !locales.isEmpty) locales.get(0) else null
            candidate?.takeIf { !it.language.isNullOrBlank() || !it.displayLanguage.isNullOrBlank() }
                ?: Locale.getDefault()
        } catch (_: Throwable) {
            Locale.getDefault()
        }
    }

    private fun getDefaultTargetLanguage(): String {
        val locale = getDefaultTargetLocale()
        return locale.getDisplayLanguage(Locale.ENGLISH).takeIf { it.isNotBlank() }
            ?: locale.displayLanguage.takeIf { it.isNotBlank() }
            ?: "English"
    }

    private fun canonicalTargetLanguageKey(targetLanguage: String): String {
        return resolveTargetLanguageCode(targetLanguage) ?: targetLanguage.trim().lowercase(Locale.ROOT)
    }

    private fun hasUsableGeminiItems(
        sourceLines: List<String>,
        items: List<GeminiLyricItem>,
        targetLanguage: String
    ): Boolean {
        if (items.size != sourceLines.size) return false
        val nonBlankPairs = sourceLines.zip(items).filter { (orig, _) -> orig.isNotBlank() }
        if (nonBlankPairs.isEmpty()) return false

        val langCode = resolveTargetLanguageCode(targetLanguage)
        val nonBlankSource = nonBlankPairs.map { it.first }
        if (requiresNonLatinTargetScript(langCode) && !matchesTargetLanguageScript(nonBlankSource, langCode)) {
            val translated = nonBlankPairs.mapNotNull { (orig, item) ->
                item.translated?.trim()?.takeIf { it.isNotBlank() && !it.equals(orig.trim(), ignoreCase = true) }
            }
            return translated.isNotEmpty() && matchesTargetLanguageScript(translated, langCode)
        }

        return nonBlankPairs.any { (orig, item) ->
            val trimmedOrig = orig.trim()
            val hasTrans = item.translated?.trim()?.let { it.isNotBlank() && !it.equals(trimmedOrig, ignoreCase = true) } == true
            val hasRom = item.romanized?.trim()?.let { it.isNotBlank() && !it.equals(trimmedOrig, ignoreCase = true) } == true
            hasTrans || hasRom
        }
    }

    private sealed class SyncedGeminiSlot {
        abstract val lineIndex: Int
        abstract val text: String

        data class Main(override val lineIndex: Int, override val text: String) : SyncedGeminiSlot()
        data class Background(override val lineIndex: Int, override val text: String) : SyncedGeminiSlot()
    }

    private fun extractSyncedGeminiSlots(synced: List<SyncedLine>): List<SyncedGeminiSlot> = buildList {
        synced.forEachIndexed { index, line ->
            if (line.line.isNotBlank()) {
                add(SyncedGeminiSlot.Main(lineIndex = index, text = line.line))
            }
            val bgText = line.background?.text
            if (!bgText.isNullOrBlank()) {
                add(SyncedGeminiSlot.Background(lineIndex = index, text = bgText))
            }
        }
    }

    private suspend fun applyStoredAndAutoGemini(song: Song, lyrics: Lyrics): Pair<Lyrics, Boolean> {
        return applyCachedGeminiOnly(song, lyrics, getDefaultTargetLanguage()) to true
    }

    private suspend fun applyCachedGeminiOnly(
        song: Song,
        lyrics: Lyrics,
        targetLanguage: String
    ): Lyrics = withContext(Dispatchers.IO) {
        val dao = geminiLyricsDao
        val resolvedTargetLanguage = targetLanguage.ifBlank { getDefaultTargetLanguage() }
        val preferredModel = GeminiLyricsClient.normalizeModelName(userPreferencesRepository.geminiModelFlow.first())
        val songIdentifier = song.id.ifBlank { song.contentUriString.ifBlank { song.path } }

        if (!lyrics.synced.isNullOrEmpty()) {
            val slots = extractSyncedGeminiSlots(lyrics.synced)
            if (slots.isEmpty()) return@withContext lyrics
            val lines = slots.map { it.text }
            val textHash = hashLyricsText(lines)
            val items = findCachedGeminiItems(dao, song, songIdentifier, resolvedTargetLanguage, preferredModel, textHash, lines)
                ?: return@withContext lyrics
            return@withContext applyGeminiItemsToSynced(lyrics, items, slots)
        } else if (!lyrics.plain.isNullOrEmpty()) {
            val lines = lyrics.plain.map { it.substringBefore('\n') }
            if (lines.all { it.isBlank() }) return@withContext lyrics
            val textHash = hashLyricsText(lines)
            val items = findCachedGeminiItems(dao, song, songIdentifier, resolvedTargetLanguage, preferredModel, textHash, lines)
                ?: return@withContext lyrics
            return@withContext applyGeminiItemsToPlain(lyrics, items, lines)
        }
        lyrics
    }

    override suspend fun enrichLyricsWithGemini(song: Song, lyrics: Lyrics): Lyrics = withContext(Dispatchers.IO) {
        val enabled = userPreferencesRepository.geminiLyricsEnabledFlow.first()
        if (!enabled) return@withContext lyrics
        enrichLyricsWithGeminiResult(song, lyrics, getDefaultTargetLanguage()).getOrDefault(lyrics)
    }

    override suspend fun enrichLyricsWithGeminiResult(
        song: Song,
        lyrics: Lyrics,
        targetLanguage: String,
        forceRefresh: Boolean
    ): Result<Lyrics> = withContext(Dispatchers.IO) {
        val client = geminiLyricsClient ?: return@withContext Result.success(lyrics)
        val dao = geminiLyricsDao ?: return@withContext Result.success(lyrics)
        try {
            val apiKey = userPreferencesRepository.geminiApiKeyFlow.first()
            if (apiKey.isNullOrBlank()) {
                return@withContext Result.failure(IllegalStateException("API key is not configured"))
            }

            val resolvedTargetLanguage = targetLanguage.ifBlank { getDefaultTargetLanguage() }
            val preferredModel = GeminiLyricsClient.normalizeModelName(userPreferencesRepository.geminiModelFlow.first())
            val sendAudio = runCatching { userPreferencesRepository.geminiLyricsSendAudioFlow.first() }
                .getOrDefault(false)
            val useGoogleSearch = runCatching { userPreferencesRepository.geminiLyricsGoogleSearchFlow.first() }
                .getOrDefault(false)
            val trackContext = GeminiTrackContext(
                title = song.title,
                artist = song.displayArtist,
                album = song.album,
                audioFilePath = song.path.takeIf { it.isNotBlank() },
                mimeType = song.mimeType
            )
            val songIdentifier = song.id.ifBlank { song.contentUriString.ifBlank { song.path } }
            val trackKey = getGeminiLanguageTrackKey(songIdentifier, resolvedTargetLanguage)

            suspend fun fetchAndCacheItems(lines: List<String>, textHash: String): Result<List<GeminiLyricItem>> {
                val nonBlankEntries = lines.withIndex().filter { it.value.isNotBlank() }
                val result = client.translateAndRomanize(
                    lines = nonBlankEntries.map { it.value },
                    apiKey = apiKey,
                    targetLanguage = resolvedTargetLanguage,
                    preferredModel = preferredModel,
                    trackContext = trackContext,
                    sendAudio = sendAudio,
                    useGoogleSearch = useGoogleSearch
                )
                if (result.isFailure) {
                    val ex = result.exceptionOrNull() ?: IOException("Gemini translation failed")
                    Timber.tag(TAG).e(ex, "Gemini lyrics enrichment failed: %s", ex.message)
                    return Result.failure(ex)
                }
                val fetchedNonBlank = result.getOrThrow()
                if (fetchedNonBlank.size != nonBlankEntries.size) {
                    return Result.failure(IOException("Gemini response item count mismatch"))
                }
                val fullItems = MutableList(lines.size) { GeminiLyricItem(original = "") }
                nonBlankEntries.forEachIndexed { idx, (originalIndex, _) ->
                    fullItems[originalIndex] = fetchedNonBlank[idx]
                }
                if (!hasUsableGeminiItems(lines, fullItems, resolvedTargetLanguage)) {
                    return Result.failure(IOException("No usable translation returned for $resolvedTargetLanguage"))
                }
                if (forceRefresh) {
                    clearGeminiCachesOnly(song)
                }
                dao.insertCache(
                    GeminiLyricsCacheEntity(
                        trackKey = trackKey,
                        originalTextHash = textHash,
                        structuredJson = gson.toJson(fullItems)
                    )
                )
                saveGeminiDiskCache(song, resolvedTargetLanguage, textHash, fullItems)
                return Result.success(fullItems)
            }

            val baseLyrics = if (forceRefresh) lyrics.withoutTranslations() else lyrics
            if (!baseLyrics.synced.isNullOrEmpty()) {
                val slots = extractSyncedGeminiSlots(baseLyrics.synced)
                if (slots.isEmpty()) return@withContext Result.success(lyrics)
                val lines = slots.map { it.text }

                val textHash = hashLyricsText(lines)
                val cachedItems = if (forceRefresh) {
                    null
                } else {
                    findCachedGeminiItems(
                        dao = dao,
                        song = song,
                        songIdentifier = songIdentifier,
                        targetLanguage = resolvedTargetLanguage,
                        preferredModel = preferredModel,
                        textHash = textHash,
                        sourceLines = lines
                    )
                }

                val items: List<GeminiLyricItem> = cachedItems
                    ?: fetchAndCacheItems(lines, textHash).getOrElse { return@withContext Result.failure(it) }

                val enrichedResult = applyGeminiItemsToSynced(baseLyrics, items, slots)
                lyricsCache.put(generateCacheKey(song.id), enrichedResult)
                return@withContext Result.success(enrichedResult)
            } else if (!baseLyrics.plain.isNullOrEmpty()) {
                val lines = baseLyrics.plain.map { it.substringBefore('\n') }
                if (lines.all { it.isBlank() }) return@withContext Result.success(lyrics)

                val textHash = hashLyricsText(lines)
                val cachedItems = if (forceRefresh) {
                    null
                } else {
                    findCachedGeminiItems(
                        dao = dao,
                        song = song,
                        songIdentifier = songIdentifier,
                        targetLanguage = resolvedTargetLanguage,
                        preferredModel = preferredModel,
                        textHash = textHash,
                        sourceLines = lines
                    )
                }

                val items: List<GeminiLyricItem> = cachedItems
                    ?: fetchAndCacheItems(lines, textHash).getOrElse { return@withContext Result.failure(it) }

                val enrichedResult = applyGeminiItemsToPlain(baseLyrics, items, lines)
                lyricsCache.put(generateCacheKey(song.id), enrichedResult)
                return@withContext Result.success(enrichedResult)
            }

            Result.success(lyrics)
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Unexpected error in enrichLyricsWithGeminiResult: %s", e.message)
            Result.failure(e)
        }
    }

    private suspend fun findCachedGeminiItems(
        dao: GeminiLyricsDao?,
        song: Song,
        songIdentifier: String,
        targetLanguage: String,
        preferredModel: String,
        textHash: String,
        sourceLines: List<String>
    ): List<GeminiLyricItem>? {
        fun usableOrNull(items: List<GeminiLyricItem>?): List<GeminiLyricItem>? =
            items?.takeIf { hasUsableGeminiItems(sourceLines, it, targetLanguage) }

        val languageCandidates = listOf(
            targetLanguage,
            getDefaultTargetLocale().displayLanguage
        ).filter { it.isNotBlank() }.distinct()

        if (dao != null) {
            val primaryKeys = buildList {
                add(getGeminiLanguageTrackKey(songIdentifier, targetLanguage))
                languageCandidates.forEach { lang ->
                    add(getLegacyGeminiLanguageTrackKey(songIdentifier, lang))
                }
            }.distinct()
            for (key in primaryKeys) {
                val primary = dao.getCache(key)
                if (primary != null && primary.originalTextHash == textHash) {
                    usableOrNull(deserializeGeminiItems(primary.structuredJson))?.let { return it }
                }
            }

            val modelSpecificKeys = buildList {
                add(getGeminiTrackKey(songIdentifier, targetLanguage, preferredModel))
                languageCandidates.forEach { lang ->
                    add(getLegacyGeminiTrackKey(songIdentifier, lang, preferredModel))
                }
            }.distinct()
            for (key in modelSpecificKeys) {
                val modelSpecific = dao.getCache(key)
                if (modelSpecific != null && modelSpecific.originalTextHash == textHash) {
                    usableOrNull(deserializeGeminiItems(modelSpecific.structuredJson))?.let { return it }
                }
            }

            val prefixCandidates = buildList {
                add(getGeminiLanguagePrefix(songIdentifier, targetLanguage) + "%")
                languageCandidates.forEach { lang ->
                    add(getLegacyGeminiLanguagePrefix(songIdentifier, lang) + "%")
                }
            }.distinct()
            for (prefix in prefixCandidates) {
                val langPrefixMatch = dao.findCacheByPrefixAndHash(prefix, textHash)
                if (langPrefixMatch != null && langPrefixMatch.originalTextHash == textHash) {
                    usableOrNull(deserializeGeminiItems(langPrefixMatch.structuredJson))?.let { return it }
                }
            }

            val legacyModels = (GeminiLyricsClient.PRESET_MODELS + GeminiLyricsClient.LEGACY_MODEL_ALIASES.keys).distinct()
            for (model in legacyModels) {
                if (model.equals(preferredModel, ignoreCase = true)) continue
                for (lang in languageCandidates) {
                    val legacy = dao.getCache(getLegacyGeminiTrackKey(songIdentifier, lang, model))
                    if (legacy != null && legacy.originalTextHash == textHash) {
                        usableOrNull(deserializeGeminiItems(legacy.structuredJson))?.let { return it }
                    }
                }
            }
        }

        return usableOrNull(readGeminiDiskCache(song, targetLanguage, textHash))
    }

    private fun applyGeminiItemsToSynced(
        lyrics: Lyrics,
        items: List<GeminiLyricItem>,
        slots: List<SyncedGeminiSlot>
    ): Lyrics {
        val synced = lyrics.synced ?: return lyrics
        val mutable = synced.toMutableList()
        var appliedTranslations = 0

        slots.forEachIndexed { slotIndex, slot ->
            val item = items.getOrNull(slotIndex) ?: return@forEachIndexed
            val current = mutable[slot.lineIndex]
            val trimmedOrig = slot.text.trim()
            val itemOrig = item.original.trim()
            val rom = item.romanized?.trim()?.takeIf {
                it.isNotBlank() && !it.equals(trimmedOrig, ignoreCase = true) && !it.equals(itemOrig, ignoreCase = true)
            }
            val trans = item.translated?.trim()?.takeIf {
                it.isNotBlank() && !it.equals(trimmedOrig, ignoreCase = true) && !it.equals(itemOrig, ignoreCase = true)
            }
            if (trans != null) appliedTranslations++
            mutable[slot.lineIndex] = when (slot) {
                is SyncedGeminiSlot.Main -> current.copy(
                    translation = trans ?: current.translation,
                    romanization = rom ?: current.romanization
                )
                is SyncedGeminiSlot.Background -> {
                    val bg = current.background ?: return@forEachIndexed
                    val updatedBg = bg.copy(translation = trans ?: bg.translation)
                    if (current.line.isBlank()) {
                        current.copy(
                            background = updatedBg,
                            translation = trans ?: current.translation,
                            romanization = rom ?: current.romanization
                        )
                    } else {
                        current.copy(background = updatedBg)
                    }
                }
            }
        }
        val enrichedPlain = mutable.map { line ->
            buildString {
                append(line.line.ifBlank { line.background?.text.orEmpty() })
                if (!line.romanization.isNullOrEmpty()) append("\n").append(line.romanization)
                if (!line.translation.isNullOrEmpty()) append("\n").append(line.translation)
                val bgTrans = line.background?.translation
                if (line.line.isNotBlank() && !bgTrans.isNullOrEmpty()) {
                    append("\n").append(bgTrans)
                }
            }
        }
        return lyrics.copy(synced = mutable, plain = enrichedPlain, isAiTranslated = appliedTranslations > 0)
    }

    private fun applyGeminiItemsToPlain(
        lyrics: Lyrics,
        items: List<GeminiLyricItem>,
        baseLines: List<String>
    ): Lyrics {
        var appliedTranslations = 0
        val enrichedPlain = baseLines.mapIndexed { index, orig ->
            val item = items.getOrNull(index)
            if (item != null) {
                val trimmedOrig = orig.trim()
                val parts = mutableListOf(orig)
                val rom = item.romanized?.trim()?.takeIf {
                    it.isNotBlank() && !it.equals(trimmedOrig, ignoreCase = true)
                }
                val trans = item.translated?.trim()?.takeIf {
                    it.isNotBlank() && !it.equals(trimmedOrig, ignoreCase = true)
                }
                if (rom != null) parts.add(rom)
                if (trans != null) {
                    parts.add(trans)
                    appliedTranslations++
                }
                parts.joinToString("\n")
            } else {
                orig
            }
        }
        return lyrics.copy(plain = enrichedPlain, isAiTranslated = appliedTranslations > 0)
    }

    private fun stableSongKeyHash(song: Song): String? {
        val raw = when {
            song.path.isNotBlank() -> "path:${song.path.trim()}"
            song.contentUriString.isNotBlank() -> "uri:${song.contentUriString.trim()}"
            song.title.isNotBlank() -> "meta:${song.displayArtist.trim().lowercase(Locale.ROOT)}|${song.title.trim().lowercase(Locale.ROOT)}|${song.duration}"
            else -> return null
        }
        return sha256Hex(raw)
    }

    private fun sha256Hex(input: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        val digest = md.digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun getGeminiSongPrefix(songId: String): String {
        return "gemini_${sha256Hex(songId)}_"
    }

    private fun getGeminiLanguagePrefix(songId: String, targetLanguage: String): String {
        val langHash = sha256Hex("lang:${canonicalTargetLanguageKey(targetLanguage)}")
        return "${getGeminiSongPrefix(songId)}${langHash}_"
    }

    private fun getLegacyGeminiLanguagePrefix(songId: String, targetLanguage: String): String {
        val langHash = sha256Hex("lang:${targetLanguage.trim().lowercase(Locale.ROOT)}")
        return "${getGeminiSongPrefix(songId)}${langHash}_"
    }

    private fun getGeminiLanguageTrackKey(songId: String, targetLanguage: String): String {
        return "${getGeminiLanguagePrefix(songId, targetLanguage)}v2"
    }

    private fun getLegacyGeminiLanguageTrackKey(songId: String, targetLanguage: String): String {
        return "${getLegacyGeminiLanguagePrefix(songId, targetLanguage)}v2"
    }

    private fun getGeminiTrackKey(songId: String, targetLanguage: String, model: String): String {
        val prefix = getGeminiSongPrefix(songId)
        val normalizedLang = canonicalTargetLanguageKey(targetLanguage)
        val normalizedModel = model.trim().lowercase(Locale.ROOT)
        val subKey = "$normalizedLang:$normalizedModel"
        return "$prefix${sha256Hex(subKey)}"
    }

    private fun getLegacyGeminiTrackKey(songId: String, targetLanguage: String, model: String): String {
        val prefix = getGeminiSongPrefix(songId)
        val normalizedLang = targetLanguage.trim().lowercase(Locale.ROOT)
        val normalizedModel = model.trim().lowercase(Locale.ROOT)
        val subKey = "$normalizedLang:$normalizedModel"
        return "$prefix${sha256Hex(subKey)}"
    }

    private fun saveGeminiDiskCache(
        song: Song,
        targetLanguage: String,
        textHash: String,
        items: List<GeminiLyricItem>
    ) {
        val lyricsDir = lyricsCacheDir() ?: return
        val stableHash = stableSongKeyHash(song) ?: return
        runCatching {
            lyricsDir.mkdirs()
            val langHash = sha256Hex(canonicalTargetLanguageKey(targetLanguage)).take(16)
            val file = File(lyricsDir, "gemini_${stableHash}_$langHash.json")
            val payload = GeminiDiskCachePayload(textHash = textHash, items = items)
            file.writeText(gson.toJson(payload))
            if (song.id.isNotBlank()) {
                File(lyricsDir, "idx_${song.id}").writeText(stableHash)
            }
        }
    }

    private fun readGeminiDiskCache(
        song: Song,
        targetLanguage: String,
        textHash: String
    ): List<GeminiLyricItem>? {
        val lyricsDir = lyricsCacheDir() ?: return null
        val stableHash = stableSongKeyHash(song) ?: return null
        val keys = listOf(
            canonicalTargetLanguageKey(targetLanguage),
            targetLanguage.trim().lowercase(Locale.ROOT),
            getDefaultTargetLocale().displayLanguage.trim().lowercase(Locale.ROOT)
        ).filter { it.isNotBlank() }.distinct()
        for (key in keys) {
            val langHash = sha256Hex(key).take(16)
            val file = File(lyricsDir, "gemini_${stableHash}_$langHash.json")
            if (!file.exists()) continue
            val payload = runCatching {
                gson.fromJson(file.readText(), GeminiDiskCachePayload::class.java)
            }.getOrNull() ?: continue
            val items = payload.items.takeIf { payload.textHash == textHash && it.isNotEmpty() }
            if (items != null) return items
        }
        return null
    }

    private fun hashLyricsText(lines: List<String>): String {
        return sha256Hex(lines.joinToString("\n"))
    }

    private fun deserializeGeminiItems(json: String): List<GeminiLyricItem>? {
        return try {
            val listType = object : com.google.gson.reflect.TypeToken<List<GeminiLyricItem>>() {}.type
            gson.fromJson<List<GeminiLyricItem>>(json, listType)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed to deserialize cached GeminiLyricItem list")
            null
        }
    }

    override fun clearCache() {
        LogUtils.d(this, "Clearing lyrics in-memory cache")
        lyricsCache.evictAll()
        pickerSearchCache.clear()
    }

    override fun getCachedLyrics(song: Song): Lyrics? {
        val cacheKey = generateCacheKey(song.id)
        return lyricsCache.get(cacheKey)
    }

    override fun cacheLyrics(song: Song, lyrics: Lyrics) {
        manuallyResetSongIds.remove(song.id)
        val cacheKey = generateCacheKey(song.id)
        lyricsCache.put(cacheKey, lyrics)
        if (!lyrics.isAiTranslated) {
            saveLocalLyricsJson(song, lyrics)
        }
    }

    private fun generateCacheKey(songId: String): String = songId

    private fun createTempFileFromUri(uri: Uri): File? {
        return try {
            context.contentResolver.openInputStream(uri)?.use { inputStream ->
                val fileName = context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (nameIndex >= 0) cursor.getString(nameIndex) else "temp_audio"
                    } else "temp_audio"
                } ?: "temp_audio"

                val tempFile = File.createTempFile("lyrics_", "_$fileName", context.cacheDir)
                FileOutputStream(tempFile).use { output ->
                    inputStream.copyTo(output)
                }
                tempFile
            }
        } catch (e: Exception) {
            LogUtils.e(this, e, "Error creating temp file from URI")
            null
        }
    }

    private fun cleanTitleSmart(title: String): String {
        // 1. Remove leading digits/spaces/dots/hyphens (e.g., "01 ", "01. ", "01 - ")
        // \uFF0D is the fullwidth hyphen-minus character used in fullwidth/CJK text.
        var cleaned = title.replace(Regex("^[\\d\\s.\\-\\uFF0D]+"), "")

        // 2. Truncate at the first hyphen or opening bracket, including CJK brackets.
        val splitRegex = Regex("""[-\(\[\{\uFF08\uFF3B\uFF5B\u3010\u300E\u300C\u3014\u3008\u300A]""")
        cleaned = cleaned.split(splitRegex).firstOrNull() ?: cleaned

        return cleaned.trim()
    }

    private fun romanizeForMatch(text: String): String {
        return when {
            MultiLangRomanizer.isJapanese(text) -> MultiLangRomanizer.romanizeJapanese(text) ?: text
            MultiLangRomanizer.isChinese(text) -> MultiLangRomanizer.romanizeChinese(text) ?: text
            MultiLangRomanizer.isKorean(text) -> MultiLangRomanizer.romanizeKorean(text)
            else -> text
        }
    }
}

data class LyricsSearchResult(val record: LrcLibResponse, val lyrics: Lyrics, val rawLyrics: String)

@Keep
private data class GeminiDiskCachePayload(
    @SerializedName("textHash") val textHash: String,
    @SerializedName("items") val items: List<GeminiLyricItem>
)

data class NoLyricsFoundException(val query: String? = null) : Exception()

class LyricsException(message: String, cause: Throwable? = null) : Exception(message, cause)
