package dev.mirutime.app.pdf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PdfPageTextLayoutTest {

    @Test
    fun `parses ordered line geometry and page rotation`() {
        val layout = PdfPageTextLayout.fromJson(
            """{"pageWidth":612,"pageHeight":792,"rotation":90,"lines":[
                {"text":"First line","left":24,"top":48,"width":180,"height":14,"fontSize":12},
                {"text":"Second line","left":24,"top":70,"width":210,"height":16,"fontSize":13}
            ]}""",
        )

        assertNotNull(layout)
        assertEquals(612f, layout!!.pageWidth)
        assertEquals(792f, layout.pageHeight)
        assertEquals(90, layout.rotation)
        assertEquals(2, layout.lines.size)
        assertEquals("First line", layout.lines[0].text)
        assertEquals(24f, layout.lines[0].left)
        assertEquals(48f, layout.lines[0].top)
        assertEquals(180f, layout.lines[0].width)
        assertEquals(14f, layout.lines[0].height)
        assertEquals("Second line", layout.lines[1].text)
    }

    @Test
    fun `skips blank and invalid line geometry without losing valid lines`() {
        val layout = PdfPageTextLayout.fromJson(
            """{"pageWidth":300,"pageHeight":400,"lines":[
                {"text":"   ","left":1,"top":1,"width":2,"height":2},
                {"text":"bad","left":1,"top":1,"width":0,"height":2},
                {"text":"valid","left":4,"top":5,"width":20,"height":8}
            ]}""",
        )

        assertNotNull(layout)
        assertEquals(1, layout!!.lines.size)
        assertEquals("valid", layout.lines.single().text)
        assertEquals(8f, layout.lines.single().fontSize)
    }

    @Test
    fun `rejects missing or invalid page dimensions`() {
        assertNull(PdfPageTextLayout.fromJson("""{"pageHeight":400,"lines":[]}"""))
        assertNull(PdfPageTextLayout.fromJson("""{"pageWidth":0,"pageHeight":400,"lines":[]}"""))
        assertNull(PdfPageTextLayout.fromJson("""{"pageWidth":300,"pageHeight":-1,"lines":[]}"""))
        assertNull(PdfPageTextLayout.fromJson("not-json"))
    }

    @Test
    fun `serializes and restores the complete layout`() {
        val original = PdfPageTextLayout(
            pageWidth = 420f,
            pageHeight = 595f,
            rotation = 270,
            lines = listOf(PdfPageTextLine("Saved line", 12f, 30f, 140f, 11f, 10f)),
        )

        assertEquals(original, PdfPageTextLayout.fromJson(original.toJson()))
    }

    @Test
    fun `accepts an empty text layer for image-only pages`() {
        val layout = PdfPageTextLayout.fromJson(
            """{"pageWidth":300,"pageHeight":400,"rotation":0,"lines":[]}""",
        )

        assertNotNull(layout)
        assertTrue(layout!!.lines.isEmpty())
    }
}
