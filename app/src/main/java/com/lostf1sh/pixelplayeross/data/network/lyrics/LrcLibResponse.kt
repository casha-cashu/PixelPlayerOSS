package com.lostf1sh.pixelplayeross.data.network.lyrics

import androidx.annotation.Keep
import com.google.gson.annotations.SerializedName

/**
 * Represents the response from the LRCLIB API.
 * Contains the song's lyrics in both plain and synced formats.
 */
@Keep
data class LrcLibResponse(
    @SerializedName("id") val id: Int,
    @SerializedName("name") val name: String,
    @SerializedName("artistName") val artistName: String,
    @SerializedName("albumName") val albumName: String,
    @SerializedName("duration") val duration: Double,
    @SerializedName("plainLyrics") val plainLyrics: String?,
    @SerializedName("syncedLyrics") val syncedLyrics: String?,
    @SerializedName("lyricsfile") val lyricsfile: String? = null,
    @SerializedName("hasWordSync") val hasWordSync: Boolean? = null,
    @Transient val providerName: String? = null,
) {
    val hasWordSyncedContent: Boolean
        get() = (!syncedLyrics.isNullOrBlank() && hasEnhancedWordTiming(syncedLyrics)) ||
            (!lyricsfile.isNullOrBlank() && hasWordSync != false &&
                LyricsfileParser.toEnhancedLrc(lyricsfile)?.let(::hasEnhancedWordTiming) == true)

    val hasSyncedContent: Boolean
        get() = !lyricsfile.isNullOrBlank() || hasWordSync == true || !syncedLyrics.isNullOrBlank()

    internal fun preferredLyricsContent(): String? =
        lyricsfile
            ?.takeIf { hasWordSync != false }
            ?.let(LyricsfileParser::toEnhancedLrc)
            ?: syncedLyrics?.takeIf { it.isNotBlank() }
            ?: plainLyrics?.takeIf { it.isNotBlank() }

    companion object {
        // Matches a word timing tag followed by non-whitespace text on the same line, excluding
        // bare trailing end-time tags like `<00:12.80>` at the end of a single-timed line.
        private val WORD_TIMING_START_TAG_REGEX = Regex("""<(\d{1,3}:\d{2}(?:[.:]\d{1,3})?)>[^<\r\n]*?\S""")

        internal fun hasEnhancedWordTiming(lrcText: String): Boolean {
            return lrcText.lineSequence().any { rawLine ->
                val matches = WORD_TIMING_START_TAG_REGEX.findAll(rawLine).iterator()
                if (!matches.hasNext()) return@any false
                val firstTs = matches.next().groupValues[1]
                while (matches.hasNext()) {
                    if (matches.next().groupValues[1] != firstTs) return@any true
                }
                false
            }
        }
    }
}
