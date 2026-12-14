package dev.mirutime.app.features.translation.data

import dev.mirutime.app.features.translation.domain.ChapterTranslationResult
import dev.mirutime.app.features.translation.domain.TranslationEngine
import dev.mirutime.app.features.translation.domain.TranslationRequest
import dev.mirutime.data.library.BookTranslationMemoryEntity
import dev.mirutime.data.library.LibraryRepository
import dev.mirutime.translator.ProviderId

/** Persists continuity notes using the stable library book id, never request.bookId. */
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
        val existing = library.bookTranslationMemory(book.bookId, source, target)
        if (existing?.lastProcessedChapterIndex?.let { it >= chapter.idx } == true) return
        val patch = engine.analyzeBookMemory(request, translated)?.let(BookTranslationMemoryMerge::parse)
        val timestamp = now()
        if (patch == null) {
            val base = existing ?: BookTranslationMemoryEntity(bookId=book.bookId, sourceLanguage=source, targetLanguage=target, updatedAt=timestamp)
            library.saveBookTranslationMemory(base.copy(
                lastProcessedChapterIndex=maxOf(base.lastProcessedChapterIndex ?: Int.MIN_VALUE, chapter.idx),
                updatedAt=timestamp,
            ))
            return
        }
        library.saveBookTranslationMemory(BookTranslationMemoryMerge.merge(
            existing=existing, patch=patch, bookId=book.bookId, sourceLanguage=source,
            targetLanguage=target, chapterIndex=chapter.idx, now=timestamp,
        ))
    }
    private companion object {
        val ContextAwareProviders=setOf(ProviderId.GEMINI,ProviderId.OPENAI,ProviderId.OPENAI_COMPATIBLE,ProviderId.ANTHROPIC)
    }
}
