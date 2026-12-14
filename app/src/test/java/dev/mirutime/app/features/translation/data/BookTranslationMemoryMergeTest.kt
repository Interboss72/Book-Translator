package dev.mirutime.app.features.translation.data

import dev.mirutime.data.library.BookTranslationMemoryEntity
import dev.mirutime.data.library.ChapterTranslationMemoryEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class BookTranslationMemoryMergeTest {
    @Test
    fun parseAcceptsValidMemoryPatchAndRejectsInvalidPayload() {
        val patch = BookTranslationMemoryMerge.parse(
            """{"summary":"Mira found the key.","glossary":{"Mira":"Мира"},"styleNotes":"Keep dialogue concise."}""",
        )
        assertNotNull(patch)
        assertEquals("Mira found the key.", patch?.summary)
        assertEquals("Мира", patch?.glossary?.get("Mira"))
        assertEquals("Keep dialogue concise.", patch?.styleNotes)
        assertNull(BookTranslationMemoryMerge.parse("not json"))
        assertNull(BookTranslationMemoryMerge.parse("""{"summary":"","glossary":{}}"""))
    }

    @Test
    fun mergeAddsGlossaryEntriesWithoutDeletingExistingOnes() {
        val existing = BookTranslationMemoryEntity(
            bookId = 7, sourceLanguage = "en", targetLanguage = "ru",
            summary = "Earlier events.",
            glossaryJson = """{"Mira":"Мира","North Gate":"Северные ворота"}""",
            styleNotes = "Past tense narration.",
            lastProcessedChapterIndex = 2, revision = 4, updatedAt = 100,
        )
        val patch = BookTranslationMemoryMerge.Patch(
            summary = "Mira found the key.",
            glossary = mapOf("Mira" to "Мира", "Warden" to "Смотритель"),
            styleNotes = "Keep dialogue concise.",
        )
        val merged = BookTranslationMemoryMerge.merge(
            existing, patch, 7, "en", "ru", 3, 200,
        )
        val glossary = BookTranslationMemoryMerge.parse(
            """{"glossary":${merged.glossaryJson}}""",
        )?.glossary.orEmpty()

        assertEquals("Мира", glossary["Mira"])
        assertEquals("Северные ворота", glossary["North Gate"])
        assertEquals("Смотритель", glossary["Warden"])
        assertEquals("Mira found the key.", merged.summary)
        assertEquals("Keep dialogue concise.", merged.styleNotes)
        assertEquals(3, merged.lastProcessedChapterIndex)
        assertEquals(5, merged.revision)
        assertEquals(200L, merged.updatedAt)
    }

    @Test
    fun aggregateOrdersChaptersAndReplacesAnEditedChapterPatch() {
        fun row(id: Long, index: Int, summary: String, glossary: String) =
            ChapterTranslationMemoryEntity(
                bookId = 7, chapterKey = id.toString(), chapterId = id, chapterIndex = index,
                sourceLanguage = "en", targetLanguage = "ru", sourceHash = "source-" + id,
                translationHash = "translation-" + id, summary = summary,
                glossaryJson = glossary, styleNotes = "", updatedAt = id,
            )
        val legacy = ChapterTranslationMemoryEntity(
            bookId = 7, chapterKey = BookTranslationMemoryMerge.LEGACY_CHAPTER_KEY,
            chapterId = null, chapterIndex = -1, sourceLanguage = "en", targetLanguage = "ru",
            sourceHash = "legacy", translationHash = "legacy", summary = "Old aggregate",
            glossaryJson = """{"Obsolete":"Старое"}""", styleNotes = "Legacy style", updatedAt = 1,
        )
        val records = listOf(
            legacy,
            row(20, 20, "Events in chapter twenty.", """{"Warden":"Смотритель"}"""),
            row(3, 3, "Revised events in chapter three.", """{"Mira":"Мира","New term":"Новый термин"}"""),
            row(21, 21, "Events in chapter twenty-one.", """{"Mira":"Мира"}"""),
        )
        val aggregate = BookTranslationMemoryMerge.aggregate(
            existing = BookTranslationMemoryEntity(7, "en", "ru", summary = "stale", updatedAt = 1),
            records = records, bookId = 7, sourceLanguage = "en", targetLanguage = "ru",
            totalChapters = 3, now = 100,
        )
        assertEquals(
            "Chapter 3: Revised events in chapter three.\n" +
                "Chapter 20: Events in chapter twenty.\n" +
                "Chapter 21: Events in chapter twenty-one.",
            aggregate.summary,
        )
        val glossaryJson = """{"glossary":""" + aggregate.glossaryJson + "}"
        val glossary = BookTranslationMemoryMerge.parse(glossaryJson)?.glossary.orEmpty()
        assertEquals("Мира", glossary["Mira"])
        assertEquals("Новый термин", glossary["New term"])
        assertEquals("Смотритель", glossary["Warden"])
        assertNull(glossary["Obsolete"])
        assertEquals(
            BookTranslationMemoryMerge.translationHash(mapOf(2 to "b", 1 to "a")),
            BookTranslationMemoryMerge.translationHash(mapOf(1 to "a", 2 to "b")),
        )
    }

    @Test
    fun blankPatchFieldsNeverEraseExistingMemory() {
        val existing = BookTranslationMemoryEntity(
            bookId = 1, sourceLanguage = "en", targetLanguage = "ru",
            summary = "Keep this summary.", glossaryJson = """{"Mira":"Мира"}""",
            styleNotes = "Keep this style.", updatedAt = 1,
        )
        val merged = BookTranslationMemoryMerge.merge(
            existing, BookTranslationMemoryMerge.Patch(), 1, "en", "ru", 4, 2,
        )
        assertEquals(existing.summary, merged.summary)
        assertEquals(existing.glossaryJson, merged.glossaryJson)
        assertEquals(existing.styleNotes, merged.styleNotes)
        assertEquals(4, merged.lastProcessedChapterIndex)
    }
}
