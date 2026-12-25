package com.lostf1sh.pixelplayeross.data.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable

/**
 * Data model for song lyrics.
 *
 * @param plain List of plain-text lines (unsynced).
 * @param synced List of (milliseconds, line) pairs for synced lyrics.
 * @param areFromRemote Indicates whether the lyrics were fetched from a remote source.
 * @param remoteProvider Name of the remote lyrics provider, if known.
 */
@Immutable
@Serializable
data class Lyrics(
    val plain: List<String>? = null,
    val synced: List<SyncedLine>? = null,
    val areFromRemote: Boolean = false,
    val remoteProvider: String? = null,
    val isAiTranslated: Boolean = false
)

fun List<SyncedWord>?.hasDistinctWordTimings(): Boolean {
    val items = this ?: return false
    if (items.size < 2) return false
    val firstTime = items[0].time
    for (i in 1 until items.size) {
        if (items[i].time != firstTime) return true
    }
    return false
}

fun SyncedLine.hasRealWordTimings(): Boolean =
    words.hasDistinctWordTimings() || background?.words.hasDistinctWordTimings()

fun List<SyncedLine>.hasRealWordTimings(): Boolean =
    any { it.hasRealWordTimings() }

/**
 * Returns true when this lyrics object was AI-translated OR when at least half of non-blank lines
 * carry a translation matching the target script (so English backing-vocal / overlay lines paired
 * by identical LRC timestamp are not mistaken for e.g. a Russian translation).
 */
fun Lyrics.hasSubstantialTranslation(targetLanguageCode: String? = java.util.Locale.getDefault().language): Boolean {
    if (isAiTranslated) return true

    val syncedLines = synced
    if (!syncedLines.isNullOrEmpty()) {
        val nonBlankCount = syncedLines.count { it.line.isNotBlank() }
        if (nonBlankCount == 0) return false
        val translatedLines = syncedLines
            .filter { it.line.isNotBlank() && !it.translation.isNullOrBlank() }
            .mapNotNull { it.translation }
        val enoughLines = if (nonBlankCount <= 2) {
            translatedLines.size == nonBlankCount
        } else {
            translatedLines.size * 2 >= nonBlankCount
        }
        if (!enoughLines) return false
        return matchesTargetLanguageScript(translatedLines, targetLanguageCode)
    }
    val plainLines = plain
    if (!plainLines.isNullOrEmpty()) {
        val nonBlankCount = plainLines.count { it.isNotBlank() }
        if (nonBlankCount == 0) return false
        val translatedLines = plainLines.filter { '\n' in it }.map { it.substringAfter('\n') }
        val enoughLines = if (nonBlankCount <= 2) {
            translatedLines.size == nonBlankCount
        } else {
            translatedLines.size * 2 >= nonBlankCount
        }
        if (!enoughLines) return false
        return matchesTargetLanguageScript(translatedLines, targetLanguageCode)
    }
    return false
}

private fun matchesTargetLanguageScript(samples: List<String>, rawLanguageCode: String?): Boolean {
    val lang = rawLanguageCode?.trim()?.lowercase(java.util.Locale.ROOT)?.substringBefore('-').orEmpty()
    val joined = samples.joinToString(" ")
    if (joined.isBlank()) return false

    return when (lang) {
        "ru", "uk", "be", "bg", "sr", "kk", "ky", "mk" ->
            joined.any { ch -> Character.UnicodeBlock.of(ch) == Character.UnicodeBlock.CYRILLIC }
        "ja" -> joined.any { ch ->
            val block = Character.UnicodeBlock.of(ch)
            block == Character.UnicodeBlock.HIRAGANA ||
                block == Character.UnicodeBlock.KATAKANA ||
                block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS
        }
        "zh" -> joined.any { ch -> Character.UnicodeBlock.of(ch) == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS }
        "ko" -> joined.any { ch -> Character.UnicodeBlock.of(ch) == Character.UnicodeBlock.HANGUL_SYLLABLES }
        "ar", "fa" -> joined.any { ch -> Character.UnicodeBlock.of(ch) == Character.UnicodeBlock.ARABIC }
        "hi" -> joined.any { ch -> Character.UnicodeBlock.of(ch) == Character.UnicodeBlock.DEVANAGARI }
        "th" -> joined.any { ch -> Character.UnicodeBlock.of(ch) == Character.UnicodeBlock.THAI }
        else -> true
    }
}

@Immutable
@Serializable
data class SyncedLine(
    val time: Int,
    val line: String,
    val words: List<SyncedWord>? = null,
    val translation: String? = null,
    val romanization: String? = null,
    /** Singer number from an enhanced-LRC `vN:` prefix or a TTML `ttm:agent`; null when unmarked. */
    val voice: Int? = null,
    /** Backing vocals sung under this line, from a `[bg: …]` line or TTML `x-bg` spans. */
    val background: BackgroundVocals? = null
)

@Serializable
data class BackgroundVocals(
    val text: String,
    val words: List<SyncedWord>? = null
)

@Immutable
@Serializable
data class SyncedWord(
    val time: Int,
    val word: String,
    val startsNewWord: Boolean = true,
    /** When the syllable stops, from a trailing empty LRC tag or a Kugou duration; null when unknown. */
    val endTime: Int? = null
)
