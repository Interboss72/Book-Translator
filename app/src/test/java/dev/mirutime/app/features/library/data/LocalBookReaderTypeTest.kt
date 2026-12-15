package dev.mirutime.app.features.library.data

import dev.mirutime.core.api.ContentType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalBookReaderTypeTest {
    @Test
    fun `PDF is a document and not manga`() {
        assertFalse(isLocalManga(LocalBooksInstallId, "PDF"))
        assertEquals(ContentType.NOVEL, localBookContentType(LocalBooksInstallId, "PDF"))
    }

    @Test
    fun `CBZ remains manga`() {
        assertTrue(isLocalManga(LocalMangaInstallId, "CBZ"))
        assertEquals(ContentType.MANGA, localBookContentType(LocalMangaInstallId, "CBZ"))
    }
}
