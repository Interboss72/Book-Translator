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
        pageWidth: Float,
        pageHeight: Float,
        ocrLayout: PdfPageTextLayout? = null,
    ): PageExtraction {
        val selected = layout?.takeIf { PdfTextQuality.assess(it.lines).usable } ?: ocrLayout
        val fromOcr = selected != null && selected === ocrLayout
        require(pageWidth.isFinite() && pageWidth > 0f) { "Invalid PDF page width" }
        require(pageHeight.isFinite() && pageHeight > 0f) { "Invalid PDF page height" }
        val width = selected?.pageWidth ?: pageWidth
        val height = selected?.pageHeight ?: pageHeight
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
            pageWidth = width,
            pageHeight = height,
        )
    }
}
