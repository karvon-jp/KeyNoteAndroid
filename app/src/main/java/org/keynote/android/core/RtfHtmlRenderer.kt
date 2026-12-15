package org.keynote.android.core

import java.nio.charset.Charset
import java.nio.charset.StandardCharsets

/** Converts the common RTF formatting used by KeyNote notes into safe, local HTML for display. */
object RtfHtmlRenderer {
    private val windows1252: Charset = Charset.forName("windows-1252")
    private val ignoredDestinations = setOf(
        "fonttbl", "colortbl", "stylesheet", "info", "generator", "pict", "object",
        "header", "headerl", "headerr", "footer", "footerl", "footerr", "filetbl",
        "listtable", "listoverridetable", "revtbl", "xmlnstbl", "themedata", "datastore",
        "latentstyles", "rsidtbl", "protusertbl", "colorschememapping"
    )

    private data class Style(
        var bold: Boolean = false,
        var italic: Boolean = false,
        var underline: Boolean = false,
        var strike: Boolean = false,
        var fontSizeHalfPoints: Int = 20,
        var foreground: String? = null,
        var highlight: String? = null,
        var hidden: Boolean = false,
        var superSub: String? = null
    )

    fun renderNote(
        note: KntTextParser.Note,
        embeddedImages: List<KntTextParser.EmbeddedImage> = emptyList()
    ): String {
        val body = buildString {
            note.entries.forEach { entry ->
                if (entry.rawContent.isNotEmpty()) {
                    val rendered = when (entry.kind) {
                        "rtf" -> renderRtf(entry.rawContent, embeddedImages)
                        "text" -> "<div>${escape(decodeText(entry.rawContent)).replace("\r\n", "<br>").replace("\n", "<br>")}</div>"
                        else -> ""
                    }
                    if (rendered.isNotBlank()) append(rendered).append("<div class=\"entry-gap\"></div>")
                }
            }
        }
        return """
            <!doctype html><html><head><meta name="viewport" content="width=device-width, initial-scale=1.0">
            <style>
              body { font-family: sans-serif; font-size: 16px; line-height: 1.45; color: #202124; margin: 8px; overflow-wrap: anywhere; }
              p { margin: 0 0 0.55em 0; }
              .entry-gap { height: 8px; }
              img { max-width: 100%; height: auto; }
            </style></head><body>$body</body></html>
        """.trimIndent()
    }

    private fun renderRtf(
        bytes: ByteArray,
        embeddedImages: List<KntTextParser.EmbeddedImage>
    ): String {
        val originalSource = bytes.toString(StandardCharsets.ISO_8859_1)
        val (source, imageHtml) = replaceImageFields(originalSource, embeddedImages)
        val colors = parseColors(source)
        val codePage = Regex("""\\ansicpg(\d+)""").find(source)?.groupValues?.get(1)?.toIntOrNull()
        val rtfCharset = when (codePage) {
            // Android reliably provides Shift_JIS; the Windows-31J alias is not
            // available on every Android charset provider.
            932 -> Charset.forName("Shift_JIS")
            65001 -> StandardCharsets.UTF_8
            null -> if (Regex("""\\fcharset128""").containsMatchIn(source)) {
                Charset.forName("Shift_JIS")
            } else windows1252
            // Avoid constructing unsupported or malformed "windows-..." names.
            else -> windows1252
        }
        val out = StringBuilder()
        val text = StringBuilder()
        val stack = ArrayDeque<Style>()
        var style = Style()
        var i = 0
        var skipDepth = 0
        var unicodeFallback = 1

        fun flush() {
            if (text.isEmpty()) return
            if (!style.hidden) {
                val css = buildList {
                    if (style.bold) add("font-weight:bold")
                    if (style.italic) add("font-style:italic")
                    val decorations = buildList {
                        if (style.underline) add("underline")
                        if (style.strike) add("line-through")
                    }
                    if (decorations.isNotEmpty()) add("text-decoration:${decorations.joinToString(" ")}")
                    if (style.fontSizeHalfPoints > 0) add("font-size:${style.fontSizeHalfPoints / 2.0}pt")
                    style.foreground?.let { add("color:$it") }
                    style.highlight?.let { add("background-color:$it") }
                }.joinToString(";")
                val content = escape(text.toString())
                if (style.superSub == "super") out.append("<sup>")
                if (style.superSub == "sub") out.append("<sub>")
                if (css.isNotEmpty()) out.append("<span style=\"").append(css).append("\">").append(content).append("</span>")
                else out.append(content)
                if (style.superSub == "super") out.append("</sup>")
                if (style.superSub == "sub") out.append("</sub>")
            }
            text.setLength(0)
        }

        fun appendBreak() { flush(); out.append("<br>") }
        fun isDestinationAt(index: Int): Boolean {
            var p = index + 1
            while (p < source.length && source[p].isWhitespace()) p++
            if (p < source.length && source[p] == '\\') {
                p++
                if (p < source.length && source[p] == '*') {
                    p++
                    if (p < source.length && source[p] == '\\') p++
                }
                val start = p
                while (p < source.length && source[p].isLetter()) p++
                val word = source.substring(start, p)
                return word in ignoredDestinations || word.startsWith("\u0000")
            }
            return false
        }

        while (i < source.length) {
            val ch = source[i]
            if (skipDepth > 0) {
                if (ch == '{') skipDepth++
                if (ch == '}') skipDepth--
                i++
                continue
            }
            when (ch) {
                '{' -> {
                    if (isDestinationAt(i)) {
                        skipDepth = 1
                    } else {
                        flush()
                        stack.add(style.copy())
                    }
                    i++
                }
                '}' -> {
                    flush()
                    if (stack.isNotEmpty()) style = stack.removeLast()
                    i++
                }
                '\\' -> {
                    if (i + 1 >= source.length) { i++; continue }
                    val next = source[i + 1]
                    when {
                        next == '\\' || next == '{' || next == '}' -> { text.append(next); i += 2 }
                        next == '~' -> { text.append('\u00a0'); i += 2 }
                        next == '_' -> { text.append('\u2011'); i += 2 }
                        next == '-' -> { text.append('\u00ad'); i += 2 }
                        next == 39.toChar() && i + 3 < source.length -> {
                            // Decode adjacent RTF hex escapes together; Japanese CP932 is multibyte.
                            val escapedBytes = java.io.ByteArrayOutputStream()
                            var p = i
                            while (p + 3 < source.length && source[p] == '\\' && source[p + 1] == '\'') {
                                val value = source.substring(p + 2, p + 4).toIntOrNull(16) ?: break
                                escapedBytes.write(value)
                                p += 4
                            }
                            if (escapedBytes.size() > 0) text.append(escapedBytes.toByteArray().toString(rtfCharset))
                            i = p
                        }
                        next == '*' -> { i += 2 }
                        next == '\n' || next == '\r' -> { i += 2 }
                        next.isLetter() -> {
                            var p = i + 1
                            while (p < source.length && source[p].isLetter()) p++
                            val word = source.substring(i + 1, p)
                            val numberStart = p
                            if (p < source.length && (source[p] == '-' || source[p].isDigit())) {
                                if (source[p] == '-') p++
                                while (p < source.length && source[p].isDigit()) p++
                            }
                            val parameter = if (p > numberStart) source.substring(numberStart, p).toIntOrNull() else null
                            if (p < source.length && source[p] == ' ') p++
                            when (word) {
                                "par", "line", "page" -> appendBreak()
                                "tab" -> text.append("\t")
                                "b" -> { flush(); style.bold = parameter != 0 }
                                "i" -> { flush(); style.italic = parameter != 0 }
                                "ul", "uld", "ulw", "uldb" -> { flush(); style.underline = parameter != 0 }
                                "ulnone", "ul0" -> { flush(); style.underline = false }
                                "strike" -> { flush(); style.strike = parameter != 0 }
                                "fs" -> { flush(); parameter?.let { style.fontSizeHalfPoints = it.coerceIn(8, 144) } }
                                "cf" -> { flush(); style.foreground = colors.getOrNull(parameter ?: -1) }
                                "highlight", "chcbpat" -> { flush(); style.highlight = colors.getOrNull(parameter ?: -1) }
                                "plain", "pard" -> { flush(); style.bold = false; style.italic = false; style.underline = false; style.strike = false; style.foreground = null; style.highlight = null; style.hidden = false; style.superSub = null; if (word == "plain") style.fontSizeHalfPoints = 20 }
                                "v" -> { flush(); style.hidden = parameter != 0 }
                                "super" -> { flush(); style.superSub = "super" }
                                "sub" -> { flush(); style.superSub = "sub" }
                                "nosupersub" -> { flush(); style.superSub = null }
                                "uc" -> unicodeFallback = (parameter ?: 1).coerceIn(0, 8)
                                "u" -> {
                                    flush()
                                    val code = parameter ?: 0
                                    text.append(code.toChar())
                                    var consumed = 0
                                    while (consumed < unicodeFallback && p < source.length) {
                                        if (source[p] == '\\' && p + 3 < source.length && source[p + 1] == '\'') p += 4
                                        else if (source[p] == '\\' && p + 1 < source.length) p += 2
                                        else p++
                                        consumed++
                                    }
                                }
                                "emdash" -> text.append('\u2014')
                                "endash" -> text.append('\u2013')
                                "bullet" -> text.append('\u2022')
                                "lquote" -> text.append('\u2018')
                                "rquote" -> text.append('\u2019')
                                "ldblquote" -> text.append('\u201c')
                                "rdblquote" -> text.append('\u201d')
                                "bin" -> { val count = (parameter ?: 0).coerceAtLeast(0); i = (p + count).coerceAtMost(source.length); continue }
                            }
                            i = p
                        }
                        else -> { i += 2 }
                    }
                }
                '\r', '\n' -> { i++ }
                else -> { text.append(ch); i++ }
            }
        }
        flush()
        var rendered = out.toString()
        imageHtml.forEach { (marker, html) -> rendered = rendered.replace(marker, html) }
        return rendered
    }

    /** Replace KeyNote's image hyperlink fields with safe placeholders before parsing RTF. */
    private fun replaceImageFields(
        source: String,
        embeddedImages: List<KntTextParser.EmbeddedImage>
    ): Pair<String, Map<String, String>> {
        if (embeddedImages.isEmpty()) return source to emptyMap()
        val imagesById = embeddedImages.associateBy { it.id }
        val hyperlinkPattern = Regex("""HYPERLINK\s+"img:(\d+),(\d+),(\d+)""")
        val result = StringBuilder()
        val replacements = linkedMapOf<String, String>()
        var searchFrom = 0
        var markerNumber = 0

        while (searchFrom < source.length) {
            val fieldStart = source.indexOf("{\\field", searchFrom)
            if (fieldStart < 0) break
            var cursor = fieldStart
            var depth = 0
            var fieldEnd = -1
            while (cursor < source.length) {
                val ch = source[cursor]
                if (ch == '\\') {
                    cursor = (cursor + 2).coerceAtMost(source.length)
                    continue
                }
                if (ch == '{') depth++
                if (ch == '}') {
                    depth--
                    if (depth == 0) {
                        fieldEnd = cursor + 1
                        break
                    }
                }
                cursor++
            }
            if (fieldEnd < 0) break

            val field = source.substring(fieldStart, fieldEnd)
            val link = hyperlinkPattern.find(field)
            val imageId = link?.groupValues?.get(1)?.toIntOrNull()
            val image = imageId?.let { imagesById[it] }
            if (link != null && image != null) {
                val width = link.groupValues[2].toIntOrNull()?.coerceAtLeast(1) ?: 1
                val height = link.groupValues[3].toIntOrNull()?.coerceAtLeast(1) ?: 1
                val alt = Regex("""\\fldrslt\s*\{([^{}]*)\}""")
                    .find(field)?.groupValues?.get(1)?.trim().orEmpty().ifBlank { image.fileName }
                val mime = when {
                    image.bytes.size >= 8 && image.bytes.copyOfRange(0, 8).contentEquals(
                        byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)
                    ) -> "image/png"
                    image.bytes.size >= 3 && image.bytes[0] == 0xff.toByte() &&
                        image.bytes[1] == 0xd8.toByte() && image.bytes[2] == 0xff.toByte() -> "image/jpeg"
                    image.bytes.size >= 6 && String(image.bytes, 0, 3, StandardCharsets.US_ASCII) == "GIF" -> "image/gif"
                    image.bytes.size >= 12 && String(image.bytes, 0, 4, StandardCharsets.US_ASCII) == "RIFF" &&
                        String(image.bytes, 8, 4, StandardCharsets.US_ASCII) == "WEBP" -> "image/webp"
                    else -> "application/octet-stream"
                }
                val encoded = android.util.Base64.encodeToString(image.bytes, android.util.Base64.NO_WRAP)
                val marker = "KEYNOTEIMAGE${markerNumber++}PLACEHOLDER"
                val html = "<img src=\"data:$mime;base64,$encoded\" alt=\"${escape(alt)}\" width=\"$width\" height=\"$height\">"
                result.append(source, searchFrom, fieldStart).append(marker)
                replacements[marker] = html
            } else {
                result.append(source, searchFrom, fieldEnd)
            }
            searchFrom = fieldEnd
        }
        result.append(source, searchFrom, source.length)
        return result.toString() to replacements
    }

    private fun parseColors(rtf: String): List<String?> {
        val match = Regex("\\\\colortbl([^}]*)\\}").find(rtf) ?: return listOf(null)
        val entries = match.groupValues[1].split(';')
        return entries.map { entry ->
            val red = Regex("\\\\red(\\d+)").find(entry)?.groupValues?.get(1)?.toIntOrNull()
            val green = Regex("\\\\green(\\d+)").find(entry)?.groupValues?.get(1)?.toIntOrNull()
            val blue = Regex("\\\\blue(\\d+)").find(entry)?.groupValues?.get(1)?.toIntOrNull()
            if (red == null || green == null || blue == null) null
            else "rgb(${red.coerceIn(0, 255)},${green.coerceIn(0, 255)},${blue.coerceIn(0, 255)})"
        }
    }

    private fun decodeText(bytes: ByteArray): String = try {
        StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
    } catch (_: Exception) {
        bytes.toString(windows1252)
    }

    private fun escape(value: String): String = value
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&#39;")
}
