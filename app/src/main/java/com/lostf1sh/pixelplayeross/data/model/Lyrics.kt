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
    val remoteProvider: String? = null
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
