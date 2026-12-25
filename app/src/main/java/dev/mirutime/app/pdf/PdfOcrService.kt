package dev.mirutime.app.pdf
import android.app.Service
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.IBinder
import android.os.ParcelFileDescriptor
import com.googlecode.tesseract.android.TessBaseAPI
import dev.mirutime.core.log.MiruLog
import java.io.File
import java.io.FileOutputStream
import org.json.JSONArray
import org.json.JSONObject
class PdfOcrService : Service() {
 override fun onBind(intent: Intent?): IBinder = OcrBinder()
 private inner class OcrBinder : IPdfOcrService.Stub() {
  override fun recognize(image: ParcelFileDescriptor?, result: ParcelFileDescriptor?, languages: String?): Boolean = try {
   requireNotNull(image).use { source -> requireNotNull(result).use { target ->
    val requested = requireNotNull(languages).split('+').map { it.trim().lowercase() }.filter { it.isNotBlank() }.distinct()
    check(requested.isNotEmpty() && requested.all { it in SUPPORTED_LANGUAGES }) { "Unsupported OCR languages" }
    val languageSpec = requested.joinToString("+")
    val bitmap = ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(source.fileDescriptor)).use { BitmapFactory.decodeStream(it) } ?: error("Cannot decode OCR image")
    try {
     val data = File(filesDir,"tessdata").apply { mkdirs() }
     requested.forEach { lang -> val model=File(data,"$lang.traineddata"); if(!model.isFile || model.length()==0L) assets.open("tessdata/$lang.traineddata").use { input -> model.outputStream().use { input.copyTo(it) } }; check(model.isFile && model.length()>0L) }
     val api=TessBaseAPI()
     try {
      check(api.init(filesDir.absolutePath+"/",languageSpec,TessBaseAPI.OEM_LSTM_ONLY)) { "Cannot initialize OCR for $languageSpec" }
      api.setPageSegMode(TessBaseAPI.PageSegMode.PSM_AUTO); api.setImage(bitmap)
      check(api.getUTF8Text().orEmpty().isNotBlank()) { "OCR returned empty text" }
      val iterator=api.resultIterator ?: error("OCR iterator unavailable")
      val lines=JSONArray(); val confidence=mutableListOf<Float>()
      try { iterator.begin(); do {
       val text=iterator.getUTF8Text(TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE)?.trim().orEmpty()
       val b=iterator.getBoundingBox(TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE); val c=iterator.confidence(TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE)
       if(text.isNotBlank() && b.size>=4 && b[2]>b[0] && b[3]>b[1]) { confidence+=c; lines.put(JSONObject().put("text",text).put("left",b[0]).put("top",b[1]).put("width",b[2]-b[0]).put("height",b[3]-b[1]).put("fontSize",b[3]-b[1])) }
      } while(iterator.next(TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE)) } finally { iterator.delete() }
      check(lines.length()>=3) { "OCR found too few readable lines" }
      val avg=confidence.average().toFloat(); check(avg.isFinite() && avg>=45f) { "OCR confidence too low: ${avg.toInt()}%" }
      val json=JSONObject().put("pageWidth",bitmap.width).put("pageHeight",bitmap.height).put("rotation",0).put("lines",lines).toString()
      FileOutputStream(target.fileDescriptor).use { it.write(json.toByteArray(Charsets.UTF_8)); it.flush() }; true
     } finally { api.recycle() }
    } finally { bitmap.recycle() }
   } }
  } catch(t:Throwable) { MiruLog.event("pdf","pdf_ocr_failed","error" to (t::class.simpleName ?: "unknown")); false }
 }
 private companion object {
  val SUPPORTED_LANGUAGES = setOf("rus", "eng")
 }
}
