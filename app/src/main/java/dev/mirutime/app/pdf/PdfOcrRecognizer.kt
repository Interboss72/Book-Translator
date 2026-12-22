package dev.mirutime.app.pdf

import android.content.Context
import android.graphics.BitmapFactory
import com.googlecode.tesseract.android.TessBaseAPI
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Local OCR adapter. Language data is installed under filesDir/tessdata by
 * the app's model installer before this class is used.
 *
 * Coordinates returned by Tesseract are pixels in the rendered page bitmap.
 */
class PdfOcrRecognizer(context: Context) {
    private val appContext = context.applicationContext

    suspend fun recognize(imageFile: File): PdfPageTextLayout? = withContext(Dispatchers.IO) {
        require(imageFile.isFile && imageFile.length() > 0L) { "OCR input image is missing" }
        val bitmap = BitmapFactory.decodeFile(imageFile.absolutePath)
            ?: throw IllegalStateException("Cannot decode rendered PDF page for OCR")
        val tessdata = File(appContext.filesDir, "tessdata").apply { mkdirs() }
        listOf("rus", "eng").forEach { language ->
            val target = File(tessdata, "$language.traineddata")
            if (!target.isFile || target.length() == 0L) {
                appContext.assets.open("tessdata/$language.traineddata").use { input ->
                    target.outputStream().use { output -> input.copyTo(output) }
                }
            }
            require(target.isFile && target.length() > 0L) { "OCR model $language is missing" }
        }

        val api = TessBaseAPI()
        try {
            check(api.init(appContext.filesDir.absolutePath + "/", "rus+eng", TessBaseAPI.OEM_LSTM_ONLY)) {
                "Cannot initialize offline OCR engine"
            }
            api.setPageSegMode(TessBaseAPI.PageSegMode.PSM_AUTO)
            api.setImage(bitmap)
            // Force recognition before opening the iterator.
            val recognized = api.getUTF8Text().orEmpty()
            if (recognized.isBlank()) return@withContext null

            val iterator = api.resultIterator ?: return@withContext null
            val lines = mutableListOf<PdfPageTextLine>()
            try {
                iterator.begin()
                do {
                    val text = iterator.getUTF8Text(TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE)
                        ?.trim().orEmpty()
                    val bounds = iterator.getBoundingBox(TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE)
                    if (text.isNotBlank() && bounds.size >= 4 && bounds[2] > bounds[0] && bounds[3] > bounds[1]) {
                        lines += PdfPageTextLine(
                            text = text,
                            left = bounds[0].toFloat(),
                            top = bounds[1].toFloat(),
                            width = (bounds[2] - bounds[0]).toFloat(),
                            height = (bounds[3] - bounds[1]).toFloat(),
                            fontSize = (bounds[3] - bounds[1]).toFloat(),
                        )
                    }
                } while (iterator.next(TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE))
            } finally {
                iterator.delete()
            }
            if (lines.isEmpty()) null else PdfPageTextLayout(
                pageWidth = bitmap.width.toFloat(),
                pageHeight = bitmap.height.toFloat(),
                rotation = 0,
                lines = lines,
            )
        } finally {
            api.recycle()
            bitmap.recycle()
        }
    }
}
