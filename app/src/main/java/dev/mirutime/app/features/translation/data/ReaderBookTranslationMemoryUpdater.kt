package dev.mirutime.app.features.translation.data

import dev.mirutime.app.features.translation.domain.ChapterTranslationResult
import dev.mirutime.app.features.translation.domain.TranslationEngine
import dev.mirutime.app.features.translation.domain.TranslationRequest
import dev.mirutime.data.library.ChapterTranslationMemoryEntity
import dev.mirutime.data.library.LibraryRepository
import dev.mirutime.translator.ProviderId

internal class ReaderBookTranslationMemoryUpdater(
    private val library: LibraryRepository,
    private val engine: TranslationEngine,
    private val now: () -> Long = System::currentTimeMillis,
) {
    suspend fun update(request: TranslationRequest, translated: ChapterTranslationResult) {
        if (request.provider !in ContextAwareProviders) return
        val book = library.book(request.bookUrl) ?: return
        val chapter = library.chapterByUrl(book.bookId, request.chapterUrl) ?: return
        val source = request.source?.value ?: "auto"
        val target = request.target.value
        BookTranslationMemoryUpdateLock.withLock(book.bookId, source, target) {
            val existing = library.bookTranslationMemory(book.bookId, source, target)
            val previous = library.chapterTranslationMemory(book.bookId, chapter.chapterId, source, target)
            val hash = BookTranslationMemoryMerge.translationHash(translated.translations)
            if (previous?.sourceHash == request.revision.sourceHash && previous.translationHash == hash && previous.chapterIndex == chapter.idx) return@withLock
            val patch = try {
                engine.analyzeBookMemory(memoryAnalysisRequest(request, existing), translated)?.let(BookTranslationMemoryMerge::parse)
            } catch (error: kotlinx.coroutines.CancellationException) {
                throw error
            } catch (_: Exception) {
                null
            } ?: return@withLock
            val timestamp = now()
            val row = ChapterTranslationMemoryEntity(
                bookId = book.bookId, chapterKey = chapter.chapterId.toString(), chapterId = chapter.chapterId,
                chapterIndex = chapter.idx, sourceLanguage = source, targetLanguage = target,
                sourceHash = request.revision.sourceHash, translationHash = hash,
                summary = patch.summary.orEmpty().take(BookTranslationMemoryMerge.MAX_SUMMARY_CHARS),
                glossaryJson = BookTranslationMemoryMerge.glossaryJson(patch.glossary),
                styleNotes = patch.styleNotes.orEmpty().take(BookTranslationMemoryMerge.MAX_STYLE_CHARS),
                updatedAt = timestamp,
            )
            val records = library.chapterTranslationMemories(book.bookId, source, target)
                .filterNot { it.chapterId == chapter.chapterId } + row
            val activeChapterCount = library.activeChapterCount(book.bookId)
            val complete = activeChapterCount > 0 &&
                records.mapNotNull { it.chapterId }.distinct().size >= activeChapterCount
            val aggregate = BookTranslationMemoryMerge.aggregate(
                existing, records, book.bookId, source, target,
                activeChapterCount, timestamp,
            )
            library.saveChapterAndBookTranslationMemory(row, aggregate, retireLegacy = complete)
        }
    }

    private companion object {
        val ContextAwareProviders = setOf(ProviderId.GEMINI, ProviderId.OPENAI, ProviderId.OPENAI_COMPATIBLE, ProviderId.ANTHROPIC)
    }
}
