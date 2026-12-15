package org.keynote.android.core

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

/**
 * Read-only parser for the textual payload used by KeyNote NF 2.1.3.1.
 * Content blocks (notably RTF) are retained as their original bytes.
 * This parser does not yet serialize edited notebooks.
 */
object KntTextParser {
    data class Entry(
        val fields: MutableMap<String, String> = linkedMapOf(),
        var kind: String? = null,
        var rawContent: ByteArray = byteArrayOf()
    )

    data class Note(
        var gid: Int = -1,
        var name: String = "",
        var alias: String = "",
        val fields: MutableMap<String, String> = linkedMapOf(),
        val entries: MutableList<Entry> = mutableListOf()
    )

    data class TreeNode(
        var nodeGid: Int = -1,
        var noteGid: Int = -1,
        var nodeId: Int = 0,
        var level: Int = 0,
        val fields: MutableMap<String, String> = linkedMapOf()
    )

    data class Folder(
        var name: String = "",
        var folderId: Int = -1,
        val fields: MutableMap<String, String> = linkedMapOf(),
        val nodes: MutableList<TreeNode> = mutableListOf(),
        var declaredNodeCount: Int? = null
    )

    data class EmbeddedImage(
        val id: Int,
        val fileName: String,
        val bytes: ByteArray
    )

    data class Notebook(
        val originalPayload: ByteArray,
        val headerLines: List<ByteArray>,
        val notes: List<Note>,
        val folders: List<Folder>,
        val trailingSections: List<ByteArray>,
        val embeddedImages: List<EmbeddedImage>
    ) {
        fun validate(): List<String> {
            val errors = mutableListOf<String>()
            val noteIds = notes.map { it.gid }
            if (noteIds.size != noteIds.toSet().size) errors += "Duplicate note global IDs"
            val folderIds = folders.map { it.folderId }
            if (folderIds.size != folderIds.toSet().size) errors += "Duplicate folder IDs"
            val nodeIds = folders.flatMap { f -> f.nodes.map { it.nodeGid } }
            if (nodeIds.size != nodeIds.toSet().size) errors += "Duplicate global tree-node IDs"
            val validNoteIds = noteIds.toSet()
            folders.forEach { folder ->
                if (folder.declaredNodeCount != null && folder.declaredNodeCount != folder.nodes.size) {
                    errors += "${folder.name}: declared ${folder.declaredNodeCount} nodes, parsed ${folder.nodes.size}"
                }
                folder.nodes.forEach { node ->
                    if (node.noteGid !in validNoteIds) errors += "${folder.name}: node ${node.nodeGid} references missing note ${node.noteGid}"
                }
            }
            return errors
        }

        val treeNodeCount: Int get() = folders.sumOf { it.nodes.size }
        val entryCount: Int get() = notes.sumOf { it.entries.size }
        val rtfEntryCount: Int get() = notes.sumOf { n -> n.entries.count { it.kind == "rtf" } }
        val pictureMarkerCount: Int get() = countOccurrences(originalPayload, "\\pict".toByteArray(StandardCharsets.US_ASCII))
        val embeddedImageCount: Int get() = embeddedImages.size
        val maxTreeDepth: Int get() = folders.flatMap { it.nodes }.maxOfOrNull { it.level } ?: 0
    }

    private enum class Section { HEADER, NOTES, FOLDERS, TRAILING }

    fun parse(payload: ByteArray): Notebook {
        val lines = splitLines(payload)
        val notes = mutableListOf<Note>()
        val folders = mutableListOf<Folder>()
        val header = mutableListOf<ByteArray>()
        val trailing = mutableListOf<ByteArray>()
        var section = Section.HEADER
        var note: Note? = null
        var entry: Entry? = null
        var entryContent = ByteArrayOutputStream()
        var folder: Folder? = null
        var node: TreeNode? = null
        var inContent = false
        var lastLevel = 0

        fun finishEntry() {
            val e = entry
            if (e != null && note != null) {
                e.rawContent = entryContent.toByteArray()
                note!!.entries += e
            }
            entryContent.reset()
            entry = null
            inContent = false
        }
        fun finishNote() {
            finishEntry()
            note?.let { notes += it }
            note = null
        }
        fun finishNode() {
            val n = node
            if (n != null && folder != null) folder!!.nodes += n
            node = null
        }
        fun finishFolder() {
            finishNode()
            folder?.let { folders += it }
            folder = null
        }

        for (rawLine in lines) {
            val line = stripLineEnding(rawLine)
            if (section == Section.HEADER && line.contentEquals(ASTERISK)) {
                section = Section.NOTES
                note = Note()
                continue
            }
            if (section == Section.HEADER) {
                header += rawLine
                continue
            }
            if (line.contentEquals(ASTERISK) && section == Section.NOTES) {
                finishNote(); note = Note(); continue
            }
            if (line.contentEquals(PLUS) && section == Section.NOTES) {
                finishNote(); section = Section.FOLDERS; folder = Folder(); lastLevel = 0; continue
            }
            if (line.contentEquals(BK) || line.contentEquals(SECTION_S) || line.contentEquals(PERCENT_PERCENT)) {
                finishNote(); finishFolder(); section = Section.TRAILING; trailing += rawLine; continue
            }
            if (section == Section.TRAILING) { trailing += rawLine; continue }

            if (section == Section.NOTES) {
                if (line.contentEquals(DOT)) { finishEntry(); entry = Entry(); entryContent.reset(); continue }
                if ((line.contentEquals(COLON) || line.contentEquals(GREATER)) && entry != null) {
                    entry!!.kind = if (line.contentEquals(COLON)) "rtf" else "text"
                    inContent = true
                    continue
                }
                if (inContent && entry != null) {
                    entryContent.write(rawLine)
                    continue
                }
                val pair = splitField(line) ?: continue
                val key = decode(pair.first); val value = decode(pair.second)
                note?.let {
                    it.fields[key] = value
                    when (key) {
                        "GI" -> it.gid = value.toInt()
                        "ND" -> it.name = value
                        "AL" -> it.alias = value
                    }
                }
                entry?.fields?.set(key, value)
                continue
            }

            if (section == Section.FOLDERS) {
                if (line.contentEquals(PLUS)) { finishFolder(); folder = Folder(); lastLevel = 0; continue }
                if (line.contentEquals(MINUS)) { finishNode(); node = TreeNode(level = lastLevel); continue }
                val pair = splitField(line) ?: continue
                val key = decode(pair.first); val value = decode(pair.second)
                if (node != null) {
                    val current = node!!
                    current.fields[key] = value
                    when (key) {
                        "gi" -> { current.nodeGid = value.toInt(); current.noteGid = value.toInt() }
                        "GI" -> current.noteGid = value.toInt()
                        "DI" -> current.nodeId = value.toInt()
                        "LV" -> { lastLevel = value.toInt(); current.level = lastLevel }
                    }
                } else if (folder != null) {
                    val current = folder!!
                    current.fields[key] = value
                    when (key) {
                        "NN" -> current.name = value
                        "ID" -> current.folderId = value.toInt()
                        "n:" -> current.declaredNodeCount = value.toInt()
                    }
                }
            }
        }
        finishNote(); finishFolder()
        return Notebook(
            originalPayload = payload.copyOf(),
            headerLines = header,
            notes = notes,
            folders = folders,
            trailingSections = trailing,
            embeddedImages = extractEmbeddedImages(payload)
        )
    }

    /**
     * KeyNote NF stores linked images after the %EI marker. Each EI record gives
     * the image ID, original filename, and exact byte length, followed by the
     * binary image and ##END_IMAGE##. Read by byte length so JPEG line feeds do
     * not interfere with extraction.
     */
    private fun extractEmbeddedImages(payload: ByteArray): List<EmbeddedImage> {
        val marker = "%EI\r\n".toByteArray(StandardCharsets.US_ASCII)
        val markerLf = "%EI\n".toByteArray(StandardCharsets.US_ASCII)
        val endMarker = "##END_IMAGE##".toByteArray(StandardCharsets.US_ASCII)
        val markerStart = findSequence(payload, marker).let {
            if (it >= 0) it to marker.size else {
                val lf = findSequence(payload, markerLf)
                if (lf >= 0) lf to markerLf.size else return emptyList()
            }
        }
        var cursor = markerStart.first + markerStart.second
        val images = mutableListOf<EmbeddedImage>()

        while (cursor < payload.size) {
            val lineEnd = findByte(payload, 10.toByte(), cursor)
            if (lineEnd < 0) break
            val line = payload.copyOfRange(cursor, lineEnd)
                .toString(StandardCharsets.UTF_8).trimEnd('\r')
            cursor = lineEnd + 1
            if (line == "%%" || line.isEmpty()) break
            if (!line.startsWith("EI=")) continue

            val fields = line.substring(3).split('|', limit = 3)
            if (fields.size != 3) break
            val imageId = fields[0].toIntOrNull() ?: break
            val fileName = fields[1]
            val byteCount = fields[2].toIntOrNull() ?: break
            if (byteCount < 0 || byteCount > payload.size - cursor) break

            val imageEnd = cursor + byteCount
            val imageBytes = payload.copyOfRange(cursor, imageEnd)
            var endMarkerStart = imageEnd
            while (endMarkerStart < payload.size &&
                (payload[endMarkerStart] == 10.toByte() || payload[endMarkerStart] == 13.toByte())) {
                endMarkerStart++
            }
            if (!matchesAt(payload, endMarker, endMarkerStart)) break

            images += EmbeddedImage(imageId, fileName, imageBytes)
            cursor = endMarkerStart + endMarker.size
            while (cursor < payload.size &&
                (payload[cursor] == 10.toByte() || payload[cursor] == 13.toByte())) {
                cursor++
            }
        }
        return images
    }

    private fun findSequence(haystack: ByteArray, needle: ByteArray): Int {
        if (needle.isEmpty() || haystack.size < needle.size) return -1
        for (i in 0..haystack.size - needle.size) {
            if (matchesAt(haystack, needle, i)) return i
        }
        return -1
    }

    private fun matchesAt(haystack: ByteArray, needle: ByteArray, offset: Int): Boolean {
        if (offset < 0 || offset + needle.size > haystack.size) return false
        for (i in needle.indices) if (haystack[offset + i] != needle[i]) return false
        return true
    }

    private fun findByte(bytes: ByteArray, value: Byte, start: Int): Int {
        for (i in start until bytes.size) if (bytes[i] == value) return i
        return -1
    }

    private fun splitLines(bytes: ByteArray): List<ByteArray> {
        val out = mutableListOf<ByteArray>()
        var start = 0
        var i = 0
        while (i < bytes.size) {
            if (bytes[i] == 10.toByte()) {
                out += bytes.copyOfRange(start, i + 1)
                start = i + 1
            }
            i++
        }
        if (start < bytes.size) out += bytes.copyOfRange(start, bytes.size)
        return out
    }

    private fun stripLineEnding(line: ByteArray): ByteArray {
        var end = line.size
        while (end > 0 && (line[end - 1] == 10.toByte() || line[end - 1] == 13.toByte())) end--
        return line.copyOfRange(0, end)
    }

    private fun splitField(line: ByteArray): Pair<ByteArray, ByteArray>? {
        val idx = line.indexOf(61.toByte())
        if (idx < 0) return null
        return line.copyOfRange(0, idx) to line.copyOfRange(idx + 1, line.size)
    }

    private fun decode(bytes: ByteArray): String = StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()

    private fun countOccurrences(haystack: ByteArray, needle: ByteArray): Int {
        if (needle.isEmpty() || haystack.size < needle.size) return 0
        var count = 0; var i = 0
        while (i <= haystack.size - needle.size) {
            var match = true
            for (j in needle.indices) if (haystack[i + j] != needle[j]) { match = false; break }
            if (match) { count++; i += needle.size } else i++
        }
        return count
    }

    private val ASTERISK = byteArrayOf('%'.code.toByte(), '*'.code.toByte())
    private val PLUS = byteArrayOf('%'.code.toByte(), '+'.code.toByte())
    private val MINUS = byteArrayOf('%'.code.toByte(), '-'.code.toByte())
    private val DOT = byteArrayOf('%'.code.toByte(), '.'.code.toByte())
    private val COLON = byteArrayOf('%'.code.toByte(), ':'.code.toByte())
    private val GREATER = byteArrayOf('%'.code.toByte(), '>'.code.toByte())
    private val BK = "%BK".toByteArray(StandardCharsets.US_ASCII)
    private val SECTION_S = "%S".toByteArray(StandardCharsets.US_ASCII)
    private val PERCENT_PERCENT = "%%".toByteArray(StandardCharsets.US_ASCII)
}
