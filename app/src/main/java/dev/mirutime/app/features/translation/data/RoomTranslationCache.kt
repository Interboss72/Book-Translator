package dev.mirutime.app.features.translation.data

import dev.mirutime.core.log.MiruLog
import dev.mirutime.app.features.book.data.chapterSourceLogLine
import dev.mirutime.app.features.finder.data.localFileChapterIndex
import dev.mirutime.core.reader.ChapterSource
import dev.mirutime.app.features.translation.domain.ChapterTranslationResult
import dev.mirutime.app.features.translation.domain.TranslationRequest
import dev.mirutime.data.library.ChapterTranslationEntity
import dev.mirutime.data.library.LibraryRepository
import dev.mirutime.data.library.TranslationBlockEntity
import java.security.MessageDigest

/** L2 cache for chapter translations; L1 stays in TranslationController. */
interface ChapterTranslationCache {
    suspend fun load(request: TranslationRequest): Map<Int, String>?
    suspend fun loadLatest(request: TranslationRequest): Map<Int, String>?

    /**
     * Same prompt/pipeline identity, ignoring only the source revision.
     * Implementations must filter by prompt hash: a row made with another
     * prompt is a different translation and must never be served as this one.
     */
    suspend fun loadSameConfig(request: TranslationRequest): Map<Int, String>?

    suspend fun save(request: TranslationRequest, result: ChapterTranslationResult)
    suspend fun markFailed(request: TranslationRequest)
}

class RoomTranslationCache(
    private val library: LibraryRepository,
    private val now: () -> Long = System::currentTimeMillis,
) : ChapterTranslationCache {
    override suspend fun load(request: TranslationRequest): Map<Int, String>? {
        val started = System.nanoTime()
        val chapterId = resolveChapterId(request) ?: return null
        val row = library.chapterTranslation(
            chapterId = chapterId,
            source = request.source?.value.orEmpty(),
            target = request.target.value,
            provider = request.provider.name,
            promptHash = promptHash(request),
            sourceHash = request.revision.sourceHash,
            pipelineVersion = request.revision.pipelineVersion,
        ) ?: return null
        if (!row.status.equals(StatusComplete, ignoreCase = true)) return null
        val blocks = library.translationBlocks(row.translationId)
        if (blocks.isEmpty()) return null
        val result = blocks.associate { it.blockIndex to it.translatedText }
        MiruLog.d(
            "chapter-source",
            chapterSourceLogLine(
                source = ChapterSource.TRANSLATION_CACHE,
                chapterId = chapterId,
                chapterIndex = null,
                bytes = result.values.sumOf { it.toByteArray().size },
                elapsedMs = (System.nanoTime() - started) / 1_000_000,
                cacheHit = true,
            ),
        )
        return result
    }

    override suspend fun loadLatest(request: TranslationRequest): Map<Int, String>? {
        val chapterId = resolveChapterId(request) ?: return null
        val row = library.latestCompleteChapterTranslation(
            chapterId = chapterId,
            source = request.source?.value.orEmpty(),
            target = request.target.value,
            provider = request.provider.name,
        ) ?: return null
        if (!row.status.equals(StatusComplete, ignoreCase = true)) return null
        val blocks = library.translationBlocks(row.translationId)
        if (blocks.isEmpty()) return null
        return blocks.associate { it.blockIndex to it.translatedText }
    }

    override suspend fun loadSameConfig(request: TranslationRequest): Map<Int, String>? {
        val chapterId = resolveChapterId(request) ?: return null
        val row = library.latestChapterTranslation(
            chapterId = chapterId,
            source = request.source?.value.orEmpty(),
            target = request.target.value,
            provider = request.provider.name,
            promptHash = promptHash(request),
            pipelineVersion = request.revision.pipelineVersion,
        ) ?: return null
        if (!row.status.equals(StatusComplete, ignoreCase = true)) return null
        val blocks = library.translationBlocks(row.translationId)
        if (blocks.isEmpty()) return null
        return blocks.associate { it.blockIndex to it.translatedText }
    }

    override suspend fun save(request: TranslationRequest, result: ChapterTranslationResult) {
        val chapterId = resolveChapterId(request) ?: return
        val sourceByIndex = request.units.mapNotNull { unit ->
            unit.id.toIntOrNull()?.let { it to unit.text }
        }.toMap()
        val blocks = result.translations.mapNotNull { (index, text) ->
            val source = sourceByIndex[index] ?: return@mapNotNull null
            TranslationBlockEntity(
                translationId = 0,
                blockIndex = index,
                sourceTextHash = sha256(source),
                translatedText = text,
            )
        }
        if (blocks.isEmpty()) error("Translation produced no blocks")
        library.saveChapterTranslationWithBlocks(
            translation = ChapterTranslationEntity(
                chapterId = chapterId,
                source = request.source?.value.orEmpty(),
                target = request.target.value,
                // The request owns the identity; the result provider may differ
                // (a fallback provider answered) and would orphan the row.
                provider = request.provider.name,
                model = result.model,
                promptHash = promptHash(request),
                sourceHash = request.revision.sourceHash,
                pipelineVersion = request.revision.pipelineVersion,
                status = StatusComplete,
                updatedAt = now(),
            ),
            blocks = blocks,
        )
    }

    override suspend fun markFailed(request: TranslationRequest) {
        val chapterId = resolveChapterId(request) ?: return
        library.saveChapterTranslationFailure(
            ChapterTranslationEntity(
                chapterId = chapterId,
                source = request.source?.value.orEmpty(),
                target = request.target.value,
                provider = request.provider.name,
                model = null,
                promptHash = promptHash(request),
                sourceHash = request.revision.sourceHash,
                pipelineVersion = request.revision.pipelineVersion,
                status = StatusFailed,
                updatedAt = now(),
            ),
        )
    }

    private suspend fun resolveChapterId(request: TranslationRequest): Long? {
        // Unique-URL resolution only: with two installs sharing a URL a
        // URL-only lookup could read another work's cached chapter.
        val bookId = library.bookIdByUrlUnique(request.bookUrl) ?: return null
        // PDF pages are separate translation cache entries but belong to the
        // imported chapter row. Strip the page suffix before resolving that row.
        val chapterLocator = request.chapterUrl.substringBefore("#pdf-page=")
        library.chapterByUrl(bookId, chapterLocator)?.let { return it.chapterId }
        // A synthetic chapter url (`…#chapter=N`) can be built from another
        // form of the book url than the stored one (a container key vs the real
        // file url). Chapter order is the identity, the url is a locator.
        val index = localFileChapterIndex(chapterLocator) ?: return null
        val chapterId = library.chapterByIndex(bookId, index)?.chapterId
        MiruLog.w(
            "translation",
            "event=chapter-url-miss book=${MiruLog.idHash(request.bookUrl)} " +
                "chapter=${MiruLog.idHash(request.chapterUrl)} index=$index " +
                "resolved=${chapterId != null}",
        )
        return chapterId
    }

    private fun promptHash(request: TranslationRequest): String =
        ChapterTranslationPlanner.promptHash(request.prompt)

    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.encodeToByteArray())
            .joinToString("") { "%02x".format(it) }

    private companion object {
        const val StatusComplete = "COMPLETE"
        const val StatusFailed = "FAILED"
    }
}
