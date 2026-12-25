package dev.mirutime.pdfepub.epub

import dev.mirutime.pdfepub.model.ChapterContent
import dev.mirutime.pdfepub.model.ExtractedImage
import dev.mirutime.pdfepub.model.TocItem
import dev.mirutime.pdfepub.pdf.StructureRebuilder
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.time.Instant
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Generates a valid, spec-compliant EPUB 3 archive with reflowable XHTML chapters,
 * embedded illustrations stored under OEBPS/images/, CSS typography, EPUB 3 nav.xhtml,
 * and EPUB 2 toc.ncx compatibility.
 */
object EpubBuilder {

    fun buildEpub(
        outputFile: File,
        title: String,
        author: String?,
        language: String = "ru",
        chapters: List<ChapterContent>,
        toc: List<TocItem>,
        images: List<ExtractedImage>,
        coverImage: ExtractedImage? = null
    ): File {
        outputFile.parentFile?.mkdirs()
        val bookUid = "urn:uuid:${UUID.randomUUID()}"
        val modified = Instant.now().toString().substringBefore(".") + "Z"
        val safeTitle = title.ifBlank { "Без названия" }
        val safeAuthor = author?.takeIf { it.isNotBlank() } ?: "Неизвестный автор"

        ZipOutputStream(BufferedOutputStream(FileOutputStream(outputFile))).use { zos ->
            // 1. EPUB spec requires `mimetype` as the FIRST entry, uncompressed (STORED)
            writeStoredEntry(zos, "mimetype", "application/epub+zip".toByteArray(Charsets.UTF_8))

            // 2. META-INF/container.xml
            writeTextEntry(zos, "META-INF/container.xml", containerXml())

            // 3. OEBPS/styles/reader.css
            writeTextEntry(zos, "OEBPS/styles/reader.css", defaultStylesheet())

            // 4. OEBPS/content.opf
            writeTextEntry(
                zos,
                "OEBPS/content.opf",
                contentOpf(
                    uid = bookUid,
                    title = safeTitle,
                    author = safeAuthor,
                    language = language,
                    modified = modified,
                    chapters = chapters,
                    images = images,
                    coverImage = coverImage
                )
            )

            // 5. OEBPS/nav.xhtml (EPUB 3 navigation document / TOC)
            writeTextEntry(zos, "OEBPS/nav.xhtml", navXhtml(safeTitle, chapters, toc, language))

            // 6. OEBPS/toc.ncx (EPUB 2 compatibility TOC)
            writeTextEntry(zos, "OEBPS/toc.ncx", tocNcx(bookUid, safeTitle, chapters, toc))

            // 7. Chapters (valid XHTML 1.1 / HTML5 XML serialization)
            for (chapter in chapters) {
                val xhtml = chapterXhtml(chapter.title, chapter.htmlBody, language)
                writeTextEntry(zos, "OEBPS/${chapter.href}", xhtml)
            }

            // 8. Images (stored separately inside OEBPS/images/)
            val writtenNames = mutableSetOf<String>()
            for (img in images) {
                if (img.fileName in writtenNames) continue
                val file = File(img.filePath)
                if (!file.exists()) continue
                writtenNames.add(img.fileName)
                zos.putNextEntry(ZipEntry("OEBPS/images/${img.fileName}"))
                FileInputStream(file).use { it.copyTo(zos) }
                zos.closeEntry()
            }
        }
        return outputFile
    }

    private fun writeStoredEntry(zos: ZipOutputStream, name: String, bytes: ByteArray) {
        val crc = CRC32().apply { update(bytes) }
        val entry = ZipEntry(name).apply {
            method = ZipEntry.STORED
            size = bytes.size.toLong()
            compressedSize = bytes.size.toLong()
            this.crc = crc.value
        }
        zos.putNextEntry(entry)
        zos.write(bytes)
        zos.closeEntry()
    }

    private fun writeTextEntry(zos: ZipOutputStream, name: String, content: String) {
        val entry = ZipEntry(name)
        zos.putNextEntry(entry)
        zos.write(content.toByteArray(Charsets.UTF_8))
        zos.closeEntry()
    }

    private fun containerXml(): String = """
        <?xml version="1.0" encoding="UTF-8"?>
        <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
          <rootfiles>
            <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
          </rootfiles>
        </container>
    """.trimIndent()

    private fun defaultStylesheet(): String = """
        @charset "UTF-8";
        body {
          font-family: serif;
          line-height: 1.58;
          margin: 1em;
          text-align: left;
          word-wrap: break-word;
          hyphens: auto;
        }
        h1, h2, h3 {
          line-height: 1.28;
          margin-top: 1.4em;
          margin-bottom: 0.6em;
          page-break-after: avoid;
        }
        p {
          margin-top: 0;
          margin-bottom: 0.85em;
          text-indent: 0;
        }
        figure.epub-figure {
          margin: 1.2em auto;
          text-align: center;
          page-break-inside: avoid;
        }
        figure.epub-figure img {
          max-width: 100%;
          height: auto;
          display: block;
          margin: 0 auto;
        }
        figcaption {
          font-size: 0.86em;
          opacity: 0.78;
          margin-top: 0.45em;
        }
    """.trimIndent()

    private fun contentOpf(
        uid: String,
        title: String,
        author: String,
        language: String,
        modified: String,
        chapters: List<ChapterContent>,
        images: List<ExtractedImage>,
        coverImage: ExtractedImage?
    ): String = buildString {
        appendLine("""<?xml version="1.0" encoding="UTF-8"?>""")
        appendLine("""<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="BookId" xml:lang="${esc(language)}">""")
        appendLine("""  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">""")
        appendLine("""    <dc:identifier id="BookId">${esc(uid)}</dc:identifier>""")
        appendLine("""    <dc:title>${esc(title)}</dc:title>""")
        appendLine("""    <dc:creator>${esc(author)}</dc:creator>""")
        appendLine("""    <dc:language>${esc(language)}</dc:language>""")
        appendLine("""    <meta property="dcterms:modified">$modified</meta>""")
        appendLine("""  </metadata>""")
        appendLine("""  <manifest>""")
        appendLine("""    <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>""")
        appendLine("""    <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>""")
        appendLine("""    <item id="css" href="styles/reader.css" media-type="text/css"/>""")
        chapters.forEachIndexed { idx, ch ->
            appendLine("""    <item id="ch_${idx + 1}" href="${esc(ch.href)}" media-type="application/xhtml+xml"/>""")
        }
        val uniqueImages = images.distinctBy { it.fileName }
        uniqueImages.forEach { img ->
            val props = if (coverImage != null && coverImage.fileName == img.fileName) """ properties="cover-image"""" else ""
            appendLine("""    <item id="${esc(img.id)}" href="images/${esc(img.fileName)}" media-type="${esc(img.mimeType)}"$props/>""")
        }
        appendLine("""  </manifest>""")
        appendLine("""  <spine toc="ncx">""")
        chapters.forEachIndexed { idx, _ ->
            appendLine("""    <itemref idref="ch_${idx + 1}"/>""")
        }
        appendLine("""  </spine>""")
        appendLine("""</package>""")
    }

    private fun navXhtml(
        title: String,
        chapters: List<ChapterContent>,
        toc: List<TocItem>,
        language: String
    ): String = buildString {
        appendLine("""<?xml version="1.0" encoding="UTF-8"?>""")
        appendLine("""<!DOCTYPE html>""")
        appendLine("""<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops" xml:lang="${esc(language)}" lang="${esc(language)}">""")
        appendLine("""<head><meta charset="utf-8"/><title>${esc(title)}</title></head>""")
        appendLine("""<body>""")
        appendLine("""  <nav epub:type="toc" id="toc">""")
        appendLine("""    <h1>Оглавление</h1>""")
        appendLine("""    <ol>""")
        val entries = if (toc.isNotEmpty()) toc else chapters.mapIndexed { i, c -> TocItem(c.title, i, c.level, c.pageStart) }
        for (item in entries) {
            val href = chapters.getOrNull(item.chapterIndex)?.href ?: continue
            appendLine("""      <li><a href="${esc(href)}">${esc(item.title)}</a></li>""")
        }
        appendLine("""    </ol>""")
        appendLine("""  </nav>""")
        appendLine("""</body></html>""")
    }

    private fun tocNcx(
        uid: String,
        title: String,
        chapters: List<ChapterContent>,
        toc: List<TocItem>
    ): String = buildString {
        appendLine("""<?xml version="1.0" encoding="UTF-8"?>""")
        appendLine("""<ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1">""")
        appendLine("""  <head>""")
        appendLine("""    <meta name="dtb:uid" content="${esc(uid)}"/>""")
        appendLine("""    <meta name="dtb:depth" content="2"/>""")
        appendLine("""  </head>""")
        appendLine("""  <docTitle><text>${esc(title)}</text></docTitle>""")
        appendLine("""  <navMap>""")
        val entries = if (toc.isNotEmpty()) toc else chapters.mapIndexed { i, c -> TocItem(c.title, i, c.level, c.pageStart) }
        entries.forEachIndexed { idx, item ->
            val href = chapters.getOrNull(item.chapterIndex)?.href ?: return@forEachIndexed
            appendLine("""    <navPoint id="navPoint-${idx + 1}" playOrder="${idx + 1}">""")
            appendLine("""      <navLabel><text>${esc(item.title)}</text></navLabel>""")
            appendLine("""      <content src="${esc(href)}"/>""")
            appendLine("""    </navPoint>""")
        }
        appendLine("""  </navMap>""")
        appendLine("""</ncx>""")
    }

    private fun chapterXhtml(title: String, bodyHtml: String, language: String): String = """
        <?xml version="1.0" encoding="UTF-8"?>
        <!DOCTYPE html>
        <html xmlns="http://www.w3.org/1999/xhtml" xml:lang="${esc(language)}" lang="${esc(language)}">
        <head>
          <meta charset="utf-8"/>
          <title>${esc(title)}</title>
          <link rel="stylesheet" type="text/css" href="../styles/reader.css"/>
        </head>
        <body>
        $bodyHtml
        </body>
        </html>
    """.trimIndent()

    private fun esc(text: String): String = StructureRebuilder.escapeHtml(text)
}
