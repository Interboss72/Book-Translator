package dev.mirutime.app.features.translation.data

import dev.mirutime.data.library.BookTranslationMemoryEntity
import dev.mirutime.data.library.ChapterTranslationMemoryEntity
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

object BookTranslationMemoryMerge {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    const val MAX_SUMMARY_CHARS = 5_000
    const val MAX_GLOSSARY_CHARS = 8_000
    const val MAX_STYLE_CHARS = 2_500
    const val LEGACY_CHAPTER_KEY = "__legacy__"

    data class Patch(val summary: String? = null, val glossary: Map<String, String> = emptyMap(), val styleNotes: String? = null)

    fun parse(raw: String): Patch? {
        val cleaned = raw.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        val root = runCatching { json.parseToJsonElement(cleaned) as? JsonObject }.getOrNull() ?: return null
        val summary = root["summary"]?.toStringValue()?.trim()?.takeIf(String::isNotEmpty)
        val style = (root["styleNotes"] ?: root["style_notes"])?.toStringValue()?.trim()?.takeIf(String::isNotEmpty)
        val glossary = (root["glossary"] as? JsonObject)?.mapNotNull { (source, value) ->
            val target = value.toStringValue()?.trim()
            if (source.isBlank() || target.isNullOrBlank()) null else source.trim() to target
        }?.toMap().orEmpty()
        if (summary == null && style == null && glossary.isEmpty()) return null
        return Patch(summary, glossary, style)
    }

    fun glossaryJson(glossary: Map<String, String>): String =
        buildJsonObject { glossary.forEach { (source, target) -> put(source, target) } }.toString()

    fun translationHash(translations: Map<Int, String>): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        translations.toSortedMap().forEach { (index, text) ->
            digest.update(index.toString().encodeToByteArray()); digest.update(0)
            digest.update(text.encodeToByteArray()); digest.update(0)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun aggregate(existing: BookTranslationMemoryEntity?, records: List<ChapterTranslationMemoryEntity>, bookId: Long, sourceLanguage: String, targetLanguage: String, totalChapters: Int, now: Long): BookTranslationMemoryEntity {
        val legacy = records.firstOrNull { it.chapterKey == LEGACY_CHAPTER_KEY }
        val chapters = records.filter { it.chapterId != null && it.chapterKey != LEGACY_CHAPTER_KEY }
            .sortedWith(compareBy<ChapterTranslationMemoryEntity> { it.chapterIndex }.thenBy { it.chapterId })
        val complete = totalChapters > 0 && chapters.map { it.chapterId }.distinct().size >= totalChapters
        val summaries = buildList {
            if (!complete) legacy?.summary?.trim()?.takeIf(String::isNotEmpty)?.let(::add)
            chapters.forEach { row -> row.summary.trim().takeIf(String::isNotEmpty)?.let { add("Chapter " + row.chapterIndex + ": " + it) } }
        }
        val glossary = LinkedHashMap<String, String>()
        if (!complete) glossary.putAll(parseGlossary(legacy?.glossaryJson))
        chapters.forEach { glossary.putAll(parseGlossary(it.glossaryJson)) }
        val glossaryText = glossaryJson(glossary).let { if (it.length <= MAX_GLOSSARY_CHARS) it else "{}" }
        val styles = LinkedHashSet<String>()
        if (!complete) legacy?.styleNotes?.split("\n")?.map(String::trim)?.filter(String::isNotEmpty)?.let(styles::addAll)
        chapters.forEach { it.styleNotes.split("\n").map(String::trim).filter(String::isNotEmpty).forEach(styles::add) }
        return BookTranslationMemoryEntity(
            bookId = bookId, sourceLanguage = sourceLanguage, targetLanguage = targetLanguage,
            summary = summaries.joinToString("\n").takeLast(MAX_SUMMARY_CHARS),
            glossaryJson = glossaryText, styleNotes = styles.joinToString("\n").takeLast(MAX_STYLE_CHARS),
            lastProcessedChapterIndex = chapters.maxOfOrNull { it.chapterIndex } ?: if (!complete) existing?.lastProcessedChapterIndex else null,
            revision = (existing?.revision ?: 0) + 1, updatedAt = now,
        )
    }

    /** Compatibility helper for older callers/tests; v2 writers use aggregate(). */
    fun merge(existing: BookTranslationMemoryEntity?, patch: Patch, bookId: Long, sourceLanguage: String, targetLanguage: String, chapterIndex: Int, now: Long): BookTranslationMemoryEntity {
        val base = existing ?: BookTranslationMemoryEntity(bookId, sourceLanguage, targetLanguage, updatedAt = now)
        val old = parseGlossary(base.glossaryJson)
        val merged = LinkedHashMap(old).apply { putAll(patch.glossary) }
        val encoded = glossaryJson(merged).let { if (it.length <= MAX_GLOSSARY_CHARS) it else base.glossaryJson }
        return base.copy(
            summary = patch.summary?.take(MAX_SUMMARY_CHARS) ?: base.summary,
            glossaryJson = encoded,
            styleNotes = patch.styleNotes?.take(MAX_STYLE_CHARS) ?: base.styleNotes,
            lastProcessedChapterIndex = maxOf(base.lastProcessedChapterIndex ?: Int.MIN_VALUE, chapterIndex),
            revision = base.revision + 1, updatedAt = now,
        )
    }

    private fun parseGlossary(raw: String?): Map<String, String> {
        if (raw.isNullOrBlank()) return emptyMap()
        val root = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return emptyMap()
        return root.mapNotNull { (key, value) ->
            val text = value.toStringValue()?.trim()
            if (key.isBlank() || text.isNullOrBlank()) null else key to text
        }.toMap()
    }

    private fun kotlinx.serialization.json.JsonElement.toStringValue(): String? =
        when (this) { is kotlinx.serialization.json.JsonPrimitive -> content; else -> null }
}
