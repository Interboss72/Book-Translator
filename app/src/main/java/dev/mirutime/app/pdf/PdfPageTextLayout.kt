package dev.mirutime.app.pdf

import org.json.JSONObject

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
    companion object {
        fun fromJson(json: String): PdfPageTextLayout? = runCatching {
            val root = JSONObject(json)
            val pageWidth = root.getDouble("pageWidth").toFloat()
            val pageHeight = root.getDouble("pageHeight").toFloat()
            require(pageWidth.isFinite() && pageWidth > 0f)
            require(pageHeight.isFinite() && pageHeight > 0f)
            val source = root.getJSONArray("lines")
            val lines = buildList {
                for (index in 0 until source.length()) {
                    val item = source.getJSONObject(index)
                    val text = item.optString("text").trimEnd()
                    if (text.isBlank()) continue
                    val left = item.getDouble("left").toFloat()
                    val top = item.getDouble("top").toFloat()
                    val width = item.getDouble("width").toFloat()
                    val height = item.getDouble("height").toFloat()
                    val fontSize = item.optDouble("fontSize", height.toDouble()).toFloat()
                    if (
                        left.isFinite() && top.isFinite() &&
                        width.isFinite() && height.isFinite() &&
                        fontSize.isFinite() && width > 0f && height > 0f
                    ) {
                        add(PdfPageTextLine(text, left, top, width, height, fontSize.coerceAtLeast(0f)))
                    }
                }
            }
            PdfPageTextLayout(
                pageWidth = pageWidth,
                pageHeight = pageHeight,
                rotation = root.optInt("rotation", 0),
                lines = lines,
            )
        }.getOrNull()
    }
}
