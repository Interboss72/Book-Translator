package dev.mirutime.app.features.book.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.mirutime.app.features.book.data.EpubImageArchive
import dev.mirutime.app.features.book.data.EpubImageEntry
import dev.mirutime.app.features.book.data.PdfToEpubConverter
import dev.mirutime.app.pdf.PdfPageRenderer
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun BookFileToolsScreen(contentPadding: androidx.compose.foundation.layout.PaddingValues) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val renderer = remember(context) { PdfPageRenderer(context) }
    DisposableEffect(renderer) { onDispose { renderer.close() } }

    var status by remember { mutableStateOf("Choose a PDF to convert or an EPUB to edit.") }
    var busy by remember { mutableStateOf(false) }
    var convertedFile by remember { mutableStateOf<File?>(null) }
    var editedFile by remember { mutableStateOf<File?>(null) }
    var sourceEpub by remember { mutableStateOf<File?>(null) }
    var imageEntries by remember { mutableStateOf<List<EpubImageEntry>>(emptyList()) }
    var selectedImage by remember { mutableStateOf<String?>(null) }
    var replacementBytes by remember { mutableStateOf<ByteArray?>(null) }
    var extractedImageBytes by remember { mutableStateOf<ByteArray?>(null) }

    fun copyUriToCache(uri: Uri, prefix: String, suffix: String): File {
        val file = File.createTempFile(prefix, suffix, context.cacheDir)
        context.contentResolver.openInputStream(uri)?.use { input ->
            file.outputStream().use { output -> input.copyTo(output) }
        } ?: error("Cannot read selected file")
        return file
    }

    val saveEpub = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/epub+zip")) { uri ->
        val file = convertedFile ?: editedFile
        if (uri != null && file != null) {
            scope.launch {
                runCatching {
                    withContext(Dispatchers.IO) {
                        context.contentResolver.openOutputStream(uri, "wt")?.use { output ->
                            file.inputStream().use { it.copyTo(output) }
                        } ?: error("Cannot create output EPUB")
                    }
                }.onSuccess { status = "EPUB saved successfully." }
                    .onFailure { status = "Save failed: ${it.message}" }
            }
        }
        convertedFile = null
        editedFile = null
    }

    val pickPdf = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            busy = true
            status = "Extracting PDF text and embedded images…"
            runCatching {
                val input = withContext(Dispatchers.IO) { copyUriToCache(uri, "source-", ".pdf") }
                val output = File(context.cacheDir, "converted-${System.nanoTime()}.epub")
                val result = PdfToEpubConverter(renderer).convert(input, output) { done, total ->
                    status = "Converting page $done of $total…"
                }.getOrThrow()
                convertedFile = output
                status = "Conversion complete: $result pages. Save the EPUB."
                input.delete()
            }.onFailure { status = "PDF conversion failed: ${it.message}" }
            busy = false
        }
    }

    val pickEpub = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            busy = true
            runCatching {
                val file = withContext(Dispatchers.IO) { copyUriToCache(uri, "source-", ".epub") }
                val entries = withContext(Dispatchers.IO) { EpubImageArchive.listImages(file) }
                sourceEpub = file
                imageEntries = entries
                selectedImage = entries.firstOrNull()?.path
                replacementBytes = null
                status = "Found ${entries.size} images in EPUB. Select one to replace."
            }.onFailure { status = "Cannot open EPUB: ${it.message}" }
            busy = false
        }
    }

    val saveExtractedImage = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("image/png")) { uri ->
        val bytes = extractedImageBytes
        if (uri != null && bytes != null) scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(uri, "wt")?.use { it.write(bytes) }
                        ?: error("Cannot create image file")
                }
            }.onSuccess { status = "Image exported. Edit it in an image editor, then choose it as the replacement." }
                .onFailure { status = "Image export failed: ${it.message}" }
        }
        extractedImageBytes = null
    }

    val pickReplacement = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            runCatching {
                replacementBytes = withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: error("Cannot read replacement image")
                }
                status = "Replacement image selected. Export a new EPUB."
            }.onFailure { status = "Image read failed: ${it.message}" }
        }
    }

    Column(
        modifier = Modifier.fillMaxSize().padding(contentPadding).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("PDF to EPUB", style = MaterialTheme.typography.titleLarge)
        Text(
            "Extracts selectable PDF text and embedded images as separate EPUB resources. Whole pages are not converted into JPEGs. Scanned PDFs without a text layer need a separate OCR pass.",
            style = MaterialTheme.typography.bodyMedium,
        )
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(onClick = { pickPdf.launch(arrayOf("application/pdf")) }, enabled = !busy) {
                    Text("Choose PDF")
                }
                if (convertedFile != null) {
                    Button(onClick = { saveEpub.launch("converted-book.epub") }, enabled = !busy) {
                        Text("Save converted EPUB")
                    }
                }
            }
        }

        Text("EPUB image manager", style = MaterialTheme.typography.titleLarge)
        Text(
            "Extract an image to edit it in another app, then replace the original. Its archive path stays unchanged, so the book's references remain intact. The source EPUB is never overwritten.",
            style = MaterialTheme.typography.bodyMedium,
        )
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(onClick = { pickEpub.launch(arrayOf("application/epub+zip", "application/octet-stream")) }, enabled = !busy) {
                    Text("Open EPUB")
                }
                if (imageEntries.isNotEmpty()) {
                    Text("Images: ${imageEntries.size}", style = MaterialTheme.typography.titleMedium)
                    LazyColumn(modifier = Modifier.fillMaxWidth().weight(1f, fill = false)) {
                        items(imageEntries, key = { it.path }) { entry ->
                            Row(
                                modifier = Modifier.fillMaxWidth()
                                    .clickable { selectedImage = entry.path }
                                    .padding(vertical = 8.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    (if (selectedImage == entry.path) "● " else "○ ") + entry.path,
                                    modifier = Modifier.weight(1f),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                                Text("${entry.sizeBytes / 1024} KB", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                    Text("Selected: ${selectedImage ?: "none"}", style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(
                        onClick = {
                            val original = sourceEpub
                            val path = selectedImage
                            if (original != null && path != null) scope.launch {
                                busy = true
                                runCatching {
                                    extractedImageBytes = withContext(Dispatchers.IO) {
                                        EpubImageArchive.readImage(original, path)
                                    }
                                    saveExtractedImage.launch(path.substringAfterLast('/'))
                                }.onFailure { status = "Image extraction failed: ${it.message}" }
                                busy = false
                            }
                        },
                        enabled = selectedImage != null && !busy,
                    ) { Text("Extract image for editing") }
                    OutlinedButton(onClick = { pickReplacement.launch(arrayOf("image/*")) }, enabled = selectedImage != null && !busy) {
                        Text("Choose replacement image")
                    }
                    Button(
                        onClick = {
                            val original = sourceEpub
                            val path = selectedImage
                            val bytes = replacementBytes
                            if (original != null && path != null && bytes != null) scope.launch {
                                busy = true
                                runCatching {
                                    val output = File(context.cacheDir, "edited-${System.nanoTime()}.epub")
                                    withContext(Dispatchers.IO) {
                                        EpubImageArchive.replaceImage(original, output, path, bytes)
                                    }
                                    editedFile = output
                                    status = "Image replaced. Save the edited EPUB as a new file."
                                }.onFailure { status = "Replacement failed: ${it.message}" }
                                busy = false
                            }
                        },
                        enabled = selectedImage != null && replacementBytes != null && !busy,
                    ) { Text("Replace image and export") }
                    if (editedFile != null) {
                        Button(onClick = { saveEpub.launch("edited-book.epub") }, enabled = !busy) {
                            Text("Save edited EPUB")
                        }
                    }
                } else if (sourceEpub != null) {
                    Text("No supported image files were found in this EPUB.")
                }
            }
        }
        if (busy) CircularProgressIndicator()
        Text(status, style = MaterialTheme.typography.bodySmall)
    }
}
