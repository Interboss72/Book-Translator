package dev.mirutime.app.pdf

import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.IBinder
import android.os.ParcelFileDescriptor
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.font.PDType0Font
import com.tom_roush.pdfbox.text.PDFTextStripper
import dev.mirutime.core.log.MiruLog
import android.os.ParcelFileDescriptor.AutoCloseInputStream
import java.io.FileOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject

/**
 * Untrusted PDF parsing stays inside the isolated service. The service has no
 * permissions or network access; only duplicated input and output descriptors
 * cross the process boundary.
 */
class PdfRenderService : Service() {

    override fun onCreate() {
        super.onCreate()
        PDFBoxResourceLoader.init(applicationContext)
    }

    override fun onBind(intent: Intent?): IBinder = RenderBinder()

    private inner class RenderBinder : IPdfRenderService.Stub() {
        override fun pageCount(pdf: ParcelFileDescriptor?): Int = try {
            requireNotNull(pdf).use { source -> withRenderer(source) { it.pageCount } }
        } catch (e: Throwable) {
            MiruLog.event("pdf", "pdf_open_failed", "error" to e::class.simpleName)
            -1
        }

        override fun renderPage(
            pdf: ParcelFileDescriptor?,
            pageIndex: Int,
            maxWidthPx: Int,
            dst: ParcelFileDescriptor?,
        ) {
            try {
                requireNotNull(pdf).use { source ->
                    requireNotNull(dst).use { target ->
                        withRenderer(source) { renderer ->
                            if (pageIndex < 0 || pageIndex >= renderer.pageCount) {
                                throw IndexOutOfBoundsException("page $pageIndex")
                            }
                            renderer.openPage(pageIndex).use { page ->
                                val bitmap = bitmapFor(page, maxWidthPx)
                                try {
                                    page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                    writeJpeg(bitmap, target)
                                } finally {
                                    bitmap.recycle()
                                }
                            }
                        }
                    }
                }
            } catch (e: Throwable) {
                MiruLog.event("pdf", "pdf_render_failed", "page" to pageIndex, "error" to e::class.simpleName)
            }
        }

        override fun extractPageTextLayout(
            pdf: ParcelFileDescriptor?,
            pageIndex: Int,
            dst: ParcelFileDescriptor?,
        ) {
            try {
                requireNotNull(pdf).use { source ->
                    requireNotNull(dst).use { target ->
                        val duplicate = ParcelFileDescriptor.dup(source.fileDescriptor)
                        val json = AutoCloseInputStream(duplicate).use { input ->
                            PDDocument.load(input).use { document ->
                                if (pageIndex < 0 || pageIndex >= document.numberOfPages) {
                                    throw IndexOutOfBoundsException("page $pageIndex")
                                }
                                val page = document.getPage(pageIndex)
                                val crop = page.cropBox
                                val rotation = ((page.rotation % 360) + 360) % 360
                                val pageWidth = if (rotation == 90 || rotation == 270) crop.height else crop.width
                                val pageHeight = if (rotation == 90 || rotation == 270) crop.width else crop.height
                                val lines = org.json.JSONArray()
                                val stripper = object : PDFTextStripper() {
                                    init {
                                        startPage = pageIndex + 1
                                        endPage = pageIndex + 1
                                        sortByPosition = true
                                    }

                                    override fun writeString(
                                        text: String,
                                        textPositions: MutableList<com.tom_roush.pdfbox.text.TextPosition>,
                                    ) {
                                        val positions = textPositions.filter { it.unicode.isNotEmpty() }
                                        if (text.isBlank() || positions.isEmpty()) return
                                        val left = positions.minOf { it.xDirAdj }
                                        val top = positions.minOf { it.yDirAdj - it.heightDir }
                                        val right = positions.maxOf { it.xDirAdj + it.widthDirAdj }
                                        val bottom = positions.maxOf { it.yDirAdj }
                                        val height = (bottom - top).coerceAtLeast(0.1f)
                                        val fontSize = positions.map { it.fontSizeInPt }
                                            .filter { it.isFinite() && it > 0f }
                                            .average().toFloat().takeIf { it.isFinite() } ?: height
                                        lines.put(
                                            org.json.JSONObject()
                                                .put("text", text)
                                                .put("left", left)
                                                .put("top", top)
                                                .put("width", (right - left).coerceAtLeast(0.1f))
                                                .put("height", height)
                                                .put("fontSize", fontSize),
                                        )
                                    }
                                }
                                stripper.getText(document)
                                org.json.JSONObject()
                                    .put("pageWidth", pageWidth)
                                    .put("pageHeight", pageHeight)
                                    .put("rotation", rotation)
                                    .put("lines", lines)
                                    .toString()
                            }
                        }
                        FileOutputStream(target.fileDescriptor).use { output ->
                            output.write(json.toByteArray(Charsets.UTF_8))
                            output.flush()
                        }
                    }
                }
            } catch (e: Throwable) {
                MiruLog.event("pdf", "pdf_text_layout_failed", "page" to pageIndex, "error" to e::class.simpleName)
            }
        }

        override fun exportTranslatedPdf(
            pdf: ParcelFileDescriptor?,
            overlays: ParcelFileDescriptor?,
            dst: ParcelFileDescriptor?,
        ) {
            try {
                requireNotNull(pdf).use { source ->
                    requireNotNull(overlays).use { overlayFd ->
                        requireNotNull(dst).use { target ->
                            val sourceCopy = ParcelFileDescriptor.dup(source.fileDescriptor)
                            val overlayCopy = ParcelFileDescriptor.dup(overlayFd.fileDescriptor)
                            val overlayJson = AutoCloseInputStream(overlayCopy).use {
                                it.readBytes().toString(Charsets.UTF_8)
                            }
                            AutoCloseInputStream(sourceCopy).use { input ->
                                PDDocument.load(input).use { document ->
                                    val root = org.json.JSONObject(overlayJson)
                                    val pages = root.optJSONArray("pages")
                                        ?: throw IllegalArgumentException("Missing pages")
                                    val fontFile = File("/system/fonts/NotoSans-Regular.ttf")
                                    if (!fontFile.isFile) {
                                        throw IllegalStateException("System font unavailable")
                                    }
                                    val font = FileInputStream(fontFile).use {
                                        PDType0Font.load(document, it)
                                    }
                                    for (pageIndex in 0 until pages.length()) {
                                        val pageOverlay = pages.optJSONObject(pageIndex) ?: continue
                                        val pageIndexValue = pageOverlay.optInt("pageIndex", pageIndex)
                                        if (pageIndexValue !in 0 until document.numberOfPages) {
                                            throw IndexOutOfBoundsException("page $pageIndexValue")
                                        }
                                        val page = document.getPage(pageIndexValue)
                                        val rotation = ((page.rotation % 360) + 360) % 360
                                        // Until rotated-page transforms are validated, fail closed
                                        // rather than silently placing text at incorrect coordinates.
                                        if (rotation != 0) {
                                            throw IllegalArgumentException("Rotated PDF pages are not supported yet")
                                        }
                                        val crop = page.cropBox
                                        val lines = pageOverlay.optJSONArray("lines") ?: continue
                                        PDPageContentStream(
                                            document,
                                            page,
                                            PDPageContentStream.AppendMode.APPEND,
                                            true,
                                            true,
                                        ).use { canvas ->
                                            for (lineIndex in 0 until lines.length()) {
                                                val line = lines.optJSONObject(lineIndex) ?: continue
                                                val translated = line.optString("translated").trim()
                                                if (translated.isEmpty()) continue
                                                val left = line.optDouble("left", Double.NaN).toFloat()
                                                val top = line.optDouble("top", Double.NaN).toFloat()
                                                val width = line.optDouble("width", Double.NaN).toFloat()
                                                val height = line.optDouble("height", Double.NaN).toFloat()
                                                val requestedSize = line.optDouble("fontSize", Double.NaN).toFloat()
                                                if (
                                                    !left.isFinite() || !top.isFinite() ||
                                                    !width.isFinite() || !height.isFinite() ||
                                                    !requestedSize.isFinite() || width <= 0f || height <= 0f
                                                ) continue
                                                val x = crop.lowerLeftX + left
                                                val topY = crop.upperRightY - top
                                                val pad = (height * 0.08f).coerceIn(0.5f, 2f)
                                                val boxBottom = topY - height - pad
                                                val boxHeight = height + pad * 2f
                                                canvas.setNonStrokingColor(1f, 1f, 1f)
                                                canvas.addRect(x - pad, boxBottom, width + pad * 2f, boxHeight)
                                                canvas.fill()

                                                var fontSize = requestedSize.coerceIn(4f, 72f)
                                                val maxTextWidth = (width - 1f).coerceAtLeast(1f)
                                                val measured = font.getStringWidth(translated) / 1000f * fontSize
                                                if (measured > maxTextWidth && measured > 0f) {
                                                    fontSize = (fontSize * maxTextWidth / measured).coerceAtLeast(4f)
                                                }
                                                val baseline = topY - (height * 0.82f)
                                                canvas.beginText()
                                                canvas.setFont(font, fontSize)
                                                canvas.setNonStrokingColor(0f, 0f, 0f)
                                                canvas.newLineAtOffset(x, baseline)
                                                canvas.showText(translated)
                                                canvas.endText()
                                            }
                                        }
                                    }
                                    FileOutputStream(target.fileDescriptor).use { output ->
                                        document.save(output)
                                        output.flush()
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (e: Throwable) {
                MiruLog.event(
                    "pdf",
                    "pdf_export_failed",
                    "error" to e::class.simpleName,
                )
            }
        }

        override fun extractPageImages(
            pdf: ParcelFileDescriptor?,
            pageIndex: Int,
            dst: ParcelFileDescriptor?,
        ) {
            try {
                requireNotNull(pdf).use { source ->
                    requireNotNull(dst).use { target ->
                        val duplicate = ParcelFileDescriptor.dup(source.fileDescriptor)
                        AutoCloseInputStream(duplicate).use { input ->
                            PDDocument.load(input).use { document ->
                                require(pageIndex in 0 until document.numberOfPages) {
                                    "Invalid PDF page index: $pageIndex"
                                }
                                val resources = document.getPage(pageIndex).resources
                                FileOutputStream(target.fileDescriptor).use { raw ->
                                    ZipOutputStream(raw).use { zip ->
                                        var imageIndex = 0
                                        for (name in resources.xObjectNames) {
                                            val image = runCatching { resources.getXObject(name) as? PDImageXObject }
                                                .getOrNull() ?: continue
                                            val suffix = image.suffix?.lowercase()
                                                ?.takeIf { it.matches(Regex("[a-z0-9]{2,5}")) } ?: "bin"
                                            val entryName = "image-%03d.%s".format(++imageIndex, suffix)
                                            zip.putNextEntry(ZipEntry(entryName))
                                            image.createInputStream().use { it.copyTo(zip) }
                                            zip.closeEntry()
                                        }
                                        zip.finish()
                                        zip.flush()
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (e: Throwable) {
                MiruLog.event("pdf", "pdf_image_extract_failed", "page" to pageIndex, "error" to e::class.simpleName)
            }
        }

        override fun extractPageText(
            pdf: ParcelFileDescriptor?,
            pageIndex: Int,
            dst: ParcelFileDescriptor?,
        ) {
            try {
                requireNotNull(pdf).use { source ->
                    requireNotNull(dst).use { target ->
                        val duplicate = ParcelFileDescriptor.dup(source.fileDescriptor)
                        val text = AutoCloseInputStream(duplicate).use { input ->
                            PDDocument.load(input).use { document ->
                                if (pageIndex < 0 || pageIndex >= document.numberOfPages) {
                                    throw IndexOutOfBoundsException("page $pageIndex")
                                }
                                PDFTextStripper().run {
                                    startPage = pageIndex + 1
                                    endPage = pageIndex + 1
                                    sortByPosition = true
                                    getText(document)
                                }
                            }
                        }
                        FileOutputStream(target.fileDescriptor).use { output ->
                            output.write(text.toByteArray(Charsets.UTF_8))
                            output.flush()
                        }
                    }
                }
            } catch (e: Throwable) {
                MiruLog.event("pdf", "pdf_text_extract_failed", "page" to pageIndex, "error" to e::class.simpleName)
            }
        }
    }

    private inline fun <T> withRenderer(pdf: ParcelFileDescriptor, block: (PdfRenderer) -> T): T {
        val dup = ParcelFileDescriptor.dup(pdf.fileDescriptor)
        val renderer = try {
            PdfRenderer(dup)
        } catch (e: Throwable) {
            dup.close()
            throw e
        }
        return renderer.use(block)
    }

    private fun bitmapFor(page: PdfRenderer.Page, maxWidthPx: Int): Bitmap {
        val width = maxWidthPx.coerceIn(1, MAX_RENDER_WIDTH_PX)
        val height = ((width.toLong() * page.height) / page.width).toInt().coerceAtLeast(1)
        val scale = if (maxOf(width, height) > MAX_BITMAP_DIM_PX) {
            MAX_BITMAP_DIM_PX.toFloat() / maxOf(width, height)
        } else 1f
        val w = (width * scale).toInt().coerceAtLeast(1)
        val h = (height * scale).toInt().coerceAtLeast(1)
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { it.eraseColor(Color.WHITE) }
    }

    private fun writeJpeg(bitmap: Bitmap, dst: ParcelFileDescriptor) {
        val stream = FileOutputStream(dst.fileDescriptor)
        if (!bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, stream)) {
            throw IOException("JPEG encode failed")
        }
        stream.flush()
    }

    private companion object {
        const val MAX_RENDER_WIDTH_PX = 2048
        const val MAX_BITMAP_DIM_PX = 4096
        const val JPEG_QUALITY = 85
    }
}
