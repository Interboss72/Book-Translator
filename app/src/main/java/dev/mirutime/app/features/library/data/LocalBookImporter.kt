package dev.mirutime.app.features.library.data

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import dev.mirutime.core.api.ContentType
import dev.mirutime.core.api.getOrNull
import dev.mirutime.core.log.MiruLog
import dev.mirutime.core.host.FileSystem
import dev.mirutime.core.local.CbzFileReader
import dev.mirutime.core.local.ComicInfoMeta
import dev.mirutime.core.local.EpubFileReader
import dev.mirutime.core.local.Fb2FileReader
import dev.mirutime.core.local.TxtFileReader
import dev.mirutime.core.local.LocalChapter
import dev.mirutime.core.local.DrmProtectedException
import dev.mirutime.core.local.parseComicInfo
import dev.mirutime.app.features.finder.data.ScannedNode
import dev.mirutime.app.features.finder.data.collectMangaChapters
import dev.mirutime.app.features.finder.data.firstComicInfoUri
import dev.mirutime.app.features.local.data.MAX_LOCAL_SCAN_DEPTH
import dev.mirutime.app.features.local.data.PageImageExtensions
import dev.mirutime.app.features.local.data.naturalSortKey
import dev.mirutime.app.features.reader.data.MaxPdfPages
import dev.mirutime.app.features.reader.data.pdfPageRefs
import dev.mirutime.app.pdf.PdfInlineImage
import dev.mirutime.app.pdf.PdfEnginePageAdapter
import dev.mirutime.pdfepub.model.ExtractedImage
import dev.mirutime.pdfepub.model.OutlineEntry
import dev.mirutime.pdfepub.pdf.StructureRebuilder
import dev.mirutime.app.pdf.PdfPageRenderer
import dev.mirutime.app.pdf.PdfOcrRecognizer
import dev.mirutime.app.pdf.PdfTextQuality
import dev.mirutime.app.pdf.pdfPageLayoutToHtml
import dev.mirutime.data.library.BookEntity
import dev.mirutime.data.library.BookTagEntity
import dev.mirutime.data.library.ChapterBodyEntity
import dev.mirutime.data.library.ChapterPageEntity
import dev.mirutime.data.library.ChapterSeed
import dev.mirutime.data.library.ImportJobEntity
import dev.mirutime.data.library.LibraryRepository
import dev.mirutime.data.library.LocalBookFileEntity
import dev.mirutime.data.library.TagEntity
import dev.mirutime.data.library.genreKey
import java.io.EOFException
import java.util.zip.ZipException
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipInputStream
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** One supported local format, its install/source id and content-addressed name. */
internal enum class LocalImportFormat(
    val installId: String,
    val format: String,
    val extension: String,
) {
    EPUB(LocalBooksInstallId, "EPUB", "epub"),
    FB2(LocalBooksInstallId, "FB2", "fb2"),
    TXT(LocalBooksInstallId, "TXT", "txt"),
    CBZ(LocalMangaInstallId, "CBZ", "cbz"),
    // PDF pages are rendered as document pages, not manga panels.
    PDF(LocalBooksInstallId, "PDF", "pdf"),
    ;

    val contentType: ContentType
        get() = if (isManga) ContentType.MANGA else ContentType.NOVEL

    val isManga: Boolean get() = this == CBZ

    companion object {
        // OPDS/Calibre catalogs hand out fb2 both zipped and as XML, under
        // several unregistered media types; the reader sniffs the archive
        // itself, so both map to FB2.
        private val FB2_MIME = setOf(
            "application/x-fictionbook+xml",
            "application/x-fictionbook",
            "application/fb2+zip",
            "application/x-fb2+zip",
            "application/fb2",
            "text/fb2+xml",
        )

        fun forFile(fileName: String, mime: String? = null): LocalImportFormat? {
            val name = fileName.lowercase()
            if (name.endsWith(".fb2.zip")) return FB2
            val extension = name.substringAfterLast('.', "")
            entries.firstOrNull { it.extension == extension }?.let { return it }
            return when (mime?.substringBefore(';')?.trim()?.lowercase()) {
                "application/epub+zip" -> EPUB
                in FB2_MIME -> FB2
                "application/vnd.comicbook+zip", "application/x-cbz" -> CBZ
                "application/pdf", "application/x-pdf" -> PDF
                else -> null
            }
        }
    }
}

internal fun localCopyPath(format: LocalImportFormat, sha256: String): String =
    "local_books/${format.installId}/$sha256.${format.extension}"

// One CBZ archive is one manga chapter; the stage keeps every page path in
// natural order and its first page as the cover.
internal data class CbzPageStage(
    val paths: List<String>,
    val totalBytes: Long,
    val coverBytes: ByteArray?,
)

internal fun cbzChapterSeed(bookUrl: String, title: String): ChapterSeed = ChapterSeed(
    index = 1,
    url = LocalBookProvider.chapterUrl(bookUrl, 1),
    title = title,
)

/**
 * Copies the archive pages under the book directory using the folder-import
 * layout (`chapters/1/00001.ext`). Empty archives and unreadable pages fail
 * before a chapter is persisted; already-written pages are removed on error so
 * the outer import cleanup sees no partial payload.
 */
internal fun stageCbzPages(
    bookDir: String,
    imageNames: List<String>,
    readPage: (String) -> ByteArray?,
    fileSystem: FileSystem,
    chapterIndex: Int = 1,
): CbzPageStage {
    if (imageNames.isEmpty()) throw IllegalStateException("CBZ has no images")
    val paths = mutableListOf<String>()
    var totalBytes = 0L
    var cover: ByteArray? = null
    try {
        imageNames.forEachIndexed { position, name ->
            val bytes = readPage(name) ?: throw IllegalStateException("Missing page: $name")
            if (bytes.isEmpty()) throw IllegalStateException("Empty page: $name")
            if (cover == null) cover = bytes
            val index = position + 1
            val extension = name.substringAfterLast('.', "").lowercase()
                .takeIf { it in PageImageExtensions } ?: "jpg"
            val path = "$bookDir/chapters/$chapterIndex/${index.toString().padStart(5, '0')}.$extension"
            fileSystem.write(path, bytes)
            if (!fileSystem.exists(path)) throw IllegalStateException("Cannot write page: $name")
            paths += path
            totalBytes += bytes.size
        }
    } catch (e: Exception) {
        paths.forEach { runCatching { fileSystem.delete(it) } }
        throw e
    }
    return CbzPageStage(paths = paths, totalBytes = totalBytes, coverBytes = cover)
}

// Only the basename is used in app storage; separators/traversal prefixes are
// stripped and unsafe names get a deterministic fallback.
internal fun safePageName(name: String, fallback: String): String {
    val base = name.substringAfterLast('/').substringAfterLast('\\').trim()
    if (base.isEmpty() || base == "." || base == ".." || base.any { it.code < 0x20 }) {
        return fallback
    }
    return base
}

internal fun folderAuthor(comic: ComicInfoMeta?): String =
    listOfNotNull(
        comic?.author?.takeIf { it.isNotBlank() },
        comic?.artist?.takeIf { it.isNotBlank() },
    ).distinct().joinToString(", ").ifBlank { "Unknown" }

private const val MAX_TREE_DEPTH = MAX_LOCAL_SCAN_DEPTH
private const val MAX_COMIC_INFO_BYTES = 512L * 1024

// Folder pages have their own smaller per-page cap; the streamed per-file cap
// lives in LocalLimits per format.
private const val MAX_PAGE_BYTES = 32L * 1024 * 1024
// Kept free on the volume so a folder write never fills the disk completely.
private const val IMPORT_SPACE_RESERVE = 16L * 1024 * 1024

private const val PDF_COVER_WIDTH = 1600
private const val PDF_OCR_WIDTH = 2600


internal fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .joinToString("") { "%02x".format(it) }

internal fun readLimited(input: InputStream, maxBytes: Long): ByteArray? {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(64 * 1024)
    var total = 0L
    while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        total += read
        if (total > maxBytes) return null
        out.write(buffer, 0, read)
    }
    return out.toByteArray()
}

// Catalogue taps import transiently (inLibrary=false); "Import all" and the
// BookScreen action persist membership. Kept as one pure mapping so the two
// row builders cannot drift.
internal data class LocalImportMembership(
    val inLibrary: Boolean,
    val addedToLibraryAt: Long?,
)

internal fun localImportMembership(
    addToLibrary: Boolean,
    timestamp: Long,
): LocalImportMembership = LocalImportMembership(
    inLibrary = addToLibrary,
    addedToLibraryAt = timestamp.takeIf { addToLibrary },
)

/**
 * Catalogue provenance for an OPDS import. [sourceFileUrl] is the acquisition
 * URL the copy came from: the temp file it was downloaded into is deleted.
 */
data class ImportOrigin(
    val catalogUrl: String,
    val catalogName: String,
    val entryUrl: String,
    /** Source URL for `local_book_files.uri`, not the deleted temp path. */
    val sourceFileUrl: String,
)

// The file row is pure data; keeping its construction testable is what lets the
// catalogue provenance be asserted without an Android Context.
internal fun localBookFileEntity(
    bookId: Long,
    uri: String,
    displayName: String,
    format: LocalImportFormat,
    mime: String?,
    size: Long,
    sha256: String,
    target: String,
    timestamp: Long,
    origin: ImportOrigin?,
): LocalBookFileEntity = LocalBookFileEntity(
    bookId = bookId,
    // A catalogue row keeps the acquisition URL: the temp file the import
    // copied from is deleted.
    uri = origin?.sourceFileUrl ?: uri,
    displayName = displayName,
    format = format.format,
    mime = mime,
    sizeBytes = size,
    sha256 = sha256,
    copyPath = target,
    importedAt = timestamp,
    originCatalogUrl = origin?.catalogUrl.orEmpty(),
    originEntryUrl = origin?.entryUrl.orEmpty(),
    originCatalogName = origin?.catalogName.orEmpty(),
)

/**
 * Same bytes, added again from a catalogue: the newest add wins, so the library
 * card and the "in library" badge point at the entry the user actually used.
 * A row imported from a device file keeps its own SAF [uri]: only a row that
 * already came from a catalogue switches to the newest acquisition URL.
 */
internal fun LocalBookFileEntity.withOrigin(origin: ImportOrigin): LocalBookFileEntity = copy(
    uri = if (originCatalogUrl.isNotBlank()) origin.sourceFileUrl else uri,
    originCatalogUrl = origin.catalogUrl,
    originEntryUrl = origin.entryUrl,
    originCatalogName = origin.catalogName,
)

/** The one import call the catalogue lane needs; a fake implements it in tests. */
interface LocalImportPort {
    suspend fun import(file: java.io.File, origin: ImportOrigin?): LocalImportResult
}

private data class PersistedBook(val bookId: Long, val title: String)

sealed class LocalImportResult {
    data class Success(
        val bookId: Long,
        val bookUrl: String,
        val title: String,
        val duplicate: Boolean,
    ) : LocalImportResult()

    data class Failure(
        val message: String,
        val reason: ImportFailureReason? = null,
    ) : LocalImportResult()
}

/** A file exceeded [limitBytes]; [actualBytes] is the size seen when it did. */
internal class ImportLimitException(val limitBytes: Long, val actualBytes: Long) :
    IllegalStateException("File too large")

/** [requiredBytes] is the free space the import would need to finish. */
internal class ImportNoSpaceException(val requiredBytes: Long) :
    IllegalStateException("Not enough free space")

internal fun failureReason(e: Throwable): ImportFailureReason? = when (e) {
    is ImportLimitException -> ImportFailureReason.SizeLimit(e.limitBytes, e.actualBytes)
    is ImportNoSpaceException -> ImportFailureReason.InsufficientSpace(e.requiredBytes)
    // The core parser types the one encryption case an ordinary EPUB never has.
    is DrmProtectedException -> ImportFailureReason.Drm
    // A valid central directory can still hide a truncated deflate stream.
    is ZipException, is EOFException -> ImportFailureReason.BadArchive
    else -> null
}

private fun reasonName(reason: ImportFailureReason): String = when (reason) {
    is ImportFailureReason.SizeLimit -> "size-limit"
    is ImportFailureReason.InsufficientSpace -> "no-space"
    ImportFailureReason.Drm -> "drm"
    ImportFailureReason.BadArchive -> "bad-archive"
}

// Streaming copy with digest/cap. Deletes its temp file on any failure or
// cancellation, before rethrowing to the import job's cleanup.
internal suspend fun streamToTemp(
    input: InputStream,
    temp: File,
    maxBytes: Long,
    onChunk: () -> Unit = {},
): Pair<String, Long> {
    val digest = MessageDigest.getInstance("SHA-256")
    var total = 0L
    try {
        FileOutputStream(temp).use { out ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = input.read(buffer)
                if (n < 0) break
                total += n
                if (total > maxBytes) throw ImportLimitException(maxBytes, total)
                digest.update(buffer, 0, n)
                out.write(buffer, 0, n)
                onChunk()
            }
            out.fd.sync()
        }
        return digest.digest().joinToString("") { "%02x".format(it) } to total
    } catch (e: Throwable) {
        temp.delete()
        throw e
    }
}

internal data class PreparedChapterBody(val path: String, val size: Long, val sha256: String)

// Writes inline images and the interleaved HTML body under the book directory;
// the importer only persists the returned metadata. Extracted so the file
// layout and HTML can be tested with a fake FileSystem.
internal fun prepareChapterBody(
    chapter: LocalChapter,
    bodyKey: String,
    chapterIndex: Int,
    bookDir: String,
    baseDir: File,
    fileSystem: FileSystem,
): PreparedChapterBody {
    val imageDir = "$bookDir/images/$chapterIndex"
    val pages = chapter.images.mapIndexedNotNull { imageIndex, image ->
        if (image.bytes.isEmpty()) return@mapIndexedNotNull null
        val extension = imageExtension(image.mediaType, image.bytes)
        val imagePath = "$imageDir/${imageIndex + 1}.$extension"
        fileSystem.write(imagePath, image.bytes)
        if (!fileSystem.exists(imagePath)) {
            throw IllegalStateException("Cannot write chapter image: $imagePath")
        }
        InlinePage(
            position = image.position,
            url = File(baseDir, imagePath).toURI().toString(),
        )
    }
    val bodyPath = "$bookDir/chapters/$bodyKey.html"
    val bodyBytes = interleaveChapterText(chapter.body, pages).encodeToByteArray()
    fileSystem.write(bodyPath, bodyBytes)
    if (!fileSystem.exists(bodyPath)) {
        throw IllegalStateException("Cannot write chapter body: $bodyKey")
    }
    return PreparedChapterBody(bodyPath, bodyBytes.size.toLong(), sha256Hex(bodyBytes))
}

private data class SafFile(val name: String, val uri: Uri)

private data class SafDir(
    val name: String,
    val files: List<SafFile> = emptyList(),
    val dirs: List<SafDir> = emptyList(),
) {
    // The importer shares the catalogue's chapter walker; ScannedNode keeps the
    // SAF document URI so archives and pages stay addressable.
    fun toScannedNode(): ScannedNode = ScannedNode(
        uri = "",
        documentId = name,
        name = name,
        isDirectory = true,
        children = files.map {
            ScannedNode(
                uri = it.uri.toString(),
                documentId = it.name,
                name = it.name,
                isDirectory = false,
            )
        } + dirs.map { it.toScannedNode() },
    )

    fun findFile(uri: String): SafFile? {
        files.firstOrNull { it.uri.toString() == uri }?.let { return it }
        for (dir in dirs) {
            dir.findFile(uri)?.let { return it }
        }
        return null
    }
}

private data class ChapterPlan(
    val title: String,
    val pages: List<SafFile> = emptyList(),
    val archive: SafFile? = null,
)

/**
 * Imports a SAF-picked EPUB/FB2/CBZ into the library:
 * copy under filesDir -> sha256 identity -> parse with core LocalSource ->
 * book + local file + chapters + import job rows.
 */
class LocalBookImporter(
    private val context: Context,
    private val library: LibraryRepository,
    private val fileSystem: FileSystem,
    private val baseDir: File,
    private val coverStore: BookCoverStore? = null,
    private val now: () -> Long = System::currentTimeMillis,
    private val newId: () -> String = { UUID.randomUUID().toString() },
    // One renderer for the whole app: the reader uses the same bound service,
    // so an import never starts a second isolated process.
    private val pdfRenderer: PdfPageRenderer,
    private val pdfOcr: PdfOcrRecognizer = PdfOcrRecognizer(context),
) : LocalImportPort {
    private val resolver = context.applicationContext.contentResolver

    /** Catalogue entry point: a download is always an explicit library add. */
    override suspend fun import(file: java.io.File, origin: ImportOrigin?): LocalImportResult =
        import(Uri.fromFile(file), addToLibrary = true, origin = origin)

    suspend fun import(
        uri: Uri,
        addToLibrary: Boolean = true,
        origin: ImportOrigin? = null,
    ): LocalImportResult = importWithOrigin(uri, addToLibrary, origin)

    // D8 (AGP 9.4) crashes with ArrayIndexOutOfBounds on this one large suspend
    // method once the origin parameter is added; the body lives in a separate
    // signature so the dexer keeps two small methods.
    private suspend fun importWithOrigin(
        uri: Uri,
        addToLibrary: Boolean,
        origin: ImportOrigin?,
    ): LocalImportResult {
        val displayName = displayName(uri)
        val mime = runCatching { resolver.getType(uri) }.getOrNull()
        val format = LocalImportFormat.forFile(displayName, mime)
            ?: return LocalImportResult.Failure("Unsupported file: $displayName")

        var job = ImportJobEntity(
            kind = format.installId,
            status = "RUNNING",
            progress = 0.05,
            createdAt = now(),
        )
        job = job.copy(id = library.saveImportJob(job))
        val temp = File(context.applicationContext.cacheDir, "local-import-${newId()}.tmp")
        var createdBookId: Long? = null
        var copyPath: String? = null
        var bookDir: String? = null
        val limit = importLimit(format)
        val known = fileSize(uri)
        try {
            if (known != null && known > limit) {
                throw ImportLimitException(limit, known)
            }
            // Only the temp copy is extra: commitTemp renames it into filesDir on
            // the same volume, so no second copy appears. The FileOutputStream
            // fallback (cross-volume) would instead fail later as a plain
            // IOException, without the typed no-space reason.
            if (known != null) {
                val required = known + 8L * 1024 * 1024
                // usableSpace is 0 when the platform cannot report it.
                val usable = baseDir.usableSpace
                if (usable > 0 && required > usable) {
                    throw ImportNoSpaceException(requiredBytes = required)
                }
            }
            val (sha256, size) = copyToTemp(uri, temp, limit)
            update(job, progress = 0.25)

            val existing = library.localBookFileBySha(sha256)
            val existingBook = existing?.let { library.book(it.bookId) }
            if (existingBook != null) {
                // Re-importing from "Import all" is the explicit library add;
                // opening a transient book again must not change membership.
                if (addToLibrary && !existingBook.inLibrary) {
                    library.addToLibrary(existingBook.bookId, now())
                }
                if (origin != null && existing != null) {
                    library.saveLocalBookFile(existing.withOrigin(origin))
                }
                temp.delete()
                update(job, progress = 1.0, status = "COMPLETE")
                return LocalImportResult.Success(
                    bookId = existingBook.bookId,
                    bookUrl = existingBook.url,
                    title = existingBook.title,
                    duplicate = true,
                )
            }

            val target = localCopyPath(format, sha256)
            commitTemp(temp, target)
            copyPath = target
            bookDir = "local_books/${format.installId}/$sha256"
            deleteTree(bookDir)
            val file = File(baseDir, target)
            update(job, progress = 0.4)

            val timestamp = now()
            val bookUrl = "local://${newId()}"
            val fallbackTitle = displayName.substringBeforeLast('.').ifBlank { "Untitled" }
            val persisted = persistBook(
                format = format,
                file = file,
                bookUrl = bookUrl,
                fallbackTitle = fallbackTitle,
                uri = uri,
                displayName = displayName,
                mime = mime,
                size = size,
                sha256 = sha256,
                target = target,
                bookDir = bookDir,
                timestamp = timestamp,
                addToLibrary = addToLibrary,
                origin = origin,
            )
            createdBookId = persisted.bookId
            update(job, progress = 1.0, status = "COMPLETE")
            return LocalImportResult.Success(
                bookId = persisted.bookId,
                bookUrl = bookUrl,
                title = persisted.title,
                duplicate = false,
            )
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                cleanupImport(createdBookId, copyPath, bookDir)
                update(job, progress = 0.0, status = "FAILED", error = "Cancelled")
            }
            throw e
        } catch (e: Exception) {
            cleanupImport(createdBookId, copyPath, bookDir)
            val message = e.message ?: e::class.simpleName ?: "Import failed"
            val reason = failureReason(e)
            MiruLog.event(
                "library",
                "import-failed",
                "format" to format.format,
                "bytes" to ((reason as? ImportFailureReason.SizeLimit)?.actualBytes ?: known ?: -1L),
                "limit" to limit,
                "reason" to (reason?.let(::reasonName) ?: "unknown"),
            )
            update(job, progress = 0.0, status = "FAILED", error = message)
            return LocalImportResult.Failure(message, reason)
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    // Kept out of importWithOrigin: D8 (AGP 9.4) fails on that one large
    // suspend method, and the three parser branches are the bulk of it.
    private suspend fun persistBook(
        format: LocalImportFormat,
        file: File,
        bookUrl: String,
        fallbackTitle: String,
        uri: Uri,
        displayName: String,
        mime: String?,
        size: Long,
        sha256: String,
        target: String,
        bookDir: String,
        timestamp: Long,
        addToLibrary: Boolean,
        origin: ImportOrigin?,
    ): PersistedBook = when (format) {
        LocalImportFormat.EPUB -> EpubFileReader(file, checkDrm = true).use { reader ->
            val title = reader.title.trim().ifBlank { fallbackTitle }
            val bookId = saveBook(
                format = format,
                bookUrl = bookUrl,
                title = title,
                author = reader.author?.trim().orEmpty(),
                description = reader.description.orEmpty(),
                genres = emptyList(),
                timestamp = timestamp,
                inLibrary = addToLibrary,
                origin = origin,
            )
            saveFileRow(bookId, uri, displayName, format, mime, size, sha256, target, timestamp, origin)
            val count = persistTextChapters(
                bookId = bookId,
                bookUrl = bookUrl,
                bookDir = bookDir,
                timestamp = timestamp,
            ) { consumer -> reader.forEachChapter(consumer) }
            library.updateTotalChapters(bookId, count)
            storeCover(bookId, reader.coverBytes)
            PersistedBook(bookId, title)
        }

        LocalImportFormat.FB2 -> Fb2FileReader(file).let { reader ->
            val title = reader.book.title.trim().ifBlank { fallbackTitle }
            val bookId = saveBook(
                format = format,
                bookUrl = bookUrl,
                title = title,
                author = reader.book.author?.trim().orEmpty(),
                description = reader.book.description.orEmpty(),
                genres = emptyList(),
                timestamp = timestamp,
                inLibrary = addToLibrary,
                origin = origin,
            )
            saveFileRow(bookId, uri, displayName, format, mime, size, sha256, target, timestamp, origin)
            val count = persistTextChapters(
                bookId = bookId,
                bookUrl = bookUrl,
                bookDir = bookDir,
                timestamp = timestamp,
            ) { consumer -> reader.forEachChapter(consumer) }
            library.updateTotalChapters(bookId, count)
            storeCover(bookId, reader.book.coverBytes)
            PersistedBook(bookId, title)
        }

        LocalImportFormat.TXT -> TxtFileReader(file).let { reader ->
            // The stored copy is named after its sha; the title comes from the
            // original file name the user picked.
            val title = fallbackTitle
            val bookId = saveBook(
                format = format,
                bookUrl = bookUrl,
                title = title,
                author = "",
                description = "",
                genres = emptyList(),
                timestamp = timestamp,
                inLibrary = addToLibrary,
                origin = origin,
            )
            saveFileRow(bookId, uri, displayName, format, mime, size, sha256, target, timestamp, origin)
            val count = persistTextChapters(
                bookId = bookId,
                bookUrl = bookUrl,
                bookDir = bookDir,
                timestamp = timestamp,
            ) { consumer -> reader.forEachChapter(consumer) }
            library.updateTotalChapters(bookId, count)
            PersistedBook(bookId, title)
        }

        LocalImportFormat.CBZ -> CbzFileReader(file).use { reader ->
            val title = reader.title.trim().ifBlank { fallbackTitle }
            val bookId = saveBook(
                format = format,
                bookUrl = bookUrl,
                title = title,
                author = "Unknown",
                description = reader.description.orEmpty(),
                genres = emptyList(),
                timestamp = timestamp,
                inLibrary = addToLibrary,
                origin = origin,
            )
            saveFileRow(bookId, uri, displayName, format, mime, size, sha256, target, timestamp, origin)
            val staged = persistCbzPages(
                bookId = bookId,
                bookUrl = bookUrl,
                bookDir = bookDir,
                title = title,
                reader = reader,
                timestamp = timestamp,
            )
            library.updateTotalChapters(bookId, 1)
            // The first natural page is the CBZ cover.
            storeCover(bookId, staged.coverBytes)
            PersistedBook(bookId, title)
        }

        // Kept out of this `when` body: D8 fails on the grown suspend method.
        LocalImportFormat.PDF -> persistPdfBook(
            format = format,
            file = file,
            bookUrl = bookUrl,
            fallbackTitle = fallbackTitle,
            uri = uri,
            displayName = displayName,
            mime = mime,
            size = size,
            sha256 = sha256,
            target = target,
            bookDir = bookDir,
            timestamp = timestamp,
            addToLibrary = addToLibrary,
            origin = origin,
        )
    }

    /**
     * One PDF is one chapter whose pages are `pdfpage://` references: nothing
     * is rendered at import time except the cover, so the import stays fast and
     * the renderer is only needed when a page is actually opened.
     */
    private suspend fun persistPdfBook(
        format: LocalImportFormat,
        file: File,
        bookUrl: String,
        fallbackTitle: String,
        uri: Uri,
        displayName: String,
        mime: String?,
        size: Long,
        sha256: String,
        target: String,
        bookDir: String,
        timestamp: Long,
        addToLibrary: Boolean,
        origin: ImportOrigin?,
    ): PersistedBook = try {
        // Count before any row exists: an unreadable document leaves no trace.
        val pageCount = pdfRenderer.pageCount(file)
            ?: throw IllegalStateException("Unreadable PDF")
        if (pageCount > MaxPdfPages) throw IllegalStateException("PDF has too many pages")
        val title = fallbackTitle
        val bookId = saveBook(
            format = format,
            bookUrl = bookUrl,
            title = title,
            author = "Unknown",
            description = "",
            genres = emptyList(),
            timestamp = timestamp,
            inLibrary = addToLibrary,
            origin = origin,
        )
        saveFileRow(bookId, uri, displayName, format, mime, size, sha256, target, timestamp, origin)
        val seed = ChapterSeed(
            index = 1,
            url = LocalBookProvider.chapterUrl(bookUrl, 1),
            title = title,
        )
        val chapterId = library.replaceChapters(bookId, listOf(seed), timestamp)
            .firstOrNull { it.idx == seed.index }?.chapterId
            ?: throw IllegalStateException("Missing PDF chapter")
        val pageRefs = pdfPageRefs(bookId, pageCount)
        library.saveChapterPage(
            ChapterPageEntity(
                chapterId = chapterId,
                format = "pdf",
                pagePathsJson = JSONArray(pageRefs).toString(),
                totalBytes = 0,
                parserVersion = FolderParserVersion,
            ),
        )

        // Keep readable text as real HTML paragraphs. Pages with absent or
        // damaged font maps remain linked to their original rendered PDF page.
        val html = StringBuilder()
        var readablePages = 0
        var extractedImageCount = 0
        val enginePages = mutableListOf<dev.mirutime.pdfepub.model.PageExtraction>()
        for (pageIndex in 0 until pageCount) {
            currentCoroutineContext().ensureActive()
            // Collect image objects first, then place them on the same page canvas as text.
            val pageImages = mutableListOf<PdfInlineImage>()
            val engineImages = mutableListOf<ExtractedImage>()
            val imageArchive = File(context.cacheDir, "pdf-images-$bookId-$pageIndex.zip")
            try {
                if (pdfRenderer.extractPageImages(file, pageIndex, imageArchive)) {
                    ZipInputStream(imageArchive.inputStream().buffered()).use { zip ->
                        var manifest: JSONObject? = null
                        val payloads = linkedMapOf<String, ByteArray>()
                        while (true) {
                            val entry = zip.nextEntry ?: break
                            if (!entry.isDirectory) {
                                val bytes = zip.readBytes()
                                if (entry.name == "manifest.json") {
                                    manifest = JSONObject(bytes.toString(Charsets.UTF_8))
                                } else if (!entry.name.startsWith("/") &&
                                    !entry.name.split('/').any { it == ".." } &&
                                    bytes.isNotEmpty()
                                ) {
                                    payloads[entry.name] = bytes
                                }
                            }
                            zip.closeEntry()
                        }
                        val root = manifest
                            ?: throw IllegalStateException("PDF image manifest missing on page ${pageIndex + 1}")
                        val images = root.optJSONArray("images") ?: JSONArray()
                        val pageWidth = root.optDouble("pageWidth", 0.0)
                        val pageHeight = root.optDouble("pageHeight", 0.0)
                        if (pageWidth <= 0.0 || pageHeight <= 0.0) {
                            throw IllegalStateException("Invalid PDF image page geometry on page ${pageIndex + 1}")
                        }
                        for (imageIndex in 0 until images.length()) {
                            val image = images.getJSONObject(imageIndex)
                            val assetName = image.getString("path")
                            val bytes = payloads[assetName]
                                ?: throw IllegalStateException("Missing extracted PDF image: $assetName")
                            val order = image.optInt("order", imageIndex)
                            val imagePath = "$bookDir/images/pdf/${pageIndex + 1}/${order + 1}.png"
                            fileSystem.write(imagePath, bytes)
                            if (!fileSystem.exists(imagePath)) {
                                throw IllegalStateException("Cannot save extracted PDF image: $imagePath")
                            }
                            val left = image.optDouble("left", 0.0) / pageWidth * 100.0
                            val top = image.optDouble("top", 0.0) / pageHeight
                            val width = image.optDouble("width", 0.0) / pageWidth * 100.0
                            val height = image.optDouble("height", 0.0) / pageHeight * 100.0
                            if (width <= 0.0 || height <= 0.0) {
                                throw IllegalStateException("Invalid PDF image bounds: $assetName")
                            }
                            val src = File(baseDir, imagePath).toURI().toString()
                            val pixelWidth = image.optInt("pixelWidth", 0).coerceAtLeast(0)
                            val pixelHeight = image.optInt("pixelHeight", 0).coerceAtLeast(0)
                            val areaCoverage = (width / 100.0 * height / 100.0).toFloat().coerceIn(0f, 1f)
                            val fileName = File(imagePath).name
                            engineImages += ExtractedImage(
                                id = "pdf-${pageIndex + 1}-${order + 1}",
                                pageNumber = pageIndex + 1,
                                fileName = fileName,
                                filePath = File(baseDir, imagePath).absolutePath,
                                mimeType = "image/png",
                                widthPx = pixelWidth,
                                heightPx = pixelHeight,
                                yTopNorm = top.toFloat().coerceIn(0f, 1f),
                                yBottomNorm = (top + height).toFloat().coerceIn(0f, 1f),
                                areaCoverage = areaCoverage,
                            )
                            pageImages += PdfInlineImage(
                                yFraction = top.toFloat(),
                                html = """<figure class="pdf-illustration"><img class="pdf-image" src="$src" alt="" style="display:block;max-width:100%;height:auto;margin:0 auto;"/></figure>"""
                            )
                            extractedImageCount++
                        }
                    }
                }
            } finally {
                imageArchive.delete()
            }

            val layout = pdfRenderer.extractPageTextLayout(file, pageIndex)
            val usableLayout = layout?.takeIf { PdfTextQuality.assess(it.lines).usable }
            val ocrLayout = if (usableLayout == null) {
                // OCR only this page when its extracted text layer is absent or corrupt.
                val ocrImage = File(context.cacheDir, "pdf-ocr-$bookId-$pageIndex.jpg")
                try {
                    if (!pdfRenderer.renderPage(file, pageIndex, PDF_OCR_WIDTH, ocrImage)) {
                        throw IllegalStateException("Cannot render PDF page ${pageIndex + 1} for OCR")
                    }
                    pdfOcr.recognize(ocrImage)
                } finally {
                    ocrImage.delete()
                }
            } else null
            val geometryWidth = usableLayout?.pageWidth ?: ocrLayout?.pageWidth
                ?: engineImages.firstOrNull()?.let { 595f } ?: 595f
            val geometryHeight = usableLayout?.pageHeight ?: ocrLayout?.pageHeight
                ?: 842f
            enginePages += PdfEnginePageAdapter.adapt(
                pageNumber = pageIndex + 1,
                layout = usableLayout,
                images = engineImages,
                pageWidth = geometryWidth,
                pageHeight = geometryHeight,
                ocrLayout = ocrLayout,
            )
            if (usableLayout != null || ocrLayout != null || engineImages.isNotEmpty()) readablePages++
        }
        if (readablePages > 0 || extractedImageCount > 0) {
            val rebuilt = StructureRebuilder.rebuild(
                bookTitle = title,
                pages = enginePages,
                outline = emptyList<OutlineEntry>(),
            )
            for (chapter in rebuilt.chapters) {
                var chapterHtml = chapter.htmlBody
                for (image in rebuilt.allImages) {
                    val stored = File(image.filePath).toURI().toString()
                    chapterHtml = chapterHtml.replace("../images/${image.fileName}", stored)
                }
                html.append(chapterHtml)
            }
            val bodyPath = "$bookDir/chapters/$chapterId.html"
            val bytes = html.toString().encodeToByteArray()
            fileSystem.write(bodyPath, bytes)
            if (!fileSystem.exists(bodyPath)) {
                throw IllegalStateException("Cannot write PDF chapter text")
            }
            library.saveChapterBody(
                ChapterBodyEntity(
                    chapterId = chapterId,
                    format = "html",
                    path = bodyPath,
                    bytes = bytes.size.toLong(),
                    sha256 = sha256Hex(bytes),
                    fetchedAt = timestamp,
                ),
            )
        }
        library.updateTotalChapters(bookId, 1)
        storeCover(bookId, pdfCoverBytes(file))
        PersistedBook(bookId, title)
    } finally {
        // The renderer is shared with the reader: release the isolated process
        // when the import is done instead of waiting for the idle timeout.
        pdfRenderer.close()
    }

    private suspend fun pdfCoverBytes(file: File): ByteArray? {
        val temp = File(context.applicationContext.cacheDir, "pdf-cover-${newId()}.jpg")
        return try {
            if (pdfRenderer.renderPage(file, 0, PDF_COVER_WIDTH, temp)) temp.readBytes() else null
        } finally {
            temp.delete()
        }
    }

    private suspend fun cleanupImport(bookId: Long?, copyPath: String?, bookDir: String?) {
        bookId?.let { runCatching { library.deleteBook(it) } }
        copyPath?.let { runCatching { fileSystem.delete(it) } }
        bookDir?.let(::deleteTree)
    }

    private fun fileSize(uri: Uri): Long? = runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else null
        }
    }.getOrNull()

    // Streams SAF -> cache temp, hashing and enforcing the cap while copying.
    private suspend fun copyToTemp(uri: Uri, temp: File, maxBytes: Long): Pair<String, Long> {
        val input = resolver.openInputStream(uri)
            ?: throw IllegalStateException("Cannot read file")
        return input.use { source -> streamToTemp(source, temp, maxBytes) }
    }

    // fsync'ed temp -> app storage; never leaves a partial target path.
    private fun commitTemp(temp: File, target: String) {
        val targetFile = File(baseDir, target)
        try {
            targetFile.parentFile?.mkdirs()
            if (targetFile.exists()) targetFile.delete()
            if (temp.renameTo(targetFile)) return
            FileOutputStream(targetFile).use { out ->
                temp.inputStream().use { input -> input.copyTo(out) }
                out.fd.sync()
            }
            temp.delete()
        } catch (e: Exception) {
            targetFile.delete()
            throw e
        }
    }

    private suspend fun saveBook(
        format: LocalImportFormat,
        bookUrl: String,
        title: String,
        author: String,
        description: String,
        genres: List<String>,
        timestamp: Long,
        inLibrary: Boolean,
        origin: ImportOrigin?,
    ): Long = library.saveBook(
        BookEntity(
            installId = format.installId,
            url = bookUrl,
            title = title,
            author = author.ifBlank { "Unknown" },
            coverUrl = null,
            contentType = if (format.isManga) "Manga" else "Novel",
            rating = 0.0,
            shelfId = "reading",
            totalChapters = 0,
            inLibrary = localImportMembership(inLibrary, timestamp).inLibrary,
            addedAt = timestamp,
            updatedAt = timestamp,
            lastReadAt = null,
            lastChapterId = null,
            lastChapterIndex = null,
            chapterListHash = null,
            lastUpdateAt = null,
            genresJson = JSONArray(genres).toString(),
            firstSeenAt = timestamp,
            addedToLibraryAt = localImportMembership(inLibrary, timestamp).addedToLibraryAt,
            authorRaw = author,
            authorsJson = JSONArray(listOfNotNull(author.takeIf { it.isNotBlank() })).toString(),
            description = description,
            metadataSource = if (origin != null) "OPDS" else "LOCAL",
            metadataUpdatedAt = timestamp,
        ),
    )

    private suspend fun saveFileRow(
        bookId: Long,
        uri: Uri,
        displayName: String,
        format: LocalImportFormat,
        mime: String?,
        size: Long,
        sha256: String,
        target: String,
        timestamp: Long,
        origin: ImportOrigin?,
    ) {
        library.saveLocalBookFile(
            localBookFileEntity(
                bookId = bookId,
                uri = uri.toString(),
                displayName = displayName,
                format = format,
                mime = mime,
                size = size,
                sha256 = sha256,
                target = target,
                timestamp = timestamp,
                origin = origin,
            ),
        )
    }

    private suspend fun storeCover(bookId: Long, bytes: ByteArray?) {
        if (bytes == null) return
        runCatching { coverStore?.storeLocalCover(bookId, remoteUrl = null, bytes) }
    }

    private data class StagedBody(
        val index: Int,
        val path: String,
        val size: Long,
        val sha256: String,
    )

    // Parses/persists one chapter at a time; only body files and small seeds
    // survive between iterations.
    private suspend fun persistTextChapters(
        bookId: Long,
        bookUrl: String,
        bookDir: String,
        timestamp: Long,
        forEachChapter: ((LocalChapter) -> Unit) -> Unit,
    ): Int {
        val seeds = mutableListOf<ChapterSeed>()
        val staged = mutableListOf<StagedBody>()
        forEachChapter { chapter ->
            val index = seeds.size + 1
            val prepared = prepareChapterBody(
                chapter = chapter,
                bodyKey = "index-$index",
                chapterIndex = index,
                bookDir = bookDir,
                baseDir = baseDir,
                fileSystem = fileSystem,
            )
            staged += StagedBody(index, prepared.path, prepared.size, prepared.sha256)
            seeds += ChapterSeed(
                index = index,
                url = LocalBookProvider.chapterUrl(bookUrl, index),
                title = chapter.title,
            )
        }
        val saved = library.replaceChapters(bookId, seeds, timestamp)
        val byIndex = saved.associateBy { it.idx }
        for (body in staged) {
            val chapterId = byIndex[body.index]?.chapterId
                ?: throw IllegalStateException("Missing chapter ${body.index}")
            val finalPath = "$bookDir/chapters/$chapterId.html"
            if (body.path != finalPath) {
                if (fileSystem.exists(finalPath)) fileSystem.delete(finalPath)
                fileSystem.rename(body.path, finalPath)
                if (!fileSystem.exists(finalPath)) {
                    throw IllegalStateException("Cannot commit chapter body: ${body.index}")
                }
            }
            library.saveChapterBody(
                ChapterBodyEntity(
                    chapterId = chapterId,
                    format = "html",
                    path = finalPath,
                    bytes = body.size,
                    sha256 = body.sha256,
                    fetchedAt = timestamp,
                ),
            )
        }
        return seeds.size
    }

    private suspend fun persistCbzPages(
        bookId: Long,
        bookUrl: String,
        bookDir: String,
        title: String,
        reader: CbzFileReader,
        timestamp: Long,
    ): CbzPageStage {
        // CbzFileReader already sorts naturally; sorting again keeps the
        // contract explicit if the reader changes.
        val names = reader.imageNames.sortedWith(compareBy(::naturalSortKey))
        val staged = stageCbzPages(
            bookDir = bookDir,
            imageNames = names,
            readPage = reader::readPage,
            fileSystem = fileSystem,
        )
        // ONE manga chapter for the whole archive: the pager reads all pages
        // from chapter_pages.pagePathsJson, exactly like a folder import.
        val seed = cbzChapterSeed(bookUrl = bookUrl, title = title)
        val saved = library.replaceChapters(bookId, listOf(seed), timestamp)
        val chapterId = saved.firstOrNull { it.idx == seed.index }?.chapterId
            ?: throw IllegalStateException("Missing CBZ chapter")
        library.saveChapterPage(
            ChapterPageEntity(
                chapterId = chapterId,
                format = "images",
                pagePathsJson = JSONArray(staged.paths).toString(),
                totalBytes = staged.totalBytes,
                parserVersion = FolderParserVersion,
            ),
        )
        return staged
    }

    /**
     * Imports a SAF tree of loose manga images. Returns null when the tree has
     * no image layout (e.g. only CBZ files) so the caller can fall back to the
     * ordinary per-file import.
     */
    suspend fun importTree(
        uri: Uri,
        documentId: String? = null,
        addToLibrary: Boolean = true,
    ): LocalImportResult? {
        val rootId = documentId ?: rootDocumentId(uri)
        val rootName = treeRootName(uri, rootId)
        val root = walkTree(uri, rootId, rootName, depth = 0)
        val units = collectMangaChapters(root.toScannedNode())
        if (units.isEmpty()) return null

        // Root ComicInfo wins; many libraries keep it inside the first chapter
        // folder, so fall back to the first one found in the tree.
        val comic = readComicInfo(root)
            ?: firstComicInfoUri(root.toScannedNode())?.let { readComicInfo(it) }
        val chapters = units.mapNotNull { unit ->
            val archiveUri = unit.archiveUri
            if (archiveUri != null) {
                root.findFile(archiveUri)?.let { ChapterPlan(title = unit.title, archive = it) }
            } else {
                val pages = unit.pages.mapNotNull(root::findFile)
                if (pages.isEmpty()) null else ChapterPlan(title = unit.title, pages = pages)
            }
        }
        if (chapters.isEmpty()) return null

        var job = ImportJobEntity(
            kind = LocalMangaInstallId,
            status = "RUNNING",
            progress = 0.05,
            createdAt = now(),
        )
        job = job.copy(id = library.saveImportJob(job))
        val stagingRoot = "local_books/$LocalMangaInstallId/.import-${newId()}"
        val staged = mutableListOf<String>()
        var finalRoot: String? = null
        var createdBookId: Long? = null
        val limit = importLimit(LocalImportFormat.CBZ)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var totalBytes = 0L
            val stagedChapters = chapters.mapIndexed { chapterIndex, chapter ->
                val archive = chapter.archive
                if (archive != null) {
                    val temp = File(context.applicationContext.cacheDir, "local-cbz-${newId()}.tmp")
                    try {
                        val known = fileSize(archive.uri)
                        if (known != null && known > limit) {
                            throw ImportLimitException(limit, known)
                        }
                        // Check before copying: the temp file lands in the same volume.
                        if (known != null) {
                            val free = baseDir.usableSpace
                            if (free > 0 && known > free - IMPORT_SPACE_RESERVE) {
                                throw ImportNoSpaceException(known + IMPORT_SPACE_RESERVE)
                            }
                        }
                        val (sha, size) = copyToTemp(archive.uri, temp, limit)
                        digest.update("$chapterIndex:${archive.name}:$sha\u0000".encodeToByteArray())
                        totalBytes += size
                        // Providers without SIZE can still reveal the size only here.
                        val free = baseDir.usableSpace
                        if (free > 0 && size > free - IMPORT_SPACE_RESERVE) {
                            throw ImportNoSpaceException(size + IMPORT_SPACE_RESERVE)
                        }
                        CbzFileReader(temp).use { reader ->
                            val stage = stageCbzPages(
                                bookDir = stagingRoot,
                                imageNames = reader.imageNames.sortedWith(compareBy(::naturalSortKey)),
                                readPage = reader::readPage,
                                fileSystem = fileSystem,
                                chapterIndex = chapterIndex + 1,
                            )
                            staged += stage.paths
                            StagedChapter(
                                title = chapter.title,
                                paths = stage.paths,
                                bytes = stage.totalBytes,
                            )
                        }
                    } finally {
                        temp.delete()
                    }
                } else {
                    var chapterBytes = 0L
                    val paths = chapter.pages.mapIndexed { pageIndex, page ->
                        val bytes = resolver.openInputStream(page.uri)
                            ?.use { readLimited(it, MAX_PAGE_BYTES) }
                            ?: throw IllegalStateException("Cannot read ${page.name}")
                        if (bytes.isEmpty()) throw IllegalStateException("Empty page: ${page.name}")
                        totalBytes += bytes.size
                        val free = baseDir.usableSpace
                        if (free > 0 && bytes.size > free - IMPORT_SPACE_RESERVE) {
                            throw ImportNoSpaceException(bytes.size + IMPORT_SPACE_RESERVE)
                        }
                        digest.update("$chapterIndex:${page.name}\u0000".encodeToByteArray())
                        digest.update(bytes)
                        val extension = page.name.substringAfterLast('.', "").lowercase()
                            .takeIf { it in PageImageExtensions } ?: "jpg"
                        val safe = safePageName(page.name, "page-${pageIndex + 1}.$extension")
                        val path = "$stagingRoot/chapters/${chapterIndex + 1}/" +
                            "${(pageIndex + 1).toString().padStart(5, '0')}-$safe"
                        fileSystem.write(path, bytes)
                        if (!fileSystem.exists(path)) {
                            throw IllegalStateException("Cannot copy ${page.name}")
                        }
                        staged += path
                        chapterBytes += bytes.size
                        path
                    }
                    StagedChapter(title = chapter.title, paths = paths, bytes = chapterBytes)
                }
            }
            val sha256 = digest.digest().joinToString("") { "%02x".format(it) }
            update(job, progress = 0.55)

            val existing = library.localBookFileBySha(sha256)
            val existingBook = existing?.let { library.book(it.bookId) }
            if (existingBook != null) {
                if (addToLibrary && !existingBook.inLibrary) {
                    library.addToLibrary(existingBook.bookId, now())
                }
                staged.forEach { runCatching { fileSystem.delete(it) } }
                staged.clear()
                deleteTree(stagingRoot)
                update(job, progress = 1.0, status = "COMPLETE")
                return LocalImportResult.Success(
                    bookId = existingBook.bookId,
                    bookUrl = existingBook.url,
                    title = existingBook.title,
                    duplicate = true,
                )
            }

            finalRoot = "local_books/$LocalMangaInstallId/$sha256"
            deleteTree(finalRoot)
            val finalChapters = stagedChapters.mapIndexed { index, chapter ->
                val chapterDir = "$finalRoot/chapters/${index + 1}"
                val paths = chapter.paths.mapIndexed { pageIndex, stagedPath ->
                    val fileName = stagedPath.substringAfterLast('/')
                    val finalPath = "$chapterDir/$fileName"
                    if (fileSystem.exists(finalPath)) fileSystem.delete(finalPath)
                    fileSystem.rename(stagedPath, finalPath)
                    if (!fileSystem.exists(finalPath)) throw IllegalStateException("Cannot move $finalPath")
                    finalPath
                }
                StagedChapter(title = chapter.title, paths = paths, bytes = chapter.bytes)
            }
            deleteTree(stagingRoot)
            staged.clear()
            update(job, progress = 0.75)

            // A local manga book is named after its folder; ComicInfo Title
            // belongs to a chapter and never names the book.
            val title = rootName.ifBlank { "Manga folder" }
            val author = folderAuthor(comic)
            val genres = comic?.genres.orEmpty()
            val timestamp = now()
            val bookUrl = "local://${newId()}"
            val bookId = library.saveBook(
                BookEntity(
                    installId = LocalMangaInstallId,
                    url = bookUrl,
                    title = title,
                    author = author,
                    coverUrl = null,
                    contentType = "Manga",
                    rating = 0.0,
                    shelfId = "reading",
                    totalChapters = finalChapters.size,
                    inLibrary = localImportMembership(addToLibrary, timestamp).inLibrary,
                    addedAt = timestamp,
                    updatedAt = timestamp,
                    lastReadAt = null,
                    lastChapterId = null,
                    lastChapterIndex = null,
                    chapterListHash = null,
                    lastUpdateAt = null,
                    genresJson = JSONArray(genres).toString(),
                    firstSeenAt = timestamp,
                    addedToLibraryAt = localImportMembership(addToLibrary, timestamp).addedToLibraryAt,
                    authorRaw = author,
                    authorsJson = JSONArray(listOfNotNull(author.takeIf { it != "Unknown" })).toString(),
                    description = comic?.summary.orEmpty(),
                    metadataSource = "LOCAL",
                    metadataUpdatedAt = timestamp,
                ),
            )
            createdBookId = bookId
            saveGenres(bookId, genres, timestamp)
            library.saveLocalBookFile(
                LocalBookFileEntity(
                    bookId = bookId,
                    uri = documentUri(uri, rootId).toString(),
                    displayName = rootName.ifBlank { "Manga folder" },
                    format = "CBZ",
                    mime = null,
                    sizeBytes = totalBytes,
                    sha256 = sha256,
                    copyPath = finalRoot,
                    parserVersion = FolderParserVersion,
                    importedAt = timestamp,
                ),
            )
            val savedChapters = library.replaceChapters(
                bookId = bookId,
                seeds = finalChapters.mapIndexed { index, chapter ->
                    ChapterSeed(
                        index = index + 1,
                        url = LocalBookProvider.chapterUrl(bookUrl, index + 1),
                        title = chapter.title,
                    )
                },
                at = timestamp,
            )
            val byIndex = savedChapters.associateBy { it.idx }
            finalChapters.forEachIndexed { index, chapter ->
                val chapterId = byIndex[index + 1]?.chapterId ?: return@forEachIndexed
                library.saveChapterPage(
                    ChapterPageEntity(
                        chapterId = chapterId,
                        format = "images",
                        pagePathsJson = JSONArray(chapter.paths).toString(),
                        totalBytes = chapter.bytes,
                        parserVersion = FolderParserVersion,
                    ),
                )
            }
            runCatching {
                finalChapters.firstOrNull()?.paths?.firstOrNull()?.let { firstPage ->
                    fileSystem.read(firstPage)?.let { bytes ->
                        coverStore?.storeLocalCover(bookId, remoteUrl = null, bytes)
                    }
                }
            }
            update(job, progress = 1.0, status = "COMPLETE")
            return LocalImportResult.Success(
                bookId = bookId,
                bookUrl = bookUrl,
                title = title,
                duplicate = false,
            )
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                cleanupFolderImport(createdBookId, staged, stagingRoot, finalRoot)
                update(job, progress = 0.0, status = "FAILED", error = "Cancelled")
            }
            throw e
        } catch (e: Exception) {
            cleanupFolderImport(createdBookId, staged, stagingRoot, finalRoot)
            val message = e.message ?: e::class.simpleName ?: "Folder import failed"
            val reason = failureReason(e)
            MiruLog.event(
                "library",
                "import-failed",
                "format" to "folder",
                "bytes" to ((reason as? ImportFailureReason.SizeLimit)?.actualBytes ?: -1L),
                "freeBytes" to baseDir.usableSpace,
                "reason" to (reason?.let(::reasonName) ?: "unknown"),
            )
            update(job, progress = 0.0, status = "FAILED", error = message)
            return LocalImportResult.Failure(message, reason)
        }
    }

    private suspend fun cleanupFolderImport(
        bookId: Long?,
        staged: List<String>,
        stagingRoot: String,
        finalRoot: String?,
    ) {
        bookId?.let { id ->
            runCatching { library.bookCover(id)?.localPath }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?.let(fileSystem::delete)
            runCatching { library.deleteBook(id) }
        }
        staged.forEach { runCatching { fileSystem.delete(it) } }
        deleteTree(stagingRoot)
        finalRoot?.let(::deleteTree)
    }

    private data class StagedChapter(
        val title: String,
        val paths: List<String>,
        val bytes: Long,
    )

    private fun treeRootName(uri: Uri, documentId: String): String =
        displayName(documentUri(uri, documentId))
            ?.takeIf { it.isNotBlank() }
            ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: "Manga folder"

    private fun rootDocumentId(uri: Uri): String =
        if (DocumentsContract.isTreeUri(uri)) {
            DocumentsContract.getTreeDocumentId(uri)
        } else {
            DocumentsContract.getDocumentId(uri)
        }

    private fun childDocumentsUri(uri: Uri, parentId: String): Uri? {
        val authority = uri.authority ?: return null
        return if (DocumentsContract.isTreeUri(uri)) {
            DocumentsContract.buildChildDocumentsUriUsingTree(uri, parentId)
        } else {
            DocumentsContract.buildChildDocumentsUri(authority, parentId)
        }
    }

    private fun documentUri(uri: Uri, documentId: String): Uri {
        val authority = uri.authority ?: return uri
        return if (DocumentsContract.isTreeUri(uri)) {
            DocumentsContract.buildDocumentUriUsingTree(uri, documentId)
        } else {
            DocumentsContract.buildDocumentUri(authority, documentId)
        }
    }

    // SAF-only walk: every child comes from buildChildDocumentsUriUsingTree,
    // so nothing outside the picked tree can be reached. Depth is bounded and
    // hidden/metadata files are filtered by the pure layout detector.
    private fun walkTree(
        treeUri: Uri,
        documentId: String,
        name: String,
        depth: Int,
    ): SafDir {
        if (depth > MAX_TREE_DEPTH) {
            // The cut branch would otherwise vanish from the imported book.
            MiruLog.w("local", "import tree truncated at depth=$depth")
            return SafDir(name)
        }
        val files = mutableListOf<SafFile>()
        val dirs = mutableListOf<SafDir>()
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )
        runCatching {
            childDocumentsUri(treeUri, documentId)?.let { childrenUri ->
                resolver.query(childrenUri, projection, null, null, null)
            }?.use { cursor ->
                while (cursor.moveToNext()) {
                    val childName = cursor.getString(0) ?: continue
                    val childId = cursor.getString(1) ?: continue
                    val mime = cursor.getString(2).orEmpty()
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        dirs += walkTree(treeUri, childId, childName, depth + 1)
                    } else {
                        files += SafFile(
                            name = childName,
                            uri = documentUri(treeUri, childId),
                        )
                    }
                }
            }
        }
        return SafDir(name = name, files = files, dirs = dirs)
    }

    private fun readComicInfo(dir: SafDir): ComicInfoMeta? {
        val file = dir.files.firstOrNull { it.name.equals("ComicInfo.xml", ignoreCase = true) }
            ?: return null
        return runCatching {
            resolver.openInputStream(file.uri)?.use { readLimited(it, MAX_COMIC_INFO_BYTES) }
                ?.let(::parseComicInfo)
        }.getOrNull()
    }

    private fun readComicInfo(documentUri: String): ComicInfoMeta? = runCatching {
        resolver.openInputStream(Uri.parse(documentUri))
            ?.use { readLimited(it, MAX_COMIC_INFO_BYTES) }
            ?.let(::parseComicInfo)
    }.getOrNull()

    private fun deleteTree(path: String) {
        fileSystem.list(path).forEach { child -> deleteTree(child) }
        runCatching { fileSystem.delete(path) }
    }

    private suspend fun saveGenres(bookId: Long, genres: List<String>, timestamp: Long) {
        library.deleteBookTags(bookId)
        var position = 0
        for (name in genres.map { it.trim() }.filter { it.isNotEmpty() }.distinct()) {
            val normalized = genreKey(name)
            var tag = library.tagByNormalized(normalized)
            if (tag == null) {
                library.saveTag(
                    TagEntity(
                        name = name,
                        normalizedName = normalized,
                        kind = "GENRE",
                        createdAt = timestamp,
                    ),
                )
                tag = library.tagByNormalized(normalized)
            }
            tag?.let {
                library.saveBookTag(
                    BookTagEntity(
                        bookId = bookId,
                        tagId = it.tagId,
                        source = "LOCAL",
                        position = position++,
                    ),
                )
            }
        }
    }

    private suspend fun update(
        job: ImportJobEntity,
        progress: Double,
        status: String = "RUNNING",
        error: String? = null,
    ): ImportJobEntity {
        val finished = status == "COMPLETE" || status == "FAILED"
        val updated = job.copy(
            progress = progress,
            status = status,
            error = error,
            finishedAt = if (finished) now() else null,
        )
        library.saveImportJob(updated)
        return updated
    }

    private fun displayName(uri: Uri): String {
        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (index >= 0 && cursor.moveToFirst()) {
                        cursor.getString(index)?.takeIf { it.isNotBlank() }?.let { return it }
                    }
                }
        }
        return uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: uri.toString().substringAfterLast('/')
    }
}
