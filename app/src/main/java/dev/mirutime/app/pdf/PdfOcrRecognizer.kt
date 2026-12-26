package dev.mirutime.app.pdf

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.ParcelFileDescriptor
import dev.mirutime.core.log.MiruLog
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Binds to the isolated-from-renderer OCR process for one page at a time.
 * Connection failures are surfaced with their actual cause instead of being
 * collapsed into a generic timeout.
 */
class PdfOcrRecognizer(context: Context) {
    private val appContext = context.applicationContext

    suspend fun recognize(
        imageFile: File,
        languages: String = "rus+eng",
    ): PdfPageTextLayout? = withContext(Dispatchers.IO) {
        require(imageFile.isFile && imageFile.length() > 0L) {
            "OCR input image is missing"
        }

        val normalizedLanguages = languages.split('+', ',', ' ')
            .map { it.trim().lowercase() }
            .filter { it.isNotBlank() }
            .distinct()
            .also {
                require(it.isNotEmpty() && it.all { lang -> lang in SUPPORTED_LANGUAGES }) {
                    "Unsupported OCR language selection: $languages"
                }
            }
            .joinToString("+")

        val output = File.createTempFile("pdf-ocr-", ".json", appContext.cacheDir)
        val startedAt = android.os.SystemClock.elapsedRealtime()
        try {
            val ready = CompletableDeferred<IPdfOcrService?>()
            val connection = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                    MiruLog.event("pdf", "pdf_ocr_service_connected", "component" to name?.className.orEmpty())
                    val service = binder?.let { IPdfOcrService.Stub.asInterface(it) }
                    if (service == null) {
                        ready.completeExceptionally(
                            IllegalStateException("OCR service connected with an empty Binder"),
                        )
                    } else {
                        ready.complete(service)
                    }
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    val failure = IllegalStateException("OCR service process disconnected: $name")
                    MiruLog.e("pdf", "event=pdf_ocr_service_disconnected", failure)
                    ready.completeExceptionally(failure)
                }

                override fun onBindingDied(name: ComponentName?) {
                    val failure = IllegalStateException("OCR service binding died: $name")
                    MiruLog.e("pdf", "event=pdf_ocr_binding_died", failure)
                    ready.completeExceptionally(failure)
                }

                override fun onNullBinding(name: ComponentName?) {
                    val failure = IllegalStateException("OCR service returned a null binding: $name")
                    MiruLog.e("pdf", "event=pdf_ocr_null_binding", failure)
                    ready.completeExceptionally(failure)
                }
            }

            val bound = try {
                appContext.bindService(
                    Intent(appContext, PdfOcrService::class.java),
                    connection,
                    Context.BIND_AUTO_CREATE,
                )
            } catch (failure: Exception) {
                MiruLog.event(
                    "pdf",
                    "pdf_ocr_bind_exception",
                    "error" to (failure::class.simpleName ?: "unknown"),
                )
                throw IllegalStateException(
                    "Cannot bind offline OCR service: ${failure.message ?: failure.javaClass.simpleName}",
                    failure,
                )
            }
            check(bound) {
                MiruLog.event("pdf", "pdf_ocr_bind_rejected", "image_bytes" to imageFile.length())
                "Android rejected the OCR service binding"
            }

            try {
                val service = withTimeoutOrNull(SERVICE_BIND_TIMEOUT_MS) {
                    ready.await()
                } ?: run {
                    val elapsed = android.os.SystemClock.elapsedRealtime() - startedAt
                    MiruLog.event(
                        "pdf",
                        "pdf_ocr_bind_timeout",
                        "timeout_ms" to SERVICE_BIND_TIMEOUT_MS,
                        "elapsed_ms" to elapsed,
                        "image_bytes" to imageFile.length(),
                    )
                    error("OCR service connection timed out after ${elapsed}ms")
                }

                val ok = try {
                    ParcelFileDescriptor.open(
                        imageFile,
                        ParcelFileDescriptor.MODE_READ_ONLY,
                    ).use { source ->
                        ParcelFileDescriptor.open(
                            output,
                            ParcelFileDescriptor.MODE_CREATE or
                                ParcelFileDescriptor.MODE_TRUNCATE or
                                ParcelFileDescriptor.MODE_WRITE_ONLY,
                        ).use { target ->
                            service.recognize(source, target, normalizedLanguages)
                        }
                    }
                } catch (failure: Exception) {
                    MiruLog.e(
                        "pdf",
                        "event=pdf_ocr_binder_call_failed image_bytes=${imageFile.length()}",
                        failure,
                    )
                    throw IllegalStateException(
                        "OCR Binder call failed: ${failure.message ?: failure.javaClass.simpleName}",
                        failure,
                    )
                }

                check(ok && output.length() > 0L) {
                    "Offline OCR service returned failure (image ${imageFile.length()} bytes)"
                }
                PdfPageTextLayout.fromJson(output.readText(Charsets.UTF_8))
                    ?: error("OCR returned invalid layout")
            } finally {
                runCatching { appContext.unbindService(connection) }
            }
        } finally {
            output.delete()
        }
    }

    private companion object {
        const val SERVICE_BIND_TIMEOUT_MS = 30_000L
        val SUPPORTED_LANGUAGES = setOf("rus", "eng")
    }
}
