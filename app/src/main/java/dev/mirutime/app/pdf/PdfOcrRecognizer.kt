package dev.mirutime.app.pdf
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.ParcelFileDescriptor
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
class PdfOcrRecognizer(context: Context) {
 private val appContext=context.applicationContext
 suspend fun recognize(imageFile: File, languages: String = "rus+eng"): PdfPageTextLayout? = withContext(Dispatchers.IO) {
  require(imageFile.isFile && imageFile.length()>0L) { "OCR input image is missing" }
  val normalizedLanguages = languages.split('+', ',', ' ')
   .map { it.trim().lowercase() }
   .filter { it.isNotBlank() }
   .distinct()
   .also { require(it.isNotEmpty() && it.all { lang -> lang in SUPPORTED_LANGUAGES }) { "Unsupported OCR language selection: $languages" } }
   .joinToString("+")
  val output=File.createTempFile("pdf-ocr-",".json",appContext.cacheDir)
  try {
   val ready=CompletableDeferred<IPdfOcrService?>()
   val connection=object:ServiceConnection {
    override fun onServiceConnected(name:ComponentName?, binder:IBinder?) { ready.complete(binder?.let { IPdfOcrService.Stub.asInterface(it) }) }
    override fun onServiceDisconnected(name:ComponentName?) {}
    override fun onBindingDied(name:ComponentName?) { ready.complete(null) }
    override fun onNullBinding(name:ComponentName?) { ready.complete(null) }
   }
   check(appContext.bindService(Intent(appContext,PdfOcrService::class.java),connection,Context.BIND_AUTO_CREATE)) { "Cannot start offline OCR service" }
   try {
    val svc=withTimeoutOrNull(10000L) { ready.await() } ?: error("OCR service did not connect")
    val ok=ParcelFileDescriptor.open(imageFile,ParcelFileDescriptor.MODE_READ_ONLY).use { src ->
     ParcelFileDescriptor.open(output,ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE or ParcelFileDescriptor.MODE_WRITE_ONLY).use { dst -> svc.recognize(src,dst,normalizedLanguages) }
    }
    check(ok && output.length()>0L) { "Offline OCR failed" }
    PdfPageTextLayout.fromJson(output.readText(Charsets.UTF_8)) ?: error("OCR returned invalid layout")
   } finally { runCatching { appContext.unbindService(connection) } }
  } finally { output.delete() }
 }
 private companion object {
  val SUPPORTED_LANGUAGES = setOf("rus", "eng")
 }
}
