package dev.mirutime.app.pdf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PdfPageHtmlTest {
    private fun line(
        text: String,
        left: Float = 40f,
        top: Float,
        width: Float = 220f,
        height: Float = 10f,
    ) = PdfPageTextLine(text, left, top, width, height, 10f)

    @Test
    fun `single column lines become paragraphs not preformatted text`() {
        val layout = PdfPageTextLayout(
            pageWidth = 600f,
            pageHeight = 800f,
            rotation = 0,
            lines = listOf(
                line("First line of a sentence", top = 30f),
                line("continues on the next baseline.", top = 43f),
                line("A separate paragraph follows.", top = 75f),
            ),
        )

        val html = pdfPageLayoutToHtml(layout)
        assertTrue(html!!.contains("data-pdf-layout=\"vertical\""))
        assertTrue(html.contains("First line of a sentence"))
        assertTrue(html.contains("continues on the next baseline."))
        assertTrue(html.contains("A separate paragraph follows."))
        assertEquals(3, Regex("class=\"pdf-line\"").findAll(html).count())
    }

    @Test
    fun `html metacharacters are escaped`() {
        val layout = PdfPageTextLayout(
            600f,
            800f,
            0,
            listOf(
                line("A readable sentence with <tags> & \"quotes\".", top = 30f),
            ),
        )

        val html = pdfPageLayoutToHtml(layout)
        assertTrue(html!!.contains("A readable sentence with &lt;tags&gt; &amp; &quot;quotes&quot;."))
        assertTrue(html.contains("data-pdf-layout=\"vertical\""))
    }

    @Test
    fun `parallel columns are rejected instead of interleaved`() {
        val layout = PdfPageTextLayout(
            600f,
            800f,
            0,
            listOf(
                line("Left column starts with enough readable text", left = 35f, top = 30f, width = 210f),
                line("Right column starts with enough readable text", left = 330f, top = 31f, width = 210f),
                line("Left column continues with another readable line", left = 35f, top = 48f, width = 210f),
                line("Right column continues with another readable line", left = 330f, top = 49f, width = 210f),
            ),
        )

        assertNull(pdfPageLayoutToHtml(layout))
    }

    @Test
    fun `unusable extracted text is rejected`() {
        val layout = PdfPageTextLayout(
            600f,
            800f,
            0,
            listOf(line("x 7 q % 4 z", top = 30f)),
        )

        assertNull(pdfPageLayoutToHtml(layout))
    }
    @Test
    fun `text lines use vertical flow without absolute coordinates`() {
        val html = pdfPageLayoutToHtml(
            PdfPageTextLayout(
                600f, 800f, 0,
                listOf(
                    line("Positioned sentence with enough readable words", left = 60f, top = 80f, width = 300f),
                ),
            ),
        )

        org.junit.Assert.assertNotNull(html)
        org.junit.Assert.assertTrue(html!!.contains("""data-pdf-layout="vertical""""))
        org.junit.Assert.assertFalse(html.contains("position:absolute"))
        org.junit.Assert.assertFalse(html.contains("left:"))
        org.junit.Assert.assertFalse(html.contains("aspect-ratio:"))
    }

}
