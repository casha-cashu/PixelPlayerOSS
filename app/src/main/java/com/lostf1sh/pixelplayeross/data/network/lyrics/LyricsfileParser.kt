package com.lostf1sh.pixelplayeross.data.network.lyrics

import java.util.Locale
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor

/** Converts LRCLIB's open Lyricsfile YAML payload into the enhanced-LRC format we persist. */
internal object LyricsfileParser {
    private const val MAX_LYRICSFILE_CODE_POINTS = 1_000_000
    private const val MAX_LINES = 10_000
    private const val MAX_WORDS_PER_LINE = 2_000

    private fun newYaml(): Yaml {
        val options = LoaderOptions().apply {
            codePointLimit = MAX_LYRICSFILE_CODE_POINTS
            maxAliasesForCollections = 0
            nestingDepthLimit = 20
            isAllowDuplicateKeys = false
        }
        return Yaml(SafeConstructor(options))
    }

    fun toEnhancedLrc(rawLyricsfile: String?): String? {
        val source = rawLyricsfile?.takeIf { it.isNotBlank() } ?: return null
        when (val fast = parseFastBlockYaml(source)) {
            is FastParseResult.Parsed -> return fast.enhancedLrc
            FastParseResult.UnsupportedVersion -> return null
            FastParseResult.Fallback -> Unit
        }
        val root = runCatching { newYaml().load<Any?>(source) }.getOrNull() as? Map<*, *>
            ?: return null
        // Lyricsfile is still a draft. Refuse unknown versions instead of silently
        // interpreting a future, potentially incompatible schema as version 1.0.
        if (root["version"]?.toString() != "1.0") return null
        val lines = (root["lines"] as? List<*>)
            ?.take(MAX_LINES)
            .orEmpty()

        return lines.mapNotNull(::parseLine)
            .takeIf { it.isNotEmpty() }
            ?.joinToString("\n")
    }

    private sealed interface FastParseResult {
        data class Parsed(val enhancedLrc: String?) : FastParseResult
        data object UnsupportedVersion : FastParseResult
        data object Fallback : FastParseResult
    }

    /**
     * Fast streaming parser for LRCLIB's standard block-YAML Lyricsfile v1.0 payloads.
     * Avoids SnakeYAML's heavy reflection/allocation overhead during multi-result picker searches.
     * Returns [FastParseResult.Fallback] on any exotic YAML construct so SnakeYAML handles it.
     */
    private fun parseFastBlockYaml(source: String): FastParseResult {
        if (source.length > MAX_LYRICSFILE_CODE_POINTS) return FastParseResult.Fallback

        var version: String? = null
        var section: String? = null
        var linesIndent = -1
        var lineItemIndent = -1
        var linePropIndent = -1
        var wordsIndent = -1
        var wordItemIndent = -1
        var wordPropIndent = -1

        var curLineText: String? = null
        var curLineStartMs: Int? = null
        var curLineEndMs: Int? = null
        var curWords: MutableList<TimedWord>? = null
        var inLine = false

        var curWordText: String? = null
        var curWordStartMs: Int? = null
        var curWordEndMs: Int? = null
        var inWord = false

        val outLines = ArrayList<String>(64)

        fun flushWord() {
            if (!inWord) return
            val wt = curWordText
            val ws = curWordStartMs
            if (!wt.isNullOrEmpty() && ws != null) {
                val list = curWords ?: ArrayList<TimedWord>(8).also { curWords = it }
                if (list.size < MAX_WORDS_PER_LINE) {
                    list.add(TimedWord(startMs = ws, endMs = curWordEndMs, text = wt))
                }
            }
            curWordText = null
            curWordStartMs = null
            curWordEndMs = null
            inWord = false
        }

        fun flushLine() {
            flushWord()
            if (!inLine) return
            if (outLines.size < MAX_LINES) {
                val text = curLineText?.sanitizeLineText().orEmpty()
                val rawWords = curWords
                val words = if (!rawWords.isNullOrEmpty()) {
                    if (rawWords.last().endMs == null && curLineEndMs != null) {
                        rawWords[rawWords.lastIndex] = rawWords.last().copy(endMs = curLineEndMs)
                    }
                    rawWords
                } else {
                    emptyList()
                }
                val startMs = curLineStartMs ?: words.firstOrNull()?.startMs
                if (startMs != null) {
                    val content = if (words.isNotEmpty()) buildWordSyncedContent(text, words) else text
                    outLines.add("[${formatTimestamp(startMs)}]$content")
                }
            }
            curLineText = null
            curLineStartMs = null
            curLineEndMs = null
            curWords = null
            inLine = false
            wordsIndent = -1
            wordItemIndent = -1
            wordPropIndent = -1
        }

        var pos = 0
        val len = source.length
        while (pos < len) {
            var nl = source.indexOf('\n', pos)
            if (nl == -1) nl = len
            val rawEnd = if (nl > pos && source[nl - 1] == '\r') nl - 1 else nl
            val lineStart = pos
            pos = nl + 1

            var indent = 0
            while (lineStart + indent < rawEnd) {
                val ch = source[lineStart + indent]
                if (ch == ' ') {
                    indent++
                } else if (ch == '\t') {
                    return FastParseResult.Fallback
                } else {
                    break
                }
            }
            val contentStart = lineStart + indent
            if (contentStart >= rawEnd) continue
            val first = source[contentStart]
            if (first == '#') continue

            // Ignore document markers only if unexpected -> fallback to SnakeYAML
            if (indent == 0 && (source.regionMatches(contentStart, "---", 0, 3) || source.regionMatches(contentStart, "...", 0, 3))) {
                return FastParseResult.Fallback
            }

            // Check if this is a list item (`- ...` or `-`). Note: LRCLIB serializes `lines:` items
            // with 0-space indentation (`- text:` at indent 0), so handle those before top-level keys.
            val isListItem = first == '-' && (contentStart + 1 == rawEnd || source[contentStart + 1] == ' ')
            if (indent == 0 && !(section == "lines" && isListItem)) {
                flushLine()
                val colon = source.indexOf(':', contentStart)
                if (colon == -1 || colon >= rawEnd) return FastParseResult.Fallback
                val key = source.substring(contentStart, colon).trim()
                val rawVal = source.substring(colon + 1, rawEnd)
                section = key
                when (key) {
                    "version" -> {
                        if (version != null) return FastParseResult.Fallback
                        val parsed = parseYamlScalar(rawVal) ?: return FastParseResult.Fallback
                        version = parsed
                        if (parsed != "1.0") return FastParseResult.UnsupportedVersion
                    }
                    "lines" -> {
                        val trimmedVal = rawVal.trim()
                        if (trimmedVal.isNotEmpty() && !trimmedVal.startsWith("#")) {
                            // e.g. `lines: []`
                            if (trimmedVal == "[]") {
                                linesIndent = 0
                            } else {
                                return FastParseResult.Fallback
                            }
                        } else {
                            linesIndent = 0
                        }
                    }
                    "plain" -> {
                        // Top-level plain-text block (`plain: |-`) is ignored by toEnhancedLrc.
                        val tv = rawVal.trim()
                        if (tv.isNotEmpty() && (tv[0] == '&' || tv[0] == '*')) {
                            return FastParseResult.Fallback
                        }
                    }
                    else -> {
                        // metadata or other top-level keys: reject anchors/block scalars
                        val tv = rawVal.trim()
                        if (tv.isNotEmpty() && (tv[0] == '&' || tv[0] == '*' || tv[0] == '|' || tv[0] == '>')) {
                            return FastParseResult.Fallback
                        }
                    }
                }
                continue
            }

            if (section != "lines") {
                // Skip nested metadata or top-level `plain: |-` block content.
                if (section != "plain" && (first == '&' || first == '*')) return FastParseResult.Fallback
                continue
            }

            if (linesIndent == -1) return FastParseResult.Fallback

            if (isListItem) {
                val afterDash = if (contentStart + 1 < rawEnd) contentStart + 2 else rawEnd
                if (lineItemIndent == -1 || indent == lineItemIndent) {
                    flushLine()
                    lineItemIndent = indent
                    inLine = true
                    var ks = afterDash
                    while (ks < rawEnd && source[ks] == ' ') ks++
                    if (ks < rawEnd) {
                        val colon = source.indexOf(':', ks)
                        if (colon == -1 || colon >= rawEnd) return FastParseResult.Fallback
                        val key = source.substring(ks, colon).trim()
                        val rawVal = source.substring(colon + 1, rawEnd)
                        linePropIndent = ks - lineStart
                        when (key) {
                            "text" -> curLineText = parseYamlScalar(rawVal) ?: return FastParseResult.Fallback
                            "start_ms" -> curLineStartMs = parseYamlScalar(rawVal)?.toLongOrNull()?.takeIf { it in 0..Int.MAX_VALUE.toLong() }?.toInt()
                                ?: return FastParseResult.Fallback
                            "end_ms" -> {
                                val s = parseYamlScalar(rawVal) ?: return FastParseResult.Fallback
                                curLineEndMs = if (s.isEmpty() || s == "null" || s == "~") null
                                else s.toLongOrNull()?.takeIf { it in 0..Int.MAX_VALUE.toLong() }?.toInt() ?: return FastParseResult.Fallback
                            }
                            "words" -> {
                                val tv = rawVal.trim()
                                if (tv.isNotEmpty() && tv != "[]" && !tv.startsWith("#")) return FastParseResult.Fallback
                                wordsIndent = linePropIndent
                            }
                            else -> Unit
                        }
                    }
                    continue
                }
                if (wordsIndent != -1 && indent >= wordsIndent && (wordItemIndent == -1 || indent == wordItemIndent)) {
                    flushWord()
                    wordItemIndent = indent
                    inWord = true
                    var ks = afterDash
                    while (ks < rawEnd && source[ks] == ' ') ks++
                    if (ks < rawEnd) {
                        val colon = source.indexOf(':', ks)
                        if (colon == -1 || colon >= rawEnd) return FastParseResult.Fallback
                        val key = source.substring(ks, colon).trim()
                        val rawVal = source.substring(colon + 1, rawEnd)
                        wordPropIndent = ks - lineStart
                        when (key) {
                            "text" -> curWordText = parseYamlScalar(rawVal) ?: return FastParseResult.Fallback
                            "start_ms" -> curWordStartMs = parseYamlScalar(rawVal)?.toLongOrNull()?.takeIf { it in 0..Int.MAX_VALUE.toLong() }?.toInt()
                                ?: return FastParseResult.Fallback
                            "end_ms" -> {
                                val s = parseYamlScalar(rawVal) ?: return FastParseResult.Fallback
                                curWordEndMs = if (s.isEmpty() || s == "null" || s == "~") null
                                else s.toLongOrNull()?.takeIf { it in 0..Int.MAX_VALUE.toLong() }?.toInt() ?: return FastParseResult.Fallback
                            }
                            else -> Unit
                        }
                    }
                    continue
                }
                return FastParseResult.Fallback
            }

            // Key-value property inside current word or current line
            val colon = source.indexOf(':', contentStart)
            if (colon == -1 || colon >= rawEnd) return FastParseResult.Fallback
            val key = source.substring(contentStart, colon).trim()
            val rawVal = source.substring(colon + 1, rawEnd)

            if (inWord && indent == wordPropIndent) {
                when (key) {
                    "text" -> curWordText = parseYamlScalar(rawVal) ?: return FastParseResult.Fallback
                    "start_ms" -> curWordStartMs = parseYamlScalar(rawVal)?.toLongOrNull()?.takeIf { it in 0..Int.MAX_VALUE.toLong() }?.toInt()
                        ?: return FastParseResult.Fallback
                    "end_ms" -> {
                        val s = parseYamlScalar(rawVal) ?: return FastParseResult.Fallback
                        curWordEndMs = if (s.isEmpty() || s == "null" || s == "~") null
                        else s.toLongOrNull()?.takeIf { it in 0..Int.MAX_VALUE.toLong() }?.toInt() ?: return FastParseResult.Fallback
                    }
                    else -> Unit
                }
                continue
            }

            if (inLine && (linePropIndent == -1 || indent == linePropIndent)) {
                flushWord()
                linePropIndent = indent
                when (key) {
                    "text" -> curLineText = parseYamlScalar(rawVal) ?: return FastParseResult.Fallback
                    "start_ms" -> curLineStartMs = parseYamlScalar(rawVal)?.toLongOrNull()?.takeIf { it in 0..Int.MAX_VALUE.toLong() }?.toInt()
                        ?: return FastParseResult.Fallback
                    "end_ms" -> {
                        val s = parseYamlScalar(rawVal) ?: return FastParseResult.Fallback
                        curLineEndMs = if (s.isEmpty() || s == "null" || s == "~") null
                        else s.toLongOrNull()?.takeIf { it in 0..Int.MAX_VALUE.toLong() }?.toInt() ?: return FastParseResult.Fallback
                    }
                    "words" -> {
                        val tv = rawVal.trim()
                        if (tv.isNotEmpty() && tv != "[]" && !tv.startsWith("#")) return FastParseResult.Fallback
                        wordsIndent = indent
                    }
                    else -> Unit
                }
                continue
            }

            return FastParseResult.Fallback
        }

        flushLine()
        if (version != "1.0") {
            return if (version != null) FastParseResult.UnsupportedVersion else FastParseResult.Fallback
        }
        return FastParseResult.Parsed(outLines.takeIf { it.isNotEmpty() }?.joinToString("\n"))
    }

    /**
     * Parses a single-line YAML scalar (single-quoted, double-quoted, or plain).
     * Returns null when the value needs full YAML parsing (e.g. block scalars, anchors, escapes).
     */
    private fun parseYamlScalar(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        val first = trimmed[0]
        if (first == '|' || first == '>' || first == '&' || first == '*' || first == '{' || first == '[' || first == '!') {
            return null
        }
        if (first == '\'') {
            val sb = StringBuilder(trimmed.length)
            var i = 1
            while (i < trimmed.length) {
                val ch = trimmed[i]
                if (ch == '\'') {
                    if (i + 1 < trimmed.length && trimmed[i + 1] == '\'') {
                        sb.append('\'')
                        i += 2
                    } else {
                        val rest = trimmed.substring(i + 1).trim()
                        if (rest.isNotEmpty() && !rest.startsWith("#")) return null
                        return sb.toString()
                    }
                } else {
                    sb.append(ch)
                    i++
                }
            }
            return null
        }
        if (first == '"') {
            val sb = StringBuilder(trimmed.length)
            var i = 1
            while (i < trimmed.length) {
                val ch = trimmed[i]
                if (ch == '\\') {
                    if (i + 1 >= trimmed.length) return null
                    when (val esc = trimmed[i + 1]) {
                        '"' -> sb.append('"')
                        '\\' -> sb.append('\\')
                        '/' -> sb.append('/')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        '0' -> sb.append('\u0000')
                        else -> return null
                    }
                    i += 2
                } else if (ch == '"') {
                    val rest = trimmed.substring(i + 1).trim()
                    if (rest.isNotEmpty() && !rest.startsWith("#")) return null
                    return sb.toString()
                } else {
                    sb.append(ch)
                    i++
                }
            }
            return null
        }
        // Plain scalar: strip trailing ` # comment` if present
        val commentIdx = trimmed.indexOf(" #")
        return if (commentIdx >= 0) trimmed.substring(0, commentIdx).trimEnd() else trimmed
    }

    private fun parseLine(rawLine: Any?): String? {
        val line = rawLine as? Map<*, *> ?: return null
        val text = line["text"]?.toString()?.sanitizeLineText().orEmpty()
        val lineEndMs = line["end_ms"].asMilliseconds()
        val rawWords = (line["words"] as? List<*>)
            ?.take(MAX_WORDS_PER_LINE)
            .orEmpty()
        val words = rawWords.mapNotNull(::parseWord).let { parsed ->
            if (parsed.isNotEmpty() && parsed.last().endMs == null && lineEndMs != null) {
                parsed.dropLast(1) + parsed.last().copy(endMs = lineEndMs)
            } else {
                parsed
            }
        }
        val startMs = line["start_ms"].asMilliseconds()
            ?: words.firstOrNull()?.startMs
            ?: return null

        val content = if (words.isNotEmpty()) {
            buildWordSyncedContent(text, words)
        } else {
            text
        }
        return "[${formatTimestamp(startMs)}]$content"
    }

    /**
     * Lyricsfile's line text is canonical; word entries from some providers omit punctuation or
     * surrounding spaces. Place timing tags at the matching word positions in that canonical text
     * so enhanced-LRC playback keeps both timing and the exact visible lyric.
     */
    private fun buildWordSyncedContent(text: String, words: List<TimedWord>): String {
        if (text.isNotBlank()) {
            val aligned = StringBuilder()
            var cursor = 0
            var allWordsAligned = true
            for ((index, word) in words.withIndex()) {
                val token = word.text.sanitizeLineText().trim()
                if (token.isEmpty()) continue
                val position = text.indexOf(token, startIndex = cursor)
                if (position < cursor) {
                    allWordsAligned = false
                    break
                }
                val nextStartMs = words.drop(index + 1).firstOrNull { it.text.trim().isNotEmpty() }?.startMs
                val endTag = word.endMs
                    ?.takeIf { endMs -> endMs > word.startMs && (nextStartMs == null || nextStartMs > endMs) }
                    ?.let { "<${formatTimestamp(it)}>" }
                    .orEmpty()
                aligned.append(text, cursor, position)
                aligned.append('<').append(formatTimestamp(word.startMs)).append('>')
                aligned.append(token).append(endTag)
                cursor = position + token.length
            }
            if (allWordsAligned && aligned.isNotEmpty()) {
                aligned.append(text, cursor, text.length)
                return aligned.toString()
            }
        }

        return words.mapIndexed { index, word ->
            val nextStartMs = words.getOrNull(index + 1)?.startMs
            val endTag = word.endMs
                ?.takeIf { endMs -> endMs > word.startMs && (nextStartMs == null || nextStartMs > endMs) }
                ?.let { "<${formatTimestamp(it)}>" }
                .orEmpty()
            "<${formatTimestamp(word.startMs)}>${word.text.sanitizeLineText()}$endTag"
        }.joinToString(separator = "")
    }

    private fun parseWord(rawWord: Any?): TimedWord? {
        val word = rawWord as? Map<*, *> ?: return null
        val text = word["text"]?.toString()?.takeIf { it.isNotEmpty() } ?: return null
        val startMs = word["start_ms"].asMilliseconds() ?: return null
        val endMs = word["end_ms"].asMilliseconds()
        return TimedWord(startMs = startMs, endMs = endMs, text = text)
    }

    private fun Any?.asMilliseconds(): Int? {
        val value = when (this) {
            is Number -> toLong()
            is String -> toLongOrNull()
            else -> null
        } ?: return null
        return value.takeIf { it in 0..Int.MAX_VALUE.toLong() }?.toInt()
    }

    private fun String.sanitizeLineText(): String =
        replace('\r', ' ').replace('\n', ' ')

    private fun formatTimestamp(timeMs: Int): String {
        val totalSeconds = timeMs / 1_000
        val minutes = totalSeconds / 60
        val seconds = totalSeconds % 60
        val hundredths = (timeMs % 1_000) / 10
        return String.format(Locale.US, "%02d:%02d.%02d", minutes, seconds, hundredths)
    }

    private data class TimedWord(
        val startMs: Int,
        val endMs: Int?,
        val text: String,
    )
}
