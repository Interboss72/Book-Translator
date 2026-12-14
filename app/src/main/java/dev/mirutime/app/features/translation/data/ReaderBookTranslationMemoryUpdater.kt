package dev.mirutime.app.features.translation.data

import dev.mirutime.app.features.translation.domain.ChapterTranslationResult
import dev.mirutime.app.features.translation.domain.TranslationEngine
import dev.mirutime.app.features.translation.domain.TranslationRequest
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
        BookTranslationMemoryUpdateLock.withLock(book.bookId, source, target) {
            val existing = library.bookTranslationMemory(book.bookId, source, target)
            val analysisRequest = memoryAnalysisRequest(request, existing)
            val patch = try {
                engine.analyzeBookMemory(analysisRequest, translated)
                    ?.let(BookTranslationMemoryMerge::parse)
            } catch (error: kotlinx.coroutines.CancellationException) {
                throw error
            } catch (_: Exception) {
                null
            } ?: return@withLock

            library.saveBookTranslationMemory(
                BookTranslationMemoryMerge.merge(
                    existing = existing,
                    patch = patch,
                    bookId = book.bookId,
                    sourceLanguage = source,
                    targetLanguage = target,
                    chapterIndex = chapter.idx,
                    now = now(),
                ),
            )
        }
    }
    private companion object {
        val ContextAwareProviders=setOf(ProviderId.GEMINI,ProviderId.OPENAI,ProviderId.OPENAI_COMPATIBLE,ProviderId.ANTHROPIC)
    }
}
