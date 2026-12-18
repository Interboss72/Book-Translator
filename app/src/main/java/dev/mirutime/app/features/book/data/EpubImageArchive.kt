package dev.mirutime.app.features.book.data

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** An image stored inside an EPUB archive. The path is the OPF-relative ZIP entry path. */
data class EpubImageEntry(val path: String, val sizeBytes: Long)

/**
 * Minimal safe EPUB image archive editor.
 *
 * It never extracts archive paths to disk, so ZIP-slip entries cannot escape the
 * selected folder. Replacements retain the original entry path and therefore
 * every XHTML reference continues to point at the replacement image.
 */
object EpubImageArchive {
    private val imageExtensions = setOf("jpg", "jpeg", "png", "gif", "webp", "svg", "avif")

    fun listImages(epub: File): List<EpubImageEntry> {
        require(epub.isFile && epub.length() > 0L) { "EPUB file is empty" }
        val result = mutableListOf<EpubImageEntry>()
        ZipInputStream(FileInputStream(epub)).use { zip ->
            var entry = zip.nextEntry
            var sawMimetype = false
            while (entry != null) {
                if (entry.name == "mimetype") {
                    val value = zip.readBytes().toString(Charsets.UTF_8).trim()
                    require(value == "application/epub+zip") { "Selected file is not a valid EPUB" }
                    sawMimetype = true
                } else if (!entry.isDirectory &&
                    entry.name.substringAfterLast('.', "").lowercase() in imageExtensions
                ) {
                    var size = 0L
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        val count = zip.read(buffer)
                        if (count < 0) break
                        size += count
                    }
                    result += EpubImageEntry(entry.name, size)
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
            require(sawMimetype) { "EPUB mimetype entry is missing" }
        }
        return result
    }

    /** Reads one image without extracting any archive path to disk. */
    fun readImage(epub: File, entryPath: String): ByteArray {
        require(entryPath.substringAfterLast('.', "").lowercase() in imageExtensions) {
            "Selected archive entry is not an image"
        }
        ZipInputStream(FileInputStream(epub)).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (entry.name == entryPath && !entry.isDirectory) {
                    return zip.readBytes()
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
        error("Image entry was not found in the EPUB")
    }

    /** Rebuilds a new EPUB and replaces exactly one image entry. Source is never modified. */
    fun replaceImage(source: File, destination: File, entryPath: String, replacement: ByteArray) {
        require(replacement.isNotEmpty()) { "Replacement image is empty" }
        require(entryPath.substringAfterLast('.', "").lowercase() in imageExtensions) {
            "Selected archive entry is not an image"
        }
        require(source.canonicalFile != destination.canonicalFile) {
            "Choose a different output file; the original EPUB is kept unchanged"
        }
        var found = false
        destination.parentFile?.mkdirs()
        try {
            ZipInputStream(FileInputStream(source)).use { input ->
                ZipOutputStream(FileOutputStream(destination)).use { output ->
                    var entry = input.nextEntry
                    while (entry != null) {
                        require(!entry.name.startsWith("/") && !entry.name.split('/').contains("..")) {
                            "Unsafe path in EPUB archive"
                        }
                        val bytes = if (entry.name == entryPath) {
                            found = true
                            replacement
                        } else {
                            input.readBytes()
                        }
                        val copy = ZipEntry(entry.name)
                        if (entry.name == "mimetype") {
                            val crc = CRC32().apply { update(bytes) }
                            copy.method = ZipEntry.STORED
                            copy.size = bytes.size.toLong()
                            copy.compressedSize = bytes.size.toLong()
                            copy.crc = crc.value
                        } else {
                            copy.method = ZipEntry.DEFLATED
                            entry.time.takeIf { it >= 0L }?.let { copy.time = it }
                        }
                        output.putNextEntry(copy)
                        output.write(bytes)
                        output.closeEntry()
                        input.closeEntry()
                        entry = input.nextEntry
                    }
                }
            }
            check(found) { "Image entry was not found in the EPUB" }
            // Validate the finished archive before reporting success.
            listImages(destination)
        } catch (error: Throwable) {
            destination.delete()
            throw error
        }
    }
}
