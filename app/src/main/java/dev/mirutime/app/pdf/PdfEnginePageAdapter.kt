package dev.mirutime.app.pdf

import dev.mirutime.pdfepub.model.ExtractedImage
import dev.mirutime.pdfepub.model.PageExtraction
import dev.mirutime.pdfepub.model.PageKind
import dev.mirutime.pdfepub.model.TextLine
import dev.mirutime.pdfepub.pdf.PageClassifier

/**
 * Converts the app's isolated-renderer output into the reusable PDF/EPUB
 * engine model. Coordinates stay in PDF points with a top-left origin.
 */
internal object PdfEnginePageAdapter {
    fun adapt(
        pageNumber: Int,
        layout: PdfPageTextLayout?,
        images: List<ExtractedImage>,
        ocrLayout: PdfPageTextLayout? = null,
    ): PageExtraction {
        val selected = layout?.takeIf { PdfTextQuality.assess(it.lines).usable } ?: ocrLayout
        val fromOcr = selected != null && selected === ocrLayout
        val width = selected?.pageWidth ?: images.firstOrNull()?.let { 0f } ?: 0f
        val height = selected?.pageHeight ?: 0f
        val lines = selected?.lines.orEmpty().map { line ->
            TextLine(
                pageNumber = pageNumber,
                text = line.text,
                y = line.top,
                x = line.left,
                endX = line.left + line.width,
                fontSize = line.fontSize,
                pageHeight = selected.pageHeight,
                pageWidth = selected.pageWidth,
                isFromOcr = fromOcr,
            )
        }
        val imageCoverage = images.map { it.areaCoverage }
        val rawText = lines.joinToString("\n") { it.text }
        val kind = when {
            selected == null && images.isEmpty() -> PageKind.BLANK
            selected == null -> PageKind.SCANNED
            else -> PageClassifier.classify(rawText, imageCoverage)
        }
        return PageExtraction(
            pageNumber = pageNumber,
            kind = kind,
            lines = lines,
            images = images,
            pageWidth = if (width > 0f) width else images.firstOrNull()?.let { 595f } ?: 595f,
            pageHeight = if (height > 0f) height else 842f,
        )
    }
}
