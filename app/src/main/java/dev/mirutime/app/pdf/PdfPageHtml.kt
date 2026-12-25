package dev.mirutime.app.pdf

data class PdfInlineImage(val yFraction: Float, val html: String)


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

fun pdfPageLayoutToHtml(layout: PdfPageTextLayout, images: List<PdfInlineImage>): String? =
    pdfPageLayoutToPositionedHtml(layout, images)

/** Kept under its existing API name for callers; output is vertical/reflowable. */
fun pdfPageLayoutToPositionedHtml(layout: PdfPageTextLayout): String? = pdfPageLayoutToPositionedHtml(layout, emptyList())

fun pdfPageLayoutToPositionedHtml(layout: PdfPageTextLayout, images: List<PdfInlineImage>): String? {
    val lines = layout.lines
        .filter { it.text.isNotBlank() && it.left.isFinite() && it.top.isFinite() }
        .sortedWith(compareBy<PdfPageTextLine> { it.top }.thenBy { it.left })

    if (!PdfTextQuality.assess(lines).usable || lines.isEmpty()) return null
    if (!layout.pageHeight.isFinite() || layout.pageHeight <= 0f) return null
    if (looksLikeMultipleColumns(lines, layout.pageWidth)) return null

    val textItems = lines.mapIndexed { index, line ->
        (line.top / layout.pageHeight).coerceIn(0f, 1f) to (index * 2 to """<p class="pdf-line">${escapePdfHtml(line.text.trim())}</p>""")
    }
    val imageItems = images.mapIndexedNotNull { index, image ->
        if (image.yFraction.isFinite() && image.html.isNotBlank()) image.yFraction.coerceIn(0f, 1f) to (index * 2 + 1 to image.html) else null
    }
    val content = (textItems + imageItems).sortedBy { it.first }.joinToString("") { it.second.second }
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
