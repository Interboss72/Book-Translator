package dev.mirutime.pdfepub.pdf

import dev.mirutime.pdfepub.model.ChapterContent
import dev.mirutime.pdfepub.model.DocumentBlock
import dev.mirutime.pdfepub.model.ExtractedImage
import dev.mirutime.pdfepub.model.OutlineEntry
import dev.mirutime.pdfepub.model.PageExtraction
import dev.mirutime.pdfepub.model.PageKind
import dev.mirutime.pdfepub.model.TextLine
import dev.mirutime.pdfepub.model.TocItem
import kotlin.math.abs

/**
 * Rebuilds clean reflowable chapters, paragraphs, headings, inline illustrations,
 * and a hierarchical Table of Contents from raw positioned PDF/OCR extractions.
 */
object StructureRebuilder {

    private val PAGE_NUMBER_REGEX = Regex("^(?:[-–—\\s]*\\d{1,5}[-–—\\s]*|стр\\.?\\s*\\d+|page\\s*\\d+)$", RegexOption.IGNORE_CASE)
    private val CHAPTER_HEADING_REGEX = Regex(
        "^(?:глава|часть|раздел|розділ|частина|chapter|part|section|book|книга|том)\\s+(?:[IVXLCDM]+|\\d+)\\b.*$",
        RegexOption.IGNORE_CASE
    )
    private val SPECIAL_HEADING_REGEX = Regex(
        "^(?:введение|предисловие|пролог|эпилог|заключение|послесловие|содержание|оглавление|примечания|список литературы|приложение|" +
            "вступ|передмова|висновок|зміст|примітки|додаток|" +
            "introduction|preface|foreword|prologue|epilogue|conclusion|afterword|contents|table of contents|references|bibliography|appendix)\\s*[:.\\-]?$",
        RegexOption.IGNORE_CASE
    )
    private val FIGURE_CAPTION_REGEX = Regex(
        "^(?:рис\\.?|рисунок|илл\\.?|фото|табл\\.?|схема|fig\\.?|figure|image|table)\\s*\\d+.*$",
        RegexOption.IGNORE_CASE
    )
    private val SENTENCE_END_CHARS = setOf('.', '!', '?', '…', ':', '»', '"', '”', ')')
    private val HYPHEN_BREAK_REGEX = Regex("([\\p{L}])-\\s*$")

    data class RebuildConfig(
        val removeHeadersFooters: Boolean = true,
        val mergeHyphenatedWords: Boolean = true,
        val targetPagesPerFallbackChapter: Int = 18
    )

    data class RebuiltDocument(
        val chapters: List<ChapterContent>,
        val toc: List<TocItem>,
        val allImages: List<ExtractedImage>
    )

    fun rebuild(
        bookTitle: String,
        pages: List<PageExtraction>,
        outline: List<OutlineEntry>,
        config: RebuildConfig = RebuildConfig()
    ): RebuiltDocument {
        val allLines = pages.flatMap { it.lines }
        val bodyFontSize = computeMedianFontSize(allLines)

        val repeatedEdgeTexts = if (config.removeHeadersFooters && pages.size >= 4) {
            detectRepeatedHeadersAndFooters(pages)
        } else {
            emptySet()
        }

        val outlineByPage = outline
            .filter { it.title.isNotBlank() && it.pageNumber >= 1 }
            .groupBy { it.pageNumber }

        val allBlocks = mutableListOf<DocumentBlock>()
        val pageKinds = pages.associate { it.pageNumber to it.kind }
        val keptImages = mutableListOf<ExtractedImage>()

        for (page in pages) {
            val filteredLines = page.lines.filter { line ->
                val trimmed = line.text.trim()
                if (trimmed.isEmpty()) return@filter false
                if (config.removeHeadersFooters) {
                    val normY = if (line.pageHeight > 0f) line.y / line.pageHeight else 0.5f
                    if ((normY < 0.11f || normY > 0.89f) && PAGE_NUMBER_REGEX.matches(trimmed)) {
                        return@filter false
                    }
                    val normalizedKey = normalizeForRepeatCheck(trimmed)
                    if ((normY < 0.12f || normY > 0.88f) && normalizedKey in repeatedEdgeTexts) {
                        return@filter false
                    }
                }
                true
            }.sortedBy { it.y }

            val pageImages = page.images.sortedBy { it.yTopNorm }

            // Insert outline headings assigned to this page if no matching heading line exists
            val pageOutlineItems = outlineByPage[page.pageNumber].orEmpty()
            val addedOutlineTitles = mutableSetOf<String>()

            // Interleave lines and images strictly by normalized vertical reading position
            data class PositionedItem(val yNorm: Float, val line: TextLine? = null, val image: ExtractedImage? = null)

            val items = mutableListOf<PositionedItem>()
            for (line in filteredLines) {
                val yNorm = if (line.pageHeight > 0f) (line.y / line.pageHeight).coerceIn(0f, 1f) else 0.5f
                items.add(PositionedItem(yNorm = yNorm, line = line))
            }
            for (img in pageImages) {
                items.add(PositionedItem(yNorm = img.yTopNorm.coerceIn(0f, 1f), image = img))
                keptImages.add(img)
            }
            items.sortBy { it.yNorm }

            val pageBlocks = buildBlocksFromStream(
                pageNumber = page.pageNumber,
                items = items.map { it.line to it.image },
                bodyFontSize = bodyFontSize,
                mergeHyphenated = config.mergeHyphenatedWords,
                outlineTitlesForPage = pageOutlineItems,
                addedOutlineTitles = addedOutlineTitles
            )

            // Prepend unmatched outline entries for this page so TOC navigation always lands cleanly
            val missingOutline = pageOutlineItems.filter {
                normalizeForRepeatCheck(it.title) !in addedOutlineTitles
            }
            for (entry in missingOutline) {
                allBlocks.add(
                    DocumentBlock.Heading(
                        pageNumber = page.pageNumber,
                        level = entry.level.coerceIn(1, 3),
                        text = entry.title.trim()
                    )
                )
            }

            allBlocks.addAll(pageBlocks)
        }

        // Cross-page paragraph continuation: if a page ends mid-sentence and the next starts with lowercase
        val mergedBlocks = mergeAcrossPageBoundaries(allBlocks, config.mergeHyphenatedWords)

        // Split into logical chapters and build TOC
        val chapters = splitIntoChapters(
            bookTitle = bookTitle,
            blocks = mergedBlocks,
            pageKinds = pageKinds,
            targetPagesPerFallbackChapter = config.targetPagesPerFallbackChapter
        )

        val toc = chapters.mapIndexed { idx, chapter ->
            TocItem(
                title = chapter.title,
                chapterIndex = idx,
                level = chapter.level,
                pageNumber = chapter.pageStart
            )
        }

        return RebuiltDocument(
            chapters = chapters,
            toc = toc,
            allImages = keptImages
        )
    }

    private fun buildBlocksFromStream(
        pageNumber: Int,
        items: List<Pair<TextLine?, ExtractedImage?>>,
        bodyFontSize: Float,
        mergeHyphenated: Boolean,
        outlineTitlesForPage: List<OutlineEntry>,
        addedOutlineTitles: MutableSet<String>
    ): List<DocumentBlock> {
        val blocks = mutableListOf<DocumentBlock>()
        val paraLines = mutableListOf<TextLine>()
        var lastImage: ExtractedImage? = null

        fun flushParagraph() {
            if (paraLines.isEmpty()) return
            val merged = joinLinesIntoParagraph(paraLines, mergeHyphenated)
            if (merged.isNotBlank()) {
                // Attach short figure caption right below an image
                val prev = blocks.lastOrNull()
                if (prev is DocumentBlock.Image &&
                    lastImage != null &&
                    merged.length <= 220 &&
                    FIGURE_CAPTION_REGEX.matches(merged)
                ) {
                    val updated = prev.image.copy(caption = merged)
                    blocks[blocks.lastIndex] = prev.copy(image = updated)
                    lastImage = null
                } else {
                    blocks.add(DocumentBlock.Paragraph(pageNumber = pageNumber, text = merged))
                    lastImage = null
                }
            }
            paraLines.clear()
        }

        val outlineLookup = outlineTitlesForPage.associateBy { normalizeForRepeatCheck(it.title) }

        for ((line, image) in items) {
            if (image != null) {
                flushParagraph()
                blocks.add(DocumentBlock.Image(pageNumber = pageNumber, image = image))
                lastImage = image
                continue
            }
            if (line == null) continue

            val text = line.text.trim()
            if (text.isEmpty()) {
                flushParagraph()
                continue
            }

            val normText = normalizeForRepeatCheck(text)
            val outlineMatch = outlineLookup[normText]
            val headingLevel = outlineMatch?.level?.coerceIn(1, 3)
                ?: detectHeadingLevel(line, text, bodyFontSize)

            if (headingLevel != null) {
                flushParagraph()
                if (outlineMatch != null) addedOutlineTitles.add(normText)
                blocks.add(DocumentBlock.Heading(pageNumber = pageNumber, level = headingLevel, text = text))
                lastImage = null
                continue
            }

            if (paraLines.isNotEmpty() && shouldStartNewParagraph(paraLines.last(), line, bodyFontSize)) {
                flushParagraph()
            }
            paraLines.add(line)
        }

        flushParagraph()
        return blocks
    }

    private fun shouldStartNewParagraph(prev: TextLine, curr: TextLine, bodyFontSize: Float): Boolean {
        val prevText = prev.text.trim()
        val currText = curr.text.trim()
        if (prevText.isEmpty() || currText.isEmpty()) return true

        val verticalGap = curr.y - prev.y
        val lineHeight = maxOf(prev.fontSize, curr.fontSize, bodyFontSize).coerceAtLeast(8f)

        // Clear vertical paragraph gap
        if (verticalGap > lineHeight * 1.55f) return true

        // Bullet or numbered list item starts new paragraph
        if (currText.startsWith("•") || currText.startsWith("– ") || currText.startsWith("— ") ||
            currText.startsWith("- ") || Regex("^\\d+[.)]\\s+").containsMatchIn(currText)
        ) {
            return true
        }

        // First-line indent detection (digital text layer only where x coordinates are reliable)
        if (!curr.isFromOcr && !prev.isFromOcr) {
            val indentDelta = curr.x - prev.x
            val prevEndsSentence = prevText.last() in SENTENCE_END_CHARS
            if (indentDelta > lineHeight * 0.9f && prevEndsSentence) return true

            // Short previous line that ended a sentence (classic book paragraph end)
            val pageUsableWidth = (prev.pageWidth * 0.72f).coerceAtLeast(200f)
            val prevLineWidth = prev.endX - prev.x
            if (prevEndsSentence && prevLineWidth in 1f..(pageUsableWidth * 0.78f)) return true
        } else {
            // OCR lines rely mostly on sentence ending + vertical spacing
            if (prevText.last() in SENTENCE_END_CHARS && verticalGap > lineHeight * 1.28f) return true
        }

        return false
    }

    internal fun joinLinesIntoParagraph(lines: List<TextLine>, mergeHyphenated: Boolean): String {
        val sb = StringBuilder()
        for (i in lines.indices) {
            val raw = lines[i].text.trim().replace(Regex("\\s+"), " ")
            if (raw.isEmpty()) continue

            if (sb.isEmpty()) {
                sb.append(raw)
                continue
            }

            val current = sb.toString()
            val hyphenMatch = if (mergeHyphenated) HYPHEN_BREAK_REGEX.find(current) else null
            val startsWithLetter = raw.firstOrNull()?.isLetter() == true

            if (hyphenMatch != null && startsWithLetter) {
                // Keep real hyphenated compound words only if next word is uppercase after known prefix?
                // In standard Russian/Ukrainian/English prose, line-end hyphen + lowercase letter merges cleanly.
                val nextIsLower = raw.first().isLowerCase()
                if (nextIsLower) {
                    sb.deleteCharAt(sb.length - 1)
                    sb.append(raw)
                    continue
                }
            }

            sb.append(' ').append(raw)
        }
        return sb.toString().trim()
    }

    private fun mergeAcrossPageBoundaries(
        blocks: List<DocumentBlock>,
        mergeHyphenated: Boolean
    ): List<DocumentBlock> {
        if (blocks.size < 2) return blocks
        val result = mutableListOf<DocumentBlock>()

        for (block in blocks) {
            val prev = result.lastOrNull()
            if (prev is DocumentBlock.Paragraph &&
                block is DocumentBlock.Paragraph &&
                block.pageNumber == prev.pageNumber + 1
            ) {
                val prevText = prev.text.trimEnd()
                val nextText = block.text.trimStart()
                val prevEnded = prevText.isNotEmpty() && prevText.last() in SENTENCE_END_CHARS
                val hyphenated = mergeHyphenated && HYPHEN_BREAK_REGEX.containsMatchIn(prevText)
                val continuesLower = nextText.isNotEmpty() && nextText.first().isLowerCase()

                if (hyphenated && continuesLower) {
                    val joined = prevText.dropLast(1) + nextText
                    result[result.lastIndex] = prev.copy(text = joined)
                    continue
                } else if (!prevEnded && continuesLower) {
                    result[result.lastIndex] = prev.copy(text = "$prevText $nextText")
                    continue
                }
            }
            result.add(block)
        }
        return result
    }

    internal fun detectHeadingLevel(line: TextLine, text: String, bodyFontSize: Float): Int? {
        if (text.length > 120 || text.length < 2) return null
        if (text.endsWith(",") || text.endsWith(";")) return null
        if (FIGURE_CAPTION_REGEX.matches(text)) return null

        val wordCount = text.split(Regex("\\s+")).size
        if (wordCount > 16) return null

        if (CHAPTER_HEADING_REGEX.matches(text)) return 1
        if (SPECIAL_HEADING_REGEX.matches(text)) return 1

        if (!line.isFromOcr && bodyFontSize > 0f) {
            val ratio = line.fontSize / bodyFontSize
            if (ratio >= 1.45f && wordCount <= 14) return 1
            if (ratio >= 1.22f && wordCount <= 12) return 2
            if (line.isBold && ratio >= 1.05f && wordCount <= 10 && !text.endsWith(".")) return 3
        } else {
            // For OCR lines (no reliable vector font size), detect ALL CAPS short headings
            val letters = text.filter { it.isLetter() }
            if (letters.length in 4..60 && letters.all { it.isUpperCase() } && wordCount <= 8) {
                return 2
            }
        }
        return null
    }

    private fun splitIntoChapters(
        bookTitle: String,
        blocks: List<DocumentBlock>,
        pageKinds: Map<Int, PageKind>,
        targetPagesPerFallbackChapter: Int
    ): List<ChapterContent> {
        if (blocks.isEmpty()) {
            return listOf(
                ChapterContent(
                    orderIndex = 0,
                    title = bookTitle.ifBlank { "Документ" },
                    level = 1,
                    href = "text/chapter_0001.xhtml",
                    htmlBody = "<p>Не удалось извлечь текст из документа.</p>",
                    plainText = "Не удалось извлечь текст из документа.",
                    pageStart = 1,
                    pageEnd = 1,
                    sourceKind = "EMPTY"
                )
            )
        }

        val hasMajorHeadings = blocks.any { it is DocumentBlock.Heading && it.level <= 2 }
        val rawChunks = mutableListOf<Triple<String, Int, List<DocumentBlock>>>()

        if (hasMajorHeadings) {
            var currentTitle = bookTitle.ifBlank { "Начало" }
            var currentLevel = 1
            var currentBlocks = mutableListOf<DocumentBlock>()

            for (block in blocks) {
                if (block is DocumentBlock.Heading && block.level <= 2 && currentBlocks.isNotEmpty()) {
                    // Only split if accumulated chunk has meaningful content (avoid tiny empty cover chapters)
                    val hasBody = currentBlocks.any { it is DocumentBlock.Paragraph || it is DocumentBlock.Image }
                    if (hasBody) {
                        rawChunks.add(Triple(currentTitle, currentLevel, currentBlocks))
                        currentBlocks = mutableListOf()
                        currentTitle = block.text
                        currentLevel = block.level
                    } else if (currentBlocks.all { it is DocumentBlock.Heading }) {
                        // Keep front headings in the same intro section
                        rawChunks.add(Triple(currentTitle, currentLevel, currentBlocks))
                        currentBlocks = mutableListOf()
                        currentTitle = block.text
                        currentLevel = block.level
                    }
                } else if (block is DocumentBlock.Heading && block.level <= 2 && currentBlocks.isEmpty()) {
                    currentTitle = block.text
                    currentLevel = block.level
                }
                currentBlocks.add(block)
            }
            if (currentBlocks.isNotEmpty()) {
                rawChunks.add(Triple(currentTitle, currentLevel, currentBlocks))
            }
        } else {
            // No headings in PDF: split into balanced readable sections by page ranges
            val byPage = blocks.groupBy { it.pageNumber }.toSortedMap()
            val pageNumbers = byPage.keys.toList()
            val pageGroups = pageNumbers.chunked(targetPagesPerFallbackChapter.coerceAtLeast(1))
            for ((idx, group) in pageGroups.withIndex()) {
                val start = group.first()
                val end = group.last()
                val title = if (pageGroups.size == 1) {
                    bookTitle.ifBlank { "Документ" }
                } else {
                    "Раздел ${idx + 1} (стр. $start–$end)"
                }
                val chunkBlocks = group.flatMap { byPage[it].orEmpty() }
                rawChunks.add(Triple(title, 1, chunkBlocks))
            }
        }

        return rawChunks.mapIndexed { idx, (title, level, chunkBlocks) ->
            val pageStart = chunkBlocks.minOfOrNull { it.pageNumber } ?: 1
            val pageEnd = chunkBlocks.maxOfOrNull { it.pageNumber } ?: pageStart
            val kindsInRange = (pageStart..pageEnd).mapNotNull { pageKinds[it] }.toSet()
            val sourceKind = when {
                PageKind.SCANNED in kindsInRange && PageKind.TEXT_LAYER in kindsInRange -> "MIXED"
                PageKind.SCANNED in kindsInRange && PageKind.TEXT_LAYER !in kindsInRange && PageKind.MIXED !in kindsInRange -> "OCR"
                PageKind.MIXED in kindsInRange -> "MIXED"
                else -> "TEXT_LAYER"
            }

            val html = buildChapterHtml(chunkBlocks)
            val plain = buildChapterPlainText(chunkBlocks)

            ChapterContent(
                orderIndex = idx,
                title = title.trim().ifBlank { "Глава ${idx + 1}" },
                level = level.coerceIn(1, 3),
                href = String.format("text/chapter_%04d.xhtml", idx + 1),
                htmlBody = html,
                plainText = plain,
                pageStart = pageStart,
                pageEnd = pageEnd,
                sourceKind = sourceKind
            )
        }
    }

    private fun buildChapterHtml(blocks: List<DocumentBlock>): String {
        val sb = StringBuilder()
        for (block in blocks) {
            when (block) {
                is DocumentBlock.Heading -> {
                    val tag = "h${block.level.coerceIn(1, 3)}"
                    sb.append("<$tag>${escapeHtml(block.text)}</$tag>\n")
                }
                is DocumentBlock.Paragraph -> {
                    sb.append("<p>${escapeHtml(block.text)}</p>\n")
                }
                is DocumentBlock.Image -> {
                    val img = block.image
                    val alt = escapeHtml(img.caption ?: "Иллюстрация (стр. ${img.pageNumber})")
                    sb.append("<figure class=\"epub-figure\">")
                    sb.append("<img src=\"../images/${escapeHtml(img.fileName)}\" alt=\"$alt\" data-img-id=\"${escapeHtml(img.id)}\" />")
                    if (!img.caption.isNullOrBlank()) {
                        sb.append("<figcaption>${escapeHtml(img.caption)}</figcaption>")
                    }
                    sb.append("</figure>\n")
                }
            }
        }
        return sb.toString()
    }

    private fun buildChapterPlainText(blocks: List<DocumentBlock>): String {
        val parts = mutableListOf<String>()
        for (block in blocks) {
            when (block) {
                is DocumentBlock.Heading -> parts.add(block.text)
                is DocumentBlock.Paragraph -> parts.add(block.text)
                is DocumentBlock.Image -> {
                    if (!block.image.caption.isNullOrBlank()) {
                        parts.add("[Иллюстрация: ${block.image.caption}]")
                    }
                }
            }
        }
        return parts.joinToString("\n\n")
    }

    private fun computeMedianFontSize(lines: List<TextLine>): Float {
        val sizes = lines
            .filter { !it.isFromOcr && it.fontSize in 6f..40f && it.text.trim().length >= 12 }
            .map { it.fontSize }
            .sorted()
        if (sizes.isEmpty()) return 12f
        return sizes[sizes.size / 2]
    }

    private fun detectRepeatedHeadersAndFooters(pages: List<PageExtraction>): Set<String> {
        val counts = mutableMapOf<String, Int>()
        val minOccurrences = maxOf(3, (pages.size * 0.35f).toInt())

        for (page in pages) {
            val edgeKeys = page.lines.filter {
                val normY = if (it.pageHeight > 0f) it.y / it.pageHeight else 0.5f
                normY < 0.12f || normY > 0.88f
            }.map { normalizeForRepeatCheck(it.text) }
                .filter { it.length in 2..90 }
                .toSet()

            for (key in edgeKeys) {
                counts[key] = (counts[key] ?: 0) + 1
            }
        }
        return counts.filterValues { it >= minOccurrences }.keys
    }

    internal fun normalizeForRepeatCheck(text: String): String =
        text.lowercase()
            .replace(Regex("\\d+"), "#")
            .replace(Regex("[^\\p{L}#]+"), " ")
            .trim()

    fun escapeHtml(text: String): String = buildString(text.length + 16) {
        for (ch in text) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&#39;")
                else -> append(ch)
            }
        }
    }
}
