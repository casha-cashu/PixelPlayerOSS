package com.lostf1sh.pixelplayeross.data.network.gemini

import com.google.gson.Gson
import com.lostf1sh.pixelplayeross.data.model.GeminiLyricItem
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class GeminiLyricsClientTest {

    private lateinit var client: GeminiLyricsClient
    private val gson = Gson()

    @BeforeEach
    fun setUp() {
        client = GeminiLyricsClient(OkHttpClient(), gson)
    }

    @Test
    fun parseStructuredLyricsJson_withStandardJson_parsesCorrectly() {
        val json = """
            [
                {
                    "original": "こんにちは",
                    "romanized": "Konnichiwa",
                    "translated": "Hello"
                },
                {
                    "original": "さようなら",
                    "romanized": "Sayounara",
                    "translated": "Goodbye"
                }
            ]
        """.trimIndent()

        val items = client.parseStructuredLyricsJson(json)
        assertNotNull(items)
        assertEquals(2, items?.size)
        assertEquals("こんにちは", items?.get(0)?.original)
        assertEquals("Konnichiwa", items?.get(0)?.romanized)
        assertEquals("Hello", items?.get(0)?.translated)
        assertEquals("さようなら", items?.get(1)?.original)
        assertEquals("Sayounara", items?.get(1)?.romanized)
        assertEquals("Goodbye", items?.get(1)?.translated)
    }

    @Test
    fun parseStructuredLyricsJson_withMarkdownFences_stripsFencesAndParses() {
        val markdownJson = """
            ```json
            [
                {
                    "original": "你好",
                    "romanized": "Nǐ hǎo",
                    "translated": "Hello"
                }
            ]
            ```
        """.trimIndent()

        val items = client.parseStructuredLyricsJson(markdownJson)
        assertNotNull(items)
        assertEquals(1, items?.size)
        assertEquals("你好", items?.first()?.original)
        assertEquals("Nǐ hǎo", items?.first()?.romanized)
        assertEquals("Hello", items?.first()?.translated)
    }

    @Test
    fun parseGeminiResponse_withFullApiResponse_extractsItemsSuccessfully() {
        val apiResponse = """
            {
              "candidates": [
                {
                  "content": {
                    "parts": [
                      {
                        "text": "[\n  {\n    \"original\": \"Привет\",\n    \"romanized\": \"Privet\",\n    \"translated\": \"Hello\"\n  }\n]"
                      }
                    ],
                    "role": "model"
                  },
                  "finishReason": "STOP"
                }
              ]
            }
        """.trimIndent()

        val items = client.parseGeminiResponse(apiResponse)
        assertNotNull(items)
        assertEquals(1, items?.size)
        assertEquals("Привет", items?.first()?.original)
        assertEquals("Privet", items?.first()?.romanized)
        assertEquals("Hello", items?.first()?.translated)
    }

    @Test
    fun parseStructuredLyricsJson_withMalformedJson_returnsNullWithoutCrashing() {
        val malformed = "{ this is not valid json }"
        val items = client.parseStructuredLyricsJson(malformed)
        assertNull(items)
    }

    @Test
    fun parseGeminiResponse_withEmptyCandidates_returnsNull() {
        val emptyCandidates = """{ "candidates": [] }"""
        val items = client.parseGeminiResponse(emptyCandidates)
        assertNull(items)
    }

    @Test
    fun validateLyricItems_withMatchingLinesAndOrder_returnsTrue() {
        val lines = listOf("First line", "Second line", "Third line")
        val items = listOf(
            GeminiLyricItem(original = "First line", romanized = "First line", translated = "Primera línea"),
            GeminiLyricItem(original = "Second line", romanized = "Second line", translated = "Segunda línea"),
            GeminiLyricItem(original = "Third line", romanized = "Third line", translated = "Tercera línea")
        )
        assertTrue(client.validateLyricItems(lines, items))
    }

    @Test
    fun validateLyricItems_withEchoedIndexPrefix_returnsTrue() {
        val lines = listOf("First line", "Second line")
        val items = listOf(
            GeminiLyricItem(original = "[0] First line", romanized = "First line", translated = "Primera línea"),
            GeminiLyricItem(original = "[1] Second line", romanized = "Second line", translated = "Segunda línea")
        )
        assertTrue(client.validateLyricItems(lines, items))
    }

    @Test
    fun validateLyricItems_withMismatchedCount_returnsFalse() {
        val lines = listOf("Line 1", "Line 2", "Line 3")
        val items = listOf(
            GeminiLyricItem(original = "Line 1", translated = "L1"),
            GeminiLyricItem(original = "Line 2", translated = "L2")
        )
        assertFalse(client.validateLyricItems(lines, items))
    }

    @Test
    fun validateLyricItems_withMismatchedOrder_returnsFalse() {
        val lines = listOf("First line", "Second line")
        val items = listOf(
            GeminiLyricItem(original = "Second line", translated = "L2"),
            GeminiLyricItem(original = "First line", translated = "L1")
        )
        assertFalse(client.validateLyricItems(lines, items))
    }

    @Test
    fun normalizeModelName_mapsDeprecatedAliasesAndDefaultsToHelium() {
        assertEquals("gemini-helium", GeminiLyricsClient.DEFAULT_MODEL)
        assertEquals("gemini-helium", GeminiLyricsClient.normalizeModelName(null))
        assertEquals("gemini-helium", GeminiLyricsClient.normalizeModelName("   "))
        assertEquals("gemini-helium", GeminiLyricsClient.normalizeModelName("gemini-2.5-flash"))
        assertEquals("gemini-3.8-flash", GeminiLyricsClient.normalizeModelName("gemini-3.5-flash"))
        assertEquals("gemini-3.8-flash", GeminiLyricsClient.normalizeModelName("gemini-2.5-pro"))
        assertEquals("gemini-4-hydrogen", GeminiLyricsClient.normalizeModelName("gemini-4-hydrogen"))
    }

    @Test
    fun parseGeminiResponse_ignoresThoughtPartsAndUsesAnswerPart() {
        val apiResponse = """
            {
              "candidates": [
                {
                  "content": {
                    "parts": [
                      {
                        "thought": true,
                        "text": "Thinking draft: [{\"original\":\"bad\",\"translated\":\"bad\"}]"
                      },
                      {
                        "text": "[{\"original\":\"Hello\",\"romanized\":\"Hello\",\"translated\":\"Привет\"}]"
                      }
                    ],
                    "role": "model"
                  },
                  "finishReason": "STOP"
                }
              ]
            }
        """.trimIndent()

        val items = client.parseGeminiResponse(apiResponse)
        assertNotNull(items)
        assertEquals(1, items?.size)
        assertEquals("Hello", items?.first()?.original)
        assertEquals("Привет", items?.first()?.translated)
    }

    @Test
    fun validateParsedItems_rejectsUntranslatedLinesForNonLatinTargetAndAcceptsCyrillic() {
        val lines = listOf("Put your money where your mouth be")
        val untranslated = listOf(
            GeminiLyricItem(
                original = "Put your money where your mouth be",
                romanized = "Put your money where your mouth be",
                translated = "Put your money where your mouth be"
            )
        )
        val englishEcho = listOf(
            GeminiLyricItem(
                original = "Put your money where your mouth be",
                romanized = "Put your money where your mouth be",
                translated = "Back up what you say"
            )
        )
        val translated = listOf(
            GeminiLyricItem(
                original = "Put your money where your mouth be",
                romanized = "Put your money where your mouth be",
                translated = "Отвечай за свои слова"
            )
        )

        assertNotNull(client.validateParsedItems(lines, untranslated, targetLanguage = "Russian"))
        assertNotNull(client.validateParsedItems(lines, englishEcho, targetLanguage = "Russian"))
        assertNull(client.validateParsedItems(lines, translated, targetLanguage = "Russian"))
    }

    @Test
    fun buildPrompt_includesTrackContextAudioNoteAndSingableInstructions() {
        val prompt = client.buildPrompt(
            lines = listOf("Bling-Bang-Bang-Born"),
            targetLanguage = "Russian",
            trackContext = GeminiTrackContext(title = "Bling-Bang-Bang-Born", artist = "Creepy Nuts", album = "Single"),
            hasAudioAttached = true
        )

        assertTrue(prompt.contains("Title: Bling-Bang-Bang-Born"))
        assertTrue(prompt.contains("Artist: Creepy Nuts"))
        assertTrue(prompt.contains("Album: Single"))
        assertTrue(prompt.contains("SINGABLE"))
        assertTrue(prompt.contains("syllable count"))
        assertTrue(prompt.contains("audio track is attached"))
        assertTrue(prompt.contains("Google Search"))
    }

    @Test
    fun buildRequestJson_includesGoogleSearchThinkingLevelAndInlineAudio() {
        val hydrogenJson = client.buildRequestJson(
            promptText = "Translate",
            model = "gemini-4-hydrogen",
            audioPart = mapOf("inline_data" to mapOf("mime_type" to "audio/flac", "data" to "AAAA"))
        )
        assertTrue(hydrogenJson.contains("google_search"))
        assertTrue(hydrogenJson.contains("\"thinkingLevel\":\"medium\""))
        assertFalse(hydrogenJson.contains("\"thinkingLevel\":\"minimal\""))
        assertTrue(hydrogenJson.contains("inline_data"))
        assertTrue(hydrogenJson.contains("audio/flac"))

        val heliumJson = client.buildRequestJson(
            promptText = "Translate",
            model = "gemini-helium"
        )
        assertTrue(heliumJson.contains("google_search"))
        assertTrue(heliumJson.contains("\"thinkingLevel\":\"low\""))

        val flash38Json = client.buildRequestJson(
            promptText = "Translate",
            model = "gemini-3.8-flash"
        )
        assertTrue(flash38Json.contains("\"thinkingLevel\":\"medium\""))
    }

    @Test
    fun translateAndRomanize_retriesWithoutJsonMimeTypeOnHttp400WithGoogleSearch() {
        val seenBodies = mutableListOf<String>()
        val mockHttp = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val buf = okio.Buffer()
                req.body?.writeTo(buf)
                seenBodies.add(buf.readUtf8())
                if (seenBodies.size == 1) {
                    okhttp3.Response.Builder()
                        .request(req)
                        .protocol(okhttp3.Protocol.HTTP_1_1)
                        .code(400)
                        .message("Bad Request")
                        .body(
                            """{"error":{"message":"response_mime_type unsupported with google_search","status":"INVALID_ARGUMENT"}}"""
                                .toResponseBody("application/json".toMediaType())
                        )
                        .build()
                } else {
                    okhttp3.Response.Builder()
                        .request(req)
                        .protocol(okhttp3.Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(
                            """{"candidates":[{"content":{"parts":[{"text":"```json\n[{\"original\":\"Hello\",\"romanized\":\"Hello\",\"translated\":\"Привет\"}]\n```"}]}}]}"""
                                .toResponseBody("application/json".toMediaType())
                        )
                        .build()
                }
            }
            .build()
        val testClient = GeminiLyricsClient(mockHttp, gson)

        val result = kotlinx.coroutines.runBlocking {
            testClient.translateAndRomanize(
                lines = listOf("Hello"),
                apiKey = "fake-key",
                targetLanguage = "Russian",
                preferredModel = "gemini-4-hydrogen",
                useGoogleSearch = true
            )
        }

        assertTrue(result.isSuccess)
        assertEquals("Привет", result.getOrThrow().single().translated)
        assertEquals(2, seenBodies.size)
        assertTrue(seenBodies[0].contains("google_search"))
        assertTrue(seenBodies[0].contains("responseMimeType"))
        assertTrue(seenBodies[1].contains("google_search"))
        assertFalse(seenBodies[1].contains("responseMimeType"))
    }

    @Test
    fun translateAndRomanize_retriesSameModelWithoutGoogleSearchOnHttp429AndCachesCooldown() {
        val seenRequests = mutableListOf<Triple<String, String?, String>>()
        val mockHttp = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val buf = okio.Buffer()
                req.body?.writeTo(buf)
                seenRequests.add(Triple(req.url.toString(), req.header("x-goog-api-key"), buf.readUtf8()))
                if (seenRequests.size == 1) {
                    okhttp3.Response.Builder()
                        .request(req)
                        .protocol(okhttp3.Protocol.HTTP_1_1)
                        .code(429)
                        .message("Too Many Requests")
                        .body(
                            """{"error":{"code":429,"message":"You exceeded your current quota","status":"RESOURCE_EXHAUSTED"}}"""
                                .toResponseBody("application/json".toMediaType())
                        )
                        .build()
                } else {
                    okhttp3.Response.Builder()
                        .request(req)
                        .protocol(okhttp3.Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(
                            """{"candidates":[{"content":{"parts":[{"text":"[{\"original\":\"Hello\",\"romanized\":\"Hello\",\"translated\":\"Привет\"}]"}]}}]}"""
                                .toResponseBody("application/json".toMediaType())
                        )
                        .build()
                }
            }
            .build()
        val testClient = GeminiLyricsClient(mockHttp, gson)
        val fakeKey = "fake-cooldown-test-key"

        val first = kotlinx.coroutines.runBlocking {
            testClient.translateAndRomanize(
                lines = listOf("Hello"),
                apiKey = fakeKey,
                targetLanguage = "Russian",
                preferredModel = "gemini-helium",
                useGoogleSearch = true
            )
        }
        assertTrue(first.isSuccess)
        assertEquals("Привет", first.getOrThrow().single().translated)
        assertEquals(2, seenRequests.size)
        assertTrue(seenRequests[0].first.contains("models/gemini-helium:generateContent"))
        assertFalse(seenRequests[0].first.contains("?key="))
        assertEquals(fakeKey, seenRequests[0].second)
        assertTrue(seenRequests[0].third.contains("google_search"))

        assertTrue(seenRequests[1].first.contains("models/gemini-helium:generateContent"))
        assertFalse(seenRequests[1].first.contains("?key="))
        assertEquals(fakeKey, seenRequests[1].second)
        assertFalse(seenRequests[1].third.contains("google_search"))
        assertTrue(seenRequests[1].third.contains("responseMimeType"))

        val second = kotlinx.coroutines.runBlocking {
            testClient.translateAndRomanize(
                lines = listOf("Hello"),
                apiKey = fakeKey,
                targetLanguage = "Russian",
                preferredModel = "gemini-helium",
                useGoogleSearch = true
            )
        }
        assertTrue(second.isSuccess)
        assertEquals(3, seenRequests.size)
        assertFalse(seenRequests[2].third.contains("google_search"))
    }

    @Test
    fun translateAndRomanize_defaultSkipsGoogleSearchToolAndPromptHint() {
        val seenBodies = mutableListOf<String>()
        val mockHttp = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val buf = okio.Buffer()
                req.body?.writeTo(buf)
                seenBodies.add(buf.readUtf8())
                okhttp3.Response.Builder()
                    .request(req)
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(
                        """{"candidates":[{"content":{"parts":[{"text":"[{\"original\":\"Hello\",\"romanized\":\"Hello\",\"translated\":\"Привет\"}]"}]}}]}"""
                            .toResponseBody("application/json".toMediaType())
                    )
                    .build()
            }
            .build()
        val testClient = GeminiLyricsClient(mockHttp, gson)

        val result = kotlinx.coroutines.runBlocking {
            testClient.translateAndRomanize(
                lines = listOf("Hello"),
                apiKey = "fake-default-key",
                targetLanguage = "Russian",
                preferredModel = "gemini-helium"
            )
        }

        assertTrue(result.isSuccess)
        assertEquals(1, seenBodies.size)
        assertFalse(seenBodies[0].contains("google_search"))
        assertFalse(seenBodies[0].contains("use Google Search"))
    }
}
