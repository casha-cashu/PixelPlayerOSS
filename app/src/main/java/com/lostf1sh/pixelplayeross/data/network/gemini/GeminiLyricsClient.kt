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
import okhttp3.RequestBody.Companion.toRequestBody
import timber.log.Timber
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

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

        fun normalizeModelName(model: String?): String {
            val trimmed = model?.trim().orEmpty()
            if (trimmed.isEmpty()) return DEFAULT_MODEL
            return LEGACY_MODEL_ALIASES[trimmed.lowercase(java.util.Locale.ROOT)] ?: trimmed
        }
    }

    private val client: OkHttpClient by lazy {
        okHttpClient.newBuilder()
            .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(60, java.util.concurrent.TimeUnit.SECONDS)
            .writeTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
            .build()
    }

    /**
     * Translates and romanizes a list of lyric lines using the Gemini API.
     *
     * @param lines The raw or cleaned lyric lines to process.
     * @param apiKey The user-supplied Gemini API key.
     * @param targetLanguage Target language for translation (default: "English").
     * @param preferredModel Optional model chosen by the user in settings.
     * @return Result containing list of [GeminiLyricItem] ordered 1:1 with input, or failure.
     */
    suspend fun translateAndRomanize(
        lines: List<String>,
        apiKey: String,
        targetLanguage: String = "English",
        preferredModel: String? = null
    ): Result<List<GeminiLyricItem>> = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) {
            Timber.tag(TAG).e("Gemini API key is blank")
            return@withContext Result.failure(IllegalArgumentException("Gemini API key is blank"))
        }
        if (lines.isEmpty()) {
            return@withContext Result.success(emptyList())
        }

        val prompt = buildPrompt(lines, targetLanguage)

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

        for (model in modelsToTry) {
            val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey"
            val requestPayload = buildRequestJson(prompt, model)
            val request = Request.Builder()
                .url(url)
                .post(requestPayload.toRequestBody(JSON_MEDIA_TYPE))
                .build()

            try {
                client.newCall(request).execute().use { response ->
                    val code = response.code
                    if (!response.isSuccessful) {
                        val errorBody = response.body.string()
                        val parsedMessage = extractErrorMessage(errorBody)
                        val fullErrMsg = "HTTP $code: $parsedMessage"
                        Timber.tag(TAG).e("Gemini API ($model) failed: %s | raw: %s", fullErrMsg, errorBody)

                        val isInvalidApiKey = code == 401 ||
                            errorBody.contains("API_KEY_INVALID", ignoreCase = true) ||
                            parsedMessage.contains("API key not valid", ignoreCase = true)
                        if (isInvalidApiKey) {
                            return@withContext Result.failure(IOException(fullErrMsg))
                        }

                        // Model deprecated, unavailable for tier, rate limited, or transient error -> try next candidate
                        if (code == 400 || code == 403 || code == 404 || code == 429 || code in 500..599) {
                            lastError = IOException(fullErrMsg)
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
                        return@use
                    }

                    val validationError = validateParsedItems(lines, parsedItems, targetLanguage)
                    if (validationError != null) {
                        Timber.tag(TAG).w("Gemini model %s validation failed: %s", model, validationError)
                        lastError = IOException("Gemini response validation failed: $validationError")
                        return@use
                    }

                    Timber.tag(TAG).i("Successfully translated and validated ${parsedItems.size} lines using $model")
                    return@withContext Result.success(parsedItems)
                }
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Gemini API network call failed ($model): %s", e.message)
                lastError = e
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

    private fun buildPrompt(lines: List<String>, targetLanguage: String): String {
        val numberedLines = lines.mapIndexed { index, line ->
            "[$index] $line"
        }.joinToString("\n")

        return """
            You are an expert music lyric translator and phonetic romanizer.
            Given the following numbered lyric lines, provide a JSON array matching the exact same number of lines and sequence.
            For each line provide:
            - "original": the input line text exactly as given (without the numeric prefix)
            - "romanized": accurate phonetic Latin romanization (Romaji for Japanese, Pinyin with tone marks or tone-free for Chinese, Revised Romanization for Korean, Latin transliteration for Cyrillic/Greek/Arabic/Hebrew/Hindi/etc.). If the line is already in Latin script or instrumental, repeat the original line.
            - "translated": natural, lyrical translation written in $targetLanguage (do not leave lines untranslated in the source language unless a line is already in $targetLanguage or purely names/vocalizations).

            Input lines:
            $numberedLines
        """.trimIndent()
    }

    private fun buildRequestJson(promptText: String, model: String): String {
        val generationConfig = buildMap<String, Any> {
            put("responseMimeType", "application/json")
            put("temperature", 0.2)
            thinkingConfigForModel(model)?.let { put("thinkingConfig", it) }
        }
        val requestMap = mapOf(
            "contents" to listOf(
                mapOf(
                    "parts" to listOf(
                        mapOf("text" to promptText)
                    )
                )
            ),
            "generationConfig" to generationConfig
        )
        return gson.toJson(requestMap)
    }

    private fun thinkingConfigForModel(model: String): Map<String, Any>? {
        val lower = model.lowercase(java.util.Locale.ROOT)
        return when {
            lower.startsWith("gemini-3.8-flash") ||
                lower.startsWith("gemini-3.6-flash") ||
                lower == "gemini-flash-latest" -> mapOf("thinkingLevel" to "low")
            lower.startsWith("gemini-helium") ||
                lower.startsWith("gemini-4-") ||
                lower.startsWith("gemini-3.5-flash-lite") ||
                lower == "gemini-flash-lite-latest" -> mapOf("thinkingLevel" to "minimal")
            lower.startsWith("gemini-2.5-") -> mapOf("thinkingBudget" to 0)
            else -> null
        }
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
