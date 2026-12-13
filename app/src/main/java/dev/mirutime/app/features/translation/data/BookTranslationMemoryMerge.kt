package dev.mirutime.app.features.translation.data

import dev.mirutime.data.library.BookTranslationMemoryEntity
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Validates and merges an LLM-produced memory patch.
 *
 * Existing notes are authoritative: blank fields never erase them, and
 * glossary entries are merged by source term rather than replaced wholesale.
 */
object BookTranslationMemoryMerge {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    const val MAX_SUMMARY_CHARS = 5_000
    const val MAX_GLOSSARY_CHARS = 8_000
    const val MAX_STYLE_CHARS = 2_500

    data class Patch(
        val summary: String? = null,
        val glossary: Map<String, String> = emptyMap(),
        val styleNotes: String? = null,
    )

    fun parse(raw: String): Patch? {
        val cleaned = raw.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        val root = runCatching { json.parseToJsonElement(cleaned) as? JsonObject }
            .getOrNull() ?: return null

        val summary = root["summary"]?.toStringValue()?.trim()?.takeIf(String::isNotEmpty)
        val style = (root["styleNotes"] ?: root["style_notes"])
            ?.toStringValue()?.trim()?.takeIf(String::isNotEmpty)

        val glossaryElement = root["glossary"]
        val glossaryObject = glossaryElement as? JsonObject
        val glossary = glossaryObject?.mapNotNull { (source, targetElement) ->
            val target = targetElement.toStringValue()?.trim()
            if (source.isBlank() || target.isNullOrBlank()) null else source.trim() to target
        }?.toMap().orEmpty()

        if (summary == null && style == null && glossary.isEmpty()) return null
        return Patch(summary, glossary, style)
    }

    fun merge(
        existing: BookTranslationMemoryEntity?,
        patch: Patch,
        bookId: Long,
        sourceLanguage: String,
        targetLanguage: String,
        chapterIndex: Int,
        now: Long,
    ): BookTranslationMemoryEntity {
        val base = existing ?: BookTranslationMemoryEntity(
            bookId = bookId,
            sourceLanguage = sourceLanguage,
            targetLanguage = targetLanguage,
            updatedAt = now,
        )

        val oldGlossary = runCatching {
            json.parseToJsonElement(base.glossaryJson) as? JsonObject
        }.getOrNull().orEmpty()
        val mergedGlossary = buildJsonObject {
            oldGlossary.forEach { (key, value) -> put(key, value) }
            patch.glossary.forEach { (key, value) -> put(key, value) }
        }
        val glossaryText = mergedGlossary.toString().let {
            if (it.length <= MAX_GLOSSARY_CHARS) it else base.glossaryJson
        }

        return base.copy(
            summary = patch.summary?.take(MAX_SUMMARY_CHARS) ?: base.summary,
            glossaryJson = glossaryText,
            styleNotes = patch.styleNotes?.take(MAX_STYLE_CHARS) ?: base.styleNotes,
            lastProcessedChapterIndex = maxOf(
                base.lastProcessedChapterIndex ?: Int.MIN_VALUE,
                chapterIndex,
            ),
            revision = base.revision + 1,
            updatedAt = now,
        )
    }

    private fun kotlinx.serialization.json.JsonElement.toStringValue(): String? =
        when (this) {
            is kotlinx.serialization.json.JsonPrimitive ->
                if (isString) content else content
            else -> null
        }
}
