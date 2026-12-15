package dev.mirutime.app.features.book.data

import dev.mirutime.app.pdf.PdfPageRenderer
import dev.mirutime.app.pdf.PdfPageTextLine
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Builds a translated copy of an imported PDF from the translations already
 * stored by the reader. It deliberately never starts translation jobs.
 */
class BookPdfExporter(
    private val renderer: PdfPageRenderer,
    private val sourceFile: suspend (bookUrl: String) -> File?,
    private val chapterUrl: suspend (bookUrl: String) -> String?,
    private val translationsForPage: suspend (
        bookUrl: String,
        chapterUrl: String,
        pageIndex: Int,
        lines: List<PdfPageTextLine>,
    ) -> Map<Int, String>?,
) {
    sealed interface Result {
        data class Success(val pagesWritten: Int, val translatedLines: Int) : Result
        data object NoPages : Result
        data object NoTranslations : Result
        data class Failure(val message: String) : Result
    }

    suspend fun export(
        bookUrl: String,
        outputFile: File,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): Result {
        val source = sourceFile(bookUrl)?.takeIf { it.isFile && it.length() > 0L }
            ?: return Result.Failure("Original PDF is unavailable")
        val baseChapterUrl = chapterUrl(bookUrl)?.takeIf { it.isNotBlank() }
            ?: return Result.Failure("PDF chapter is unavailable")
        val total = renderer.pageCount(source) ?: return Result.Failure("Cannot read PDF pages")
        if (total <= 0) return Result.NoPages

        var translatedCount = 0
        var pagesWritten = 0
        val pages = buildJsonArray {
            for (pageIndex in 0 until total) {
                val layout = renderer.extractPageTextLayout(source, pageIndex)
                    ?: throw IllegalStateException("Cannot extract text from page ${pageIndex + 1}")
                val pageChapterUrl = "$baseChapterUrl#pdf-page=$pageIndex"
                val translations = (if (layout.lines.isEmpty()) null else {
                    translationsForPage(bookUrl, pageChapterUrl, pageIndex, layout.lines)
                }).orEmpty()

                val translatedLines = buildJsonArray {
                    layout.lines.forEachIndexed { lineIndex, line ->
                        val translated = translations[lineIndex]?.trim().orEmpty()
                        if (translated.isNotEmpty()) translatedCount++
                        add(buildJsonObject {
                            put("translated", translated)
                            put("left", line.left)
                            put("top", line.top)
                            put("width", line.width)
                            put("height", line.height)
                            put("fontSize", line.fontSize)
                        })
                    }
                }
                if (translations.isNotEmpty()) pagesWritten++
                add(buildJsonObject {
                    put("pageIndex", pageIndex)
                    put("lines", translatedLines)
                })
                onProgress(pageIndex + 1, total)
            }
        }
        if (translatedCount == 0) return Result.NoTranslations
        val manifest = buildJsonObject { put("pages", pages) }.toString()
        if (!renderer.exportTranslatedPdf(source, manifest, outputFile)) {
            outputFile.delete()
            return Result.Failure("PDF renderer could not write the translated file")
        }
        return Result.Success(pagesWritten, translatedCount)
    }
}
