package com.derricklee.ankidict

/**
 * .srt / .vtt / .ass subtitle parser -> cues (design §5 M5/M7; .ass added by
 * spike 007a 2026-11-23 — Jimaku/fansub rips ship ASS and shipped code stored
 * 0 cues on them). Deliberately dependency-free:
 * the repo carries zero new runtime deps (AppIo.kt header). Handles CRLF, BOM, VTT
 * headers/NOTE blocks, inline <i>/<b>/<font>/<c> tags, "<00:01:02.345>" timing tags,
 * alt timestamps (arrows), and dot-vs-comma ms separators. ASS: [Events] Format
 * column order (default order when absent), Dialogue rows only (Comment etc.
 * ignored), comma-bearing Text fields, {\...} override blocks, \N/\h line breaks.
 */
object SubtitleParser {

    data class RawCue(val startMs: Long, val endMs: Long, val textLines: List<String>)

    fun parse(fileName: String, content: String): List<SubtitleCue> =
        toCues(
            if (looksLikeAss(content)) parseAss(content)
            else if (looksLikeVtt(content)) parseVtt(content)
            else parseSrt(content)
        )

    private fun looksLikeAss(content: String): Boolean =
        content.trimStart('\uFEFF').replace("\r\n", "\n").let {
            it.trimStart().startsWith("[Script Info]") || it.contains("\n[Events]")
        }

    private fun looksLikeVtt(content: String): Boolean =
        content.trimStart('\uFEFF').startsWith("WEBVTT")

    private fun toCues(raw: List<RawCue>): List<SubtitleCue> = raw.mapNotNull { r ->
        val text = cleanLines(r.textLines)
        if (text.isBlank()) null else SubtitleCue(r.startMs, r.endMs, text)
    }

    /** cue text normalization: strip timing/format tags, decode HTML entities, join multi-line cues. */
    fun cleanLines(lines: List<String>): String = lines
        .joinToString(" ") { stripTags(it) }
        .let { decodeHtmlEntities(it) }
        // Subtitle files carry invisible formatting controls (bidi isolates U+202A-E,
        // direction marks, zero-widths, BOMs) either raw OR as HTML entities (&lrm;,
        // &rlm;, &#8206;, &#x200E;). Strip after entity decoding so both forms vanish
        // before tokenization/matching. NB: keep escapes ASCII-only in source.
        .replace(INVISIBLE_REGEX, "")
        .trim()
        .replace(Regex("\\s+"), " ")

    /**
     * Strips named/numeric HTML direction-mark entities (`&lrm;`, `&rlm;`, `&zwnj;`, `&zwj;`,
     * `&#8206;`, `&#x200E;`, etc.) and invisible Unicode bidi/zero-width controls from stored
     * sentences/cues (used by the one-time corpus cleanup migration).
     */
    fun stripBidiEntitiesAndControls(text: String): String = text
        .replace(BIDI_ENTITY_REGEX, "")
        .replace(NUMERIC_ENTITY_REGEX) { m ->
            val cp = parseEntityCodePoint(m)
            if (cp != null && isInvisibleControl(cp)) "" else m.value
        }
        .replace(INVISIBLE_REGEX, "")

    /** Decodes HTML named + numeric entities common in SRT/VTT/Netflix subtitle files. */
    fun decodeHtmlEntities(text: String): String {
        if (!text.contains('&')) return text
        return text
            .replace(BIDI_ENTITY_REGEX, "")
            .replace(NAMED_ENTITY_REGEX) { m ->
                when (m.groupValues[1].lowercase()) {
                    "nbsp" -> " "
                    "amp" -> "&"
                    "lt" -> "<"
                    "gt" -> ">"
                    "quot" -> "\""
                    "apos" -> "'"
                    else -> m.value
                }
            }
            .replace(NUMERIC_ENTITY_REGEX) { m ->
                val cp = parseEntityCodePoint(m)
                if (cp != null && Character.isValidCodePoint(cp)) String(Character.toChars(cp)) else m.value
            }
    }

    private fun parseEntityCodePoint(match: MatchResult): Int? {
        val hex = match.groupValues[1]
        val dec = match.groupValues[2]
        return when {
            hex.isNotEmpty() -> hex.toIntOrNull(16)
            dec.isNotEmpty() -> dec.toIntOrNull(10)
            else -> null
        }
    }

    private fun isInvisibleControl(cp: Int): Boolean =
        cp in 0x200B..0x200F || cp in 0x202A..0x202E || cp == 0x2060 || cp in 0x2066..0x2069 || cp == 0xFEFF

    private val INVISIBLE_REGEX = Regex(
        "[\\u200B\\u200C\\u200D\\u200E\\u200F\\u202A-\\u202E\\u2060\\u2066-\\u2069\\uFEFF]",
    )
    private val BIDI_ENTITY_REGEX = Regex("(?i)&(?:lrm|rlm|zwnj|zwj);")
    private val NAMED_ENTITY_REGEX = Regex("(?i)&(nbsp|amp|lt|gt|quot|apos);")
    private val NUMERIC_ENTITY_REGEX = Regex("&#(?:[xX]([0-9a-fA-F]{1,6})|(\\d{1,7}));")

    private val TAG_REGEX = Regex("<[^>]*>")
    private fun stripTags(line: String): String =
        line.replace(TAG_REGEX, "").trim()

    private val TS = Regex(
        """(\d{1,2}:)?(\d{1,2}):(\d{2})[.,](\d{1,3})"""
    )

    private fun parseTiming(line: String): Pair<Long, Long>? {
        if (!line.contains("-->")) return null
        val halves = line.split("-->")
        if (halves.size < 2) return null
        val start = parseStamp(halves[0]) ?: return null
        // right side may carry position/layout extras; first timestamp wins
        val end = parseStamp(halves[1].substringBefore(" ")) ?: parseStamp(halves[1]) ?: return null
        return start to end
    }

    private fun parseStamp(chunk: String): Long? {
        val m = TS.find(chunk.trim()) ?: return null
        val g = m.groupValues
        val hours = g[1].removeSuffix(":").toLongOrNull() ?: 0L
        val minutes = g[2].toLong()
        val seconds = g[3].toLong()
        val millis = g[4].let { (it + "000").substring(0, 3) }.toLong()
        return ((hours * 3600 + minutes * 60 + seconds) * 1000) + millis
    }

    private fun parseSrt(content: String): List<RawCue> {
        val blocks = content.trimStart('\uFEFF').replace("\r\n", "\n").split(Regex("\n{2,}"))
        val out = ArrayList<RawCue>()
        for (block in blocks) {
            val lines = block.split("\n").map { it.trim() }.filter { it.isNotEmpty() }
            if (lines.isEmpty()) continue
            val timingIdx = lines.indexOfFirst { it.contains("-->") }
            if (timingIdx < 0) continue
            val timing = parseTiming(lines[timingIdx]) ?: continue
            out += RawCue(timing.first, timing.second, lines.drop(timingIdx + 1))
        }
        return out
    }

    private fun parseVtt(content: String): List<RawCue> {
        val text = content.trimStart('\uFEFF').replace("\r\n", "\n")
        val body = text.substringAfter("\n\n", text)
        val blocks = body.split(Regex("\n{2,}"))
        val out = ArrayList<RawCue>()
        for (block in blocks) {
            val lines = block.split("\n").map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("NOTE") && !it.startsWith("WEBVTT") }
            if (lines.isEmpty()) continue
            val timingIdx = lines.indexOfFirst { it.contains("-->") }
            if (timingIdx < 0) continue
            val timing = parseTiming(lines[timingIdx]) ?: continue
            out += RawCue(timing.first, timing.second, lines.drop(timingIdx + 1))
        }
        return out
    }

    /**
     * ASS/SSA events section -> cues. Field order comes from the [Events] Format:
     * line when present (V4+ inserts "Layer"/"Name" variants); SSA default order
     * otherwise. The Text field is split with a limit so comma-bearing dialogue
     * survives. Comment/DialoguEx/etc lines are skipped (only "Dialogue:" yields).
     * Known limit (fine for text mining): ASS drawing spans (\p) inside override
     * blocks across dialogue lines are stripped with the block, not reconstructed.
     */
    private fun parseAss(content: String): List<RawCue> {
        val text = content.trimStart('\uFEFF').replace("\r\n", "\n")
        var fields = listOf(
            "Marked", "Start", "End", "Style", "Name",
            "MarginL", "MarginR", "MarginV", "Effect", "Text",
        )
        var inEvents = false
        val out = ArrayList<RawCue>()
        for (raw in text.split("\n")) {
            val line = raw.trim()
            if (line.startsWith("[") && line.endsWith("]")) {
                inEvents = line.equals("[Events]", ignoreCase = true)
                continue
            }
            if (!inEvents || !line.contains(":")) continue
            val key = line.substringBefore(":")
            val value = line.substringAfter(":")
            if (key.equals("Format", ignoreCase = true)) {
                val f = value.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                if (f.isNotEmpty()) fields = f
                continue
            }
            if (!key.equals("Dialogue", ignoreCase = true)) continue
            val idxStart = fields.indexOfFirst { it.equals("Start", ignoreCase = true) }
            val idxEnd = fields.indexOfFirst { it.equals("End", ignoreCase = true) }
            val idxText = fields.indexOfLast { it.equals("Text", ignoreCase = true) }
            if (idxStart < 0 || idxEnd < 0 || idxText < 0) continue
            // No split limit: override blocks like \pos(960,40) carry commas, so a
            // limit=fields.size cut mis-lands the TEXT field itself (caught by
            // SubtitleParserTest.parsesBasicAss on first run). Unsplit, then re-merge
            // any overflow back into Text — ASS convention: Text is the last column.
            val cols = value.split(',')
            if (cols.size <= idxText) continue
            val start = assStamp(cols[idxStart]) ?: continue
            val end = assStamp(cols[idxEnd]) ?: continue
            val text = if (idxText == fields.size - 1)
                cols.drop(idxText).joinToString(",")
            else cols[idxText]
            out += RawCue(start, end, listOf(assText(text)))
        }
        return out
    }

    /** "h:mm:ss.cc(.ms)" ASS stamps -> ms; missing/invalid -> null. */
    private val ASS_TS = Regex("""(\d+):(\d{1,2}):(\d{2})[.](\d{1,3})""")

    private fun assStamp(chunk: String): Long? {
        val m = ASS_TS.find(chunk.trim()) ?: return null
        val g = m.groupValues
        val frac = (g[4] + "000").substring(0, 3).toLong()
        return ((g[1].toLong() * 3600 + g[2].toLong() * 60 + g[3].toLong()) * 1000) + frac
    }

    /**
     * ASS text normalization: override blocks, then \h/\N/simple tags.
     * OVERRIDE STRIPPING IS A HAND SCANNER, NOT A REGEX — deliberate, from two
     * DEVICE-FOUND BUGS 2026-11-23: desktop JDK and Android's java.util.regex
     * disagree on brace spellings ("\{...}" AND "[{][^}]*}" both threw PSE on
     * device; Android rejects a lone '}' that OpenJDK silently accepts, and
     * every portable-spelling guess still burned a device round-trip. A
     * {..} scanner has no engine to disagree with. The remaining tag regex
     * contains no braces and is safe on both engines. Quantifier braces after
     * an atom (\d{1,3}) remain fine everywhere. Lesson pinned in
     * spikes/007 §16 + workflow skill: JVM-green does NOT prove the device
     * engine — prefer brace-free spellings or hand scanners in runtime paths.
     */
    private fun assText(value: String): String =
        stripAssOverrides(value)
            .replace(Regex("""\\[a-zA-Z][a-zA-Z0-9]*(?:\([^)]*\))?"""), " ")

    /** Replaces each {...} override block with a single space; an unterminated
     *  '{' (not real ASS, but defensive) is kept literal rather than swallowing
     *  the rest of the cue text. */
    private fun stripAssOverrides(value: String): String {
        if (!value.contains('{')) return value
        val sb = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            val c = value[i]
            if (c == '{') {
                val close = value.indexOf('}', i + 1)
                if (close >= 0) {
                    sb.append(' ')
                    i = close + 1
                } else {
                    sb.append(c)
                    i++
                }
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }

    /**
     * Apply a user offset (settings offset_ms; player-side nudge semantics): shifts cue
     * windows without touching text. Irrelevant for whole-episode text mining; consumed
     * later by the media phase (parked doc §C S3.3).
     */
    fun shifted(cues: List<SubtitleCue>, offsetMs: Int): List<SubtitleCue> =
        if (offsetMs == 0) cues else cues.map {
            it.copy(
                startMs = (it.startMs + offsetMs).coerceAtLeast(0),
                endMs = (it.endMs + offsetMs).coerceAtLeast(0),
            )
        }
}
