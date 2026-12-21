package dev.mirutime.app.pdf

/**
 * Page-level sanity check for extracted PDF text. A non-empty text layer can
 * still be unusable when a PDF has broken or missing font character maps.
 */
data class PdfTextQuality(
    val letterCount: Int,
    val letterRatio: Float,
    val wordCount: Int,
    val suspiciousLetterRatio: Float,
    val usable: Boolean,
) {
    companion object {
        private const val MIN_LETTERS = 24
        private const val MIN_LETTER_RATIO = 0.45f
        private const val MIN_WORDS = 3
        private const val MAX_SUSPICIOUS_LETTER_RATIO = 0.35f

        // Ranges frequently emitted as mojibake when legacy Cyrillic PDF
        // character codes are decoded using an unrelated Unicode mapping.
        private fun isSuspiciousMappedLetter(c: Char): Boolean =
            c.code in 0x0180..0x024F || c.code in 0x0250..0x02FF

        fun assess(lines: List<PdfPageTextLine>): PdfTextQuality {
            val text = lines.joinToString(" ") { it.text }
            val visible = text.count { !it.isWhitespace() }
            val letters = text.count { it.isLetter() }
            val words = Regex("[\\p{L}]{2,}").findAll(text).count()
            val suspicious = text.count { it.isLetter() && isSuspiciousMappedLetter(it) }
            val ratio = if (visible == 0) 0f else letters.toFloat() / visible
            val suspiciousRatio = if (letters == 0) 0f else suspicious.toFloat() / letters
            return PdfTextQuality(
                letterCount = letters,
                letterRatio = ratio,
                wordCount = words,
                suspiciousLetterRatio = suspiciousRatio,
                usable = letters >= MIN_LETTERS &&
                    ratio >= MIN_LETTER_RATIO &&
                    words >= MIN_WORDS &&
                    suspiciousRatio <= MAX_SUSPICIOUS_LETTER_RATIO,
            )
        }
    }
}
