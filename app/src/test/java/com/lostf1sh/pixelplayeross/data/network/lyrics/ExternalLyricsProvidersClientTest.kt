package com.lostf1sh.pixelplayeross.data.network.lyrics

import android.content.Context
import com.google.common.truth.Truth.assertThat
import com.google.gson.Gson
import com.lostf1sh.pixelplayeross.data.model.hasRealWordTimings
import com.lostf1sh.pixelplayeross.utils.LyricsUtils
import com.lostf1sh.pixelplayeross.utils.resolveLyricsProviderName
import com.lostf1sh.pixelplayeross.utils.resolveLyricsProviderUri
import io.mockk.mockk
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Test

class ExternalLyricsProvidersClientTest {

    private fun createClient(): ExternalLyricsProvidersClient {
        return ExternalLyricsProvidersClient(
            context = mockk<Context>(relaxed = true),
            okHttpClient = OkHttpClient(),
            gson = Gson()
        )
    }

    @Test
    fun `buildQuery strips filename extensions and bracketed video decorations`() {
        val client = createClient()

        val query = client.buildQuery(
            rawTitle = "Artist - Song Name (Official Lyric Video).flac",
            rawArtist = "",
            rawAlbum = "<unknown>",
            durationMs = 215_000L
        )

        assertThat(query).isNotNull()
        assertThat(query!!.artist).isEqualTo("Artist")
        assertThat(query.title).isEqualTo("Song Name")
        assertThat(query.album).isEmpty()
        assertThat(query.durationSec).isEqualTo(215)
    }

    @Test
    fun `parseLyricsPlusPayload parses word syllables into enhanced lrc`() {
        val client = createClient()
        val payload = """
            {
              "type": "Word",
              "lyrics": [
                {
                  "time": 1000,
                  "syllabus": [
                    { "time": 1000, "duration": 400, "text": "Hello ", "isBackground": false },
                    { "time": 1400, "duration": 600, "text": "world", "isBackground": false }
                  ]
                }
              ]
            }
        """.trimIndent()

        val response = client.parseLyricsPlusPayload(payload, "Song", "Artist", "Album", 180.0)

        assertThat(response).isNotNull()
        assertThat(response!!.hasWordSyncedContent).isTrue()
        val parsed = LyricsUtils.parseLyrics(response.syncedLyrics)
        assertThat(parsed.synced).hasSize(1)
        assertThat(parsed.synced!!.single().line).isEqualTo("Hello world")
        assertThat(parsed.synced!!.single().words).hasSize(2)
    }

    @Test
    fun `parseLrcmuxPayload parses word-level timestamps cleanly`() {
        val client = createClient()
        val payload = """
            {
              "track": { "title": "Track", "artist": "Singer", "duration": 190 },
              "meta": { "instrumental": false, "level": "word", "source": { "name": "musixmatch" } },
              "lines": [
                {
                  "start": 2000,
                  "text": "Good morning",
                  "words": [
                    { "text": "Good", "start": 2000, "end": 2500 },
                    { "text": "morning", "start": 2500, "end": 3200 }
                  ]
                }
              ]
            }
        """.trimIndent()

        val response = client.parseLrcmuxPayload(payload, "Track", "Singer", "", 190)

        assertThat(response).isNotNull()
        assertThat(response!!.providerName).isEqualTo("LRCMUX · musixmatch")
        assertThat(response.hasWordSyncedContent).isTrue()
        val parsed = LyricsUtils.parseLyrics(response.syncedLyrics)
        assertThat(parsed.synced!!.single().line).isEqualTo("Good morning")
        assertThat(parsed.synced!!.single().words).hasSize(2)
    }

    @Test
    fun `parsePaxsenixPayload parses syllable JSON into enhanced lrc`() {
        val client = createClient()
        val payload = """
            {
              "type": "Syllable",
              "content": [
                {
                  "timestamp": 1500,
                  "background": false,
                  "text": [
                    { "text": "Hel", "timestamp": 1500, "endtime": 1700, "part": true },
                    { "text": "lo", "timestamp": 1700, "endtime": 2100, "part": false },
                    { "text": "there", "timestamp": 2200, "endtime": 2800, "part": false }
                  ]
                }
              ]
            }
        """.trimIndent()

        val response = client.parsePaxsenixPayload(payload, "Track", "Singer", "Album", 200.0)

        assertThat(response).isNotNull()
        assertThat(response!!.hasWordSyncedContent).isTrue()
        val parsed = LyricsUtils.parseLyrics(response.syncedLyrics)
        assertThat(parsed.synced!!.single().line).isEqualTo("Hello there")
        assertThat(parsed.synced!!.single().words).hasSize(3)
    }

    @Test
    fun `single timing tag per line is not reported as word synced`() {
        val fakeWordSynced = LrcLibResponse(
            id = 42,
            name = "Line Track",
            artistName = "Singer",
            albumName = "Album",
            duration = 180.0,
            plainLyrics = null,
            syncedLyrics = "[00:10.00]<00:10.00>This whole line moves at once<00:14.00>",
            providerName = "LRCLIB"
        )

        assertThat(fakeWordSynced.hasWordSyncedContent).isFalse()
        assertThat(fakeWordSynced.hasSyncedContent).isTrue()
        val parsed = LyricsUtils.parseLyrics(fakeWordSynced.syncedLyrics)
        assertThat(parsed.synced).hasSize(1)
        assertThat(parsed.synced!!.hasRealWordTimings()).isFalse()
    }

    @Test
    fun `provider resolution returns exact source name and url`() {
        assertThat(resolveLyricsProviderName(null)).isEqualTo("LRCLIB")
        assertThat(resolveLyricsProviderName("Better Lyrics")).isEqualTo("Better Lyrics")
        assertThat(resolveLyricsProviderUri("Better Lyrics")).isEqualTo("https://lyrics-api.boidu.dev/")
        assertThat(resolveLyricsProviderUri("Apple Music · Paxsenix")).isEqualTo("https://lyrics.paxsenix.org/")
        assertThat(resolveLyricsProviderUri("LRCMUX · musixmatch")).isEqualTo("https://lrcmux.dev/")
    }

    @Test
    fun `buildBetterLyricsCandidateUrls prioritizes s+a+d cache key before album fallback`() {
        val client = createClient()
        val withDurationAndAlbum = ExternalLyricsProvidersClient.CleanQuery(
            title = "jeans",
            artist = "2hollis",
            album = "boy",
            durationSec = 181
        )
        val urls = client.buildBetterLyricsCandidateUrls(withDurationAndAlbum)
        assertThat(urls).containsExactly(
            "https://lyrics-api.boidu.dev/getLyrics?s=jeans&a=2hollis&d=181",
            "https://lyrics-api.boidu.dev/getLyrics?s=jeans&a=2hollis&d=181&al=boy",
            "https://lyrics-api.boidu.dev/getLyrics?s=jeans&a=2hollis"
        ).inOrder()

        val withoutDuration = withDurationAndAlbum.copy(durationSec = 0)
        assertThat(client.buildBetterLyricsCandidateUrls(withoutDuration)).containsExactly(
            "https://lyrics-api.boidu.dev/getLyrics?s=jeans&a=2hollis",
            "https://lyrics-api.boidu.dev/getLyrics?s=jeans&a=2hollis&al=boy"
        ).inOrder()
    }

    @Test
    fun `parsePaxsenixPayload ignores json null fields and parses background vocals without literal null`() {
        val client = createClient()
        val payload = """
            {
              "type": "Syllable",
              "ttmlContent": null,
              "elrc": null,
              "lrc": null,
              "plain": null,
              "content": [
                {
                  "timestamp": 1000,
                  "background": false,
                  "text": [
                    { "text": "Hello", "timestamp": 1000, "endtime": 1500, "part": false },
                    { "text": "world", "timestamp": 1500, "endtime": 2000, "part": false }
                  ],
                  "backgroundText": [
                    { "text": "(oh", "timestamp": 1200, "endtime": 1500, "part": false },
                    { "text": "yeah)", "timestamp": 1500, "endtime": 1900, "part": false }
                  ]
                },
                {
                  "timestamp": 2500,
                  "background": true,
                  "text": [
                    { "text": "(backing", "timestamp": 2500, "endtime": 2900, "part": false },
                    { "text": "only)", "timestamp": 2900, "endtime": 3300, "part": false }
                  ]
                }
              ]
            }
        """.trimIndent()

        val response = client.parsePaxsenixPayload(payload, "Track", "Artist", "Album", 180.0)

        assertThat(response).isNotNull()
        assertThat(response!!.syncedLyrics).doesNotContain("null")
        val parsed = LyricsUtils.parseLyrics(response.syncedLyrics)
        assertThat(parsed.synced).hasSize(2)
        assertThat(parsed.synced!![0].line).isEqualTo("Hello world")
        assertThat(parsed.synced!![0].background?.text).isEqualTo("(oh yeah)")
        assertThat(parsed.synced!![1].line).isEmpty()
        assertThat(parsed.synced!![1].background?.text).isEqualTo("(backing only)")
    }

    @Test
    fun `parseLrcmuxPayload and parsePaxsenixPayload avoid spaces before punctuation and between CJK`() {
        val client = createClient()
        val lrcmuxPayload = """
            {
              "track": { "title": "Song", "artist": "Artist", "duration": 180 },
              "meta": { "instrumental": false, "level": "word", "source": { "name": "test" } },
              "lines": [
                {
                  "start": 1000,
                  "text": "Ay, 君の",
                  "words": [
                    { "text": "Ay", "start": 1000, "end": 1200 },
                    { "text": ",", "start": 1200, "end": 1300 },
                    { "text": "君", "start": 1300, "end": 1600 },
                    { "text": "の", "start": 1600, "end": 1900 }
                  ]
                }
              ]
            }
        """.trimIndent()
        val paxsenixPayload = """
            {
              "type": "Syllable",
              "ttmlContent": null,
              "elrc": null,
              "content": [
                {
                  "timestamp": 1000,
                  "background": false,
                  "text": [
                    { "text": "Bang", "timestamp": 1000, "endtime": 1200, "part": false },
                    { "text": "!", "timestamp": 1200, "endtime": 1300, "part": false },
                    { "text": "君", "timestamp": 1300, "endtime": 1600, "part": false },
                    { "text": "の", "timestamp": 1600, "endtime": 1900, "part": false }
                  ]
                }
              ]
            }
        """.trimIndent()

        val lrcmuxParsed = LyricsUtils.parseLyrics(
            client.parseLrcmuxPayload(lrcmuxPayload, "Song", "Artist", "", 180)!!.syncedLyrics
        )
        val paxsenixParsed = LyricsUtils.parseLyrics(
            client.parsePaxsenixPayload(paxsenixPayload, "Song", "Artist", "", 180.0)!!.syncedLyrics
        )

        assertThat(lrcmuxParsed.synced!!.single().line).isEqualTo("Ay, 君の")
        assertThat(paxsenixParsed.synced!!.single().line).isEqualTo("Bang! 君の")
    }
}
