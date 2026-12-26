package dev.mirutime.app.pdf

import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Canvas
import android.graphics.RectF
import android.graphics.Path
import android.graphics.PointF
import android.graphics.pdf.PdfRenderer
import android.os.IBinder
import android.os.ParcelFileDescriptor
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.contentstream.PDFGraphicsStreamEngine
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImage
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
        ): Boolean {
            var succeeded = false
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
                                    succeeded = true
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
            return succeeded
        }

        override fun extractPageTextLayout(
            pdf: ParcelFileDescriptor?,
            pageIndex: Int,
            dst: ParcelFileDescriptor?,
        ): Boolean {
            var succeeded = false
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
                            succeeded = true
                        }
                    }
                }
            } catch (e: Throwable) {
                MiruLog.event("pdf", "pdf_text_layout_failed", "page" to pageIndex, "error" to e::class.simpleName)
            }
            return succeeded
        }

        override fun extractPageImages(
            pdf: ParcelFileDescriptor?,
            pageIndex: Int,
            dst: ParcelFileDescriptor?,
        ): Boolean {
            var succeeded = false
            try {
                requireNotNull(pdf).use { source ->
                    requireNotNull(dst).use { target ->
                        val duplicate = ParcelFileDescriptor.dup(source.fileDescriptor)
                        val entries = org.json.JSONArray()
                        val assets = mutableListOf<Pair<String, ByteArray>>()
                        var pageWidth = 0f
                        var pageHeight = 0f
                        var pageRotation = 0
                        AutoCloseInputStream(duplicate).use { input ->
                            PDDocument.load(input).use { document ->
                                if (pageIndex !in 0 until document.numberOfPages) {
                                    throw IndexOutOfBoundsException("page $pageIndex")
                                }
                                val page = document.getPage(pageIndex)
                                val crop = page.cropBox
                                val rotation = ((page.rotation % 360) + 360) % 360
                                val displayWidth = if (rotation == 90 || rotation == 270) crop.height else crop.width
                                val displayHeight = if (rotation == 90 || rotation == 270) crop.width else crop.height
                                pageWidth = displayWidth
                                pageHeight = displayHeight
                                pageRotation = rotation
                                var order = 0
                                data class ImageFragment(
                                    val bitmap: Bitmap,
                                    val left: Float,
                                    val top: Float,
                                    val right: Float,
                                    val bottom: Float,
                                )
                                val fragments = mutableListOf<ImageFragment>()

                                fun writeAsset(bitmap: Bitmap, left: Float, top: Float, width: Float, height: Float) {
                                    if (width <= 0f || height <= 0f) {
                                        bitmap.recycle()
                                        return
                                    }
                                    try {
                                        val bytes = java.io.ByteArrayOutputStream().use { buffer ->
                                            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, buffer)) {
                                                throw IOException("PDF image PNG encoding failed")
                                            }
                                            buffer.toByteArray()
                                        }
                                        val name = "images/page-${pageIndex + 1}-${order + 1}.png"
                                        assets += name to bytes
                                        entries.put(
                                            org.json.JSONObject()
                                                .put("path", name)
                                                .put("pageIndex", pageIndex)
                                                .put("order", order++)
                                                .put("left", left)
                                                .put("top", top)
                                                .put("width", width)
                                                .put("height", height)
                                                .put("pixelWidth", bitmap.width)
                                                .put("pixelHeight", bitmap.height),
                                        )
                                    } finally {
                                        bitmap.recycle()
                                    }
                                }

                                fun flushTinyFragments() {
                                    if (fragments.isEmpty()) return
                                    // Build connected components using page-space proximity. A 1.5 pt
                                    // tolerance absorbs PDF rounding without joining separated artwork.
                                    val parent = IntArray(fragments.size) { it }
                                    fun root(index: Int): Int {
                                        var i = index
                                        while (parent[i] != i) {
                                            parent[i] = parent[parent[i]]
                                            i = parent[i]
                                        }
                                        return i
                                    }
                                    fun join(a: Int, b: Int) {
                                        val ra = root(a)
                                        val rb = root(b)
                                        if (ra != rb) parent[rb] = ra
                                    }
                                    val sorted = fragments.indices.sortedBy { fragments[it].left }
                                    for (position in sorted.indices) {
                                        val a = sorted[position]
                                        val first = fragments[a]
                                        var next = position + 1
                                        while (next < sorted.size) {
                                            val b = sorted[next]
                                            val second = fragments[b]
                                            if (second.left > first.right + 1.5f) break
                                            val xGap = maxOf(0f, maxOf(first.left, second.left) - minOf(first.right, second.right))
                                            val yGap = maxOf(0f, maxOf(first.top, second.top) - minOf(first.bottom, second.bottom))
                                            if (xGap <= 1.5f && yGap <= 1.5f) join(a, b)
                                            next++
                                        }
                                    }
                                    val groups = fragments.indices.groupBy(::root).values
                                    groups.forEach { indices ->
                                        val group = indices.map(fragments::get)
                                        val left = group.minOf { it.left }
                                        val top = group.minOf { it.top }
                                        val right = group.maxOf { it.right }
                                        val bottom = group.maxOf { it.bottom }
                                        val width = right - left
                                        val height = bottom - top
                                        // Only reconstruct a genuine mosaic. Isolated tiny marks remain
                                        // discarded, while ordinary standalone images use the normal path.
                                        if (group.size >= 3 && width >= 8f && height >= 8f) {
                                            val scale = minOf(4f, 4096f / maxOf(width, height)).coerceAtLeast(1f)
                                            val outWidth = (width * scale).toInt().coerceIn(1, 4096)
                                            val outHeight = (height * scale).toInt().coerceIn(1, 4096)
                                            val composite = Bitmap.createBitmap(outWidth, outHeight, Bitmap.Config.ARGB_8888)
                                            composite.eraseColor(Color.TRANSPARENT)
                                            val canvas = Canvas(composite)
                                            group.forEach { fragment ->
                                                val dstRect = RectF(
                                                    (fragment.left - left) * scale,
                                                    (fragment.top - top) * scale,
                                                    (fragment.right - left) * scale,
                                                    (fragment.bottom - top) * scale,
                                                )
                                                canvas.drawBitmap(fragment.bitmap, null, dstRect, null)
                                                fragment.bitmap.recycle()
                                            }
                                            writeAsset(composite, left, top, width, height)
                                        } else {
                                            group.forEach { it.bitmap.recycle() }
                                        }
                                    }
                                    fragments.clear()
                                }

                                val engine = object : PDFGraphicsStreamEngine(page) {
                                    override fun drawImage(pdImage: PDImage) {
                                        val matrix = graphicsState.currentTransformationMatrix
                                        val corners = listOf(
                                            matrix.transformPoint(0f, 0f),
                                            matrix.transformPoint(1f, 0f),
                                            matrix.transformPoint(0f, 1f),
                                            matrix.transformPoint(1f, 1f),
                                        )
                                        fun map(point: PointF): PointF {
                                            val x = point.x - crop.lowerLeftX
                                            val y = crop.upperRightY - point.y
                                            return when (rotation) {
                                                90 -> PointF(crop.height - y, x)
                                                180 -> PointF(crop.width - x, crop.height - y)
                                                270 -> PointF(y, crop.width - x)
                                                else -> PointF(x, y)
                                            }
                                        }
                                        val mapped = corners.map(::map)
                                        val left = mapped.minOf { it.x }.coerceIn(0f, displayWidth)
                                        val top = mapped.minOf { it.y }.coerceIn(0f, displayHeight)
                                        val right = mapped.maxOf { it.x }.coerceIn(0f, displayWidth)
                                        val bottom = mapped.maxOf { it.y }.coerceIn(0f, displayHeight)
                                        val width = right - left
                                        val height = bottom - top
                                        if (width <= 0f || height <= 0f) return
                                        // A page-sized raster is the scanned page itself, not an illustration.
                                        if (width >= displayWidth * 0.92f && height >= displayHeight * 0.92f) return
                                        val bitmap = pdImage.image ?: return
                                        if (width <= 2f || height <= 2f) {
                                            fragments += ImageFragment(bitmap, left, top, right, bottom)
                                            return
                                        }
                                        writeAsset(bitmap, left, top, width, height)
                                    }

                                    override fun appendRectangle(p0: PointF, p1: PointF, p2: PointF, p3: PointF) = Unit
                                    override fun clip(windingRule: Path.FillType) = Unit
                                    override fun moveTo(x: Float, y: Float) = Unit
                                    override fun lineTo(x: Float, y: Float) = Unit
                                    override fun curveTo(x1: Float, y1: Float, x2: Float, y2: Float, x3: Float, y3: Float) = Unit
                                    override fun getCurrentPoint(): PointF? = null
                                    override fun closePath() = Unit
                                    override fun endPath() = Unit
                                    override fun strokePath() = Unit
                                    override fun fillPath(windingRule: Path.FillType) = Unit
                                    override fun fillAndStrokePath(windingRule: Path.FillType) = Unit
                                    override fun shadingFill(shadingName: com.tom_roush.pdfbox.cos.COSName) = Unit
                                }
                                engine.processPage(page)
                                flushTinyFragments()

                            }
                        }
                        ZipOutputStream(FileOutputStream(target.fileDescriptor)).use { zip ->
                            zip.putNextEntry(ZipEntry("manifest.json"))
                            zip.write(
                                org.json.JSONObject()
                                    .put("pageIndex", pageIndex)
                                    .put("pageWidth", pageWidth)
                                    .put("pageHeight", pageHeight)
                                    .put("rotation", pageRotation)
                                    .put("images", entries)
                                    .toString().toByteArray(Charsets.UTF_8),
                            )
                            zip.closeEntry()
                            assets.forEach { (name, bytes) ->
                                zip.putNextEntry(ZipEntry(name))
                                zip.write(bytes)
                                zip.closeEntry()
                            }
                        }
                        succeeded = true
                    }
                }
            } catch (e: Throwable) {
                MiruLog.event("pdf", "pdf_image_extract_failed", "page" to pageIndex, "error" to e::class.simpleName)
            }
            return succeeded
        }

        override fun exportTranslatedPdf(
            pdf: ParcelFileDescriptor?,
            overlays: ParcelFileDescriptor?,
            dst: ParcelFileDescriptor?,
        ): Boolean {
            var succeeded = false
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
                                        succeeded = true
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
            return succeeded
        }

        override fun extractPageText(
            pdf: ParcelFileDescriptor?,
            pageIndex: Int,
            dst: ParcelFileDescriptor?,
        ): Boolean {
            var succeeded = false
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
                        succeeded = true
                        }
                    }
                }
            } catch (e: Throwable) {
                MiruLog.event("pdf", "pdf_text_extract_failed", "page" to pageIndex, "error" to e::class.simpleName)
            }
            return succeeded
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
