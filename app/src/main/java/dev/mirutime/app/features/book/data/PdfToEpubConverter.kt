package dev.mirutime.app.features.book.data

import dev.mirutime.app.pdf.PdfPageRenderer
import dev.mirutime.core.local.exportStreaming
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

/**
 * Reflows the PDF text layer into EPUB chapters and embeds the page's original
 * image XObjects as independent EPUB resources. It deliberately does not rasterize
 * whole pages. Image resources are currently kept in page resource order; exact
 * inline placement is a separate graphics-operator/layout pass.
 *
 * Scanned pages without a text layer are reported as such instead of silently
 * being converted into giant JPEG pages. OCR can be added as an explicit mode.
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
            val tempParent = outputEpub.absoluteFile.parentFile
            check(tempParent.mkdirs() || tempParent.isDirectory) { "Cannot create output folder" }
            val tempDir = File(tempParent, "pdf-epub-${System.nanoTime()}")
            check(tempDir.mkdirs()) { "Cannot create temporary conversion folder" }
            try {
                val imageFiles = LinkedHashMap<String, File>()
                val pageBodies = ArrayList<Pair<String, String>>(pageCount)
                var pagesWithText = 0
                var extractedImages = 0

                for (page in 0 until pageCount) {
                    coroutineContext.ensureActive()
                    val text = renderer.extractPageText(pdf, page)?.trim().orEmpty()
                    val imageZip = File(tempDir, "page-${page + 1}.zip")
                    val pageImageNames = mutableListOf<String>()
                    if (renderer.extractPageImages(pdf, page, imageZip)) {
                        ZipInputStream(imageZip.inputStream().buffered()).use { zip ->
                            var entry = zip.nextEntry
                            var index = 0
                            while (entry != null) {
                                if (!entry.isDirectory && safeImageEntry(entry.name)) {
                                    val bytes = zip.readBytes()
                                    if (bytes.isNotEmpty() && bytes.size <= MAX_IMAGE_BYTES) {
                                        val ext = entry.name.substringAfterLast('.', "bin").lowercase()
                                            .takeIf { it.matches(Regex("[a-z0-9]{2,5}")) } ?: "bin"
                                        val epubName = "images/page-${(page + 1).toString().padStart(5, '0')}-${(++index).toString().padStart(3, '0')}.$ext"
                                        val imageFile = File(tempDir, "image-${page + 1}-$index.$ext")
                                        imageFile.writeBytes(bytes)
                                        imageFiles[epubName] = imageFile
                                        pageImageNames += epubName
                                        extractedImages++
                                    }
                                }
                                zip.closeEntry()
                                entry = zip.nextEntry
                            }
                        }
                    }
                    imageZip.delete()

                    if (text.isNotBlank()) pagesWithText++
                    val body = buildString {
                        if (text.isNotBlank()) {
                            append("<section><pre>")
                            append(escapeHtml(text))
                            append("</pre></section>")
                        }
                        pageImageNames.forEach { src ->
                            append("<figure><img src=\"")
                            append(src)
                            append("\" alt=\"Embedded PDF image\"/></figure>")
                        }
                        if (text.isBlank() && pageImageNames.isEmpty()) {
                            append("<p>[No extractable text or embedded images on this page]</p>")
                        }
                    }
                    pageBodies += "Page ${page + 1}" to body
                    onProgress(page + 1, pageCount)
                }

                require(pagesWithText > 0 || extractedImages > 0) {
                    "No extractable text or embedded images were found. This may be a scanned PDF; OCR mode is required."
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

    private fun safeImageEntry(name: String): Boolean =
        !name.startsWith("/") && name.split('/').none { it == ".." } &&
            name.substringAfterLast('.', "").lowercase() in IMAGE_EXTENSIONS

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
        const val MAX_IMAGE_BYTES = 32 * 1024 * 1024
        val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "gif", "webp", "tif", "tiff", "jp2", "jpx", "jb2", "bin")
    }
}
