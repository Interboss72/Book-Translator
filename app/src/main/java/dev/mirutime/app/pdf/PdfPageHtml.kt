package dev.mirutime.app.pdf

/**
 * Converts a trustworthy single-column PDF text layout into a vertical,
 * reflowable sequence of reader paragraphs. Geometry is deliberately not
 * retained in this first layout mode: translated lines must flow top-to-bottom
 * instead of keeping the source PDF's absolute coordinates.
 *
 * Returns null for empty/broken text and layouts that look like parallel
 * columns. Those pages must use OCR/layout handling instead of silently
 * emitting text in an unreliable reading order.
 */
fun pdfPageLayoutToHtml(layout: PdfPageTextLayout): String? =
    pdfPageLayoutToPositionedHtml(layout)

/** Kept under its existing API name for callers; output is vertical/reflowable. */
fun pdfPageLayoutToPositionedHtml(layout: PdfPageTextLayout): String? {
    val lines = layout.lines
        .filter { it.text.isNotBlank() && it.left.isFinite() && it.top.isFinite() }
        .sortedWith(compareBy<PdfPageTextLine> { it.top }.thenBy { it.left })

    if (!PdfTextQuality.assess(lines).usable || lines.isEmpty()) return null
    if (looksLikeMultipleColumns(lines, layout.pageWidth)) return null

    val content = lines.joinToString("") { line ->
        """<p class="pdf-line">${escapePdfHtml(line.text.trim())}</p>"""
    }
    return """<div class="pdf-page" data-pdf-layout="vertical">$content</div>"""
        .takeIf { content.isNotBlank() }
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
