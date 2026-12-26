package dev.mirutime.app.pdf

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PdfTextQualityTest {
    @Test
    fun `accepts readable Russian and English text`() {
        val result = PdfTextQuality.assess(
            listOf(
                PdfPageTextLine("Это обычный русский абзац для проверки качества распознавания.", 0f, 0f, 200f, 12f, 12f),
                PdfPageTextLine("This is a readable English paragraph with several words.", 0f, 20f, 200f, 12f, 12f),
            ),
        )
        assertTrue(result.usable)
    }

    @Test
    fun `accepts Tibetan transliteration and encoded glyphs in readable English`() {
        val result = PdfTextQuality.assess(
            listOf(
                PdfPageTextLine("THE EIGHT AUSPICIOUS SYMBOLS /g-; Ü<-D#<-/{+Ê (Tibetan: tashee-tag-gyay)", 0f, 0f, 300f, 12f, 12f),
                PdfPageTextLine("The set of Eight Auspicious Symbols is most popular in Buddhist Tibet.", 0f, 20f, 300f, 12f, 12f),
                PdfPageTextLine("In Sanskrit they are known as Ashtamangala, meaning eight auspicious.", 0f, 40f, 300f, 12f, 12f),
            ),
        )
        assertTrue(result.usable)
    }

    @Test
    fun `rejects broken font mapping with Latin extended glyphs`() {
        val result = PdfTextQuality.assess(
            listOf(
                PdfPageTextLine("ȿɥɟɧɚ ȼɥɚɞɢɦɢɪɨɜɧɚ Ʉɨɪɫɭɧ ɉɫɨɪɢɚɡ ɋɬɚɪɢɧɧɵɟ ɢ ɫɨɜɪɟɦɟɧɧɵɟ ɦɟɬɨɞɵ ɥɟɱɟɧɢɹ", 0f, 0f, 300f, 12f, 12f),
                PdfPageTextLine("Ɂɧɚɱɢɬɟɥɶɧɚɹ ɪɚɫɩɪɨɫɬɪɚɧɟɧɧɨɫɬɶ ɩɫɨɪɢɚɡɚ ɫɪɟɞɢ ɧɚɫɟɥɟɧɢɹ", 0f, 20f, 300f, 12f, 12f),
            ),
        )
        assertFalse(result.usable)
    }

    @Test
    fun `rejects Russian mojibake even when mapped glyphs are letters`() {
        val result = PdfTextQuality.assess(
            listOf(
                PdfPageTextLine("ȿɥɟɧɚ ȼɥɚɞɢɦɢɪɨɜɧɚ Ʉɨɪɫɭɧ ɉɫɨɪɢɚɡ ɋɬɚɪɢɧɧɵɟ ɢ ɫɨɜɪɟɦɟɧɧɵɟ ɦɟɬɨɞɵ ɥɟɱɟɧɢɹ", 0f, 0f, 300f, 12f, 12f),
                PdfPageTextLine("Ɂɧɚɱɢɬɟɥɶɧɚɹ ɪɚɫɩɪɨɫɬɪɚɧɟɧɧɨɫɬɶ ɩɫɨɪɢɚɡɚ ɫɪɟɞɢ ɧɚɫɟɥɟɧɢɹ", 0f, 20f, 300f, 12f, 12f),
            ),
        )
        assertFalse(result.usable)
    }

    @Test
    fun `rejects punctuation and isolated fragments`() {
        val result = PdfTextQuality.assess(
            listOf(
                PdfPageTextLine("(l . . .). « »", 0f, 0f, 100f, 12f, 12f),
                PdfPageTextLine("« » (128-56 . . .).", 0f, 20f, 100f, 12f, 12f),
                PdfPageTextLine(", . , — , , .", 0f, 40f, 100f, 12f, 12f),
                PdfPageTextLine("XIX. « »,", 0f, 60f, 100f, 12f, 12f),
            ),
        )
        assertFalse(result.usable)
    }

    @Test
    fun `rejects an empty image-only page`() {
        assertFalse(PdfTextQuality.assess(emptyList()).usable)
    }
}
