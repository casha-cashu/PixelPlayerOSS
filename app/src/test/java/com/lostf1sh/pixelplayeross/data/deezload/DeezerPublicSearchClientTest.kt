package com.lostf1sh.pixelplayeross.data.deezload

import com.google.common.truth.Truth.assertThat
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Test

class DeezerPublicSearchClientTest {

    private val client = DeezerPublicSearchClient(OkHttpClient())

    @Test
    fun `looksLikeSupportedMusicUrl matches bare domains and shortlinks`() {
        assertThat(client.looksLikeSupportedMusicUrl("https://deezer.com/track/123456")).isTrue()
        assertThat(client.looksLikeSupportedMusicUrl("https://www.deezer.com/album/999")).isTrue()
        assertThat(client.looksLikeSupportedMusicUrl("https://dzr.page.link/abc123")).isTrue()
        assertThat(client.looksLikeSupportedMusicUrl("https://open.spotify.com/track/xyz")).isTrue()
        assertThat(client.looksLikeSupportedMusicUrl("https://spotify.com/playlist/abc")).isTrue()
        assertThat(client.looksLikeSupportedMusicUrl("https://spotify.app.link/abc")).isTrue()
        assertThat(client.looksLikeSupportedMusicUrl("https://example.com/track/1")).isFalse()
        assertThat(client.looksLikeSupportedMusicUrl("2hollis jeans")).isFalse()
    }

    @Test
    fun `parseBulkEntries strips trailing punctuation, mixes URLs and queries, and deduplicates`() {
        val raw = """
            Check https://deezer.com/track/111, and https://open.spotify.com/track/222).
            https://deezer.com/track/111
            https://dzr.page.link/short!
            2hollis - jeans
            2hollis - jeans
        """.trimIndent()

        val entries = client.parseBulkEntries(raw)

        assertThat(entries).containsExactly(
            "https://deezer.com/track/111" to true,
            "https://open.spotify.com/track/222" to true,
            "https://dzr.page.link/short!" to true,
            "2hollis - jeans" to false,
        ).inOrder()
    }

    @Test
    fun `parseSearchResponse handles json null fields without returning literal null strings`() {
        val body = """
            {
              "data": [
                {
                  "id": 42,
                  "title": "Mirage",
                  "duration": 210,
                  "link": null,
                  "artist": {"name": "null"},
                  "album": {"title": "Night", "cover_medium": null, "cover": "null"}
                },
                {
                  "id": 43,
                  "title": "null"
                }
              ]
            }
        """.trimIndent()

        val items = client.parseSearchResponse(body, DeezLoadSearchKind.TRACK)

        assertThat(items).hasSize(1)
        val item = items.first()
        assertThat(item.id).isEqualTo("42")
        assertThat(item.title).isEqualTo("Mirage")
        assertThat(item.subtitle).isEqualTo("Night")
        assertThat(item.artworkUrl).isNull()
        assertThat(item.deezerUrl).isEqualTo("https://www.deezer.com/track/42")
    }

    @Test
    fun `parseSearchResponse parses album, playlist, and artist payloads`() {
        val album = client.parseSearchResponse(
            """{"data":[{"id":1,"title":"LP","artist":{"name":"Band"},"nb_tracks":10,"cover_medium":"https://img/a.jpg","link":"https://www.deezer.com/album/1"}]}""",
            DeezLoadSearchKind.ALBUM
        ).single()
        assertThat(album.subtitle).isEqualTo("Band · 10 tracks")
        assertThat(album.trackCount).isEqualTo(10)

        val playlist = client.parseSearchResponse(
            """{"data":[{"id":2,"title":"Mix","user":{"name":"DJ"},"nb_tracks":5,"picture_medium":"https://img/p.jpg","link":"https://www.deezer.com/playlist/2"}]}""",
            DeezLoadSearchKind.PLAYLIST
        ).single()
        assertThat(playlist.subtitle).isEqualTo("DJ · 5 tracks")
        assertThat(playlist.artworkUrl).isEqualTo("https://img/p.jpg")

        val artist = client.parseSearchResponse(
            """{"data":[{"id":3,"name":"Solo","nb_album":4,"nb_fan":99,"picture_medium":"https://img/ar.jpg","link":"https://www.deezer.com/artist/3"}]}""",
            DeezLoadSearchKind.ARTIST
        ).single()
        assertThat(artist.title).isEqualTo("Solo")
        assertThat(artist.subtitle).isEqualTo("4 albums · 99 fans")
    }
}
