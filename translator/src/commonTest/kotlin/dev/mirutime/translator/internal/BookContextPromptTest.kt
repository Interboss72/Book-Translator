package dev.mirutime.translator.internal

import dev.mirutime.translator.LanguageCode
import dev.mirutime.translator.PromptSpec
import kotlin.test.Test
import kotlin.test.assertTrue

class BookContextPromptTest {

    @Test
    fun `book context is appended without replacing the default translation contract`() {
        val rendered = renderPrompt(
            prompt = PromptSpec(
                text = "",
                context = "Mara is translated as Мара. Keep dialogue terse.",
            ),
            source = LanguageCode.parse("en"),
            target = LanguageCode.parse("ru"),
        )

        assertTrue(rendered.startsWith("Translate from en to ru."))
        assertTrue(rendered.contains("Return only JSON with a translations array"))
        assertTrue(rendered.contains("Mara is translated as Мара"))
        assertTrue(rendered.contains("Do not invent facts"))
    }

    @Test
    fun `no book context leaves the default prompt unchanged`() {
        val withoutContext = renderPrompt(
            prompt = null,
            source = LanguageCode.parse("en"),
            target = LanguageCode.parse("ru"),
        )
        val emptyContext = renderPrompt(
            prompt = PromptSpec(text = "", context = "  "),
            source = LanguageCode.parse("en"),
            target = LanguageCode.parse("ru"),
        )

        kotlin.test.assertEquals(withoutContext, emptyContext)
    }
}
