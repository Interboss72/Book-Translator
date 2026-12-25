package dev.mirutime.pdfepub.model

enum class PageKind {
    TEXT_LAYER,
    SCANNED,
    MIXED,
    BLANK
}

enum class OcrMode {
    AUTO,
    ALWAYS_OCR,
    TEXT_ONLY
}

data class TextLine(
    val pageNumber: Int,
    val text: String,
    val y: Float,
    val x: Float = 0f,
    val endX: Float = 0f,
    val fontSize: Float = 12f,
    val isBold: Boolean = false,
    val pageHeight: Float = 842f,
    val pageWidth: Float = 595f,
    val isFromOcr: Boolean = false
)

data class ExtractedImage(
    val id: String,
    val pageNumber: Int,
    val fileName: String,
    val filePath: String,
    val mimeType: String,
    val widthPx: Int,
    val heightPx: Int,
    /** Normalized top coordinate in [0..1] on the source page. */
    val yTopNorm: Float,
    /** Normalized bottom coordinate in [0..1] on the source page. */
    val yBottomNorm: Float,
    /** Approximate fraction of page area covered by this image [0..1]. */
    val areaCoverage: Float,
    val caption: String? = null
)

sealed interface DocumentBlock {
    val pageNumber: Int

    data class Heading(
        override val pageNumber: Int,
        val level: Int,
        val text: String
    ) : DocumentBlock

    data class Paragraph(
        override val pageNumber: Int,
        val text: String
    ) : DocumentBlock

    data class Image(
        override val pageNumber: Int,
        val image: ExtractedImage
    ) : DocumentBlock
}

data class OutlineEntry(
    val title: String,
    val pageNumber: Int,
    val level: Int
)

data class PageExtraction(
    val pageNumber: Int,
    val kind: PageKind,
    val lines: List<TextLine>,
    val images: List<ExtractedImage>,
    val pageWidth: Float,
    val pageHeight: Float
)

data class ChapterContent(
    val orderIndex: Int,
    val title: String,
    val level: Int,
    val href: String,
    val htmlBody: String,
    val plainText: String,
    val pageStart: Int,
    val pageEnd: Int,
    val sourceKind: String
)

data class TocItem(
    val title: String,
    val chapterIndex: Int,
    val level: Int,
    val pageNumber: Int
)

data class ConversionOptions(
    val ocrMode: OcrMode = OcrMode.AUTO,
    val ocrLanguages: String = "rus+eng",
    val extractIllustrations: Boolean = true,
    val removeHeadersFooters: Boolean = true,
    val mergeHyphenatedWords: Boolean = true,
    val customTitle: String? = null,
    val customAuthor: String? = null
)

enum class ConversionPhase {
    PREPARING,
    INSPECTING,
    EXTRACTING_PAGES,
    RUNNING_OCR,
    BUILDING_STRUCTURE,
    PACKAGING_EPUB,
    SAVING_LIBRARY,
    DONE,
    CANCELLED,
    ERROR
}

data class ConversionProgress(
    val phase: ConversionPhase = ConversionPhase.PREPARING,
    val currentPage: Int = 0,
    val totalPages: Int = 0,
    val textPages: Int = 0,
    val ocrPages: Int = 0,
    val mixedPages: Int = 0,
    val extractedImages: Int = 0,
    val statusMessage: String = "",
    val errorMessage: String? = null,
    val createdBookId: Long? = null
) {
    val fraction: Float
        get() = when {
            phase == ConversionPhase.DONE -> 1f
            totalPages <= 0 -> 0f
            phase == ConversionPhase.EXTRACTING_PAGES || phase == ConversionPhase.RUNNING_OCR ->
                (0.05f + 0.78f * (currentPage.toFloat() / totalPages)).coerceIn(0f, 0.85f)
            phase == ConversionPhase.BUILDING_STRUCTURE -> 0.88f
            phase == ConversionPhase.PACKAGING_EPUB -> 0.94f
            phase == ConversionPhase.SAVING_LIBRARY -> 0.98f
            else -> 0.03f
        }
}

data class PdfInspectionSummary(
    val fileName: String,
    val title: String?,
    val author: String?,
    val fileSizeBytes: Long,
    val pageCount: Int,
    val sampledPages: Int,
    val sampledTextPages: Int,
    val sampledScannedPages: Int,
    val sampledMixedPages: Int,
    val hasOutline: Boolean
) {
    val likelyNeedsOcr: Boolean
        get() = sampledScannedPages > 0

    val documentKindLabel: String
        get() = when {
            sampledTextPages > 0 && sampledScannedPages > 0 -> "Смешанный PDF (текст + сканы)"
            sampledScannedPages > 0 && sampledTextPages == 0 && sampledMixedPages == 0 -> "Скан-PDF (нужен OCR)"
            sampledMixedPages > 0 -> "PDF с текстом и иллюстрациями"
            sampledTextPages > 0 -> "Текстовый PDF"
            else -> "Пустой или графический PDF"
        }
}
