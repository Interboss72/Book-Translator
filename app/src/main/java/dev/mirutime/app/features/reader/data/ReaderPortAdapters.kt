package dev.mirutime.app.features.reader.data

import android.content.Context
import android.net.Uri
import dev.mirutime.app.features.settings.data.AppSettings
import dev.mirutime.app.features.settings.ui.TranslationProviderOption
import dev.mirutime.app.features.translation.data.ChapterTranslationPlanner
import dev.mirutime.data.library.BookTranslationMemoryEntity
import dev.mirutime.app.features.translation.data.MetadataTranslationController
import dev.mirutime.app.features.translation.data.ReaderChaptersJob
import dev.mirutime.app.features.translation.data.TranslationController
import dev.mirutime.app.features.translation.data.activeTranslationMode
import dev.mirutime.app.features.translation.data.cacheKey
import dev.mirutime.app.features.translation.data.metadataConfigFor
import dev.mirutime.app.features.translation.data.translationConfigKey
import dev.mirutime.app.features.translation.data.translationPresentationFor
import dev.mirutime.core.log.MiruLog
import dev.mirutime.core.text.RegexRule
import dev.mirutime.core.text.RegexRuleTarget
import dev.mirutime.core.text.applyRulesFor
import dev.mirutime.feature.reader.api.ReaderAssetPort
import dev.mirutime.feature.reader.api.ReaderBookMetadata
import dev.mirutime.feature.reader.api.ReaderChapterTranslation
import dev.mirutime.feature.reader.api.ReaderSettingsPort
import dev.mirutime.feature.reader.api.ReaderTextRules
import dev.mirutime.feature.reader.api.ReaderTranslationFailure
import dev.mirutime.feature.reader.api.ReaderTranslationMode
import dev.mirutime.feature.reader.api.ReaderTranslationStatus
import dev.mirutime.feature.reader.api.ReaderTranslationPort
import dev.mirutime.app.features.reader.document.ReaderDocument
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/** App settings are the single source of effective reader text rules. */
class AppReaderTextRules : ReaderTextRules {
    override fun effectiveRules(bookUrl: String?): List<RegexRule> =
        AppSettings.effectiveRules(bookUrl)

    override val revision: StateFlow<Long> = AppSettings.regexRulesRevision
    override val originalRevision: StateFlow<Long> = AppSettings.regexRulesOriginalRevision
}

/** Parallel display settings, read straight from the Compose snapshot state. */
class AppReaderSettingsPort : ReaderSettingsPort {
    override val parallelEnabled: Boolean get() = AppSettings.parallelEnabled
    override val parallelOrder: String get() = AppSettings.parallelOrder
}

/** Adapter over the app-owned asset store. */
class AppReaderAssetPort(context: Context) : ReaderAssetPort {
    private val store = ReaderAssetStore(context)

    override suspend fun importBackground(uri: Uri, previousPath: String?): ReaderAssetPort.StoredAsset? =
        store.importBackground(uri, previousPath)?.let {
            ReaderAssetPort.StoredAsset(it.path, it.displayName)
        }

    override suspend fun importFont(uri: Uri, previousPath: String?): ReaderAssetPort.StoredAsset? =
        store.importFont(uri, previousPath)?.let {
            ReaderAssetPort.StoredAsset(it.path, it.displayName)
        }

    override fun deleteBackground(path: String?) = store.deleteBackground(path)

    override fun deleteFont(path: String?) = store.deleteFont(path)
}

/** A synthetic document already carries translated text; never translate it again. */
internal fun isTranslatable(document: ReaderDocument): Boolean = !document.translationOnly

/**
 * Bridges the app translation controllers into the reader port. Config
 * resolution stays in app: the reader only asks for an active mode or ensures
 * a chapter, and never sees AppSettings or TranslationRequest.
 */
internal class AppReaderTranslationPort(
    private val controller: TranslationController,
    private val metadataController: MetadataTranslationController,
    private val retranslator: ChapterRetranslator,
    private val scope: CoroutineScope,
    private val context: Context,
    private val memory: suspend (bookUrl: String, sourceLanguage: String, targetLanguage: String) -> BookTranslationMemoryEntity? = { _, _, _ -> null },
) : ReaderTranslationPort {
    private val memorySnapshot = java.util.concurrent.ConcurrentHashMap<String, BookTranslationMemoryEntity>()
    private fun memoryKey(bookUrl: String, source: String, target: String) = "$bookUrl\u0000$source\u0000$target"
    private suspend fun contextualRequest(request: dev.mirutime.app.features.translation.domain.TranslationRequest): dev.mirutime.app.features.translation.domain.TranslationRequest {
        val source = request.source?.value ?: "auto"
        val key = memoryKey(request.bookUrl, source, request.target.value)
        val stored = memory(request.bookUrl, source, request.target.value)
        if (stored == null) memorySnapshot.remove(key) else memorySnapshot[key] = stored
        val prompt = ChapterTranslationPlanner.promptWithMemory(request.prompt, stored, request.provider)
        return if (prompt == request.prompt) request else request.copy(prompt = prompt)
    }
    private fun snapshotPrompt(bookUrl: String, prompt: dev.mirutime.translator.PromptSpec?, source: String?, target: String, provider: dev.mirutime.translator.ProviderId?): dev.mirutime.translator.PromptSpec? {
        if (source == null || provider == null) return prompt
        return ChapterTranslationPlanner.promptWithMemory(prompt, memorySnapshot[memoryKey(bookUrl, source, target)], provider)
    }

    override val state: StateFlow<Map<String, ReaderChapterTranslation>> =
        // Rule edits must reach the translated text immediately, not on the
        // next controller emission: the revision is a second input.
        combine(controller.state, AppSettings.regexRulesRevision) { entries, _ ->
            entries.mapValues { (_, value) ->
                ReaderChapterTranslation(
                    status = when (value.status) {
                        dev.mirutime.app.features.translation.data.ChapterTranslationStatus.Loading -> ReaderTranslationStatus.Loading
                        dev.mirutime.app.features.translation.data.ChapterTranslationStatus.Ready -> ReaderTranslationStatus.Ready
                        dev.mirutime.app.features.translation.data.ChapterTranslationStatus.Failed -> ReaderTranslationStatus.Failed
                    },
                    translations = cleanTranslatedBlocks(value.bookUrl, value.translations),
                    configKey = value.configKey,
                    bookUrl = value.bookUrl,
                    failure = when (value.failure) {
                        dev.mirutime.app.features.translation.data.ChapterTranslationFailure.LocalNetworkRequired ->
                            ReaderTranslationFailure.LocalNetworkRequired
                        dev.mirutime.app.features.translation.data.ChapterTranslationFailure.CleartextNotAllowed ->
                            ReaderTranslationFailure.CleartextNotAllowed
                        null -> null
                    },
                )
            }
        }
            .stateIn(scope, SharingStarted.Eagerly, emptyMap())

    override val metadata: StateFlow<Map<String, ReaderBookMetadata>> =
        metadataController.state
            .map { entries ->
                entries.mapValues { (_, value) ->
                    ReaderBookMetadata(
                        configKey = value.config.cacheKey(),
                        title = value.title,
                        chapterTitles = value.chapterTitles,
                    )
                }
            }
            .stateIn(scope, SharingStarted.Eagerly, emptyMap())

    override fun activeMode(bookUrl: String): ReaderTranslationMode? =
        activeTranslationMode(bookUrl)?.let {
            ReaderTranslationMode(
                source = it.source,
                target = it.target,
                provider = it.provider,
                full = it.full,
                chapterTitles = translationPresentationFor(bookUrl).chapterTitles,
            )
        }

    override fun providerLabel(provider: String): String =
        context.getString(TranslationProviderOption.from(provider).label)

    override fun ensureChapter(
        bookUrl: String,
        chapterIndex: Int,
        document: ReaderDocument,
    ) {
        // A silent gate makes a missing translation look like a broken engine:
        // every skip names its reason in the log.
        var submit: (() -> Unit)? = null
        var reason: String? = null
        if (!isTranslatable(document)) {
            reason = "not-translatable"
        } else {
            val mode = activeTranslationMode(bookUrl)
            val config = mode?.let { ChapterTranslationPlanner.config(bookUrl, it) }
            val request = config?.let { ChapterTranslationPlanner.request(document, it) }
            reason = when {
                mode == null -> "no-mode"
                config == null -> "no-config"
                request == null -> "no-request"
                else -> null
            }
            if (request != null) submit = { scope.launch { controller.submit(contextualRequest(request)) } }
        }
        submit?.invoke()
        MiruLog.event(
            "translation",
            "target",
            "chapter" to chapterIndex,
            "result" to if (submit == null) "skipped" else "submitted",
            *reason?.let { arrayOf<Pair<String, Any>>("reason" to it) }.orEmpty(),
        )
    }

    override suspend fun retranslateChapter(bookUrl: String, chapterIndex: Int): Boolean {
        val mode = activeTranslationMode(bookUrl)
        val source = mode?.source
        val target = mode?.target
        if (source != null && target != null) {
            val key = memoryKey(bookUrl, source, target)
            memory(bookUrl, source, target)?.let { memorySnapshot[key] = it } ?: memorySnapshot.remove(key)
        }
        return retranslator.retranslate(bookUrl, chapterIndex)
    }

    override fun chapterConfigKey(bookUrl: String, document: ReaderDocument): String? {
        if (!isTranslatable(document)) return null
        val mode = activeTranslationMode(bookUrl) ?: return null
        val config = ChapterTranslationPlanner.config(bookUrl, mode) ?: return null
        val request = ChapterTranslationPlanner.request(document, config) ?: return null
        val prompt = snapshotPrompt(bookUrl, request.prompt, request.source?.value ?: "auto", request.target.value, request.provider)
        return translationConfigKey(if (prompt == request.prompt) request else request.copy(prompt = prompt))
    }

    override fun promptKey(bookUrl: String): String {
        val mode = activeTranslationMode(bookUrl) ?: return ""
        val config = ChapterTranslationPlanner.config(bookUrl, mode) ?: return ""
        val prompt = snapshotPrompt(bookUrl, config.prompt, mode.source, mode.target, dev.mirutime.translator.ProviderId.from(mode.provider))
        return ChapterTranslationPlanner.promptHash(prompt)
    }

    override suspend fun preloadChapter(bookUrl: String, document: ReaderDocument) {
        if (!isTranslatable(document)) return
        val mode = activeTranslationMode(bookUrl) ?: return
        val config = ChapterTranslationPlanner.config(bookUrl, mode) ?: return
        ChapterTranslationPlanner.request(document, config)?.let { controller.preload(contextualRequest(it)) }
    }

    override fun ensurePdfPage(
        bookUrl: String,
        chapterUrl: String,
        pageIndex: Int,
        lines: List<dev.mirutime.feature.reader.api.ReaderPdfTextLine>,
    ) {
        if (lines.isEmpty()) return
        val mode = activeTranslationMode(bookUrl) ?: return
        val config = ChapterTranslationPlanner.config(bookUrl, mode) ?: return
        val pageChapterUrl = "$chapterUrl#pdf-page=$pageIndex"
        val blocks = lines.mapIndexed { index, line ->
            dev.mirutime.app.features.reader.document.ReaderBlock(
                id = dev.mirutime.app.features.reader.document.BlockId(pageChapterUrl, index),
                kind = dev.mirutime.app.features.reader.document.BlockKind.Paragraph,
                original = line.text,
            )
        }
        val document = ReaderDocument(
            bookUrl = bookUrl,
            chapterUrl = pageChapterUrl,
            chapterIndex = pageIndex,
            title = "PDF page ${pageIndex + 1}",
            blocks = blocks,
        )
        val request = ChapterTranslationPlanner.request(document, config) ?: return
        scope.launch { controller.submit(contextualRequest(request)) }
    }

    override fun forget(chapterUrls: Collection<String>) = controller.forget(chapterUrls)

    override fun metadataConfigKey(bookUrl: String): String? =
        metadataConfigFor(bookUrl)?.cacheKey()

    override suspend fun hydrateMetadata(bookUrl: String) {
        val config = metadataConfigFor(bookUrl) ?: return
        metadataController.hydrate(bookUrl, config)
    }

    override fun submitChapterTitles(
        bookUrl: String,
        title: String,
        chapters: List<Pair<Int, String>>,
    ) {
        val config = metadataConfigFor(bookUrl) ?: return
        metadataController.submitChapters(
            ReaderChaptersJob(
                bookUrl = bookUrl,
                title = title,
                chapters = chapters,
                config = config,
                includeChapterTitles = translationPresentationFor(bookUrl).chapterTitles,
            ),
        )
    }
}

/**
 * Translation-stage cleanup: only rules that target translations (or both).
 * An unknown book falls back to the global rules only.
 */
internal fun cleanTranslatedBlocks(
    bookUrl: String,
    translations: Map<Int, String>,
): Map<Int, String> {
    if (translations.isEmpty()) return translations
    val rules = AppSettings.effectiveRules(bookUrl.takeIf { it.isNotBlank() })
    if (rules.isEmpty()) return translations
    return translations.mapValues { (_, text) ->
        applyRulesFor(rules, text, RegexRuleTarget.Translation)
    }
}
