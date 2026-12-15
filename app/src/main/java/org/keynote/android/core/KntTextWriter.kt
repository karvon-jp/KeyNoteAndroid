package org.keynote.android.core

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

/**
 * Conservative, loss-preserving editor for decrypted KeyNote NF 2.1.3.1 payloads.
 *
 * This first writer operation replaces an existing note's ND (name) field only.
 * It copies every other byte verbatim, including RTF bodies, folder settings,
 * bookmarks, image state, and embedded image data.
 */
object KntTextWriter {
    data class EditResult(val payload: ByteArray, val changedNoteGid: Int)
    data class AddNoteResult(val payload: ByteArray, val noteGid: Int, val nodeGid: Int, val folderId: Int)

    /**
     * Replace one note title. The title is UTF-8 encoded, matching KeyNote's
     * CheckSaveAsUTF8 behavior for non-ANSI titles. CR/LF and NUL are rejected
     * because they cannot safely be represented in a single KeyNote field.
     */
    fun replaceNoteName(payload: ByteArray, noteGid: Int, newName: String): EditResult {
        require(newName.isNotEmpty()) { "Note title cannot be empty" }
        require(newName.none { it == '\r' || it == '\n' || it == '\u0000' }) {
            "Note title cannot contain line breaks or NUL"
        }

        val lines = scanLines(payload)
        var inNotes = false
        var currentNoteGid: Int? = null
        var beforeEntry = true
        var targetStart = -1
        var targetEnd = -1
        var matches = 0

        for (line in lines) {
            val content = payload.copyOfRange(line.start, line.contentEnd)
            if (!inNotes) {
                if (content.contentEquals(MARK_NOTE)) {
                    inNotes = true
                    currentNoteGid = null
                    beforeEntry = true
                }
                continue
            }

            if (content.contentEquals(MARK_NOTE)) {
                currentNoteGid = null
                beforeEntry = true
                continue
            }
            if (content.contentEquals(MARK_FOLDER) || content.contentEquals(MARK_BOOKMARK) ||
                content.contentEquals(MARK_SECTION) || content.contentEquals(MARK_EOF)) {
                break
            }
            if (content.contentEquals(MARK_ENTRY)) {
                beforeEntry = false
                continue
            }
            if (!beforeEntry) continue

            val equals = content.indexOf(EQUALS)
            if (equals <= 0) continue
            val key = content.copyOfRange(0, equals).toString(StandardCharsets.US_ASCII)
            val value = content.copyOfRange(equals + 1, content.size)
            when (key) {
                "GI" -> currentNoteGid = value.toString(StandardCharsets.US_ASCII).toIntOrNull()
                "ND" -> if (currentNoteGid == noteGid) {
                    targetStart = line.start + equals + 1
                    targetEnd = line.contentEnd
                    matches++
                }
            }
        }

        require(matches == 1) {
            if (matches == 0) "Note $noteGid or its title field was not found"
            else "Note $noteGid has multiple title fields; refusing ambiguous edit"
        }

        val encodedName = newName.toByteArray(StandardCharsets.UTF_8)
        val out = ByteArrayOutputStream(payload.size - (targetEnd - targetStart) + encodedName.size)
        out.write(payload, 0, targetStart)
        out.write(encodedName)
        out.write(payload, targetEnd, payload.size - targetEnd)
        return EditResult(out.toByteArray(), noteGid)
    }


    data class ReplaceRtfResult(
        val payload: ByteArray,
        val noteGid: Int,
        val entryIndex: Int,
        val oldContentLength: Int,
        val newContentLength: Int
    )

    /**
     * Replace the raw RTF body of one existing RTF entry.
     *
     * The caller supplies a complete RTF document (including its outer braces).
     * The writer changes only the selected entry's content bytes; note metadata,
     * other entries, folder trees, bookmarks, and embedded data in other entries
     * remain byte-for-byte unchanged. A CRLF is appended when the supplied RTF
     * has no final line ending, matching the line-oriented KNT payload format.
     */
    fun replaceRtfEntry(
        payload: ByteArray,
        noteGid: Int,
        entryIndex: Int,
        rtfDocument: ByteArray
    ): ReplaceRtfResult {
        require(entryIndex >= 0) { "Entry index must be non-negative" }
        require(rtfDocument.isNotEmpty()) { "RTF document cannot be empty" }
        require(rtfDocument.none { it == 0.toByte() }) { "RTF document cannot contain NUL bytes" }
        val rtfText = rtfDocument.toString(StandardCharsets.UTF_8).trimStart()
        require(rtfText.startsWith("{\\rtf")) { "Replacement must be a complete RTF document" }
        require(rtfText.trimEnd().endsWith("}")) { "RTF document must end with a closing brace" }

        val parsedBefore = KntTextParser.parse(payload)
        require(parsedBefore.validate().isEmpty()) {
            "Refusing to edit structurally invalid notebook: ${parsedBefore.validate().joinToString()}"
        }
        val note = parsedBefore.notes.singleOrNull { it.gid == noteGid }
            ?: error("Note $noteGid was not found uniquely")
        val entry = note.entries.getOrNull(entryIndex) ?: error("Entry $entryIndex not found in note $noteGid")
        require(entry.kind == "rtf") { "Entry $entryIndex in note $noteGid is not an RTF entry" }

        val lines = scanLines(payload)
        var inNotes = false
        var currentNoteGid: Int? = null
        var currentEntryIndex = -1
        var contentStart = -1
        var contentEnd = -1
        var awaitingContent = false

        for (line in lines) {
            val c = payload.copyOfRange(line.start, line.contentEnd)
            if (!inNotes) {
                if (c.contentEquals(MARK_NOTE)) {
                    inNotes = true
                    currentNoteGid = null
                    currentEntryIndex = -1
                }
                continue
            }
            if (c.contentEquals(MARK_FOLDER) || c.contentEquals(MARK_BOOKMARK) ||
                c.contentEquals(MARK_SECTION) || c.contentEquals(MARK_EOF)) {
                if (contentStart >= 0 && contentEnd < 0) contentEnd = line.start
                break
            }
            if (c.contentEquals(MARK_NOTE)) {
                if (contentStart >= 0 && contentEnd < 0) contentEnd = line.start
                currentNoteGid = null
                currentEntryIndex = -1
                awaitingContent = false
                continue
            }
            if (c.contentEquals(MARK_ENTRY)) {
                if (contentStart >= 0 && contentEnd < 0) contentEnd = line.start
                currentEntryIndex++
                awaitingContent = currentNoteGid == noteGid && currentEntryIndex == entryIndex
                continue
            }
            if (awaitingContent && (c.contentEquals(RTF_CONTENT_MARKER) || c.contentEquals(TEXT_CONTENT_MARKER))) {
                require(c.contentEquals(RTF_CONTENT_MARKER)) { "Selected entry is not marked as RTF in the payload" }
                contentStart = line.end
                awaitingContent = false
                continue
            }
            if (currentNoteGid == noteGid && currentEntryIndex == entryIndex && contentStart < 0) {
                val eq = c.indexOf(EQUALS)
                if (eq > 0) {
                    val key = c.copyOfRange(0, eq).toString(StandardCharsets.US_ASCII)
                    if (key == "GI") currentNoteGid = c.copyOfRange(eq + 1, c.size)
                        .toString(StandardCharsets.US_ASCII).toIntOrNull()
                }
            } else if (currentNoteGid == null && currentEntryIndex == -1) {
                val eq = c.indexOf(EQUALS)
                if (eq > 0) {
                    val key = c.copyOfRange(0, eq).toString(StandardCharsets.US_ASCII)
                    if (key == "GI") currentNoteGid = c.copyOfRange(eq + 1, c.size)
                        .toString(StandardCharsets.US_ASCII).toIntOrNull()
                }
            }
        }
        if (contentStart >= 0 && contentEnd < 0) contentEnd = payload.size
        require(contentStart >= 0 && contentEnd >= contentStart) {
            "Could not locate RTF body for note $noteGid entry $entryIndex"
        }

        val replacement = if (rtfDocument.lastOrNull() == LF) rtfDocument.copyOf()
            else rtfDocument + byteArrayOf(CR, LF)
        val out = ByteArrayOutputStream(payload.size - (contentEnd - contentStart) + replacement.size)
        out.write(payload, 0, contentStart)
        out.write(replacement)
        out.write(payload, contentEnd, payload.size - contentEnd)
        val result = out.toByteArray()

        val parsedAfter = KntTextParser.parse(result)
        val errors = parsedAfter.validate()
        require(errors.isEmpty()) { "RTF edit failed structural validation: ${errors.joinToString()}" }
        val afterNote = parsedAfter.notes.single { it.gid == noteGid }
        val afterEntry = afterNote.entries.getOrNull(entryIndex)
            ?: error("Edited RTF entry disappeared after parsing")
        require(afterEntry.kind == "rtf" && afterEntry.rawContent.contentEquals(replacement)) {
            "Edited RTF entry did not round-trip exactly through the parser"
        }
        // Ensure no other note or entry content was modified.
        parsedBefore.notes.forEach { oldNote ->
            val newNote = parsedAfter.notes.single { it.gid == oldNote.gid }
            require(oldNote.entries.size == newNote.entries.size) { "RTF edit changed entry count" }
            oldNote.entries.forEachIndexed { idx, oldEntry ->
                if (oldNote.gid != noteGid || idx != entryIndex) {
                    require(oldEntry.rawContent.contentEquals(newNote.entries[idx].rawContent)) {
                        "RTF edit unexpectedly changed note ${oldNote.gid}, entry $idx"
                    }
                }
            }
        }
        return ReplaceRtfResult(result, noteGid, entryIndex, contentEnd - contentStart, replacement.size)
    }

    data class AddEmbeddedImageResult(
        val payload: ByteArray,
        val noteGid: Int,
        val entryIndex: Int,
        val imageId: Int,
        val fileName: String,
        val width: Int,
        val height: Int
    )

    /**
     * Add a JPEG to an existing RTF note entry and to the notebook's %I/%EI
     * image store. Existing note content and image records are preserved.
     * Width and height are supplied by the caller after decoding the image.
     */
    fun addEmbeddedImage(
        payload: ByteArray,
        noteGid: Int,
        entryIndex: Int,
        fileName: String,
        imageBytes: ByteArray,
        width: Int,
        height: Int
    ): AddEmbeddedImageResult {
        require(fileName.isNotBlank() && fileName.none { it == '\r' || it == '\n' || it == '\u0000' || it == '|' }) {
            "Image filename is invalid"
        }
        require(width > 0 && height > 0) { "Image dimensions must be positive" }
        require(imageBytes.size >= 4 && imageBytes[0] == 0xFF.toByte() && imageBytes[1] == 0xD8.toByte()) {
            "Image must be JPEG data"
        }

        val before = KntTextParser.parse(payload)
        require(before.validate().isEmpty()) {
            "Refusing to edit structurally invalid notebook: ${before.validate().joinToString()}"
        }
        val selectedNote = before.notes.singleOrNull { it.gid == noteGid }
            ?: error("Note $noteGid was not found uniquely")
        val selectedEntry = selectedNote.entries.getOrNull(entryIndex)
            ?: error("Entry $entryIndex not found in note $noteGid")
        require(selectedEntry.kind == "rtf") { "Selected entry is not RTF" }
        require(before.embeddedImages.none { it.fileName.equals(fileName, ignoreCase = true) }) {
            "An embedded image already has the filename '$fileName'"
        }

        val imageSection = findImageSection(payload)
        val newImageId = imageSection.nextImageId
        val safeName = escapeRtfText(fileName)
        val imageField = ("\\par\r\n\\v\\'11I${newImageId}\\'12\\v0" +
            "{\\field{\\*\\fldinst{HYPERLINK \"img:${newImageId},${width},${height}\"}}" +
            "{\\fldrslt {$safeName}}}\\par\r\n").toByteArray(StandardCharsets.UTF_8)

        // Insert the new field immediately before the RTF document's final brace.
        val oldRtf = selectedEntry.rawContent.toString(StandardCharsets.UTF_8)
        val closeAt = oldRtf.trimEnd().lastIndexOf('}')
        require(closeAt > 0 && oldRtf.trimStart().startsWith("{\\rtf")) {
            "Selected RTF entry has no valid outer document braces"
        }
        val rtfWithImage = (oldRtf.substring(0, closeAt) + imageField.toString(StandardCharsets.UTF_8) +
            oldRtf.substring(closeAt)).toByteArray(StandardCharsets.UTF_8)
        val rtfEdited = replaceRtfEntry(payload, noteGid, entryIndex, rtfWithImage).payload

        // Add the PD metadata row and increment II in the %I table.
        val rtfLines = scanLines(rtfEdited)
        val table = findImageSection(rtfEdited)
        val patches = mutableListOf<BytePatch>()
        patches += BytePatch(table.countLine.start, table.countLine.contentEnd,
            "II=${newImageId + 1}".toByteArray(StandardCharsets.US_ASCII))
        val timestamp = System.currentTimeMillis() / 1000L
        val pdLine = "PD=$newImageId||$fileName|2|$width|$height|$timestamp||1|1||0\r\n"
            .toByteArray(StandardCharsets.UTF_8)
        patches += BytePatch(table.eiMarkerLine.start, table.eiMarkerLine.start, pdLine)

        // Append the binary EI record immediately before the notebook's %% terminator.
        val eofLine = rtfLines.lastOrNull { line ->
            rtfEdited.copyOfRange(line.start, line.contentEnd).contentEquals(MARK_EOF) && line.start > table.eiMarkerLine.start
        } ?: error("Notebook end marker after image section was not found")
        val imageRecord = ByteArrayOutputStream(imageBytes.size + fileName.length + 64).apply {
            write("EI=$newImageId|$fileName|${imageBytes.size}\r\n".toByteArray(StandardCharsets.UTF_8))
            write(imageBytes)
            write("\r\n##END_IMAGE##\r\n".toByteArray(StandardCharsets.US_ASCII))
        }.toByteArray()
        patches += BytePatch(eofLine.start, eofLine.start, imageRecord)

        val sorted = patches.sortedBy { it.start }
        for (i in 1 until sorted.size) require(sorted[i - 1].end <= sorted[i].start) {
            "Overlapping image-table edits; refusing to write"
        }
        val out = ByteArrayOutputStream(rtfEdited.size + pdLine.size + imageRecord.size + 32)
        var cursor = 0
        for (patch in sorted) {
            out.write(rtfEdited, cursor, patch.start - cursor)
            out.write(patch.replacement)
            cursor = patch.end
        }
        out.write(rtfEdited, cursor, rtfEdited.size - cursor)
        val result = out.toByteArray()

        val after = KntTextParser.parse(result)
        val errors = after.validate()
        require(errors.isEmpty()) { "Adding image failed notebook validation: ${errors.joinToString()}" }
        val added = after.embeddedImages.singleOrNull { it.id == newImageId }
            ?: error("New image record did not parse after writing")
        require(added.fileName == fileName && added.bytes.contentEquals(imageBytes)) {
            "New image data did not round-trip exactly"
        }
        val verifiedRtf = after.notes.single { it.gid == noteGid }.entries[entryIndex].rawContent.toString(StandardCharsets.UTF_8)
        require(verifiedRtf.contains("img:$newImageId,$width,$height")) {
            "New image reference was not retained in the RTF entry"
        }
        require(after.embeddedImages.size == before.embeddedImages.size + 1) {
            "Unexpected embedded image count after adding image"
        }
        return AddEmbeddedImageResult(result, noteGid, entryIndex, newImageId, fileName, width, height)
    }

    private data class BytePatch(val start: Int, val end: Int, val replacement: ByteArray)

    private data class ImageSection(
        val nextImageId: Int,
        val countLine: Line,
        val eiMarkerLine: Line
    )

    private fun findImageSection(payload: ByteArray): ImageSection {
        val lines = scanLines(payload)
        fun content(line: Line) = payload.copyOfRange(line.start, line.contentEnd)
        val imageMarkerIndex = lines.indexOfFirst { content(it).contentEquals("%I".toByteArray(StandardCharsets.US_ASCII)) }
        require(imageMarkerIndex >= 0) { "Notebook image table (%I) was not found" }
        val countLine = lines.drop(imageMarkerIndex + 1).firstOrNull { line ->
            content(line).let { it.size >= 3 && it.copyOfRange(0, 3).contentEquals("II=".toByteArray(StandardCharsets.US_ASCII)) }
        } ?: error("Image count (II=) was not found")
        val count = content(countLine).toString(StandardCharsets.US_ASCII).substringAfter("II=").toIntOrNull()
            ?: error("Image count (II=) is invalid")
        val eiMarker = lines.drop(imageMarkerIndex + 1).firstOrNull { content(it).contentEquals("%EI".toByteArray(StandardCharsets.US_ASCII)) }
            ?: error("Embedded image data marker (%EI) was not found")
        val existingIds = KntTextParser.parse(payload).embeddedImages.map { it.id }
        val nextId = maxOf(count, (existingIds.maxOrNull() ?: 0) + 1)
        return ImageSection(nextId, countLine, eiMarker)
    }

    private fun escapeRtfText(value: String): String = buildString {
        value.forEach { ch ->
            when (ch) {
                '\\' -> append("\\\\")
                '{' -> append("\\{")
                '}' -> append("\\}")
                else -> if (ch.code in 32..126) append(ch) else append("\\u${ch.code}?")
            }
        }
    }

    data class DeleteNoteResult(val payload: ByteArray, val deletedNoteGid: Int, val removedTreeNodes: Int)

    /**
     * Delete a note record and every folder-tree node that refers to it.
     * The operation is deliberately conservative: if a matching tree node has
     * descendant nodes immediately beneath it, deletion is refused rather than
     * silently reparenting or discarding those descendants.
     */
    fun deleteNote(payload: ByteArray, noteGid: Int): DeleteNoteResult {
        val before = KntTextParser.parse(payload)
        val beforeErrors = before.validate()
        require(beforeErrors.isEmpty()) { "Refusing to edit structurally invalid notebook: ${beforeErrors.joinToString()}" }
        require(before.notes.count { it.gid == noteGid } == 1) { "Note $noteGid not found uniquely" }

        data class Patch(val start: Int, val end: Int, val replacement: ByteArray)
        data class NodeBlock(val start: Int, val end: Int, val noteGid: Int, val level: Int)
        val patches = mutableListOf<Patch>()
        val lines = scanLines(payload)
        fun content(line: Line) = payload.copyOfRange(line.start, line.contentEnd)
        fun fieldInt(line: Line, key: String): Int? {
            val c = content(line)
            val prefix = "$key=".toByteArray(StandardCharsets.US_ASCII)
            if (c.size < prefix.size || !c.copyOfRange(0, prefix.size).contentEquals(prefix)) return null
            return c.copyOfRange(prefix.size, c.size).toString(StandardCharsets.US_ASCII).toIntOrNull()
        }

        // Locate and remove the note's complete record from the notes section.
        var inNotes = false
        var noteBlockStart = -1
        var noteBlockGid: Int? = null
        var noteRecordCount = 0
        for (i in lines.indices) {
            val c = content(lines[i])
            if (!inNotes) {
                if (c.contentEquals(MARK_NOTE)) { inNotes = true; noteBlockStart = lines[i].start; noteBlockGid = null }
                continue
            }
            if (c.contentEquals(MARK_NOTE) || c.contentEquals(MARK_FOLDER)) {
                if (noteBlockGid == noteGid) {
                    patches += Patch(noteBlockStart, lines[i].start, byteArrayOf())
                    noteRecordCount++
                }
                if (c.contentEquals(MARK_FOLDER)) break
                noteBlockStart = lines[i].start
                noteBlockGid = null
                continue
            }
            if (noteBlockGid == null && c.size > 3 && c.copyOfRange(0, 3).contentEquals("GI=".toByteArray(StandardCharsets.US_ASCII))) {
                noteBlockGid = c.copyOfRange(3, c.size).toString(StandardCharsets.US_ASCII).toIntOrNull()
            }
        }
        require(noteRecordCount == 1) { "Could not locate exactly one note record for GID $noteGid" }

        // Update the notebook-level note count.
        val noteCountLine = lines.firstOrNull { line -> content(line).let { it.size >= 3 && it.copyOfRange(0, 3).contentEquals("N:=".toByteArray(StandardCharsets.US_ASCII)) } }
            ?: error("Notebook note-count field not found")
        val oldNoteCount = content(noteCountLine).toString(StandardCharsets.US_ASCII).substringAfter("N:=").toIntOrNull()
            ?: error("Invalid notebook note count")
        require(oldNoteCount == before.notes.size) { "Declared note count does not match parsed note count" }
        patches += Patch(noteCountLine.start, noteCountLine.contentEnd,
            "N:=${oldNoteCount - 1}".toByteArray(StandardCharsets.US_ASCII))

        // Parse each folder block, remove every tree node that references the note,
        // and update that folder's declared node count.
        var i = lines.indexOfFirst { content(it).contentEquals(MARK_FOLDER) }
        require(i >= 0) { "Folder section not found" }
        var removedNodes = 0
        while (i < lines.size) {
            if (!content(lines[i]).contentEquals(MARK_FOLDER)) { i++; continue }
            val folderStartIndex = i
            var folderEndIndex = i + 1
            while (folderEndIndex < lines.size && !content(lines[folderEndIndex]).let {
                    it.contentEquals(MARK_FOLDER) || it.contentEquals(MARK_BOOKMARK) || it.contentEquals(MARK_SECTION) || it.contentEquals(MARK_EOF)
                }) folderEndIndex++
            val folderEnd = if (folderEndIndex < lines.size) lines[folderEndIndex].start else payload.size
            var folderId: Int? = null
            var countLine: Line? = null
            var declaredCount: Int? = null
            val nodes = mutableListOf<NodeBlock>()
            var j = folderStartIndex + 1
            while (j < folderEndIndex) {
                val c = content(lines[j])
                if (c.size > 3 && c.copyOfRange(0, 3).contentEquals("ID=".toByteArray(StandardCharsets.US_ASCII)))
                    folderId = c.copyOfRange(3, c.size).toString(StandardCharsets.US_ASCII).toIntOrNull()
                if (c.size >= 3 && c.copyOfRange(0, 3).contentEquals("n:=".toByteArray(StandardCharsets.US_ASCII))) {
                    countLine = lines[j]
                    declaredCount = c.copyOfRange(3, c.size).toString(StandardCharsets.US_ASCII).toIntOrNull()
                }
                if (c.contentEquals(MARK_NODE)) {
                    val nodeStartIndex = j
                    var nodeEndIndex = j + 1
                    while (nodeEndIndex < folderEndIndex && !content(lines[nodeEndIndex]).contentEquals(MARK_NODE)) nodeEndIndex++
                    var nodeGid: Int? = null
                    var nodeNoteGid: Int? = null
                    var level = 0
                    for (k in nodeStartIndex + 1 until nodeEndIndex) {
                        val row = content(lines[k])
                        fun value(key: String): Int? {
                            val prefix = "$key=".toByteArray(StandardCharsets.US_ASCII)
                            if (row.size < prefix.size || !row.copyOfRange(0, prefix.size).contentEquals(prefix)) return null
                            return row.copyOfRange(prefix.size, row.size).toString(StandardCharsets.US_ASCII).toIntOrNull()
                        }
                        value("gi")?.let { nodeGid = it; nodeNoteGid = it }
                        value("GI")?.let { nodeNoteGid = it }
                        value("LV")?.let { level = it }
                    }
                    nodes += NodeBlock(lines[nodeStartIndex].start,
                        if (nodeEndIndex < folderEndIndex) lines[nodeEndIndex].start else folderEnd,
                        nodeNoteGid ?: nodeGid ?: -1, level)
                    j = nodeEndIndex
                } else j++
            }
            val matching = nodes.filter { it.noteGid == noteGid }
            if (matching.isNotEmpty()) {
                matching.forEach { target ->
                    val index = nodes.indexOf(target)
                    val nextLevel = nodes.getOrNull(index + 1)?.level
                    require(nextLevel == null || nextLevel <= target.level) {
                        "Note $noteGid has descendant tree nodes in folder $folderId; refusing unsafe deletion"
                    }
                    patches += Patch(target.start, target.end, byteArrayOf())
                }
                val oldCount = requireNotNull(declaredCount) { "Folder $folderId has no node count" }
                require(oldCount == nodes.size) { "Folder $folderId declared node count does not match parsed nodes" }
                patches += Patch(requireNotNull(countLine).start, requireNotNull(countLine).contentEnd,
                    "n:=${oldCount - matching.size}".toByteArray(StandardCharsets.US_ASCII))
                removedNodes += matching.size
            }
            i = folderEndIndex
        }
        require(removedNodes > 0) { "No folder-tree node references note $noteGid" }

        // Apply disjoint edits in order, preserving every byte outside edited ranges.
        val sorted = patches.sortedBy { it.start }
        for (p in 1 until sorted.size) require(sorted[p - 1].end <= sorted[p].start) { "Overlapping edits; refusing to write" }
        val out = ByteArrayOutputStream(payload.size)
        var cursor = 0
        for (patch in sorted) {
            out.write(payload, cursor, patch.start - cursor)
            out.write(patch.replacement)
            cursor = patch.end
        }
        out.write(payload, cursor, payload.size - cursor)
        val result = out.toByteArray()
        val after = KntTextParser.parse(result)
        val afterErrors = after.validate()
        require(afterErrors.isEmpty()) { "Deleted note failed structural validation: ${afterErrors.joinToString()}" }
        require(after.notes.none { it.gid == noteGid }) { "Deleted note still exists after parsing" }
        require(after.notes.size == before.notes.size - 1) { "Unexpected note count after deletion" }
        require(after.treeNodeCount == before.treeNodeCount - removedNodes) { "Unexpected tree-node count after deletion" }
        return DeleteNoteResult(result, noteGid, removedNodes)
    }

    /**
     * Add a new note and a top-level tree node to an existing folder.
     * The note is written as one RTF entry. Existing records and content are
     * copied byte-for-byte; only the note count, target folder node count, and
     * the new note/node records are added or updated.
     */
    fun addNoteToFolder(
        payload: ByteArray,
        folderId: Int,
        title: String,
        text: String
    ): AddNoteResult {
        require(title.isNotEmpty()) { "Note title cannot be empty" }
        require(title.none { it == '\r' || it == '\n' || it == '\u0000' }) {
            "Note title cannot contain line breaks or NUL"
        }
        require(text.none { it == '\u0000' }) { "Note text cannot contain NUL" }

        val lines = scanLines(payload)
        val folderMarker = MARK_FOLDER

        // Find the note-count field and the start of the folder section.
        var noteCountLine: Line? = null
        var folderSectionStart = -1
        for (line in lines) {
            val content = payload.copyOfRange(line.start, line.contentEnd)
            if (content.contentEquals(folderMarker)) { folderSectionStart = line.start; break }
            if (content.size >= 3 && content.copyOfRange(0, 3).contentEquals("N:=".toByteArray(StandardCharsets.US_ASCII))) {
                noteCountLine = line
            }
        }
        require(folderSectionStart >= 0) { "Folder section not found" }
        val countLine = requireNotNull(noteCountLine) { "Notebook note-count field not found" }
        val countBytes = payload.copyOfRange(countLine.start, countLine.contentEnd)
        val oldNoteCount = countBytes.toString(StandardCharsets.US_ASCII).substringAfter("N:=").toIntOrNull()
            ?: error("Invalid notebook note count")

        val parsed = KntTextParser.parse(payload)
        require(parsed.validate().isEmpty()) { "Refusing to edit structurally invalid notebook: ${parsed.validate().joinToString()}" }
        require(parsed.folders.any { it.folderId == folderId }) { "Folder ID $folderId was not found" }
        val newNoteGid = (parsed.notes.maxOfOrNull { it.gid } ?: 0) + 1
        val newNodeGid = (parsed.folders.flatMap { it.nodes }.maxOfOrNull { it.nodeGid } ?: 0) + 1

        // Re-scan folder blocks robustly to identify the exact target folder span.
        var targetStart = -1
        var targetEnd = -1
        var currentStart = -1
        var currentId: Int? = null
        for (line in lines) {
            if (line.start < folderSectionStart) continue
            val content = payload.copyOfRange(line.start, line.contentEnd)
            if (content.contentEquals(folderMarker)) {
                if (currentStart >= 0 && currentId == folderId) { targetEnd = line.start; break }
                currentStart = line.start
                currentId = null
                continue
            }
            if (currentStart >= 0 && currentId == null && content.size >= 3 &&
                content.copyOfRange(0, 3).contentEquals("ID=".toByteArray(StandardCharsets.US_ASCII))) {
                currentId = content.copyOfRange(3, content.size).toString(StandardCharsets.US_ASCII).toIntOrNull()
                if (currentId == folderId) targetStart = currentStart
            }
            if (currentStart >= 0 && currentId == folderId &&
                (content.contentEquals(MARK_BOOKMARK) || content.contentEquals(MARK_SECTION) || content.contentEquals(MARK_EOF))) {
                targetEnd = line.start; break
            }
        }
        if (targetStart >= 0 && targetEnd < 0) targetEnd = payload.size
        require(targetStart >= 0 && targetEnd > targetStart) { "Could not locate target folder block" }

        val targetLines = lines.filter { it.start >= targetStart && it.start < targetEnd }
        val nodeCountLine = targetLines.firstOrNull { line ->
            val c = payload.copyOfRange(line.start, line.contentEnd)
            c.size >= 3 && c.copyOfRange(0, 3).contentEquals("n:=".toByteArray(StandardCharsets.US_ASCII))
        } ?: error("Folder node-count field not found")
        val nodeCount = payload.copyOfRange(nodeCountLine.start, nodeCountLine.contentEnd)
            .toString(StandardCharsets.US_ASCII).substringAfter("n:=").toIntOrNull()
            ?: error("Invalid folder node count")

        val noteRecord = buildString {
            append("%*\r\nGI=").append(newNoteGid).append("\r\nND=").append(title)
            append("\r\n%.\r\n%:\r\n")
            append(makeRtf(text)).append("\r\n")
        }.toByteArray(StandardCharsets.UTF_8)
        val nodeRecord = buildString {
            append("%-\r\ngi=").append(newNodeGid).append("\r\n")
            if (newNodeGid != newNoteGid) append("GI=").append(newNoteGid).append("\r\n")
            append("LV=0\r\n")
        }.toByteArray(StandardCharsets.US_ASCII)

        val out = ByteArrayOutputStream(payload.size + noteRecord.size + nodeRecord.size + 32)
        // Replace the notebook note count while copying up to the folder section.
        var cursor = 0
        out.write(payload, cursor, countLine.start - cursor)
        out.write("N:=${oldNoteCount + 1}".toByteArray(StandardCharsets.US_ASCII))
        out.write(payload, countLine.contentEnd, folderSectionStart - countLine.contentEnd)
        out.write(noteRecord)
        // Existing folder section follows. Replace the target folder's node count and append node.
        val remainder = payload.copyOfRange(folderSectionStart, payload.size)
        val localLines = scanLines(remainder)
        val localCount = localLines.firstOrNull { line ->
            line.start >= targetStart - folderSectionStart && line.start < targetEnd - folderSectionStart &&
                remainder.copyOfRange(line.start, line.contentEnd).let { it.size >= 3 && it.copyOfRange(0, 3).contentEquals("n:=".toByteArray(StandardCharsets.US_ASCII)) }
        } ?: error("Target folder count line not found in folder section")
        out.write(remainder, 0, localCount.start)
        out.write("n:=${nodeCount + 1}".toByteArray(StandardCharsets.US_ASCII))
        out.write(remainder, localCount.contentEnd, targetEnd - folderSectionStart - localCount.contentEnd)
        out.write(nodeRecord)
        out.write(remainder, targetEnd - folderSectionStart, remainder.size - (targetEnd - folderSectionStart))

        val result = out.toByteArray()
        val reparsed = KntTextParser.parse(result)
        val errors = reparsed.validate()
        require(errors.isEmpty()) { "Added note failed structural validation: ${errors.joinToString()}" }
        require(reparsed.notes.any { it.gid == newNoteGid && it.name == title }) { "Added note not found after parsing" }
        require(reparsed.folders.first { it.folderId == folderId }.nodes.any { it.noteGid == newNoteGid }) {
            "Added tree node not found after parsing"
        }
        return AddNoteResult(result, newNoteGid, newNodeGid, folderId)
    }

    data class MoveNodeResult(
        val payload: ByteArray,
        val movedNodeGid: Int,
        val noteGid: Int,
        val movedSubtreeNodeCount: Int,
        val sourceFolderId: Int,
        val targetFolderId: Int
    )

    /**
     * Move one folder-tree node (and any immediately nested descendants) to
     * the end of another folder as a top-level node. The note record itself is
     * not changed. The moved root is assigned LV=0 and descendant levels are
     * shifted by the same amount, preserving the subtree's relative hierarchy.
     *
     * The operation preserves every byte outside the two folder node blocks,
     * the two folder node-count fields, and LV fields within the moved block.
     */
    fun moveNodeToFolder(
        payload: ByteArray,
        sourceFolderId: Int,
        nodeGid: Int,
        targetFolderId: Int
    ): MoveNodeResult {
        require(sourceFolderId != targetFolderId) { "Source and target folders must differ" }
        val parsedBefore = KntTextParser.parse(payload)
        val beforeErrors = parsedBefore.validate()
        require(beforeErrors.isEmpty()) { "Refusing to edit structurally invalid notebook: ${beforeErrors.joinToString()}" }

        data class NodeSpan(val start: Int, val end: Int, val nodeGid: Int, val noteGid: Int, val level: Int)
        data class FolderSpan(
            val id: Int,
            val start: Int,
            val end: Int,
            val countLine: Line,
            val declaredCount: Int,
            val nodes: List<NodeSpan>
        )
        data class Patch(val start: Int, val end: Int, val replacement: ByteArray)

        val lines = scanLines(payload)
        fun content(line: Line) = payload.copyOfRange(line.start, line.contentEnd)
        fun intField(line: Line, key: String): Int? {
            val c = content(line)
            val prefix = "$key=".toByteArray(StandardCharsets.US_ASCII)
            if (c.size < prefix.size || !c.copyOfRange(0, prefix.size).contentEquals(prefix)) return null
            return c.copyOfRange(prefix.size, c.size).toString(StandardCharsets.US_ASCII).toIntOrNull()
        }
        fun isFolderBoundary(c: ByteArray) = c.contentEquals(MARK_FOLDER) || c.contentEquals(MARK_BOOKMARK) ||
            c.contentEquals(MARK_SECTION) || c.contentEquals(MARK_EOF)

        val folderMarkerIndex = lines.indexOfFirst { content(it).contentEquals(MARK_FOLDER) }
        require(folderMarkerIndex >= 0) { "Folder section not found" }
        val folders = mutableListOf<FolderSpan>()
        var i = folderMarkerIndex
        while (i < lines.size) {
            if (!content(lines[i]).contentEquals(MARK_FOLDER)) { i++; continue }
            val startIndex = i
            var endIndex = i + 1
            while (endIndex < lines.size && !isFolderBoundary(content(lines[endIndex]))) endIndex++
            val folderEnd = if (endIndex < lines.size) lines[endIndex].start else payload.size
            var id: Int? = null
            var countLine: Line? = null
            var declaredCount: Int? = null
            val nodes = mutableListOf<NodeSpan>()
            var j = startIndex + 1
            while (j < endIndex) {
                val c = content(lines[j])
                if (id == null) id = intField(lines[j], "ID")
                if (c.size >= 3 && c.copyOfRange(0, 3).contentEquals("n:=".toByteArray(StandardCharsets.US_ASCII))) {
                    countLine = lines[j]
                    declaredCount = c.copyOfRange(3, c.size).toString(StandardCharsets.US_ASCII).toIntOrNull()
                }
                if (c.contentEquals(MARK_NODE)) {
                    val nodeStartIndex = j
                    var nodeEndIndex = j + 1
                    while (nodeEndIndex < endIndex && !content(lines[nodeEndIndex]).contentEquals(MARK_NODE)) nodeEndIndex++
                    var nodeId: Int? = null
                    var noteId: Int? = null
                    var level: Int? = null
                    for (k in nodeStartIndex + 1 until nodeEndIndex) {
                        intField(lines[k], "gi")?.let { nodeId = it; noteId = it }
                        intField(lines[k], "GI")?.let { noteId = it }
                        intField(lines[k], "LV")?.let { level = it }
                    }
                    nodes += NodeSpan(
                        lines[nodeStartIndex].start,
                        if (nodeEndIndex < endIndex) lines[nodeEndIndex].start else folderEnd,
                        nodeId ?: -1,
                        noteId ?: -1,
                        level ?: 0
                    )
                    j = nodeEndIndex
                } else j++
            }
            val folderId = requireNotNull(id) { "Folder ID missing in folder block" }
            val count = requireNotNull(declaredCount) { "Folder $folderId node count missing" }
            require(count == nodes.size) { "Folder $folderId declared node count $count does not match ${nodes.size} nodes" }
            folders += FolderSpan(folderId, lines[startIndex].start, folderEnd, requireNotNull(countLine), count, nodes)
            i = endIndex
        }

        val source = folders.singleOrNull { it.id == sourceFolderId }
            ?: error("Source folder $sourceFolderId not found uniquely")
        val target = folders.singleOrNull { it.id == targetFolderId }
            ?: error("Target folder $targetFolderId not found uniquely")
        val sourceIndex = source.nodes.indexOfFirst { it.nodeGid == nodeGid }
        require(sourceIndex >= 0) { "Tree node $nodeGid not found in source folder $sourceFolderId" }
        val root = source.nodes[sourceIndex]
        val subtreeEndIndex = run {
            var end = sourceIndex + 1
            while (end < source.nodes.size && source.nodes[end].level > root.level) end++
            end
        }
        val subtree = source.nodes.subList(sourceIndex, subtreeEndIndex)
        val subtreeCount = subtree.size
        val rawStart = root.start
        val rawEnd = subtree.last().end
        val rawBlock = payload.copyOfRange(rawStart, rawEnd)

        // Rewrite only LV fields in the moved subtree so its root becomes top-level.
        val levelPatches = mutableListOf<Patch>()
        for (node in subtree) {
            val localLines = scanLines(payload.copyOfRange(node.start, node.end))
            val nodeBytes = payload.copyOfRange(node.start, node.end)
            for (line in localLines) {
                val c = nodeBytes.copyOfRange(line.start, line.contentEnd)
                if (c.size >= 3 && c.copyOfRange(0, 3).contentEquals("LV=".toByteArray(StandardCharsets.US_ASCII))) {
                    val oldLevel = c.copyOfRange(3, c.size).toString(StandardCharsets.US_ASCII).toIntOrNull()
                        ?: error("Invalid LV value in node ${node.nodeGid}")
                    val newLevel = oldLevel - root.level
                    require(newLevel >= 0) { "Invalid subtree level adjustment" }
                    val absoluteStart = node.start + line.start
                    levelPatches += Patch(absoluteStart, node.start + line.contentEnd,
                        "LV=$newLevel".toByteArray(StandardCharsets.US_ASCII))
                }
            }
        }
        var movedBlock = rawBlock
        if (levelPatches.isNotEmpty()) {
            val localPatches = levelPatches.map { Patch(it.start - rawStart, it.end - rawStart, it.replacement) }.sortedBy { it.start }
            val out = ByteArrayOutputStream(rawBlock.size)
            var cursor = 0
            for (patch in localPatches) {
                out.write(rawBlock, cursor, patch.start - cursor)
                out.write(patch.replacement)
                cursor = patch.end
            }
            out.write(rawBlock, cursor, rawBlock.size - cursor)
            movedBlock = out.toByteArray()
        }

        val sourceCountBytes = "n:=${source.declaredCount - subtreeCount}".toByteArray(StandardCharsets.US_ASCII)
        val targetCountBytes = "n:=${target.declaredCount + subtreeCount}".toByteArray(StandardCharsets.US_ASCII)
        val patches = listOf(
            Patch(rawStart, rawEnd, byteArrayOf()),
            Patch(source.countLine.start, source.countLine.contentEnd, sourceCountBytes),
            Patch(target.countLine.start, target.countLine.contentEnd, targetCountBytes),
            Patch(target.end, target.end, movedBlock)
        ).sortedBy { it.start }
        for (p in 1 until patches.size) require(patches[p - 1].end <= patches[p].start) { "Overlapping move edits; refusing to write" }
        val output = ByteArrayOutputStream(payload.size - (rawEnd - rawStart) + movedBlock.size + 32)
        var cursor = 0
        for (patch in patches) {
            output.write(payload, cursor, patch.start - cursor)
            output.write(patch.replacement)
            cursor = patch.end
        }
        output.write(payload, cursor, payload.size - cursor)
        val result = output.toByteArray()
        val after = KntTextParser.parse(result)
        val afterErrors = after.validate()
        require(afterErrors.isEmpty()) { "Moved notebook failed structural validation: ${afterErrors.joinToString()}" }
        require(after.notes.size == parsedBefore.notes.size) { "Move unexpectedly changed note count" }
        require(after.treeNodeCount == parsedBefore.treeNodeCount) { "Move unexpectedly changed tree-node count" }
        require(after.folders.single { it.folderId == sourceFolderId }.nodes.size == source.declaredCount - subtreeCount) {
            "Source folder count mismatch after move"
        }
        require(after.folders.single { it.folderId == targetFolderId }.nodes.size == target.declaredCount + subtreeCount) {
            "Target folder count mismatch after move"
        }
        val moved = after.folders.single { it.folderId == targetFolderId }.nodes
        require(moved.any { it.nodeGid == nodeGid && it.noteGid == root.noteGid && it.level == 0 }) {
            "Moved root node was not found at target folder's top level"
        }
        return MoveNodeResult(result, nodeGid, root.noteGid, subtreeCount, sourceFolderId, targetFolderId)
    }

    data class AddFolderResult(val payload: ByteArray, val folderId: Int, val tabIndex: Int, val name: String)

    /**
     * Create a new empty folder at the end of the tab list.
     *
     * The new folder's serialized settings header is cloned from an existing
     * folder so unknown 2.1.3.1 settings are retained. Identity, display name,
     * tab index, selected-node index, image index, creation timestamp and node
     * count are replaced. Existing folder blocks and all note/RTF data are
     * copied byte-for-byte.
     */
    fun addEmptyFolder(payload: ByteArray, name: String): AddFolderResult {
        require(name.isNotBlank()) { "Folder name cannot be blank" }
        require(name.none { it == '\r' || it == '\n' || it == '\u0000' }) {
            "Folder name cannot contain line breaks or NUL"
        }
        val before = KntTextParser.parse(payload)
        val errors = before.validate()
        require(errors.isEmpty()) { "Refusing to edit structurally invalid notebook: ${errors.joinToString()}" }
        require(before.folders.none { it.name.equals(name.trim(), ignoreCase = true) }) {
            "A folder with that name already exists"
        }
        require(before.folders.isNotEmpty()) { "Cannot create a folder without a template folder" }

        val lines = scanLines(payload)
        fun content(line: Line) = payload.copyOfRange(line.start, line.contentEnd)
        val folderStartIndex = lines.indexOfFirst { content(it).contentEquals(MARK_FOLDER) }
        require(folderStartIndex >= 0) { "Folder section not found" }
        val firstFolderEnd = (folderStartIndex + 1 until lines.size).firstOrNull { idx ->
            content(lines[idx]).contentEquals(MARK_FOLDER) || content(lines[idx]).contentEquals(MARK_NODE) ||
                content(lines[idx]).contentEquals(MARK_BOOKMARK) || content(lines[idx]).contentEquals(MARK_SECTION) ||
                content(lines[idx]).contentEquals(MARK_EOF)
        } ?: lines.size
        val firstNodeIndex = (folderStartIndex + 1 until lines.size).firstOrNull { content(lines[it]).contentEquals(MARK_NODE) }
        val templateHeaderEndIndex = firstNodeIndex ?: firstFolderEnd
        require(templateHeaderEndIndex > folderStartIndex) { "Could not locate a folder settings header" }

        val maxFolderId = before.folders.maxOfOrNull { it.folderId } ?: 0
        val newFolderId = maxFolderId + 1
        val tabIndex = before.folders.maxOfOrNull { it.fields["TI"]?.toIntOrNull() ?: -1 }?.plus(1) ?: 0
        val now = java.text.SimpleDateFormat("dd-MM-yyyy HH:mm:ss", java.util.Locale.US)
            .format(java.util.Date())

        val headerOut = ByteArrayOutputStream()
        for (idx in folderStartIndex until templateHeaderEndIndex) {
            val line = lines[idx]
            val row = content(line)
            val text = row.toString(StandardCharsets.UTF_8)
            val replacement = when {
                text.startsWith("NN=") -> "NN=${name.trim()}"
                text.startsWith("ID=") -> "ID=$newFolderId"
                text.startsWith("II=") -> "II=-1"
                text.startsWith("DC=") -> "DC=$now"
                text.startsWith("TI=") -> "TI=$tabIndex"
                text.startsWith("SN=") -> "SN=-1"
                text.startsWith("n:=") -> "n:=0"
                else -> null
            }
            if (replacement == null) headerOut.write(payload, line.start, line.end - line.start)
            else {
                headerOut.write(replacement.toByteArray(StandardCharsets.UTF_8))
                // Keep the original line ending exactly as it appeared.
                headerOut.write(payload, line.contentEnd, line.end - line.contentEnd)
            }
        }
        val newFolderBlock = headerOut.toByteArray()
        // A folder header fragment alone is not a complete notebook; assert its required fields directly.
        val headerText = newFolderBlock.toString(StandardCharsets.UTF_8)
        require(headerText.contains("NN=${name.trim()}\r\n") || headerText.contains("NN=${name.trim()}\n"))
        require(headerText.contains("ID=$newFolderId\r\n") || headerText.contains("ID=$newFolderId\n"))
        require(headerText.contains("n:=0\r\n") || headerText.endsWith("n:=0"))

        // Insert after the existing folder blocks but before bookmarks/image sections.
        val trailingIndex = (folderStartIndex until lines.size).firstOrNull { idx ->
            val c = content(lines[idx])
            c.contentEquals(MARK_BOOKMARK) || c.contentEquals(MARK_SECTION) || c.contentEquals(MARK_EOF)
        }
        val insertAt = if (trailingIndex != null) lines[trailingIndex].start else payload.size
        val out = ByteArrayOutputStream(payload.size + newFolderBlock.size + 8)
        out.write(payload, 0, insertAt)
        out.write(newFolderBlock)
        out.write(payload, insertAt, payload.size - insertAt)
        val result = out.toByteArray()
        val after = KntTextParser.parse(result)
        val afterErrors = after.validate()
        require(afterErrors.isEmpty()) { "Added folder failed structural validation: ${afterErrors.joinToString()}" }
        val created = after.folders.single { it.folderId == newFolderId }
        require(created.name == name.trim() && created.nodes.isEmpty()) { "New folder did not parse as an empty folder" }
        require(after.notes.size == before.notes.size && after.treeNodeCount == before.treeNodeCount) {
            "Adding an empty folder unexpectedly changed note or node counts"
        }
        return AddFolderResult(result, newFolderId, tabIndex, name.trim())
    }

    data class DeleteFolderResult(val payload: ByteArray, val deletedFolderId: Int, val deletedTabIndex: Int)

    /**
     * Delete an empty folder. Non-empty folders are refused; notes are never
     * implicitly deleted or moved. Remaining tab indices are compacted, and
     * the active-folder marker is redirected if it pointed at the deleted tab.
     */
    fun deleteEmptyFolder(payload: ByteArray, folderId: Int): DeleteFolderResult {
        val before = KntTextParser.parse(payload)
        val errors = before.validate()
        require(errors.isEmpty()) { "Refusing to edit structurally invalid notebook: ${errors.joinToString()}" }
        val target = before.folders.singleOrNull { it.folderId == folderId }
            ?: error("Folder ID $folderId not found uniquely")
        require(target.nodes.isEmpty()) { "Only empty folders can be deleted safely" }
        require(before.folders.size > 1) { "Cannot delete the last remaining folder" }
        val deletedTabIndex = target.fields["TI"]?.toIntOrNull() ?: error("Folder tab index is missing or invalid")
        val fallback = before.folders.filter { it.folderId != folderId }
            .minByOrNull { it.fields["TI"]?.toIntOrNull() ?: Int.MAX_VALUE }!!

        data class Patch(val start: Int, val end: Int, val replacement: ByteArray)
        val patches = mutableListOf<Patch>()
        val lines = scanLines(payload)
        fun content(line: Line) = payload.copyOfRange(line.start, line.contentEnd)
        val folderStartIndex = lines.indexOfFirst { content(it).contentEquals(MARK_FOLDER) }
        require(folderStartIndex >= 0) { "Folder section not found" }

        // Locate and remove the complete target folder block.
        var blockStart = -1
        var blockEnd = -1
        var currentId: Int? = null
        for (idx in folderStartIndex until lines.size) {
            val c = content(lines[idx])
            if (c.contentEquals(MARK_FOLDER)) {
                if (blockStart >= 0 && currentId == folderId) { blockEnd = lines[idx].start; break }
                blockStart = lines[idx].start
                currentId = null
                continue
            }
            if (blockStart >= 0 && currentId == null && c.size >= 3 &&
                c.copyOfRange(0, 3).contentEquals("ID=".toByteArray(StandardCharsets.US_ASCII))) {
                currentId = c.copyOfRange(3, c.size).toString(StandardCharsets.US_ASCII).toIntOrNull()
            }
            if (blockStart >= 0 && (c.contentEquals(MARK_BOOKMARK) || c.contentEquals(MARK_SECTION) || c.contentEquals(MARK_EOF))) {
                if (currentId == folderId) blockEnd = lines[idx].start
                break
            }
        }
        if (blockStart >= 0 && blockEnd < 0 && currentId == folderId) blockEnd = payload.size
        require(blockStart >= 0 && blockEnd > blockStart && currentId == folderId) {
            "Could not locate folder block for ID $folderId"
        }
        patches += Patch(blockStart, blockEnd, byteArrayOf())

        // Compact tab indices for every folder that followed the removed tab.
        var inFolders = false
        var activeFolderId: Int? = null
        for (line in lines) {
            val c = content(line)
            if (c.contentEquals(MARK_FOLDER)) { inFolders = true; activeFolderId = null; continue }
            if (!inFolders || line.start in blockStart until blockEnd) continue
            if (c.size >= 3 && c.copyOfRange(0, 3).contentEquals("ID=".toByteArray(StandardCharsets.US_ASCII))) {
                activeFolderId = c.copyOfRange(3, c.size).toString(StandardCharsets.US_ASCII).toIntOrNull()
                continue
            }
            if (activeFolderId != null && c.size >= 3 && c.copyOfRange(0, 3).contentEquals("TI=".toByteArray(StandardCharsets.US_ASCII))) {
                val oldIndex = c.copyOfRange(3, c.size).toString(StandardCharsets.US_ASCII).toIntOrNull()
                if (oldIndex != null && oldIndex > deletedTabIndex) {
                    patches += Patch(line.start, line.contentEnd, "TI=${oldIndex - 1}".toByteArray(StandardCharsets.US_ASCII))
                }
            }
            if (c.contentEquals(MARK_BOOKMARK) || c.contentEquals(MARK_SECTION) || c.contentEquals(MARK_EOF)) break
        }

        // Update the saved active-folder marker if it referred to the deleted folder.
        val activeLine = lines.firstOrNull { line ->
            val c = content(line)
            c.size > 1 && c[0] == '$'.code.toByte() && c.copyOfRange(1, c.size).toString(StandardCharsets.US_ASCII).toIntOrNull() == folderId
        }
        if (activeLine != null) patches += Patch(activeLine.start, activeLine.contentEnd,
            "\$${fallback.folderId}".toByteArray(StandardCharsets.US_ASCII))

        // ClipCap stores a tab index, not a folder ID.
        val clipLine = lines.firstOrNull { line ->
            val c = content(line)
            c.size > 2 && c[0] == '#'.code.toByte() && c[1] == 'L'.code.toByte()
        }
        if (clipLine != null) {
            val c = content(clipLine)
            val oldIndex = c.copyOfRange(2, c.size).toString(StandardCharsets.US_ASCII).toIntOrNull()
            if (oldIndex != null && oldIndex == deletedTabIndex) {
                patches += Patch(clipLine.start, clipLine.contentEnd, "#L-1".toByteArray(StandardCharsets.US_ASCII))
            } else if (oldIndex != null && oldIndex > deletedTabIndex) {
                patches += Patch(clipLine.start, clipLine.contentEnd, "#L${oldIndex - 1}".toByteArray(StandardCharsets.US_ASCII))
            }
        }

        val sorted = patches.sortedBy { it.start }
        for (idx in 1 until sorted.size) require(sorted[idx - 1].end <= sorted[idx].start) {
            "Overlapping edits; refusing to write"
        }
        val out = ByteArrayOutputStream(payload.size)
        var cursor = 0
        for (patch in sorted) {
            out.write(payload, cursor, patch.start - cursor)
            out.write(patch.replacement)
            cursor = patch.end
        }
        out.write(payload, cursor, payload.size - cursor)
        val result = out.toByteArray()
        val after = KntTextParser.parse(result)
        val afterErrors = after.validate()
        require(afterErrors.isEmpty()) { "Deleted folder failed structural validation: ${afterErrors.joinToString()}" }
        require(after.folders.none { it.folderId == folderId }) { "Deleted folder still exists after parsing" }
        require(after.folders.size == before.folders.size - 1) { "Unexpected folder count after deletion" }
        require(after.notes.size == before.notes.size && after.treeNodeCount == before.treeNodeCount) {
            "Deleting an empty folder unexpectedly changed notes or tree nodes"
        }
        if (activeLine != null) require(after.folders.any { it.folderId == fallback.folderId })
        return DeleteFolderResult(result, folderId, deletedTabIndex)
    }

    private fun findFolderIdLine(payload: ByteArray, lines: List<Line>, folderStart: Int, before: Int): Int? {
        var inFolder = false
        for (line in lines) {
            if (line.start < folderStart || line.start >= before) continue
            val c = payload.copyOfRange(line.start, line.contentEnd)
            if (c.contentEquals(MARK_FOLDER)) { inFolder = true; continue }
            if (inFolder && c.size >= 3 && c.copyOfRange(0, 3).contentEquals("ID=".toByteArray(StandardCharsets.US_ASCII))) {
                return c.copyOfRange(3, c.size).toString(StandardCharsets.US_ASCII).toIntOrNull()
            }
        }
        return null
    }

    fun makeRtfDocument(text: String): ByteArray = makeRtf(text).toByteArray(StandardCharsets.UTF_8)

    private fun makeRtf(text: String): String {
        val escaped = buildString {
            text.forEach { ch ->
                when (ch) {
                    '\\' -> append("\\\\")
                    '{' -> append("\\{")
                    '}' -> append("\\}")
                    '\r' -> Unit
                    '\n' -> append("\\par\r\n")
                    else -> if (ch.code in 32..126) append(ch) else append("\\u${ch.code}?")
                }
            }
        }
        return "{\\rtf1\\ansi\\deff0{\\fonttbl{\\f0\\fnil Arial;}}\\viewkind4\\uc1\\pard\\f0\\fs20 $escaped\\par}"
    }

    private data class Line(val start: Int, val contentEnd: Int, val end: Int)

    private fun scanLines(bytes: ByteArray): List<Line> {
        val result = ArrayList<Line>()
        var start = 0
        var i = 0
        while (i < bytes.size) {
            if (bytes[i] == LF) {
                var contentEnd = i
                if (contentEnd > start && bytes[contentEnd - 1] == CR) contentEnd--
                result += Line(start, contentEnd, i + 1)
                start = i + 1
            }
            i++
        }
        if (start < bytes.size) result += Line(start, bytes.size, bytes.size)
        return result
    }

    private fun ByteArray.indexOf(value: Byte): Int {
        for (i in indices) if (this[i] == value) return i
        return -1
    }

    private val LF = 10.toByte()
    private val CR = 13.toByte()
    private val EQUALS = '='.code.toByte()
    private val MARK_NOTE = "%*".toByteArray(StandardCharsets.US_ASCII)
    private val MARK_ENTRY = "%.".toByteArray(StandardCharsets.US_ASCII)
    private val RTF_CONTENT_MARKER = "%:".toByteArray(StandardCharsets.US_ASCII)
    private val TEXT_CONTENT_MARKER = "%>".toByteArray(StandardCharsets.US_ASCII)
    private val MARK_FOLDER = "%+".toByteArray(StandardCharsets.US_ASCII)
    private val MARK_NODE = "%-".toByteArray(StandardCharsets.US_ASCII)
    private val MARK_BOOKMARK = "%BK".toByteArray(StandardCharsets.US_ASCII)
    private val MARK_SECTION = "%S".toByteArray(StandardCharsets.US_ASCII)
    private val MARK_EOF = "%%".toByteArray(StandardCharsets.US_ASCII)
}
