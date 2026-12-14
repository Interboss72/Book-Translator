package dev.mirutime.app.features.translation.data

import dev.mirutime.data.library.BookTranslationMemoryEntity
import dev.mirutime.translator.PromptSpec
import dev.mirutime.translator.ProviderId
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/**
 * Serializes memory analysis and persistence for one book/language pair across
 * foreground reader and background download translation paths.
 *
 * The lock is process-local. The chapter ledger introduced by the next schema
 * step will provide durable per-chapter idempotency across process restarts.
 */
internal object BookTranslationMemoryUpdateLock {
    private val locks = ConcurrentHashMap<String, Mutex>()

    suspend fun <T> withLock(
        bookId: Long,
        sourceLanguage: String,
        targetLanguage: String,
        action: suspend () -> T,
    ): T {
        val key = "$bookId|$sourceLanguage|$targetLanguage"
        return locks.computeIfAbsent(key) { Mutex() }.withLock { action() }
    }
}

/** Rebuilds the analyzer's existing-memory context from the latest DB row. */
internal fun memoryAnalysisRequest(
    request: dev.mirutime.app.features.translation.domain.TranslationRequest,
    memory: BookTranslationMemoryEntity?,
): dev.mirutime.app.features.translation.domain.TranslationRequest {
    val contextPrompt = ChapterTranslationPlanner.promptWithMemory(
        prompt = PromptSpec(text = "", version = "book-memory-analysis-context-v1"),
        memory = memory,
        provider = request.provider,
    )
    return request.copy(
        prompt = PromptSpec(
            text = "",
            version = "book-memory-analysis-context-v1",
            context = contextPrompt?.context,
        ),
    )
}
