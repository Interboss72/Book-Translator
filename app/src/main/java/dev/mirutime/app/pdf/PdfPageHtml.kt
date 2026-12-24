package dev.mirutime.app.pdf

/**
 * Converts a trustworthy, single-column PDF text layout into reader HTML.
 *
 * Returns null for empty/broken text and layouts that look like parallel
 * columns. Those pages must use OCR/layout handling instead of silently
 * emitting text in an unreliable reading order.
 */
fun pdfPageLayoutToHtml(layout: PdfPageTextLayout): String? = pdfPageLayoutToPositionedHtml(layout)

fun pdfPageLayoutToPositionedHtml(layout: PdfPageTextLayout): String? {
    val lines = layout.lines
        .filter { it.text.isNotBlank() && it.left.isFinite() && it.top.isFinite() }
        .sortedWith(compareBy<PdfPageTextLine> { it.top }.thenBy { it.left })

    if (!PdfTextQuality.assess(lines).usable || lines.isEmpty()) return null
    if (looksLikeMultipleColumns(lines, layout.pageWidth)) return null

    val width = layout.pageWidth
    val height = layout.pageHeight
    val content = lines.joinToString("") { line ->
        val left = (line.left / width * 100f).coerceIn(-5f, 105f)
        val top = (line.top / height * 100f).coerceIn(-5f, 105f)
        val lineWidth = (line.width / width * 100f).coerceIn(0.1f, 110f)
        val lineHeight = (line.height / height * 100f).coerceIn(0.1f, 110f)
        val fontSize = (line.fontSize / width * 100f).coerceIn(0.2f, 12f)
        """<span class="pdf-line" style="position:absolute;left:$left%;top:$top%;width:$lineWidth%;min-height:$lineHeight%;font-size:${fontSize}cqw;line-height:1.15;white-space:pre-wrap;">${escapePdfHtml(line.text.trim())}</span>"""
    }
    return """<div class="pdf-page" data-pdf-layout="page" data-pdf-page-width="$width" data-pdf-page-height="$height" style="position:relative;width:100%;aspect-ratio:$width/$height;overflow:hidden;container-type:inline-size;">$content</div>"""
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
