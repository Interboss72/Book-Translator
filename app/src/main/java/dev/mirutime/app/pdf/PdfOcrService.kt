package dev.mirutime.app.pdf

import android.app.Service
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import com.googlecode.tesseract.android.TessBaseAPI
import dev.mirutime.core.log.MiruLog
import java.io.File
import java.io.FileOutputStream
import org.json.JSONArray
import org.json.JSONObject

/**
 * Dedicated OCR worker. MiruApp detects the :pdf_ocr process and deliberately
 * skips the main application graph, keeping Room/WorkManager/network startup
 * out of this Binder service.
 */
class PdfOcrService : Service() {
    override fun onCreate() {
        super.onCreate()
        MiruLog.event("pdf", "pdf_ocr_service_created", "pid" to android.os.Process.myPid())
    }

    override fun onBind(intent: Intent?): IBinder = OcrBinder()

    override fun onDestroy() {
        MiruLog.event("pdf", "pdf_ocr_service_destroyed", "pid" to android.os.Process.myPid())
        super.onDestroy()
    }

    private inner class OcrBinder : IPdfOcrService.Stub() {
        override fun recognize(
            image: ParcelFileDescriptor?,
            result: ParcelFileDescriptor?,
            languages: String?,
        ): Boolean {
            val startedAt = SystemClock.elapsedRealtime()
            return try {
                requireNotNull(image).use { source ->
                    requireNotNull(result).use { target ->
                        val requested = requireNotNull(languages)
                            .split('+')
                            .map { it.trim().lowercase() }
                            .filter { it.isNotBlank() }
                            .distinct()
                        check(requested.isNotEmpty() && requested.all { it in SUPPORTED_LANGUAGES }) {
                            "Unsupported OCR languages: $languages"
                        }
                        val languageSpec = requested.joinToString("+")
                        MiruLog.event(
                            "pdf",
                            "pdf_ocr_started",
                            "languages" to languageSpec,
                            "pid" to android.os.Process.myPid(),
                        )

                        val bitmap = ParcelFileDescriptor.AutoCloseInputStream(
                            ParcelFileDescriptor.dup(source.fileDescriptor),
                        ).use { BitmapFactory.decodeStream(it) }
                            ?: error("Cannot decode OCR image")

                        try {
                            val data = File(filesDir, "tessdata").apply { mkdirs() }
                            requested.forEach { lang ->
                                val model = File(data, "$lang.traineddata")
                                if (!model.isFile || model.length() == 0L) {
                                    assets.open("tessdata/$lang.traineddata").use { input ->
                                        model.outputStream().use { output -> input.copyTo(output) }
                                    }
                                }
                                check(model.isFile && model.length() > 0L) {
                                    "OCR language data is missing: $lang"
                                }
                            }

                            val api = TessBaseAPI()
                            try {
                                check(
                                    api.init(
                                        filesDir.absolutePath + "/",
                                        languageSpec,
                                        TessBaseAPI.OEM_LSTM_ONLY,
                                    ),
                                ) { "Cannot initialize OCR for $languageSpec" }
                                api.setPageSegMode(TessBaseAPI.PageSegMode.PSM_AUTO)
                                api.setImage(bitmap)
                                check(api.getUTF8Text().orEmpty().isNotBlank()) {
                                    "OCR returned empty text"
                                }

                                val iterator = api.resultIterator
                                    ?: error("OCR iterator unavailable")
                                val lines = JSONArray()
                                val confidence = mutableListOf<Float>()
                                try {
                                    iterator.begin()
                                    do {
                                        val text = iterator.getUTF8Text(
                                            TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE,
                                        )?.trim().orEmpty()
                                        val bounds = iterator.getBoundingBox(
                                            TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE,
                                        )
                                        val score = iterator.confidence(
                                            TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE,
                                        )
                                        if (
                                            text.isNotBlank() &&
                                            bounds.size >= 4 &&
                                            bounds[2] > bounds[0] &&
                                            bounds[3] > bounds[1]
                                        ) {
                                            confidence += score
                                            lines.put(
                                                JSONObject()
                                                    .put("text", text)
                                                    .put("left", bounds[0])
                                                    .put("top", bounds[1])
                                                    .put("width", bounds[2] - bounds[0])
                                                    .put("height", bounds[3] - bounds[1])
                                                    .put("fontSize", bounds[3] - bounds[1]),
                                            )
                                        }
                                    } while (
                                        iterator.next(TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE)
                                    )
                                } finally {
                                    iterator.delete()
                                }

                                check(lines.length() >= 3) { "OCR found too few readable lines" }
                                val averageConfidence = confidence.average().toFloat()
                                check(
                                    averageConfidence.isFinite() && averageConfidence >= 45f,
                                ) {
                                    "OCR confidence too low: ${averageConfidence.toInt()}%"
                                }

                                val json = JSONObject()
                                    .put("pageWidth", bitmap.width)
                                    .put("pageHeight", bitmap.height)
                                    .put("rotation", 0)
                                    .put("lines", lines)
                                    .toString()
                                FileOutputStream(target.fileDescriptor).use { output ->
                                    output.write(json.toByteArray(Charsets.UTF_8))
                                    output.flush()
                                }
                                true
                            } finally {
                                api.recycle()
                            }
                        } finally {
                            bitmap.recycle()
                        }
                    }
                }
            } catch (failure: Exception) {
                // Keep the complete stack trace. The previous event logged only the
                // exception class, which discarded the useful diagnostic evidence.
                MiruLog.e("pdf", "event=pdf_ocr_failed languages=${languages.orEmpty()}", failure)
                false
            } finally {
                MiruLog.event(
                    "pdf",
                    "pdf_ocr_finished",
                    "elapsed_ms" to (SystemClock.elapsedRealtime() - startedAt),
                    "pid" to android.os.Process.myPid(),
                )
            }
        }
    }

    private companion object {
        val SUPPORTED_LANGUAGES = setOf("rus", "eng")
    }
}
