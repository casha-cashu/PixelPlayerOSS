package com.lostf1sh.pixelplayeross.data.deezload

import android.net.Uri
import com.lostf1sh.pixelplayeross.di.FastOkHttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import timber.log.Timber
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class DeezerPublicSearchClient @Inject constructor(
    @FastOkHttpClient okHttpClient: OkHttpClient
) {
    companion object {
        private const val TAG = "DeezerPublicSearch"
        private const val DEEZER_API_BASE = "https://api.deezer.com"
        private val SUPPORTED_URL_REGEX = Regex(
            """https?://(?:[a-z0-9-]+\.)*(?:deezer\.com|deezer\.page\.link|dzr\.page\.link|spotify\.com|spotify\.link|spotify\.app\.link)/\S+""",
            RegexOption.IGNORE_CASE
        )
        private val TRAILING_URL_PUNCTUATION = charArrayOf('.', ',', ';', ')', ']', '"', '\'')
    }

    private fun JSONObject.optCleanString(key: String): String {
        if (isNull(key)) return ""
        val value = optString(key, "").trim()
        return if (value.equals("null", ignoreCase = true)) "" else value
    }

    private fun normalizeMatchedUrl(raw: String): String =
        raw.trim().trimEnd(*TRAILING_URL_PUNCTUATION)

    private val client: OkHttpClient by lazy {
        okHttpClient.newBuilder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(12, TimeUnit.SECONDS)
            .build()
    }

    suspend fun search(
        query: String,
        kind: DeezLoadSearchKind,
        limit: Int = 25
    ): Result<List<DeezerCatalogItem>> = withContext(Dispatchers.IO) {
        val cleanQuery = query.trim()
        if (cleanQuery.isBlank()) return@withContext Result.success(emptyList())

        runCatching {
            val url = Uri.parse(DEEZER_API_BASE).buildUpon()
                .appendPath("search")
                .appendPath(kind.apiSegment)
                .appendQueryParameter("q", cleanQuery)
                .appendQueryParameter("limit", limit.toString())
                .build()
                .toString()

            val request = Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IllegalStateException("Deezer API HTTP ${response.code}")
                }
                val body = response.body.string()
                parseSearchResponse(body, kind)
            }
        }.onFailure {
            Timber.tag(TAG).w(it, "Deezer search failed for query='$cleanQuery' kind=$kind")
        }
    }

    internal fun parseSearchResponse(body: String, kind: DeezLoadSearchKind): List<DeezerCatalogItem> {
        val root = JSONObject(body)
        val data = root.optJSONArray("data") ?: return emptyList()
        val items = ArrayList<DeezerCatalogItem>(data.length())

        for (i in 0 until data.length()) {
            val obj = data.optJSONObject(i) ?: continue
            val item = when (kind) {
                DeezLoadSearchKind.TRACK -> {
                    val id = obj.optCleanString("id").takeIf { it.isNotBlank() } ?: continue
                    val title = obj.optCleanString("title").ifBlank { continue }
                    val artist = obj.optJSONObject("artist")?.optCleanString("name").orEmpty()
                    val albumObj = obj.optJSONObject("album")
                    val album = albumObj?.optCleanString("title").orEmpty()
                    val cover = albumObj?.optCleanString("cover_medium")?.takeIf { it.isNotBlank() }
                        ?: albumObj?.optCleanString("cover")?.takeIf { it.isNotBlank() }
                    val link = obj.optCleanString("link").ifBlank { "https://www.deezer.com/track/$id" }
                    val subtitle = listOfNotNull(
                        artist.takeIf { it.isNotBlank() },
                        album.takeIf { it.isNotBlank() }
                    ).joinToString(" · ")
                    DeezerCatalogItem(
                        id = id,
                        kind = kind,
                        title = title,
                        subtitle = subtitle,
                        artworkUrl = cover,
                        deezerUrl = link,
                        durationSec = obj.optInt("duration", 0)
                    )
                }

                DeezLoadSearchKind.ALBUM -> {
                    val id = obj.optCleanString("id").takeIf { it.isNotBlank() } ?: continue
                    val title = obj.optCleanString("title").ifBlank { continue }
                    val artist = obj.optJSONObject("artist")?.optCleanString("name").orEmpty()
                    val nbTracks = obj.optInt("nb_tracks", 0)
                    val cover = obj.optCleanString("cover_medium").takeIf { it.isNotBlank() }
                        ?: obj.optCleanString("cover").takeIf { it.isNotBlank() }
                    val link = obj.optCleanString("link").ifBlank { "https://www.deezer.com/album/$id" }
                    val subtitle = buildList {
                        if (artist.isNotBlank()) add(artist)
                        if (nbTracks > 0) add("$nbTracks tracks")
                    }.joinToString(" · ")
                    DeezerCatalogItem(
                        id = id,
                        kind = kind,
                        title = title,
                        subtitle = subtitle,
                        artworkUrl = cover,
                        deezerUrl = link,
                        trackCount = nbTracks
                    )
                }

                DeezLoadSearchKind.PLAYLIST -> {
                    val id = obj.optCleanString("id").takeIf { it.isNotBlank() } ?: continue
                    val title = obj.optCleanString("title").ifBlank { continue }
                    val user = obj.optJSONObject("user")?.optCleanString("name").orEmpty()
                    val nbTracks = obj.optInt("nb_tracks", 0)
                    val cover = obj.optCleanString("picture_medium").takeIf { it.isNotBlank() }
                        ?: obj.optCleanString("picture").takeIf { it.isNotBlank() }
                    val link = obj.optCleanString("link").ifBlank { "https://www.deezer.com/playlist/$id" }
                    val subtitle = buildList {
                        if (user.isNotBlank()) add(user)
                        if (nbTracks > 0) add("$nbTracks tracks")
                    }.joinToString(" · ")
                    DeezerCatalogItem(
                        id = id,
                        kind = kind,
                        title = title,
                        subtitle = subtitle,
                        artworkUrl = cover,
                        deezerUrl = link,
                        trackCount = nbTracks
                    )
                }

                DeezLoadSearchKind.ARTIST -> {
                    val id = obj.optCleanString("id").takeIf { it.isNotBlank() } ?: continue
                    val name = obj.optCleanString("name").ifBlank { continue }
                    val nbFan = obj.optInt("nb_fan", 0)
                    val nbAlbum = obj.optInt("nb_album", 0)
                    val cover = obj.optCleanString("picture_medium").takeIf { it.isNotBlank() }
                        ?: obj.optCleanString("picture").takeIf { it.isNotBlank() }
                    val link = obj.optCleanString("link").ifBlank { "https://www.deezer.com/artist/$id" }
                    val subtitle = buildList {
                        if (nbAlbum > 0) add("$nbAlbum albums")
                        if (nbFan > 0) add("$nbFan fans")
                    }.joinToString(" · ")
                    DeezerCatalogItem(
                        id = id,
                        kind = kind,
                        title = name,
                        subtitle = subtitle,
                        artworkUrl = cover,
                        deezerUrl = link
                    )
                }
            }
            items.add(item)
        }
        return items
    }

    /**
     * Splits bulk pasted lines or URL blobs into normalized entries.
     * Each returned Pair is `(rawOrResolvedInput, isDirectSupportedUrl)`.
     */
    fun parseBulkEntries(rawText: String): List<Pair<String, Boolean>> {
        val urlsFromText = SUPPORTED_URL_REGEX.findAll(rawText)
            .map { normalizeMatchedUrl(it.value) }
            .filter { it.isNotBlank() }
            .toList()
        if (urlsFromText.isNotEmpty() && rawText.lines().all { line ->
                val trimmed = line.trim()
                trimmed.isEmpty() || SUPPORTED_URL_REGEX.containsMatchIn(trimmed)
            }
        ) {
            return urlsFromText.distinct()
                .map { it to true }
        }

        val entries = mutableListOf<Pair<String, Boolean>>()
        val seen = HashSet<String>()
        for (rawLine in rawText.lines()) {
            val line = rawLine.trim()
            if (line.isBlank()) continue
            val lineUrls = SUPPORTED_URL_REGEX.findAll(line)
                .map { normalizeMatchedUrl(it.value) }
                .filter { it.isNotBlank() }
                .toList()
            if (lineUrls.isNotEmpty()) {
                for (u in lineUrls) {
                    if (seen.add(u)) entries.add(u to true)
                }
            } else if (seen.add(line)) {
                entries.add(line to false)
            }
        }
        return entries
    }

    fun looksLikeSupportedMusicUrl(text: String): Boolean =
        SUPPORTED_URL_REGEX.containsMatchIn(text.trim())
}
