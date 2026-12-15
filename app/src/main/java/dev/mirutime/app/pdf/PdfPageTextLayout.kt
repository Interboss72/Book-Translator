package dev.mirutime.app.pdf

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.intOrNull

/**
 * One ordered text line extracted from a PDF page.
 *
 * Coordinates are PDF points in a top-left-origin page space after page rotation.
 * They are not screen pixels; consumers scale them to the rendered page bounds.
 */
data class PdfPageTextLine(
    val text: String,
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float,
    val fontSize: Float,
)

/** Text layer and page geometry returned by the isolated PDF process. */
data class PdfPageTextLayout(
    val pageWidth: Float,
    val pageHeight: Float,
    val rotation: Int,
    val lines: List<PdfPageTextLine>,
) {
    fun toJson(): String = buildJsonObject {
        put("pageWidth", pageWidth)
        put("pageHeight", pageHeight)
        put("rotation", rotation)
        put("lines", buildJsonArray {
            lines.forEach { line ->
                add(buildJsonObject {
                    put("text", line.text)
                    put("left", line.left)
                    put("top", line.top)
                    put("width", line.width)
                    put("height", line.height)
                    put("fontSize", line.fontSize)
                })
            }
        })
    }.toString()

    companion object {
        fun fromJson(json: String): PdfPageTextLayout? = runCatching {
            val root = Json.parseToJsonElement(json).jsonObject
            fun number(key: String): Float =
                requireNotNull(root[key]?.jsonPrimitive?.doubleOrNull).toFloat()

            val pageWidth = number("pageWidth")
            val pageHeight = number("pageHeight")
            require(pageWidth.isFinite() && pageWidth > 0f)
            require(pageHeight.isFinite() && pageHeight > 0f)

            val lines = root.getValue("lines").jsonArray.mapNotNull { element ->
                runCatching {
                    val item = element.jsonObject
                    val text = item.getValue("text").jsonPrimitive.content.trimEnd()
                    if (text.isBlank()) return@runCatching null
                    fun itemNumber(key: String, fallback: Float? = null): Float =
                        item[key]?.jsonPrimitive?.doubleOrNull?.toFloat() ?: requireNotNull(fallback)

                    val left = itemNumber("left")
                    val top = itemNumber("top")
                    val width = itemNumber("width")
                    val height = itemNumber("height")
                    val fontSize = itemNumber("fontSize", height)
                    if (
                        left.isFinite() && top.isFinite() &&
                        width.isFinite() && height.isFinite() &&
                        fontSize.isFinite() && width > 0f && height > 0f
                    ) {
                        PdfPageTextLine(text, left, top, width, height, fontSize.coerceAtLeast(0f))
                    } else null
                }.getOrNull()
            }
            val rotation = root["rotation"]?.jsonPrimitive?.intOrNull ?: 0
            PdfPageTextLayout(pageWidth, pageHeight, rotation, lines)
        }.getOrNull()
    }
}
