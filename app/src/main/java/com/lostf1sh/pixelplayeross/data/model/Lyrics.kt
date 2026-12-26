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
 * Returns true when this lyrics object has displayable translation text.
 * Unlike checking `plain` for `\n` unconditionally, synced lyrics only inspect
 * explicit translation fields so Japanese/CJK romanization does not trigger a false positive.
 */
fun Lyrics.hasDisplayableTranslation(): Boolean {
    val syncedLines = synced
    if (!syncedLines.isNullOrEmpty()) {
        return syncedLines.any {
            !it.translation.isNullOrBlank() || !it.background?.translation.isNullOrBlank()
        }
    }
    val plainLines = plain
    if (!plainLines.isNullOrEmpty()) {
        return isAiTranslated || plainLines.any { entry ->
            '\n' in entry && entry.substringAfter('\n').isNotBlank()
        }
    }
    return false
}

/**
 * Returns a copy with all translations removed while preserving original lines, timings,
 * backing vocals, and romanizations.
 */
fun Lyrics.withoutTranslations(): Lyrics {
    val syncedLines = synced
    if (!syncedLines.isNullOrEmpty()) {
        val strippedSynced = syncedLines.map { line ->
            line.copy(
                translation = null,
                background = line.background?.copy(translation = null)
            )
        }
        val rebuiltPlain = strippedSynced.map { line ->
            buildString {
                append(line.line.ifBlank { line.background?.text.orEmpty() })
                if (!line.romanization.isNullOrEmpty()) {
                    append("\n").append(line.romanization)
                }
            }
        }
        return copy(synced = strippedSynced, plain = rebuiltPlain, isAiTranslated = false)
    }
    val plainLines = plain
    if (!plainLines.isNullOrEmpty()) {
        return copy(plain = plainLines.map { it.substringBefore('\n') }, isAiTranslated = false)
    }
    return copy(isAiTranslated = false)
}

/**
 * Returns true when this lyrics object carries actual non-blank translations distinct from the
 * original lines and matching the target script (so English backing-vocal / overlay lines paired
 * by identical LRC timestamp or empty AI responses are not mistaken for e.g. a Russian translation).
 */
fun Lyrics.hasSubstantialTranslation(targetLanguageCode: String? = java.util.Locale.getDefault().language): Boolean {
    val syncedLines = synced
    if (!syncedLines.isNullOrEmpty()) {
        val nonBlankCount = syncedLines.count { it.line.isNotBlank() || !it.background?.text.isNullOrBlank() }
        if (nonBlankCount == 0) return false
        val translatedLines = buildList {
            for (item in syncedLines) {
                val mainTranslation = item.translation?.trim()
                if (!mainTranslation.isNullOrEmpty() &&
                    !mainTranslation.equals(item.line.trim(), ignoreCase = true) &&
                    (item.background == null || !mainTranslation.equals(item.background.text.trim(), ignoreCase = true))
                ) {
                    add(mainTranslation)
                }
                val bgText = item.background?.text?.trim().orEmpty()
                val bgTranslation = item.background?.translation?.trim()
                if (bgText.isNotEmpty() && !bgTranslation.isNullOrEmpty() &&
                    !bgTranslation.equals(bgText, ignoreCase = true)
                ) {
                    add(bgTranslation)
                }
            }
        }
        if (translatedLines.isEmpty()) return false
        if (isAiTranslated) {
            return matchesTargetLanguageScript(translatedLines, targetLanguageCode)
        }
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
        val translatedLines = plainLines.filter { '\n' in it }.mapNotNull { entry ->
            val orig = entry.substringBefore('\n').trim()
            val extra = entry.substringAfter('\n').trim()
            extra.takeIf { it.isNotEmpty() && !it.equals(orig, ignoreCase = true) }
        }
        if (translatedLines.isEmpty()) return false
        if (isAiTranslated) {
            return matchesTargetLanguageScript(translatedLines, targetLanguageCode)
        }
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

internal fun resolveTargetLanguageCode(rawLanguage: String?): String? {
    val normalized = rawLanguage?.trim()?.lowercase(java.util.Locale.ROOT).orEmpty()
    if (normalized.isEmpty()) return null
    val token = normalized.substringBefore('-').substringBefore('_').trim()
    if (token.length == 2 && token.all { it in 'a'..'z' }) {
        return token
    }
    return when (normalized) {
        "russian", "русский" -> "ru"
        "ukrainian", "українська" -> "uk"
        "belarusian", "беларуская" -> "be"
        "bulgarian", "български" -> "bg"
        "serbian", "српски" -> "sr"
        "kazakh", "қазақ", "қазақша" -> "kk"
        "kyrgyz", "кыргыз", "кыргызча" -> "ky"
        "macedonian", "македонски" -> "mk"
        "japanese", "日本語" -> "ja"
        "chinese", "中文", "汉语", "漢語" -> "zh"
        "korean", "한국어" -> "ko"
        "arabic", "العربية" -> "ar"
        "persian", "farsi", "فارسی" -> "fa"
        "hindi", "हिन्दी" -> "hi"
        "thai", "ไทย" -> "th"
        "english" -> "en"
        else -> token.takeIf { it.isNotEmpty() }
    }
}

internal fun requiresNonLatinTargetScript(rawLanguageCode: String?): Boolean {
    return when (resolveTargetLanguageCode(rawLanguageCode)) {
        "ru", "uk", "be", "bg", "sr", "kk", "ky", "mk",
        "ja", "zh", "ko", "ar", "fa", "hi", "th" -> true
        else -> false
    }
}

internal fun matchesTargetLanguageScript(samples: List<String>, rawLanguageCode: String?): Boolean {
    val lang = resolveTargetLanguageCode(rawLanguageCode).orEmpty()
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
    val words: List<SyncedWord>? = null,
    val translation: String? = null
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
