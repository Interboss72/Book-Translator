package dev.mirutime.app.pdf

import android.content.Context
import dev.mirutime.pdfepub.epub.EpubBuilder
import dev.mirutime.pdfepub.model.ConversionOptions
import dev.mirutime.pdfepub.model.ConversionPhase
import dev.mirutime.pdfepub.model.ConversionProgress
import dev.mirutime.pdfepub.model.ExtractedImage
import dev.mirutime.pdfepub.model.OcrMode
import dev.mirutime.pdfepub.pdf.StructureRebuilder
import java.io.File
import java.io.FileInputStream
import java.util.UUID
import java.util.zip.ZipInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import org.json.JSONObject

/**
 * Explicit, retryable PDF -> reflowable EPUB conversion.
 *
 * The original PDF is only read. Extracted images are stored as independent
 * EPUB assets; page-sized scan images are never inserted as chapter content.
 */
class PdfBookConverter(
    context: Context,
    private val renderer: PdfPageRenderer,
    private val ocr: PdfOcrRecognizer = PdfOcrRecognizer(context),
) {
    private val cacheDir = File(context.applicationContext.cacheDir, "pdf-epub")

    suspend fun convert(
        sourcePdf: File,
        outputEpub: File,
        title: String,
        author: String? = null,
        language: String = "ru",
        options: ConversionOptions = ConversionOptions(),
        onProgress: (ConversionProgress) -> Unit = {},
    ): File = withContext(Dispatchers.IO) {
        require(sourcePdf.isFile && sourcePdf.length() > 0L) { "Исходный PDF не найден" }
        val totalPages = renderer.pageCount(sourcePdf)
            ?: throw IllegalStateException("Не удалось открыть PDF")
        require(totalPages > 0) { "PDF не содержит страниц" }

        val workDir = File(cacheDir, UUID.randomUUID().toString()).apply { mkdirs() }
        val pages = ArrayList<dev.mirutime.pdfepub.model.PageExtraction>(totalPages)
        var textPages = 0
        var ocrPages = 0
        var mixedPages = 0
        var imageCount = 0

        fun report(
            phase: ConversionPhase,
            page: Int,
            message: String,
            error: String? = null,
        ) = onProgress(
            ConversionProgress(
                phase = phase,
                currentPage = page,
                totalPages = totalPages,
                textPages = textPages,
                ocrPages = ocrPages,
                mixedPages = mixedPages,
                extractedImages = imageCount,
                statusMessage = message,
                errorMessage = error,
            ),
        )

        try {
            report(ConversionPhase.PREPARING, 0, "Подготовка PDF")
            report(ConversionPhase.INSPECTING, 0, "Страниц: $totalPages")

            for (index in 0 until totalPages) {
                coroutineContext.ensureActive()
                val pageNumber = index + 1
                report(ConversionPhase.EXTRACTING_PAGES, pageNumber, "Извлечение страницы $pageNumber из $totalPages")

                val layout = renderer.extractPageTextLayout(sourcePdf, index)
                    ?: throw IllegalStateException("Не удалось прочитать текстовую структуру страницы $pageNumber")
                val usableText = PdfTextQuality.assess(layout.lines).usable
                val ocrLayout = when {
                    options.ocrMode == OcrMode.TEXT_ONLY || (usableText && options.ocrMode == OcrMode.AUTO) -> null
                    options.ocrMode == OcrMode.ALWAYS_OCR || !usableText -> {
                        report(ConversionPhase.RUNNING_OCR, pageNumber, "Распознавание страницы $pageNumber из $totalPages")
                        val rendered = File(workDir, "ocr-$pageNumber.jpg")
                        try {
                            if (!renderer.renderPage(sourcePdf, index, 2200, rendered)) {
                                throw IllegalStateException("Не удалось подготовить страницу $pageNumber для OCR")
                            }
                            ocr.recognize(rendered, options.ocrLanguages)
                        } finally {
                            rendered.delete()
                        }
                    }
                    else -> null
                }

                val images = if (options.extractIllustrations) {
                    extractImages(sourcePdf, index, pageNumber, layout.pageWidth, layout.pageHeight, workDir)
                } else {
                    emptyList()
                }
                imageCount += images.size
                val extraction = PdfEnginePageAdapter.adapt(
                    pageNumber = pageNumber,
                    layout = if (options.ocrMode == OcrMode.ALWAYS_OCR) null else layout,
                    images = images,
                    pageWidth = layout.pageWidth,
                    pageHeight = layout.pageHeight,
                    ocrLayout = ocrLayout,
                )
                when {
                    extraction.lines.isEmpty() && images.isNotEmpty() -> Unit
                    ocrLayout != null -> ocrPages++
                    images.isNotEmpty() -> mixedPages++
                    else -> textPages++
                }
                pages += extraction
                report(ConversionPhase.EXTRACTING_PAGES, pageNumber, "Обработано $pageNumber из $totalPages")
            }

            coroutineContext.ensureActive()
            report(ConversionPhase.BUILDING_STRUCTURE, totalPages, "Восстановление абзацев и структуры")
            val rebuilt = StructureRebuilder.rebuild(
                bookTitle = title,
                pages = pages,
                outline = emptyList(),
                config = StructureRebuilder.RebuildConfig(
                    removeHeadersFooters = options.removeHeadersFooters,
                    mergeHyphenatedWords = options.mergeHyphenatedWords,
                ),
            )
            require(rebuilt.chapters.any { it.plainText.isNotBlank() } || rebuilt.allImages.isNotEmpty()) {
                "В PDF не найден пригодный для EPUB текст или иллюстрации"
            }

            coroutineContext.ensureActive()
            report(ConversionPhase.PACKAGING_EPUB, totalPages, "Создание EPUB")
            outputEpub.parentFile?.mkdirs()
            outputEpub.delete()
            EpubBuilder.buildEpub(
                outputFile = outputEpub,
                title = options.customTitle?.takeIf { it.isNotBlank() } ?: title,
                author = options.customAuthor ?: author,
                language = language,
                chapters = rebuilt.chapters,
                toc = rebuilt.toc,
                images = rebuilt.allImages,
            )
            require(outputEpub.isFile && outputEpub.length() > 0L) { "EPUB не был создан" }
            report(ConversionPhase.DONE, totalPages, "EPUB готов")
            outputEpub
        } catch (cancelled: CancellationException) {
            outputEpub.delete()
            report(ConversionPhase.CANCELLED, 0, "Конвертация отменена")
            throw cancelled
        } catch (failure: Exception) {
            outputEpub.delete()
            report(ConversionPhase.ERROR, 0, "Ошибка конвертации", failure.message ?: failure.javaClass.simpleName)
            throw failure
        } finally {
            workDir.deleteRecursively()
        }
    }

    private suspend fun extractImages(
        pdf: File,
        pageIndex: Int,
        pageNumber: Int,
        pageWidth: Float,
        pageHeight: Float,
        workDir: File,
    ): List<ExtractedImage> {
        val archive = File(workDir, "page-$pageNumber-images.zip")
        if (!renderer.extractPageImages(pdf, pageIndex, archive)) {
            archive.delete()
            return emptyList()
        }
        val result = mutableListOf<ExtractedImage>()
        try {
            ZipInputStream(FileInputStream(archive)).use { zip ->
                var manifest: JSONObject? = null
                val bytesByPath = linkedMapOf<String, ByteArray>()
                while (true) {
                    val entry = zip.nextEntry ?: break
                    if (!entry.isDirectory) {
                        val bytes = zip.readBytes()
                        if (entry.name == "manifest.json") manifest = JSONObject(bytes.toString(Charsets.UTF_8))
                        else if (entry.name.startsWith("images/") && bytes.isNotEmpty()) bytesByPath[entry.name] = bytes
                    }
                    zip.closeEntry()
                }
                val items = manifest?.optJSONArray("images") ?: return emptyList()
                for (i in 0 until items.length()) {
                    val item = items.optJSONObject(i) ?: continue
                    val path = item.optString("path")
                    val bytes = bytesByPath[path] ?: continue
                    val left = item.optDouble("left", 0.0).toFloat()
                    val top = item.optDouble("top", 0.0).toFloat()
                    val width = item.optDouble("width", 0.0).toFloat()
                    val height = item.optDouble("height", 0.0).toFloat()
                    if (width <= 0f || height <= 0f || pageWidth <= 0f || pageHeight <= 0f) continue
                    val fileName = "page-$pageNumber-image-${i + 1}.png"
                    val imageFile = File(workDir, fileName).apply { writeBytes(bytes) }
                    result += ExtractedImage(
                        id = "img-${pageNumber}-${i + 1}",
                        pageNumber = pageNumber,
                        fileName = fileName,
                        filePath = imageFile.absolutePath,
                        mimeType = "image/png",
                        widthPx = item.optInt("pixelWidth", 0),
                        heightPx = item.optInt("pixelHeight", 0),
                        yTopNorm = (top / pageHeight).coerceIn(0f, 1f),
                        yBottomNorm = ((top + height) / pageHeight).coerceIn(0f, 1f),
                        areaCoverage = ((width * height) / (pageWidth * pageHeight)).coerceIn(0f, 1f),
                    )
                }
            }
        } finally {
            archive.delete()
        }
        return result
    }
}
