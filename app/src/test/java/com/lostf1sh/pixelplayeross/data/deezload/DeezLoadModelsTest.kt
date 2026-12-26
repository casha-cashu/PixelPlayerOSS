package com.lostf1sh.pixelplayeross.data.deezload

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class DeezLoadModelsTest {

    @Test
    fun `quality fromBotLabel strips checkmark and matches prefixes`() {
        assertThat(DeezLoadQuality.fromBotLabel("✅ FLAC (Lossless)")).isEqualTo(DeezLoadQuality.FLAC)
        assertThat(DeezLoadQuality.fromBotLabel("MP3 320 kbps")).isEqualTo(DeezLoadQuality.MP3_320)
        assertThat(DeezLoadQuality.fromBotLabel("  ✅ MP3 128")).isEqualTo(DeezLoadQuality.MP3_128)
        assertThat(DeezLoadQuality.fromBotLabel("Unknown format")).isNull()
    }

    @Test
    fun `zip naming avoids prefix collision between artist-title and album variant`() {
        assertThat(DeezLoadZipNaming.fromBotLabel("✅ 01. Artist - Title (Album).flac"))
            .isEqualTo(DeezLoadZipNaming.NUM_ARTIST_TITLE_ALBUM)
        assertThat(DeezLoadZipNaming.fromBotLabel("✅ 01. Artist - Title.mp3"))
            .isEqualTo(DeezLoadZipNaming.NUM_ARTIST_TITLE)
        assertThat(DeezLoadZipNaming.fromBotLabel("01. Title.mp3"))
            .isEqualTo(DeezLoadZipNaming.NUM_TITLE)
        assertThat(DeezLoadZipNaming.fromBotLabel("Artist - Title (01).flac"))
            .isEqualTo(DeezLoadZipNaming.ARTIST_TITLE_NUM)
        assertThat(DeezLoadZipNaming.fromBotLabel("Artist - Title.mp3"))
            .isEqualTo(DeezLoadZipNaming.ARTIST_TITLE)
    }
}
