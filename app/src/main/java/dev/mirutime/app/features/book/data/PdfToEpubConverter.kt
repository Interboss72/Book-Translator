package dev.mirutime.app.features.book.data

import dev.mirutime.app.pdf.PdfPageRenderer
import dev.mirutime.core.local.exportStreaming
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

/**
 * PDF -> EPUB conversion that preserves the page appearance as an embedded image
 * and also includes any extractable PDF text as selectable XHTML text.
 *
 * This first version intentionally uses one EPUB chapter per PDF page. It works
 * for text PDFs and scanned PDFs alike; OCR/reflow can be added as a separate
 * conversion mode without silently destroying page layout.
 */
class PdfToEpubConverter(
    private val renderer: PdfPageRenderer,
) {
    suspend fun convert(
        pdf: File,
        outputEpub: File,
        title: String = pdf.nameWithoutExtension,
        onProgress: (completedPages: Int, totalPages: Int) -> Unit = { _, _ -> },
    ): Result<Int> = runCatching {
        require(pdf.isFile && pdf.length() > 0L) { "PDF file is empty" }
        require(pdf.canonicalFile != outputEpub.canonicalFile) { "Output must be a new file" }
        val pageCount = renderer.pageCount(pdf) ?: error("Cannot open this PDF")
        require(pageCount in 1..MAX_PAGES) { "PDF page count exceeds the $MAX_PAGES-page limit" }

        withContext(Dispatchers.IO) {
            outputEpub.parentFile?.mkdirs()
            val tempDir = File(outputEpub.parentFile ?: outputEpub.parentFile, "pdf-epub-${System.nanoTime()}")
            check(tempDir.mkdirs()) { "Cannot create temporary conversion folder" }
            try {
                val imageFiles = HashMap<String, File>()
                val pageBodies = ArrayList<Pair<String, String>>(pageCount)
                for (page in 0 until pageCount) {
                    coroutineContext.ensureActive()
                    val imageName = "page-${(page + 1).toString().padStart(5, '0')}.jpg"
                    val imageFile = File(tempDir, imageName)
                    check(renderer.renderPage(pdf, page, PAGE_IMAGE_WIDTH, imageFile)) {
                        "Could not render PDF page ${page + 1}"
                    }
                    imageFiles[imageName] = imageFile
                    val text = renderer.extractPageText(pdf, page).orEmpty().trim()
                    val body = buildString {
                        if (text.isNotBlank()) {
                            append("<section><pre>")
                            append(escapeHtml(text))
                            append("</pre></section>")
                        }
                        append("<figure><img src=\"")
                        append(imageName)
                        append("\" alt=\"PDF page ${page + 1}\"/></figure>")
                    }
                    pageBodies += "Page ${page + 1}" to body
                    onProgress(page + 1, pageCount)
                }

                FileOutputStream(outputEpub).use { output ->
                    exportStreaming(
                        outputStream = output,
                        bookTitle = title,
                        language = "en",
                        totalChapters = pageBodies.size,
                        chapterLoader = { offset, count ->
                            pageBodies.subList(offset, minOf(offset + count, pageBodies.size))
                        },
                        imageByteLoader = { src -> imageFiles[src]?.readBytes() },
                    )
                }
                check(outputEpub.isFile && outputEpub.length() > 0L) { "EPUB export produced an empty file" }
                pageCount
            } finally {
                tempDir.deleteRecursively()
            }
        }
    }

    private fun escapeHtml(value: String): String = buildString(value.length) {
        value.forEach { char ->
            append(
                when (char) {
                    '&' -> "&amp;"
                    '<' -> "&lt;"
                    '>' -> "&gt;"
                    else -> char.toString()
                }
            )
        }
    }

    private companion object {
        const val MAX_PAGES = 2000
        const val PAGE_IMAGE_WIDTH = 1800
    }
}
