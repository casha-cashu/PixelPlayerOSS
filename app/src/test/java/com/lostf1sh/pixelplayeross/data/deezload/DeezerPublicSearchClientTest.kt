package com.lostf1sh.pixelplayeross.data.deezload

import com.google.common.truth.Truth.assertThat
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Test

class DeezerPublicSearchClientTest {

    private val client = DeezerPublicSearchClient(OkHttpClient())

    @Test
    fun `parseSearchResponse parses track catalog items`() {
        val json = """
            {
              "data": [
                {
                  "id": 3135556,
                  "title": "Harder, Better, Faster, Stronger",
                  "link": "https://www.deezer.com/track/3135556",
                  "duration": 224,
                  "artist": { "name": "Daft Punk" },
                  "album": {
                    "title": "Discovery",
                    "cover_medium": "https://cdn-images.dzcdn.net/images/cover/abc/250x250.jpg"
                  }
                }
              ]
            }
        """.trimIndent()

        val results = client.parseSearchResponse(json, DeezLoadSearchKind.TRACK)
        assertThat(results).hasSize(1)
        assertThat(results.single().title).isEqualTo("Harder, Better, Faster, Stronger")
        assertThat(results.single().subtitle).isEqualTo("Daft Punk · Discovery")
        assertThat(results.single().deezerUrl).isEqualTo("https://www.deezer.com/track/3135556")
    }

    @Test
    fun `parseBulkEntries extracts mixed links and plain track queries`() {
        val bulk = """
            https://www.deezer.com/track/111
            Daft Punk - Instant Crush
            Check out https://open.spotify.com/album/222
            https://www.deezer.com/track/111
        """.trimIndent()

        val parsed = client.parseBulkEntries(bulk)
        assertThat(parsed).containsExactly(
            "https://www.deezer.com/track/111" to true,
            "Daft Punk - Instant Crush" to false,
            "https://open.spotify.com/album/222" to true
        ).inOrder()
    }

    @Test
    fun `bot quality and zip naming label parsers match live deezload2bot buttons`() {
        assertThat(DeezLoadQuality.fromBotLabel("FLAC ✅")).isEqualTo(DeezLoadQuality.FLAC)
        assertThat(DeezLoadQuality.fromBotLabel("MP3 320")).isEqualTo(DeezLoadQuality.MP3_320)
        assertThat(DeezLoadQuality.fromBotLabel("MP3 128")).isEqualTo(DeezLoadQuality.MP3_128)

        assertThat(DeezLoadZipNaming.fromBotLabel("01. Artist - Title.mp3 ✅"))
            .isEqualTo(DeezLoadZipNaming.NUM_ARTIST_TITLE)
        assertThat(DeezLoadZipNaming.fromBotLabel("01. Artist - Title (Album).mp3"))
            .isEqualTo(DeezLoadZipNaming.NUM_ARTIST_TITLE_ALBUM)
        assertThat(DeezLoadZipNaming.fromBotLabel("Artist - Title (01).mp3"))
            .isEqualTo(DeezLoadZipNaming.ARTIST_TITLE_NUM)
    }
}
