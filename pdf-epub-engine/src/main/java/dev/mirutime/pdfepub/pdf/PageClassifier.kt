package dev.mirutime.pdfepub.pdf

import dev.mirutime.pdfepub.model.PageKind

/**
 * Classifies each PDF page individually so digital text pages use direct extraction,
 * scanned pages trigger OCR, and mixed pages keep both digital text and positioned illustrations.
 */
object PageClassifier {
    private const val MIN_DIGITAL_CHARS = 45
    private const val MIN_LETTER_RATIO = 0.45f
    private const val MAX_GARBAGE_RATIO = 0.08f
    private const val MAX_MOJIBAKE_RATIO = 0.18f
    private const val MIN_CYRILLIC_RATIO = 0.12f
    private const val FULL_PAGE_IMAGE_COVERAGE = 0.72f
    private const val ILLUSTRATION_COVERAGE_THRESHOLD = 0.03f

    data class Metrics(
        val nonWhitespaceChars: Int,
        val letterRatio: Float,
        val garbageRatio: Float,
        val maxImageCoverage: Float,
        val totalImageCoverage: Float,
        val hasDigitalTextLayer: Boolean
    )

    fun analyze(rawText: String, imageCoverages: List<Float>): Metrics {
        val cleaned = rawText.replace(Regex("\\s+"), "")
        val count = cleaned.length
        val letters = cleaned.count { it.isLetter() }
        val garbage = cleaned.count { ch ->
            ch == '\uFFFD' || ch == '\u0000' ||
                ch.code in 1..8 || ch.code in 11..12 || ch.code in 14..31 ||
                ch.code in 0xE000..0xF8FF
        }
        val letterRatio = if (count > 0) letters.toFloat() / count else 0f
        val garbageRatio = if (count > 0) garbage.toFloat() / count else 0f
        val maxCoverage = imageCoverages.maxOrNull() ?: 0f
        val totalCoverage = imageCoverages.sum().coerceAtMost(1.5f)

        val cyrillicLetters = cleaned.count { it.code in 0x0400..0x052F }
        val mappedLetters = cleaned.count { it.isLetter() && it.code in 0x0180..0x02FF }
        val cyrillicRatio = if (letters == 0) 0f else cyrillicLetters.toFloat() / letters
        val mojibakeRatio = if (letters == 0) 0f else mappedLetters.toFloat() / letters
        // Legacy Cyrillic PDFs sometimes decode into phonetic/Latin Extended characters.
        // Do not reject genuine non-Cyrillic books; this guard targets pages with a strong
        // mojibake signature and almost no Cyrillic despite a Russian/Ukrainian-looking layer.
        val likelyMojibake = cyrillicRatio < MIN_CYRILLIC_RATIO &&
            mojibakeRatio > MAX_MOJIBAKE_RATIO

        val validText = count >= MIN_DIGITAL_CHARS &&
            letterRatio >= MIN_LETTER_RATIO &&
            garbageRatio <= MAX_GARBAGE_RATIO &&
            !likelyMojibake

        return Metrics(count, letterRatio, garbageRatio, maxCoverage, totalCoverage, validText)
    }

    fun classify(rawText: String, imageCoverages: List<Float>): PageKind {
        val m = analyze(rawText, imageCoverages)
        val hasSignificantImage = imageCoverages.any { it >= ILLUSTRATION_COVERAGE_THRESHOLD }
        val hasFullPageImage = m.maxImageCoverage >= FULL_PAGE_IMAGE_COVERAGE
        return when {
            m.hasDigitalTextLayer && hasSignificantImage && !hasFullPageImage -> PageKind.MIXED
            m.hasDigitalTextLayer -> PageKind.TEXT_LAYER
            hasSignificantImage || hasFullPageImage -> PageKind.SCANNED
            m.nonWhitespaceChars in 1 until MIN_DIGITAL_CHARS -> PageKind.TEXT_LAYER
            else -> PageKind.BLANK
        }
    }

    fun isFullPageScanImage(areaCoverage: Float): Boolean = areaCoverage >= FULL_PAGE_IMAGE_COVERAGE
}
