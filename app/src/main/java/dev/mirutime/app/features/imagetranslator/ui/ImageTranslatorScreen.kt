package dev.mirutime.app.features.imagetranslator.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import dev.mirutime.app.di.ReaderGraph
import dev.mirutime.app.features.settings.data.AppSettings
import dev.mirutime.app.features.translation.domain.TranslationRequest
import dev.mirutime.translator.LanguageCode
import dev.mirutime.translator.PromptSpec
import dev.mirutime.translator.ProviderId
import dev.mirutime.translator.TranslationRevision
import dev.mirutime.translator.TranslationUnit
import dev.mirutime.core.api.Outcome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class RecognizedLine(val text: String, val bounds: RectF)

/** Image OCR and translation use the app's existing provider and language settings. */
@Composable
fun ImageTranslatorScreen(contentPadding: PaddingValues, readerGraph: ReaderGraph) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val recognizer = remember { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }
    var original by remember { mutableStateOf<Bitmap?>(null) }
    var displayBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var lines by remember { mutableStateOf<List<RecognizedLine>>(emptyList()) }
    var translations by remember { mutableStateOf<List<String>>(emptyList()) }
    var status by remember { mutableStateOf("Выберите изображение с текстом.") }
    var loading by remember { mutableStateOf(false) }
    var translated by remember { mutableStateOf(false) }

    DisposableEffect(recognizer) {
        onDispose { recognizer.close() }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            loading = true
            translated = false
            lines = emptyList()
            translations = emptyList()
            displayBitmap = null
            status = "Открываю изображение…"
            val decoded = withContext(Dispatchers.IO) {
                context.contentResolver.openInputStream(uri)?.use(BitmapFactory::decodeStream)
            }
            if (decoded == null) {
                status = "Не удалось открыть изображение."
                loading = false
                return@launch
            }
            val longest = maxOf(decoded.width, decoded.height)
            val working = if (longest > 2560) {
                val scale = 2560f / longest
                Bitmap.createScaledBitmap(
                    decoded,
                    (decoded.width * scale).toInt().coerceAtLeast(1),
                    (decoded.height * scale).toInt().coerceAtLeast(1),
                    true,
                )
            } else decoded
            original = working
            displayBitmap = working
            status = "Распознаю текст на устройстве…"
            recognizer.process(InputImage.fromBitmap(working, 0))
                .addOnSuccessListener { result ->
                    lines = result.textBlocks.flatMap { block ->
                        block.lines.mapNotNull { line ->
                            line.boundingBox?.let { box ->
                                RecognizedLine(line.text, RectF(box))
                            }
                        }
                    }
                    status = if (lines.isEmpty()) "Текст на изображении не найден."
                    else "Найдено строк: ${lines.size}. Фото осталось на устройстве."
                    loading = false
                }
                .addOnFailureListener { error ->
                    status = "Ошибка OCR: ${error.localizedMessage ?: "неизвестная ошибка"}"
                    loading = false
                }
        }
    }

    fun translateImage() {
        val sourceImage = original ?: return
        if (lines.isEmpty()) return
        scope.launch {
            loading = true
            status = "Перевожу распознанный текст…"
            val provider = ProviderId.from(AppSettings.provider) ?: ProviderId.GOOGLE_PA
            val source = AppSettings.globalSource.takeIf { it.isNotBlank() && !it.equals("auto", true) }
                ?.let(LanguageCode::parse)
            val target = runCatching { LanguageCode.parse(AppSettings.globalTarget.ifBlank { "ru" }) }
                .getOrElse { LanguageCode.parse("ru") }
            val units = lines.mapIndexed { index, line -> TranslationUnit(index.toString(), line.text) }
            when (val outcome = readerGraph.translationEngine.translateChapter(
                TranslationRequest(
                    bookId = 0L,
                    bookUrl = "image-translator://local-image",
                    chapterUrl = "image-translator://${sourceImage.width}x${sourceImage.height}",
                    units = units,
                    source = source,
                    target = target,
                    provider = provider,
                    prompt = AppSettings.activePrompt.takeIf { it.isNotBlank() }?.let { PromptSpec(text = it) },
                    revision = TranslationRevision(
                        sourceHash = units.joinToString("|") { it.text }.hashCode().toString(),
                        pipelineVersion = "image-ocr-v1",
                    ),
                ),
            )) {
                is Outcome.Ok -> {
                    val translatedLines = lines.indices.map { index ->
                        outcome.value.translations[index] ?: lines[index].text
                    }
                    translations = translatedLines
                    displayBitmap = withContext(Dispatchers.Default) {
                        renderOverlay(sourceImage, lines, translatedLines)
                    }
                    translated = true
                    status = "Переведено строк: ${translatedLines.size}."
                }
                is Outcome.Err -> status = "Ошибка перевода: ${outcome.error}"
            }
            loading = false
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxWidth().padding(contentPadding).padding(horizontal = 16.dp),
        contentPadding = PaddingValues(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Text("Перевод текста на изображениях", style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.height(4.dp))
            Text(
                "OCR выполняется на телефоне. Для перевода отправляется только распознанный текст через выбранный в приложении сервис.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(12.dp))
            Button(onClick = { picker.launch("image/*") }, modifier = Modifier.fillMaxWidth()) {
                Text("Выбрать изображение")
            }
        }
        item {
            displayBitmap?.let { image ->
                Image(
                    bitmap = image.asImageBitmap(),
                    contentDescription = if (translated) "Изображение с переводом" else "Исходное изображение",
                    modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp),
                    contentScale = ContentScale.Fit,
                )
            }
        }
        item {
            if (loading) CircularProgressIndicator()
            Text(status, style = MaterialTheme.typography.bodyMedium)
            if (lines.isNotEmpty() && !translated && !loading) {
                Spacer(Modifier.height(8.dp))
                Button(onClick = { translateImage() }, modifier = Modifier.fillMaxWidth()) {
                    Text("Перевести на русский")
                }
            }
            if (translated && !loading) {
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    onClick = {
                        val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                            as android.content.ClipboardManager
                        clipboard.setPrimaryClip(
                            android.content.ClipData.newPlainText("Перевод изображения", translations.joinToString("\n")),
                        )
                        status = "Перевод скопирован."
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Скопировать перевод") }
            }
        }
        if (lines.isNotEmpty()) {
            item { Text(if (translated) "Перевод" else "Распознанный текст", style = MaterialTheme.typography.titleMedium) }
            itemsIndexed(if (translated) translations else lines.map { it.text }) { index, value ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Text(text = "${index + 1}. $value", modifier = Modifier.padding(12.dp))
                }
            }
        }
    }
}

private fun renderOverlay(
    source: Bitmap,
    lines: List<RecognizedLine>,
    translations: List<String>,
): Bitmap {
    val result = source.copy(Bitmap.Config.ARGB_8888, true)
    val canvas = AndroidCanvas(result)
    val background = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.WHITE }
    val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.BLACK
        textAlign = Paint.Align.LEFT
    }
    lines.forEachIndexed { index, line ->
        val bounds = line.bounds
        val padding = (bounds.height() * 0.12f).coerceAtLeast(2f)
        canvas.drawRoundRect(
            RectF(bounds.left - padding, bounds.top - padding, bounds.right + padding, bounds.bottom + padding),
            padding, padding, background,
        )
        val value = translations.getOrNull(index) ?: line.text
        val maxWidth = (bounds.width() + padding * 2).coerceAtLeast(1f)
        var size = (bounds.height() * 0.78f).coerceAtLeast(8f)
        textPaint.textSize = size
        while (textPaint.measureText(value) > maxWidth && size > 7f) {
            size -= 1f
            textPaint.textSize = size
        }
        val x = bounds.left
        val y = bounds.centerY() - (textPaint.ascent() + textPaint.descent()) / 2f
        canvas.drawText(value, x, y, textPaint)
    }
    return result
}
