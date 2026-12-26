package com.lostf1sh.pixelplayeross.data.network.lyrics

import com.google.common.truth.Truth.assertThat
import com.lostf1sh.pixelplayeross.utils.LyricsUtils
import org.junit.jupiter.api.Test

class LyricsfileParserTest {

    @Test
    fun `word synced lyricsfile becomes enhanced lrc without losing text`() {
        val lyricsfile = """
            version: '1.0'
            metadata:
              title: 'Test song'
            lines:
              - text: 'Hello: world #1'
                start_ms: 1000
                end_ms: 2400
                words:
                  - text: 'Hel'
                    start_ms: 1000
                    end_ms: 1200
                  - text: 'lo '
                    start_ms: 1200
                    end_ms: 1500
                  - text: 'world #1'
                    start_ms: 1500
                    end_ms: 2400
        """.trimIndent()

        val enhancedLrc = LyricsfileParser.toEnhancedLrc(lyricsfile)
        val parsed = LyricsUtils.parseLyrics(enhancedLrc)

        assertThat(enhancedLrc).isNotNull()
        assertThat(parsed.synced).hasSize(1)
        assertThat(parsed.synced!!.single().line).isEqualTo("Hello: world #1")
        assertThat(parsed.synced!!.single().words!!.map { it.time })
            .containsExactly(1000, 1200, 1500).inOrder()
    }

    @Test
    fun `line synced lyricsfile remains usable when words are absent`() {
        val lyricsfile = """
            version: '1.0'
            lines:
              - text: "It's only a line"
                start_ms: 2500
                end_ms: 4000
        """.trimIndent()

        val enhancedLrc = LyricsfileParser.toEnhancedLrc(lyricsfile)
        val parsed = LyricsUtils.parseLyrics(enhancedLrc)

        assertThat(parsed.synced!!.single().time).isEqualTo(2500)
        assertThat(parsed.synced!!.single().line).isEqualTo("It's only a line")
        assertThat(parsed.synced!!.single().words).isNull()
    }

    @Test
    fun `malformed or empty lyricsfile is ignored`() {
        assertThat(LyricsfileParser.toEnhancedLrc("not: [valid")).isNull()
        assertThat(LyricsfileParser.toEnhancedLrc("version: '1.0'\nlines: []")).isNull()
        assertThat(
            LyricsfileParser.toEnhancedLrc(
                "version: '2.0'\nlines:\n  - text: future\n    start_ms: 0",
            ),
        ).isNull()
    }

    @Test
    fun `empty lines representing instrumental breaks are preserved in enhanced lrc`() {
        val lyricsfile = """
            version: '1.0'
            lines:
              - text: "Line 1"
                start_ms: 1000
                end_ms: 2000
              - text: ''
                start_ms: 2500
                end_ms: 5000
              - text: "Line 2"
                start_ms: 5500
                end_ms: 7000
        """.trimIndent()

        val enhancedLrc = LyricsfileParser.toEnhancedLrc(lyricsfile)
        assertThat(enhancedLrc).isNotNull()
        val parsed = LyricsUtils.parseLyrics(enhancedLrc)

        val synced = checkNotNull(parsed.synced)
        assertThat(synced).hasSize(3)
        assertThat(synced[0].line).isEqualTo("Line 1")
        assertThat(synced[1].time).isEqualTo(2500)
        assertThat(synced[1].line).isEmpty()
        assertThat(synced[2].line).isEqualTo("Line 2")
    }

    @Test
    fun `fast parser handles double quotes, escaped quotes, apostrophes, and colons`() {
        val lyricsfile = """
            version: "1.0"
            metadata:
              title: "Mixed: quotes"
            lines:
              - text: 'I''m here: "now"'
                start_ms: 1000
                end_ms: 2500
                words:
                  - text: "I'm "
                    start_ms: 1000
                    end_ms: 1300
                  - text: "here: "
                    start_ms: 1300
                    end_ms: 1800
                  - text: "\"now\""
                    start_ms: 1800
                    end_ms: 2500
        """.trimIndent()

        val enhancedLrc = LyricsfileParser.toEnhancedLrc(lyricsfile)
        val parsed = LyricsUtils.parseLyrics(enhancedLrc)

        assertThat(parsed.synced).hasSize(1)
        assertThat(parsed.synced!!.single().line).isEqualTo("I'm here: \"now\"")
        assertThat(parsed.synced!!.single().words!!.map { it.time })
            .containsExactly(1000, 1300, 1800).inOrder()
    }

    @Test
    fun `exotic yaml with block scalar falls back to SnakeYAML cleanly`() {
        val lyricsfile = """
            version: '1.0'
            lines:
              - text: |
                  Fallback line
                start_ms: 1200
                end_ms: 3000
        """.trimIndent()

        val enhancedLrc = LyricsfileParser.toEnhancedLrc(lyricsfile)
        val parsed = LyricsUtils.parseLyrics(enhancedLrc)

        assertThat(parsed.synced).hasSize(1)
        assertThat(parsed.synced!!.single().time).isEqualTo(1200)
        assertThat(parsed.synced!!.single().line).contains("Fallback line")
    }

    @Test
    fun `LrcLibResponse fast-paths hasWordSyncedContent and caches preferredLyricsContent`() {
        val wordSynced = LrcLibResponse(
            id = 1,
            name = "jeans",
            artistName = "2hollis",
            albumName = "boy",
            duration = 181.0,
            plainLyrics = "plain",
            syncedLyrics = "[00:01.00]plain",
            lyricsfile = "version: '2.0'\nlines:\n  - text: ignored\n    start_ms: 0",
            hasWordSync = true
        )
        // Fast path returns true from hasWordSync=true without failing on YAML parsing
        assertThat(wordSynced.hasWordSyncedContent).isTrue()

        val lineOnly = LrcLibResponse(
            id = 2,
            name = "jeans",
            artistName = "2hollis",
            albumName = "boy",
            duration = 181.0,
            plainLyrics = "plain",
            syncedLyrics = "[00:01.00]Hello",
            lyricsfile = """
                version: '1.0'
                lines:
                  - text: Hello
                    start_ms: 1000
                    end_ms: 2000
            """.trimIndent(),
            hasWordSync = null
        )
        assertThat(lineOnly.hasWordSyncedContent).isFalse()
        val first = lineOnly.preferredLyricsContent()
        val second = lineOnly.preferredLyricsContent()
        assertThat(first).isEqualTo("[00:01.00]Hello")
        assertThat(second).isSameInstanceAs(first)
    }

    @Test
    fun `fast parser handles zero-indented LRCLIB block YAML list items`() {
        val lyricsfile = """
            version: '1.0'
            metadata:
              title: jeans
              artist: 2hollis
            lines:
            - text: Uh, only, only
              start_ms: 13390
              end_ms: 15063
              words:
              - text: 'Uh, '
                start_ms: 13390
              - text: 'only, '
                start_ms: 13985
              - text: only
                start_ms: 14390
            - text: Only trust two god speeds
              start_ms: 15440
              end_ms: 16700
              words:
              - text: 'Only '
                start_ms: 15440
              - text: 'trust '
                start_ms: 15650
              - text: 'two '
                start_ms: 15900
              - text: 'god '
                start_ms: 16150
              - text: speeds
                start_ms: 16400
            plain: |-
              Uh, only, only
              Only trust two god speeds
        """.trimIndent()

        val enhancedLrc = LyricsfileParser.toEnhancedLrc(lyricsfile)
        val parsed = LyricsUtils.parseLyrics(enhancedLrc)

        assertThat(enhancedLrc).isNotNull()
        val synced = checkNotNull(parsed.synced)
        assertThat(synced).hasSize(2)
        assertThat(synced[0].line).isEqualTo("Uh, only, only")
        assertThat(synced[0].words!!.map { it.time }).containsExactly(13390, 13980, 14390).inOrder()
        assertThat(synced[1].line).isEqualTo("Only trust two god speeds")
        assertThat(synced[1].words!!.map { it.time }).containsExactly(15440, 15650, 15900, 16150, 16400).inOrder()
    }

    @Test
    fun `LrcLibResponse deserialized via Gson Unsafe still computes and caches preferredLyricsContent`() {
        val json = """
            {
              "id": 14908756,
              "name": "jeans",
              "artistName": "2hollis",
              "albumName": "boy",
              "duration": 181.24,
              "plainLyrics": "Only, only",
              "syncedLyrics": "[00:13.39]Only, only",
              "hasWordSync": false
            }
        """.trimIndent()
        val parsed = com.google.gson.Gson().fromJson(json, LrcLibResponse::class.java)
        val first = parsed.preferredLyricsContent()
        val second = parsed.preferredLyricsContent()
        assertThat(first).isEqualTo("[00:13.39]Only, only")
        assertThat(second).isSameInstanceAs(first)

        val emptyJson = """{"id":1,"name":"x","artistName":"y","albumName":"z","duration":10.0}"""
        val empty = com.google.gson.Gson().fromJson(emptyJson, LrcLibResponse::class.java)
        assertThat(empty.preferredLyricsContent()).isNull()
        assertThat(empty.preferredLyricsContent()).isNull()
    }

    @Test
    fun `rawContentFingerprint distinguishes payloads without parsing YAML`() {
        val yamlA = LrcLibResponse(
            id = 1, name = "a", artistName = "b", albumName = "c", duration = 100.0,
            plainLyrics = null, syncedLyrics = null,
            lyricsfile = "version: '9.9'\nlines: [invalid_a]"
        )
        val yamlB = yamlA.copy(lyricsfile = "version: '9.9'\nlines: [invalid_b]")
        val syncedOnly = yamlA.copy(lyricsfile = null, syncedLyrics = "[00:01.00]Line")
        val plainOnly = yamlA.copy(lyricsfile = null, syncedLyrics = null, plainLyrics = "Plain")
        val empty = yamlA.copy(lyricsfile = null, syncedLyrics = null, plainLyrics = null)

        assertThat(yamlA.rawContentFingerprint()).isNotEqualTo(yamlB.rawContentFingerprint())
        assertThat(syncedOnly.rawContentFingerprint()).isEqualTo("[00:01.00]Line".hashCode())
        assertThat(plainOnly.rawContentFingerprint()).isEqualTo("Plain".hashCode())
        assertThat(empty.rawContentFingerprint()).isEqualTo(0)
    }
}
