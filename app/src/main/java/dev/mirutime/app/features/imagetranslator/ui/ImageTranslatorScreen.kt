package dev.mirutime.app.features.imagetranslator.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * First image-translation milestone: local OCR with line-level results.
 * The selected image is decoded and processed on-device; only the recognized
 * text will be sent to a translation provider in the next integration step.
 */
@Composable
fun ImageTranslatorScreen(contentPadding: PaddingValues) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val recognizer = remember { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }
    var bitmap by remember { mutableStateOf<Bitmap?>(null) }
    var lines by remember { mutableStateOf<List<String>>(emptyList()) }
    var status by remember { mutableStateOf("Выберите изображение с текстом.") }
    var loading by remember { mutableStateOf(false) }

    DisposableEffect(recognizer) {
        onDispose { recognizer.close() }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            loading = true
            lines = emptyList()
            status = "Открываю изображение…"
            val decoded = withContext(Dispatchers.IO) {
                context.contentResolver.openInputStream(uri)?.use { input ->
                    BitmapFactory.decodeStream(input)
                }
            }
            if (decoded == null) {
                status = "Не удалось открыть изображение."
                loading = false
                return@launch
            }
            // Limit OCR working size to keep memory use predictable on phones.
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
            bitmap = working
            status = "Распознаю текст на устройстве…"
            recognizer.process(InputImage.fromBitmap(working, 0))
                .addOnSuccessListener { result ->
                    lines = result.textBlocks.flatMap { block ->
                        block.lines.map { line -> line.text }
                    }
                    status = if (lines.isEmpty()) {
                        "Текст на изображении не найден."
                    } else {
                        "Найдено строк: ${lines.size}. Изображение не отправлялось в сеть."
                    }
                    loading = false
                }
                .addOnFailureListener { error ->
                    status = "Ошибка OCR: ${error.localizedMessage ?: "неизвестная ошибка"}"
                    loading = false
                }
        }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxWidth()
            .padding(contentPadding)
            .padding(horizontal = 16.dp),
        contentPadding = PaddingValues(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Text("Перевод текста на изображениях", style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.height(4.dp))
            Text(
                "Первый этап: распознавание текста прямо на телефоне. Фотография остаётся на устройстве.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(12.dp))
            Button(onClick = { picker.launch("image/*") }, modifier = Modifier.fillMaxWidth()) {
                Text("Выбрать изображение")
            }
        }
        item {
            bitmap?.let { image ->
                Image(
                    bitmap = image.asImageBitmap(),
                    contentDescription = "Выбранное изображение",
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 360.dp),
                    contentScale = ContentScale.Fit,
                )
            }
        }
        item {
            if (loading) {
                CircularProgressIndicator()
                Spacer(Modifier.height(6.dp))
            }
            Text(status, style = MaterialTheme.typography.bodyMedium)
        }
        if (lines.isNotEmpty()) {
            item {
                Text("Распознанный текст", style = MaterialTheme.typography.titleMedium)
            }
            itemsIndexed(lines) { index, line ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "${index + 1}. $line",
                        modifier = Modifier.padding(12.dp),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }
            }
            item {
                OutlinedButton(
                    onClick = {
                        val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                            as android.content.ClipboardManager
                        clipboard.setPrimaryClip(
                            android.content.ClipData.newPlainText("OCR", lines.joinToString("\n")),
                        )
                        status = "Распознанный текст скопирован."
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Скопировать распознанный текст")
                }
            }
        }
    }
}
