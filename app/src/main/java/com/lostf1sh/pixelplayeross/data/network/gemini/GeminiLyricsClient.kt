package com.lostf1sh.pixelplayeross.data.network.gemini

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.lostf1sh.pixelplayeross.data.model.GeminiLyricItem
import com.lostf1sh.pixelplayeross.data.model.matchesTargetLanguageScript
import com.lostf1sh.pixelplayeross.data.model.requiresNonLatinTargetScript
import com.lostf1sh.pixelplayeross.data.model.resolveTargetLanguageCode
import com.lostf1sh.pixelplayeross.di.FastOkHttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton

data class GeminiTrackContext(
    val title: String,
    val artist: String,
    val album: String = "",
    val audioFilePath: String? = null,
    val mimeType: String? = null
)

@Singleton
class GeminiLyricsClient @Inject constructor(
    @FastOkHttpClient private val okHttpClient: OkHttpClient,
    private val gson: Gson
) {
    companion object {
        private const val TAG = "GeminiLyricsClient"
        const val DEFAULT_MODEL = "gemini-helium"
        val PRESET_MODELS = listOf(
            "gemini-helium",
            "gemini-3.5-flash-lite",
            "gemini-4-hydrogen",
            "gemini-3.8-flash",
            "gemini-3.6-flash",
            "gemini-flash-lite-latest",
            "gemini-flash-latest",
            "gemini-4-argon",
            "gemini-4-neon"
        )
        val LEGACY_MODEL_ALIASES = mapOf(
            "gemini-3.5-flash" to "gemini-3.8-flash",
            "gemini-3.7-flash" to "gemini-3.8-flash",
            "gemini-3-flash-preview" to "gemini-3.8-flash",
            "gemini-2.5-flash" to "gemini-helium",
            "gemini-2.5-pro" to "gemini-3.8-flash",
            "gemini-2.0-flash" to "gemini-3.6-flash",
            "gemini-2.0-flash-lite" to "gemini-3.5-flash-lite"
        )
        private val CANDIDATE_MODELS = listOf(
            "gemini-helium",
            "gemini-3.5-flash-lite",
            "gemini-4-hydrogen",
            "gemini-3.8-flash",
            "gemini-flash-lite-latest",
            "gemini-flash-latest"
        )
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val INLINE_AUDIO_MAX_BYTES = 15L * 1024L * 1024L
        private const val FILES_API_MAX_BYTES = 100L * 1024L * 1024L
        private const val FILES_API_PROCESSING_POLL_ATTEMPTS = 12
        private const val FILES_API_PROCESSING_POLL_MS = 1_500L
        private const val GOOGLE_SEARCH_COOLDOWN_MS = 30L * 60L * 1000L

        fun normalizeModelName(model: String?): String {
            val trimmed = model?.trim().orEmpty()
            if (trimmed.isEmpty()) return DEFAULT_MODEL
            return LEGACY_MODEL_ALIASES[trimmed.lowercase(java.util.Locale.ROOT)] ?: trimmed
        }
    }

    private val client: OkHttpClient by lazy {
        okHttpClient.newBuilder()
            .connectTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(120, java.util.concurrent.TimeUnit.SECONDS)
            .writeTimeout(120, java.util.concurrent.TimeUnit.SECONDS)
            .build()
    }

    private val googleSearchCooldownUntilMs = java.util.concurrent.ConcurrentHashMap<Int, Long>()

    private data class PreparedAudioPart(
        val part: Map<String, Any>,
        val uploadedFileName: String? = null
    )

    /**
     * Translates and romanizes a list of lyric lines using the Gemini API.
     *
     * @param lines The raw or cleaned lyric lines to process.
     * @param apiKey The user-supplied Gemini API key.
     * @param targetLanguage Target language for translation (default: "English").
     * @param preferredModel Optional model chosen by the user in settings.
     * @param trackContext Optional song metadata and local file info for context-aware singable translation.
     * @param sendAudio When true and [trackContext] has a readable local file, attaches audio via inlineData or Files API.
     * @return Result containing list of [GeminiLyricItem] ordered 1:1 with input, or failure.
     */
    suspend fun translateAndRomanize(
        lines: List<String>,
        apiKey: String,
        targetLanguage: String = "English",
        preferredModel: String? = null,
        trackContext: GeminiTrackContext? = null,
        sendAudio: Boolean = false,
        useGoogleSearch: Boolean = false
    ): Result<List<GeminiLyricItem>> = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) {
            Timber.tag(TAG).e("Gemini API key is blank")
            return@withContext Result.failure(IllegalArgumentException("Gemini API key is blank"))
        }
        if (lines.isEmpty()) {
            return@withContext Result.success(emptyList())
        }

        val audioFilePath = trackContext?.audioFilePath?.takeIf { it.isNotBlank() }
        val preparedAudio = if (sendAudio && audioFilePath != null) {
            runCatching {
                prepareAudioPart(
                    file = File(audioFilePath),
                    rawMimeType = trackContext.mimeType,
                    apiKey = apiKey
                )
            }.onFailure {
                Timber.tag(TAG).w(it, "Failed to attach audio for Gemini translation; continuing without audio")
            }.getOrNull()
        } else {
            null
        }

        val apiKeyHash = apiKey.hashCode()
        var allowGoogleSearch = useGoogleSearch &&
            (googleSearchCooldownUntilMs[apiKeyHash] ?: 0L) <= System.currentTimeMillis()

        val prompt = buildPrompt(
            lines = lines,
            targetLanguage = targetLanguage,
            trackContext = trackContext,
            hasAudioAttached = preparedAudio != null,
            includeGoogleSearchHint = allowGoogleSearch
        )

        var lastError: Throwable? = null
        val normalizedPref = preferredModel?.trim()?.takeIf { it.isNotEmpty() }?.let(::normalizeModelName)
        val modelsToTry = buildList {
            if (normalizedPref != null) {
                add(normalizedPref)
            }
            CANDIDATE_MODELS.forEach { model ->
                if (model != normalizedPref) add(model)
            }
        }

        try {
            for (model in modelsToTry) {
                val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"
                val attempts = if (allowGoogleSearch && supportsGoogleSearch(model)) {
                    listOf(
                        true to true,
                        true to false,
                        false to true
                    )
                } else {
                    listOf(false to true)
                }

                for ((useSearch, useJsonMimeType) in attempts) {
                    if (useSearch && !allowGoogleSearch) continue
                    val requestPayload = buildRequestJson(
                        promptText = prompt,
                        model = model,
                        includeGoogleSearch = useSearch,
                        includeJsonMimeType = useJsonMimeType,
                        audioPart = preparedAudio?.part
                    )
                    val request = Request.Builder()
                        .url(url)
                        .header("x-goog-api-key", apiKey)
                        .post(requestPayload.toRequestBody(JSON_MEDIA_TYPE))
                        .build()

                    var retrySameModel = false
                    try {
                        client.newCall(request).execute().use { response ->
                            val code = response.code
                            if (!response.isSuccessful) {
                                val errorBody = response.body.string()
                                val parsedMessage = extractErrorMessage(errorBody)
                                val fullErrMsg = "HTTP $code: $parsedMessage"
                                Timber.tag(TAG).e(
                                    "Gemini API ($model, search=$useSearch, jsonMime=$useJsonMimeType) failed: %s | raw: %s",
                                    fullErrMsg,
                                    errorBody
                                )

                                val isInvalidApiKey = code == 401 ||
                                    errorBody.contains("API_KEY_INVALID", ignoreCase = true) ||
                                    parsedMessage.contains("API key not valid", ignoreCase = true)
                                if (isInvalidApiKey) {
                                    return@withContext Result.failure(IOException(fullErrMsg))
                                }

                                lastError = IOException(fullErrMsg)
                                if (useSearch && (code == 429 || code == 403)) {
                                    Timber.tag(TAG).w(
                                        "Gemini Google Search grounding rejected (HTTP %d); disabling for 30 min and retrying %s without google_search",
                                        code,
                                        model
                                    )
                                    allowGoogleSearch = false
                                    googleSearchCooldownUntilMs[apiKeyHash] = System.currentTimeMillis() + GOOGLE_SEARCH_COOLDOWN_MS
                                    retrySameModel = true
                                    return@use
                                }
                                if (code == 400 && (useSearch || !useJsonMimeType)) {
                                    // Retry same model with relaxed search/responseMimeType combination.
                                    retrySameModel = true
                                    return@use
                                }
                                if (code == 400 || code == 403 || code == 404 || code == 429 || code in 500..599) {
                                    // Move on to next candidate model.
                                    retrySameModel = false
                                    return@use
                                } else {
                                    return@withContext Result.failure(IOException(fullErrMsg))
                                }
                            }

                            val responseBody = response.body.string()
                            if (responseBody.isBlank()) {
                                Timber.tag(TAG).e("Gemini API returned empty response body")
                                return@withContext Result.failure(IOException("Empty response from Gemini API"))
                            }

                            val parsedItems = parseGeminiResponse(responseBody)
                            if (parsedItems == null) {
                                Timber.tag(TAG).e("Failed to parse structured lyrics JSON: %s", responseBody.take(200))
                                lastError = IOException("Failed to parse structured lyrics from Gemini response")
                                retrySameModel = useSearch
                                return@use
                            }

                            val validationError = validateParsedItems(lines, parsedItems, targetLanguage)
                            if (validationError != null) {
                                Timber.tag(TAG).w("Gemini model %s validation failed: %s", model, validationError)
                                lastError = IOException("Gemini response validation failed: $validationError")
                                retrySameModel = useSearch
                                return@use
                            }

                            Timber.tag(TAG).i(
                                "Successfully translated and validated %d lines using %s (search=%s, audio=%s)",
                                parsedItems.size,
                                model,
                                useSearch,
                                preparedAudio != null
                            )
                            return@withContext Result.success(parsedItems)
                        }
                    } catch (e: Exception) {
                        Timber.tag(TAG).e(e, "Gemini API network call failed ($model): %s", e.message)
                        lastError = e
                        retrySameModel = false
                    }

                    if (!retrySameModel) {
                        break
                    }
                }
            }
        } finally {
            preparedAudio?.uploadedFileName?.let { fileName ->
                runCatching { deleteUploadedFile(fileName, apiKey) }
                    .onFailure { Timber.tag(TAG).w(it, "Failed to delete temporary Gemini file: %s", fileName) }
            }
        }

        Result.failure(lastError ?: IOException("Gemini request failed"))
    }

    private fun extractErrorMessage(errorBody: String): String {
        return try {
            val root = gson.fromJson(errorBody, Map::class.java)
            val errorObj = root["error"] as? Map<*, *>
            val message = errorObj?.get("message") as? String
            val status = errorObj?.get("status") as? String
            when {
                !message.isNullOrBlank() && !status.isNullOrBlank() -> "$status: $message"
                !message.isNullOrBlank() -> message
                errorBody.isNotBlank() -> errorBody.take(160)
                else -> "Unknown error"
            }
        } catch (_: Exception) {
            if (errorBody.isNotBlank()) errorBody.take(160) else "Unknown error"
        }
    }

    internal fun buildPrompt(
        lines: List<String>,
        targetLanguage: String,
        trackContext: GeminiTrackContext? = null,
        hasAudioAttached: Boolean = false,
        includeGoogleSearchHint: Boolean = true
    ): String {
        val numberedLines = lines.mapIndexed { index, line ->
            "[$index] $line"
        }.joinToString("\n")

        val contextBlock = if (trackContext != null &&
            (trackContext.title.isNotBlank() || trackContext.artist.isNotBlank() || trackContext.album.isNotBlank())
        ) {
            buildString {
                appendLine("Track context:")
                if (trackContext.title.isNotBlank()) appendLine("- Title: ${trackContext.title}")
                if (trackContext.artist.isNotBlank()) appendLine("- Artist: ${trackContext.artist}")
                if (trackContext.album.isNotBlank()) appendLine("- Album: ${trackContext.album}")
                appendLine()
            }
        } else {
            ""
        }

        val audioNote = if (hasAudioAttached) {
            "The actual audio track is attached. Listen carefully to the vocal cadence, tempo, stress pattern, phrasing, pauses, backing vocals, and emotional delivery so the adapted lines fit the real melody.\n"
        } else {
            ""
        }

        val searchHint = if (includeGoogleSearchHint) {
            "If helpful, use Google Search to verify slang, idioms, cultural references, proper nouns, anime/pop-culture allusions, or the official meaning of this track.\n"
        } else {
            ""
        }

        return """
            You are an expert song lyricist, poetic translator, and phonetic romanizer.
            ${contextBlock}${audioNote}${searchHint}Given the numbered lyric lines below, return ONLY a valid JSON array matching the exact same number of items and sequence (no prose outside the JSON array).
            For each line provide:
            - "original": the exact input line text (without the numeric prefix)
            - "romanized": accurate phonetic Latin romanization (Romaji for Japanese, Pinyin for Chinese, Revised Romanization for Korean, Latin transliteration for Cyrillic/Greek/Arabic/Hebrew/Hindi/etc.). If the line is already in Latin script or purely instrumental, repeat the original line.
            - "translated": a SINGABLE lyrical adaptation in $targetLanguage that captures the song's true meaning, imagery, tone, and emotion while closely matching the original line's syllable count, rhythmic stress, phrasing, and natural rhyme/flow so a listener can comfortably sing it along to the music. Keep vocalizations/ad-libs short and singable. Do not leave foreign lines untranslated unless they are proper names, loanwords intentionally sung as-is, or already in $targetLanguage.

            Input lines:
            $numberedLines
        """.trimIndent()
    }

    internal fun supportsGoogleSearch(model: String): Boolean {
        val lower = model.lowercase(java.util.Locale.ROOT)
        return lower.startsWith("gemini-4-") ||
            lower.startsWith("gemini-3") ||
            lower.startsWith("gemini-helium") ||
            lower.startsWith("gemini-flash-")
    }

    internal fun buildRequestJson(
        promptText: String,
        model: String,
        includeGoogleSearch: Boolean = supportsGoogleSearch(model),
        includeJsonMimeType: Boolean = true,
        audioPart: Map<String, Any>? = null
    ): String {
        val generationConfig = buildMap<String, Any> {
            if (includeJsonMimeType) {
                put("responseMimeType", "application/json")
            }
            put("temperature", 0.35)
            thinkingConfigForModel(model)?.let { put("thinkingConfig", it) }
        }
        val parts = buildList<Map<String, Any>> {
            if (audioPart != null) add(audioPart)
            add(mapOf("text" to promptText))
        }
        val requestMap = buildMap<String, Any> {
            put(
                "contents",
                listOf(
                    mapOf("parts" to parts)
                )
            )
            if (includeGoogleSearch) {
                put("tools", listOf(mapOf("google_search" to emptyMap<String, Any>())))
            }
            put("generationConfig", generationConfig)
        }
        return gson.toJson(requestMap)
    }

    internal fun thinkingConfigForModel(model: String): Map<String, Any>? {
        val lower = model.lowercase(java.util.Locale.ROOT)
        return when {
            lower.startsWith("gemini-4-") ||
                lower.startsWith("gemini-3.8-flash") ||
                lower.startsWith("gemini-3.6-flash") ||
                lower == "gemini-flash-latest" -> mapOf("thinkingLevel" to "medium")
            lower.startsWith("gemini-helium") ||
                lower.startsWith("gemini-3.5-flash-lite") ||
                lower == "gemini-flash-lite-latest" -> mapOf("thinkingLevel" to "low")
            lower.startsWith("gemini-2.5-") -> mapOf("thinkingBudget" to 1024)
            else -> null
        }
    }

    private fun resolveAudioMimeType(file: File, rawMimeType: String?): String {
        val normalized = rawMimeType?.trim()?.lowercase(java.util.Locale.ROOT).orEmpty()
        if (normalized.startsWith("audio/")) {
            return when (normalized) {
                "audio/mp3", "audio/x-mpeg-3" -> "audio/mpeg"
                "audio/x-flac" -> "audio/flac"
                "audio/x-m4a", "audio/m4a" -> "audio/mp4"
                "audio/x-wav" -> "audio/wav"
                else -> normalized
            }
        }
        return when (file.extension.lowercase(java.util.Locale.ROOT)) {
            "flac" -> "audio/flac"
            "mp3" -> "audio/mpeg"
            "m4a", "mp4" -> "audio/mp4"
            "ogg", "oga" -> "audio/ogg"
            "wav" -> "audio/wav"
            "aac" -> "audio/aac"
            "aiff", "aif" -> "audio/aiff"
            else -> "audio/mpeg"
        }
    }

    private fun prepareAudioPart(file: File, rawMimeType: String?, apiKey: String): PreparedAudioPart? {
        if (!file.exists() || !file.canRead()) return null
        val size = file.length()
        if (size <= 0L || size > FILES_API_MAX_BYTES) {
            Timber.tag(TAG).w("Skipping audio attachment: unsupported size %d bytes for %s", size, file.name)
            return null
        }
        val mimeType = resolveAudioMimeType(file, rawMimeType)
        if (size <= INLINE_AUDIO_MAX_BYTES) {
            val encoded = Base64.getEncoder().encodeToString(file.readBytes())
            return PreparedAudioPart(
                part = mapOf(
                    "inline_data" to mapOf(
                        "mime_type" to mimeType,
                        "data" to encoded
                    )
                )
            )
        }

        val (fileUri, fileName) = uploadAudioViaFilesApi(file, mimeType, apiKey) ?: return null
        return PreparedAudioPart(
            part = mapOf(
                "file_data" to mapOf(
                    "mime_type" to mimeType,
                    "file_uri" to fileUri
                )
            ),
            uploadedFileName = fileName
        )
    }

    private fun uploadAudioViaFilesApi(file: File, mimeType: String, apiKey: String): Pair<String, String>? {
        val numBytes = file.length()
        val initBody = gson.toJson(mapOf("file" to mapOf("display_name" to file.name.take(64))))
        val startRequest = Request.Builder()
            .url("https://generativelanguage.googleapis.com/upload/v1beta/files")
            .header("x-goog-api-key", apiKey)
            .header("X-Goog-Upload-Protocol", "resumable")
            .header("X-Goog-Upload-Command", "start")
            .header("X-Goog-Upload-Header-Content-Length", numBytes.toString())
            .header("X-Goog-Upload-Header-Content-Type", mimeType)
            .post(initBody.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val uploadUrl = client.newCall(startRequest).execute().use { res ->
            if (!res.isSuccessful) {
                throw IOException("Files API start failed: HTTP ${res.code}")
            }
            res.header("X-Goog-Upload-URL")
                ?: res.header("x-goog-upload-url")
                ?: throw IOException("Files API did not return upload URL")
        }

        val uploadRequest = Request.Builder()
            .url(uploadUrl)
            .header("X-Goog-Upload-Offset", "0")
            .header("X-Goog-Upload-Command", "upload, finalize")
            .post(file.asRequestBody(mimeType.toMediaType()))
            .build()

        val (fileUri, fileName, initialState) = client.newCall(uploadRequest).execute().use { res ->
            if (!res.isSuccessful) {
                throw IOException("Files API upload failed: HTTP ${res.code}")
            }
            val body = res.body.string()
            val root = gson.fromJson(body, Map::class.java)
            val fileObj = root["file"] as? Map<*, *> ?: throw IOException("Missing file metadata in upload response")
            val uri = (fileObj["uri"] as? String)?.takeIf { it.isNotBlank() }
                ?: throw IOException("Missing file uri in upload response")
            val name = (fileObj["name"] as? String)?.takeIf { it.isNotBlank() }
                ?: throw IOException("Missing file name in upload response")
            val state = (fileObj["state"] as? String).orEmpty()
            Triple(uri, name, state)
        }

        if (initialState.equals("PROCESSING", ignoreCase = true)) {
            repeat(FILES_API_PROCESSING_POLL_ATTEMPTS) {
                Thread.sleep(FILES_API_PROCESSING_POLL_MS)
                val pollReq = Request.Builder()
                    .url("https://generativelanguage.googleapis.com/v1beta/$fileName")
                    .header("x-goog-api-key", apiKey)
                    .get()
                    .build()
                val state = client.newCall(pollReq).execute().use { res ->
                    if (!res.isSuccessful) return@use ""
                    val root = gson.fromJson(res.body.string(), Map::class.java)
                    (root["state"] as? String).orEmpty()
                }
                if (state.equals("ACTIVE", ignoreCase = true)) {
                    return fileUri to fileName
                }
                if (state.equals("FAILED", ignoreCase = true)) {
                    runCatching { deleteUploadedFile(fileName, apiKey) }
                    throw IOException("Gemini Files API failed to process audio")
                }
            }
        }
        return fileUri to fileName
    }

    private fun deleteUploadedFile(fileName: String, apiKey: String) {
        val deleteReq = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/$fileName")
            .header("x-goog-api-key", apiKey)
            .delete()
            .build()
        client.newCall(deleteReq).execute().use { /* ignore body */ }
    }

    /**
     * Parses the Gemini API response JSON, extracting the structured [GeminiLyricItem] list.
     */
    internal fun parseGeminiResponse(jsonString: String): List<GeminiLyricItem>? {
        return try {
            val root = gson.fromJson(jsonString, Map::class.java)
            val candidates = root["candidates"] as? List<*> ?: return null
            if (candidates.isEmpty()) return null

            val firstCandidate = candidates[0] as? Map<*, *> ?: return null
            val content = firstCandidate["content"] as? Map<*, *> ?: return null
            val parts = content["parts"] as? List<*> ?: return null
            if (parts.isEmpty()) return null

            val partMaps = parts.mapNotNull { it as? Map<*, *> }
            val nonThoughtTexts = partMaps
                .filter { (it["thought"] as? Boolean) != true }
                .mapNotNull { (it["text"] as? String)?.takeIf(String::isNotBlank) }
            val textContent = nonThoughtTexts.lastOrNull()
                ?: partMaps.mapNotNull { (it["text"] as? String)?.takeIf(String::isNotBlank) }.lastOrNull()
                ?: return null

            parseStructuredLyricsJson(textContent)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Error parsing Gemini API response JSON")
            null
        }
    }

    /**
     * Parses raw JSON text (potentially containing markdown code fence blocks) into a list of [GeminiLyricItem].
     */
    internal fun parseStructuredLyricsJson(text: String): List<GeminiLyricItem>? {
        return try {
            val start = text.indexOf('[')
            val end = text.lastIndexOf(']')
            val cleanJson = if (start != -1 && end != -1 && end > start) {
                text.substring(start, end + 1)
            } else {
                text.trim()
                    .removePrefix("```json")
                    .removePrefix("```JSON")
                    .removePrefix("```")
                    .removeSuffix("```")
                    .trim()
            }

            val listType = object : TypeToken<List<GeminiLyricItem>>() {}.type
            gson.fromJson<List<GeminiLyricItem>>(cleanJson, listType)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed to deserialize GeminiLyricItem list: %s", text.take(100))
            null
        }
    }

    /**
     * Validates that the parsed [items] correspond 1:1 in count and order to the [expectedLines].
     * Returns null if valid, or an error description string if invalid.
     */
    internal fun validateParsedItems(
        expectedLines: List<String>,
        items: List<GeminiLyricItem>,
        targetLanguage: String? = null
    ): String? {
        if (items.size != expectedLines.size) {
            return "Item count mismatch: expected ${expectedLines.size}, got ${items.size}"
        }
        for (i in expectedLines.indices) {
            val expected = expectedLines[i].trim()
            val actual = items[i].original.trim()
            if (expected.isEmpty()) {
                continue
            }
            // Strip any echoed index prefix like "[0]" from the response
            val actualStripped = actual.removePrefix("[$i]").trim()
            if (!actualStripped.equals(expected, ignoreCase = true) && !actual.equals(expected, ignoreCase = true)) {
                val expectedNorm = normalizeForComparison(expected)
                val actualNorm = normalizeForComparison(actualStripped)
                if (expectedNorm != actualNorm && !actualNorm.contains(expectedNorm) && !expectedNorm.contains(actualNorm)) {
                    return "Line $i mismatch: expected '$expected' but got '$actual'"
                }
            }
        }
        if (targetLanguage != null) {
            val nonBlankExpected = expectedLines.filter { it.isNotBlank() }
            if (nonBlankExpected.isNotEmpty()) {
                val anyNonBlankTranslation = items.zip(expectedLines)
                    .filter { (_, orig) -> orig.isNotBlank() }
                    .any { (item, _) -> !item.translated.isNullOrBlank() }
                if (!anyNonBlankTranslation) {
                    return "Translation fields are empty"
                }
                val langCode = resolveTargetLanguageCode(targetLanguage)
                if (requiresNonLatinTargetScript(langCode) && !matchesTargetLanguageScript(nonBlankExpected, langCode)) {
                    val changedTranslations = items.zip(expectedLines).mapNotNull { (item, orig) ->
                        item.translated?.trim()?.takeIf {
                            it.isNotBlank() && !it.equals(orig.trim(), ignoreCase = true)
                        }
                    }
                    if (changedTranslations.isEmpty() || !matchesTargetLanguageScript(changedTranslations, langCode)) {
                        return "Gemini response did not translate lines into $targetLanguage"
                    }
                }
            }
        }
        return null
    }

    internal fun validateLyricItems(expectedLines: List<String>, items: List<GeminiLyricItem>): Boolean {
        return validateParsedItems(expectedLines, items) == null
    }

    private fun normalizeForComparison(text: String): String {
        return text.filter { it.isLetterOrDigit() }.lowercase()
    }
}
