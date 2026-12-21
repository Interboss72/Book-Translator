package dev.mirutime.app.pdf

/**
 * Page-level sanity check for extracted PDF text. A non-empty PDF text layer
 * is not necessarily usable: broken font maps often produce punctuation,
 * isolated glyphs and fragments. This check only decides whether direct
 * extraction is trustworthy enough to use.
 */
data class PdfTextQuality(
    val letterCount: Int,
    val letterRatio: Float,
    val wordCount: Int,
    val usable: Boolean,
) {
    companion object {
        private const val MIN_LETTERS = 24
        private const val MIN_LETTER_RATIO = 0.45f
        private const val MIN_WORDS = 3

        fun assess(lines: List<PdfPageTextLine>): PdfTextQuality {
            val text = lines.joinToString(" ") { it.text }
            val visible = text.count { !it.isWhitespace() }
            val letters = text.count { it.isLetter() }
            val words = Regex("[\\p{L}]{2,}").findAll(text).count()
            val ratio = if (visible == 0) 0f else letters.toFloat() / visible
            return PdfTextQuality(
                letterCount = letters,
                letterRatio = ratio,
                wordCount = words,
                usable = letters >= MIN_LETTERS &&
                    ratio >= MIN_LETTER_RATIO &&
                    words >= MIN_WORDS,
            )
        }
    }
}
