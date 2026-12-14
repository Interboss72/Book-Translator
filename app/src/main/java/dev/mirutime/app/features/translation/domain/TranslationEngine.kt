package dev.mirutime.app.features.translation.domain

import dev.mirutime.core.api.Outcome
import dev.mirutime.translator.BatchTranslationRequest
import dev.mirutime.translator.LanguageCode
import dev.mirutime.translator.MetadataTranslationRequest
import dev.mirutime.translator.PromptSpec
import dev.mirutime.translator.ProviderId
import dev.mirutime.translator.TranslationManager
import dev.mirutime.translator.TranslationRevision
import dev.mirutime.translator.TranslationScope
import dev.mirutime.translator.TranslationUnit

/** One chapter translation job, independent of the translator library types. */
data class TranslationRequest(
    val bookId: Long,
    val bookUrl: String,
    val chapterUrl: String,
    val units: List<TranslationUnit>,
    val source: LanguageCode?,
    val target: LanguageCode,
    val provider: ProviderId,
    val prompt: PromptSpec?,
    val revision: TranslationRevision,
    // FULL also translates metadata; the character pipeline stays STANDARD.
    val scope: TranslationScope = TranslationScope.STANDARD,
)

data class ChapterTranslationResult(
    val translations: Map<Int, String>,
    val provider: ProviderId,
    val model: String?,
)

/** One metadata batch (title/synopsis/chapter titles) of a book. */
data class MetadataRequest(
    val bookId: Long,
    val key: String,
    val units: List<TranslationUnit>,
    val source: LanguageCode?,
    val target: LanguageCode,
    val provider: ProviderId,
    val prompt: PromptSpec?,
)

data class MetadataTranslationResult(
    val translations: Map<Int, String>,
    val provider: ProviderId,
    val model: String?,
)

interface TranslationEngine {
    suspend fun translateChapter(request: TranslationRequest): Outcome<ChapterTranslationResult>

    /** Same-provider continuity analysis; unsupported engines safely return null. */
    suspend fun analyzeBookMemory(request: TranslationRequest, translated: ChapterTranslationResult): String? = null

    /** Metadata path: the library guarantees free-only providers here. */
    suspend fun translateMetadata(request: MetadataRequest): Outcome<MetadataTranslationResult>
}

/** Adapts [TranslationManager] to the reader's block-indexed contract. */
class ManagerTranslationEngine(
    private val managerProvider: () -> TranslationManager,
) : TranslationEngine {
    private val manager: TranslationManager get() = managerProvider()

    override suspend fun translateChapter(
        request: TranslationRequest,
    ): Outcome<ChapterTranslationResult> =
        when (
            val result = manager.translateBatch(
                BatchTranslationRequest(
                    bookId = request.bookId,
                    chapterKey = request.chapterUrl,
                    units = request.units,
                    source = request.source,
                    target = request.target,
                    provider = request.provider,
                    prompt = request.prompt,
                    scope = request.scope,
                    revision = request.revision,
                ),
            )
        ) {
            is Outcome.Ok -> Outcome.Ok(
                ChapterTranslationResult(
                    translations = result.value.translations.toIndexTranslations(),
                    provider = result.value.provider,
                    model = result.value.model,
                ),
            )
            is Outcome.Err -> result
        }

    override suspend fun analyzeBookMemory(
        request: TranslationRequest,
        translated: ChapterTranslationResult,
    ): String? {
        val allowed = setOf(ProviderId.GEMINI, ProviderId.OPENAI, ProviderId.OPENAI_COMPATIBLE, ProviderId.ANTHROPIC)
        if (request.provider !in allowed) return null
        val sourceById = request.units.associate { it.id to it.text }
        val chapterText = translated.translations.entries.sortedBy { it.key }.mapNotNull { (index, targetText) ->
            val sourceText = sourceById[index.toString()] ?: return@mapNotNull null
            "SOURCE:\\n${sourceText.take(1_200)}\\nTRANSLATION:\\n${targetText.take(1_200)}"
        }.joinToString("\\n\\n").take(18_000)
        if (chapterText.isBlank()) return null
        val instruction = """
            Extract a chapter-local continuity patch for the supplied translated chapter.
            Return ONLY a JSON object with optional fields summary, glossary (source term to target translation), and styleNotes.
            The summary must describe ONLY facts and events established in this chapter, not a cumulative book summary.
            The glossary must contain ONLY terms that appear in this chapter; keep translated forms consistent with existing memory.
            Style notes must contain only reusable observations supported by this chapter.
            Existing memory is context for resolving names and terms, not text to copy into this chapter's patch.
            Do not invent events, relationships, motives, or facts. Do not translate the chapter again.
            Existing memory:
            ${request.prompt?.context.orEmpty().take(12_000)}
        """.trimIndent()
        val analysisRequest = BatchTranslationRequest(
            bookId = request.bookId,
            chapterKey = request.chapterUrl + "#book-memory",
            units = listOf(TranslationUnit(id = "0", text = instruction + "\\n\\nCHAPTER SOURCE AND TRANSLATION:\\n" + chapterText)),
            source = request.source,
            target = request.target,
            provider = request.provider,
            prompt = PromptSpec(text = "Analyze the supplied chapter and return the requested JSON memory patch. Do not translate the input.", version = "book-memory-analysis-v1"),
            scope = TranslationScope.STANDARD,
            revision = TranslationRevision(sourceHash = request.revision.sourceHash + "-memory", pipelineVersion = "book-memory-analysis-v1"),
        )
        return when (val result = manager.translateBatch(analysisRequest)) {
            is Outcome.Ok -> result.value.translations["0"]
            is Outcome.Err -> null
        }
    }

    override suspend fun translateMetadata(
        request: MetadataRequest,
    ): Outcome<MetadataTranslationResult> =
        when (
            val result = manager.translateMetadata(
                MetadataTranslationRequest(
                    bookId = request.bookId,
                    key = request.key,
                    units = request.units,
                    source = request.source,
                    target = request.target,
                    provider = request.provider,
                    prompt = request.prompt,
                ),
            )
        ) {
            is Outcome.Ok -> Outcome.Ok(
                MetadataTranslationResult(
                    translations = result.value.translations.toIndexTranslations(),
                    provider = result.value.provider,
                    model = result.value.model,
                ),
            )
            is Outcome.Err -> result
        }
}

private fun Map<String, String>.toIndexTranslations(): Map<Int, String> =
    mapNotNull { (id, text) -> id.toIntOrNull()?.let { index -> index to text } }.toMap()
