package com.udm.capture

/** Expands numeric ranges with hard per-pattern, total-output, and input-size limits. */
object BatchUrlExpander {
    const val MAX_PER_PATTERN = 500
    const val MAX_TOTAL_LINKS = 2_000
    const val MAX_INPUT_CHARS = 200_000

    data class WildcardRange(val from: Long, val to: Long, val padding: Int = 0)
    data class Result(
        val text: String,
        val expandedCount: Int,
        val rejectedPatterns: Int,
        val inputRejected: Boolean = false
    )
    private val braceRange = Regex("\\{(-?\\d+)\\.\\.(-?\\d+)\\}")
    private val bracketRange = Regex("\\[(\\d+)-(\\d+)\\]")
    fun expand(rawText: String, wildcardRange: WildcardRange? = null): Result {
        if (rawText.length > MAX_INPUT_CHARS) return Result("", 0, 1, inputRejected = true)
        val output = mutableListOf<String>()
        var expanded = 0
        var rejected = 0
        rawText.lineSequence().forEach { original ->
            val line = original.trim()
            if (line.isEmpty()) return@forEach
            val match = braceRange.find(line) ?: bracketRange.find(line)
            if (match != null) {
                val start = match.groupValues[1].toLongOrNull()
                val end = match.groupValues[2].toLongOrNull()
                if (start == null || end == null || distance(start, end) >= MAX_PER_PATTERN ||
                    output.size + distance(start, end) + 1 > MAX_TOTAL_LINKS
                ) {
                    rejected++
                    return@forEach
                }
                val width = maxOf(
                    match.groupValues[1].trimStart('-').length,
                    match.groupValues[2].trimStart('-').length
                )
                val step = if (end >= start) 1L else -1L
                var value = start
                while (true) {
                    output += line.replaceRange(match.range, format(value, width))
                    expanded++
                    if (value == end) break
                    value += step
                }
            } else if ('*' in line) {
                val range = wildcardRange
                if (range == null || distance(range.from, range.to) >= MAX_PER_PATTERN ||
                    output.size + distance(range.from, range.to) + 1 > MAX_TOTAL_LINKS
                ) {
                    rejected++
                    return@forEach
                }
                val step = if (range.to >= range.from) 1L else -1L
                var value = range.from
                while (true) {
                    output += line.replace("*", format(value, range.padding))
                    expanded++
                    if (value == range.to) break
                    value += step
                }
            } else {
                if (output.size >= MAX_TOTAL_LINKS) {
                    rejected++
                    return@forEach
                }
                output += line
            }
        }
        return Result(output.joinToString("\n"), expanded, rejected)
    }

    private fun format(value: Long, width: Int): String {
        val safeWidth = width.coerceIn(0, 18)
        return if (value < 0) {
            "-${value.toString().removePrefix("-").padStart(safeWidth, '0')}"
        } else {
            value.toString().padStart(safeWidth, '0')
        }
    }

    private fun distance(a: Long, b: Long): Long {
        val d = if (a >= b) a - b else b - a
        return if (d < 0) Long.MAX_VALUE else d
    }
}
