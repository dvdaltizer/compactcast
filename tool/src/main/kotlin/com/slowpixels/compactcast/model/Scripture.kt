package com.slowpixels.compactcast.model

/** Bible readings for shows marked Christian in their settings. */
object Scripture {
    /** 3: each verse word for word from the translation being read. Christian shows' older edits are redone. */
    const val VERSION = 3

    /** Verses read one after another (less than 15 seconds apart), as one passage: "Acts 28:1–6". */
    data class Passage(val start: Double, val end: Double, val reference: String, val translation: String, val first: Int, val count: Int)

    private val refPattern = Regex("^(.+?) (\\d+):(\\d+)(?:[–-](?:(\\d+):)?(\\d+))?$")

    private data class RefSpan(val book: String, val startCh: Int, val startV: Int, val endCh: Int, val endV: Int)

    private fun comparePos(a: Pair<Int, Int>, b: Pair<Int, Int>): Int =
        if (a.first != b.first) a.first.compareTo(b.first) else a.second.compareTo(b.second)

    private fun parseSpan(r: String): RefSpan? {
        val m = refPattern.find(r.trim()) ?: return null
        // An AI's huge number is no verse, not a failed edit (review 8.9).
        val c1 = m.groupValues[2].toIntOrNull() ?: return null
        val v1 = m.groupValues[3].toIntOrNull() ?: return null
        val c2 = if (m.groupValues[4].isEmpty()) c1 else m.groupValues[4].toIntOrNull() ?: return null
        val v2 = if (m.groupValues[5].isEmpty()) v1 else m.groupValues[5].toIntOrNull() ?: return null
        val a = c1 to v1
        val b = c2 to v2
        val (lo, hi) = if (comparePos(a, b) <= 0) a to b else b to a
        return RefSpan(m.groupValues[1], lo.first, lo.second, hi.first, hi.second)
    }

    private fun formatSpan(book: String, lo: Pair<Int, Int>, hi: Pair<Int, Int>): String = when {
        lo == hi -> "$book ${lo.first}:${lo.second}"
        lo.first == hi.first -> "$book ${lo.first}:${lo.second}–${hi.second}"
        else -> "$book ${lo.first}:${lo.second}–${hi.first}:${hi.second}"
    }

    fun passages(refs: List<ScriptureRef>): List<Passage> {
        val out = mutableListOf<Passage>()
        var i = 0
        while (i < refs.size) {
            var j = i
            while (j + 1 < refs.size && refs[j + 1].start - refs[j].end < 15) j++
            val group = refs.subList(i, j + 1)
            val spans = group.map { parseSpan(it.reference) }
            val ref = if (spans.all { it != null } && spans.map { it!!.book }.distinct().size == 1) {
                val book = spans.first()!!.book
                val lo = spans.map { it!!.startCh to it.startV }.reduce { a, b -> if (comparePos(a, b) <= 0) a else b }
                val hi = spans.map { it!!.endCh to it.endV }.reduce { a, b -> if (comparePos(a, b) >= 0) a else b }
                formatSpan(book, lo, hi)
            } else {
                range(refs[i].reference, refs[j].reference)
            }
            out += Passage(refs[i].start, refs[j].end, ref,
                group.firstOrNull { it.translation.isNotBlank() }?.translation ?: "", i, j - i + 1)
            i = j + 1
        }
        return out
    }

    /** "Acts 28:1" to "Acts 28:6" → "Acts 28:1–6"; across chapters, "Acts 27:44–28:2"; otherwise both in full. */
    fun range(a: String, b: String): String {
        if (a == b) return a
        val x = parseSpan(a) ?: return "$a – $b"
        val y = parseSpan(b) ?: return "$a – $b"
        if (x.book != y.book) return "$a – $b"
        val xStart = x.startCh to x.startV
        val yStart = y.startCh to y.startV
        val xEnd = x.endCh to x.endV
        val yEnd = y.endCh to y.endV
        val lo = if (comparePos(xStart, yStart) <= 0) xStart else yStart
        val hi = if (comparePos(xEnd, yEnd) >= 0) xEnd else yEnd
        return formatSpan(x.book, lo, hi)
    }

    /** The reading playing at [t], if any. */
    fun at(refs: List<ScriptureRef>, t: Double): ScriptureRef? = refs.lastOrNull { it.start <= t + 0.5 && t < it.end }

    /** The same reading with the words heard, from the transcript. */
    fun withText(r: ScriptureRef, lines: List<Line>): ScriptureRef =
        r.copy(text = lines.filter { it.end > r.start && it.start < r.end }.joinToString(" ") { it.text }.take(600))

    /**
     * The AI sometimes skips a verse in a passage read straight through. A
     * skipped verse with a pause before the next one gets that pause (its
     * reference alone: the words heard aren't the printed text); with no
     * pause, the next entry covers both ("Acts 27:5–6").
     */
    fun fillSkippedVerses(refs: List<ScriptureRef>, transcript: List<Line>): List<ScriptureRef> {
        val out = mutableListOf<ScriptureRef>()
        for (r in refs) {
            val prev = out.lastOrNull()
            val p = prev?.let { parseSpan(it.reference) }
            val n = parseSpan(r.reference)
            if (prev != null && p != null && n != null && p.book == n.book && p.endCh == n.startCh &&
                n.startV > p.endV + 1 && n.startV - p.endV <= 4 && r.start - prev.end < 90) {
                if (r.start - prev.end > 3) {
                    val missing = if (p.endV + 1 == n.startV - 1) "${p.endV + 1}" else "${p.endV + 1}–${n.startV - 1}"
                    out += ScriptureRef(prev.end, r.start, "${p.book} ${p.endCh}:$missing", "", r.translation)
                    out += r
                } else {
                    out += r.copy(reference = formatSpan(n.book, n.startCh to (p.endV + 1), n.endCh to n.endV))
                }
                continue
            }
            out += r
        }
        return out
    }
}
