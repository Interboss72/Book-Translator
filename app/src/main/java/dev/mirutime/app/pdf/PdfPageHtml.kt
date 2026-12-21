package dev.mirutime.app.pdf

/**
 * Converts a trustworthy, single-column PDF text layout into reader HTML.
 *
 * Returns null for empty/broken text and layouts that look like parallel
 * columns. Those pages must use OCR/layout handling instead of silently
 * emitting text in an unreliable reading order.
 */
fun pdfPageLayoutToHtml(layout: PdfPageTextLayout): String? {
    val lines = layout.lines
        .filter { it.text.isNotBlank() && it.left.isFinite() && it.top.isFinite() }
        .sortedWith(compareBy<PdfPageTextLine> { it.top }.thenBy { it.left })

    if (!PdfTextQuality.assess(lines).usable || lines.isEmpty()) return null
    if (looksLikeMultipleColumns(lines, layout.pageWidth)) return null

    val paragraphs = mutableListOf<StringBuilder>()
    var previous: PdfPageTextLine? = null
    for (line in lines) {
        val prior = previous
        val gap = prior?.let { line.top - (it.top + it.height) } ?: 0f
        val typicalHeight = prior?.height?.coerceAtLeast(line.height) ?: line.height
        val paragraphGap = maxOf(typicalHeight * 0.85f, line.fontSize * 0.75f, 2f)
        if (prior == null || gap > paragraphGap) {
            paragraphs += StringBuilder(escapePdfHtml(line.text.trim()))
        } else {
            paragraphs.last().append(' ').append(escapePdfHtml(line.text.trim()))
        }
        previous = line
    }

    return paragraphs
        .map { it.toString().trim() }
        .filter { it.isNotEmpty() }
        .joinToString(separator = "") { "<p>$it</p>" }
        .takeIf { it.isNotBlank() }
}

private fun looksLikeMultipleColumns(
    lines: List<PdfPageTextLine>,
    pageWidth: Float,
): Boolean {
    if (lines.size < 4 || pageWidth <= 0f) return false
    for (i in lines.indices) {
        val first = lines[i]
        for (j in i + 1 until lines.size) {
            val second = lines[j]
            val verticalOverlap = minOf(first.top + first.height, second.top + second.height) -
                maxOf(first.top, second.top)
            val minHeight = minOf(first.height, second.height).coerceAtLeast(0.1f)
            val horizontalGap = maxOf(
                second.left - (first.left + first.width),
                first.left - (second.left + second.width),
            )
            if (
                verticalOverlap / minHeight >= 0.5f &&
                horizontalGap >= pageWidth * 0.06f
            ) return true
        }
    }
    return false
}

private fun escapePdfHtml(value: String): String = buildString(value.length) {
    value.forEach { char ->
        append(
            when (char) {
                '&' -> "&amp;"
                '<' -> "&lt;"
                '>' -> "&gt;"
                '"' -> "&quot;"
                '\'' -> "&#39;"
                else -> char.toString()
            },
        )
    }
}
