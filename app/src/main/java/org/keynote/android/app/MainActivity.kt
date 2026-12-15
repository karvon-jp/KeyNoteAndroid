package org.keynote.android.app

import android.net.Uri
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.provider.OpenableColumns
import java.io.ByteArrayOutputStream
import android.webkit.WebView
import android.text.Html
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Divider
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.keynote.android.core.KntCrypto
import org.keynote.android.core.RtfHtmlRenderer
import org.keynote.android.core.KntTextParser
import org.keynote.android.core.KntTextWriter

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { KeyNoteApp() }
    }
}

private data class OpenNotebook(
    val displayName: String,
    val encryptedBytes: ByteArray,
    val payload: ByteArray,
    val password: String,
    val model: KntTextParser.Notebook,
    val isEncrypted: Boolean
)

@Composable
private fun KeyNoteApp() {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    var notebook by remember { mutableStateOf<OpenNotebook?>(null) }
    var pendingBytes by remember { mutableStateOf<ByteArray?>(null) }
    var pendingName by remember { mutableStateOf("notebook.knt") }
    var password by remember { mutableStateOf("") }
    var showPasswordDialog by remember { mutableStateOf(false) }
    var showChangePasswordDialog by remember { mutableStateOf(false) }
    var newPassword by remember { mutableStateOf("") }
    var confirmNewPassword by remember { mutableStateOf("") }
    var selectedFolderId by remember { mutableStateOf<Int?>(null) }
    var selectedNoteGid by remember { mutableStateOf<Int?>(null) }
    var search by remember { mutableStateOf("") }
    var titleDialog by remember { mutableStateOf(false) }
    var editedTitle by remember { mutableStateOf("") }
    var bodyDialog by remember { mutableStateOf(false) }
    var editedBody by remember { mutableStateOf("") }
    var editedEntryIndex by remember { mutableStateOf(-1) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var dirty by remember { mutableStateOf(false) }
    var collapsedNodeIds by remember { mutableStateOf<Set<Int>>(emptySet()) }

    val openLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            scope.launch {
                busy = true
                try {
                    val bytes = withContext(Dispatchers.IO) {
                        context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                            ?: error("Could not read the selected file")
                    }
                    val displayName = uri.lastPathSegment?.substringAfterLast('/') ?: "notebook.knt"
                    pendingName = displayName
                    password = ""

                    // Unencrypted KeyNote text notebooks begin with this signature.
                    val isPlainTextNotebook = bytes.size >= 7 &&
                        bytes.copyOfRange(0, 7).toString(Charsets.US_ASCII) == "#!GFKNT"

                    if (isPlainTextNotebook) {
                        val opened = withContext(Dispatchers.IO) {
                            val parsed = KntTextParser.parse(bytes)
                            val errors = parsed.validate()
                            require(errors.isEmpty()) { errors.joinToString("; ") }
                            OpenNotebook(displayName, bytes, bytes, "", parsed, false)
                        }
                        notebook = opened
                        selectedFolderId = opened.model.folders.firstOrNull()?.folderId
                        selectedNoteGid = null
                        collapsedNodeIds = emptySet()
                        search = ""
                        dirty = false
                        message = "Unencrypted notebook opened."
                    } else {
                        pendingBytes = bytes
                        showPasswordDialog = true
                    }
                } catch (e: Exception) {
                    message = e.message ?: "Could not open file"
                } finally { busy = false }
            }
        }
    }

    val imageLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        val current = notebook
        val gid = selectedNoteGid
        if (uri != null && current != null && gid != null) {
            val note = current.model.notes.singleOrNull { it.gid == gid }
            val entryIndex = note?.entries?.indexOfFirst { it.kind == "rtf" } ?: -1
            if (note != null && note.entries.size == 1 && entryIndex == 0) {
                scope.launch {
                    busy = true
                    try {
                        val result = withContext(Dispatchers.IO) {
                            val displayName = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                                if (cursor.moveToFirst()) cursor.getString(0) else null
                            } ?: "image.jpg"
                            val baseName = displayName.substringAfterLast('/').substringBeforeLast('.', displayName.substringAfterLast('/'))
                                .replace(Regex("[^A-Za-z0-9 _.-]"), "_").ifBlank { "image" }
                            var fileName = "$baseName.jpg"
                            var suffix = 2
                            while (current.model.embeddedImages.any { it.fileName.equals(fileName, ignoreCase = true) }) {
                                fileName = "${baseName}_$suffix.jpg"
                                suffix++
                            }

                            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                            val boundsStream = context.contentResolver.openInputStream(uri)
                                ?: error("Android could not open the selected image")
                            boundsStream.use { BitmapFactory.decodeStream(it, null, bounds) }
                            require(bounds.outWidth > 0 && bounds.outHeight > 0) { "The selected file is not a supported image" }
                            var sample = 1
                            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 1600) sample *= 2
                            val options = BitmapFactory.Options().apply { inSampleSize = sample }
                            val bitmap = context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
                                ?: error("Could not decode the selected image")
                            val jpeg = ByteArrayOutputStream().use { output ->
                                require(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, output)) { "Could not convert the image to JPEG" }
                                output.toByteArray()
                            }
                            val width = bitmap.width
                            val height = bitmap.height
                            bitmap.recycle()
                            val added = KntTextWriter.addEmbeddedImage(
                                current.payload, gid, entryIndex, fileName, jpeg, width, height
                            )
                            val parsed = KntTextParser.parse(added.payload)
                            require(parsed.validate().isEmpty())
                            added.payload to parsed
                        }
                        notebook = current.copy(payload = result.first, model = result.second)
                        dirty = true
                        message = "Image added. Use Save as to write a new .knt file."
                    } catch (e: Exception) {
                        message = e.message ?: "Could not add image"
                    } finally { busy = false }
                }
            } else {
                message = "Images can currently be added to notes with one RTF content entry."
            }
        }
    }

    val saveLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri: Uri? ->
        val current = notebook
        if (uri != null && current != null) {
            scope.launch {
                busy = true
                try {
                    val output = withContext(Dispatchers.IO) {
                        val parsed = KntTextParser.parse(current.payload)
                        val outputBytes = if (current.isEncrypted) {
                            KntCrypto.encrypt(
                                current.encryptedBytes,
                                current.payload,
                                current.password.toCharArray(),
                                noteCount = parsed.notes.size
                            )
                        } else {
                            current.payload
                        }
                        context.contentResolver.openOutputStream(uri, "wt")?.use { it.write(outputBytes) }
                            ?: error("Could not write the selected destination")
                        outputBytes
                    }
                    notebook = current.copy(encryptedBytes = output)
                    dirty = false
                    message = "Notebook saved."
                } catch (e: Exception) {
                    message = e.message ?: "Could not save notebook"
                } finally { busy = false }
            }
        }
    }

    MaterialTheme {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.weight(1f)) {
                        Text("KeyNote", fontSize = 25.sp, fontWeight = FontWeight.Bold)
                        Text("Android notebook", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
                    }
                    OutlinedButton(onClick = { openLauncher.launch(arrayOf("*/*")) }, enabled = !busy) { Text("Open .knt") }
                }
                Spacer(Modifier.height(12.dp))
                if (notebook == null) {
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                        Column(Modifier.padding(18.dp)) {
                            Text("Open an existing KeyNote notebook", fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
                            Spacer(Modifier.height(8.dp))
                            Text("Choose an encrypted or unencrypted .knt file. Encrypted notebooks require a password.")
                            Spacer(Modifier.height(12.dp))
                            Button(onClick = { openLauncher.launch(arrayOf("*/*")) }, enabled = !busy) { Text("Choose notebook") }
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    Text("This preview can browse notebooks, rename note titles, and display note contents with basic RTF formatting. Editing note bodies is not available yet; original content and embedded images remain preserved when saving.", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
                } else {
                    val current = notebook!!
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(current.displayName, modifier = Modifier.weight(1f), fontWeight = FontWeight.SemiBold, maxLines = 1)
                        if (dirty) Text("Unsaved", color = MaterialTheme.colorScheme.tertiary, fontSize = 12.sp)
                        Spacer(Modifier.width(8.dp))
                        Button(onClick = { saveLauncher.launch(current.displayName.substringBeforeLast('.', current.displayName) + "-edited.knt") }, enabled = !busy) { Text("Save as") }
                    }
                    Spacer(Modifier.height(6.dp))
                    OutlinedButton(
                        onClick = {
                            newPassword = ""
                            confirmNewPassword = ""
                            showChangePasswordDialog = true
                        },
                        enabled = !busy
                    ) { Text(if (current.isEncrypted) "Change password" else "Add password") }
                    Text("${current.model.notes.size} notes · ${current.model.folders.size} folders", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                    Spacer(Modifier.height(10.dp))
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        current.model.folders.forEach { folder ->
                            FilterChip(
                                selected = selectedFolderId == folder.folderId,
                                onClick = { selectedFolderId = folder.folderId; selectedNoteGid = null },
                                label = { Text(folder.name.ifBlank { "Folder ${folder.folderId}" }) }
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = search,
                        onValueChange = { search = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("Search note titles") }
                    )
                    Spacer(Modifier.height(8.dp))
                    val folder = current.model.folders.firstOrNull { it.folderId == selectedFolderId }
                        ?: current.model.folders.firstOrNull()
                    if (selectedFolderId == null && folder != null) selectedFolderId = folder.folderId
                    val noteById = current.model.notes.associateBy { it.gid }
                    val treeNodes = folder?.nodes.orEmpty()
                    val visibleNodes = if (search.isNotBlank()) {
                        // Searching shows matching notes even when their branches are collapsed.
                        treeNodes.filter { node ->
                            noteById[node.noteGid]?.name.orEmpty().contains(search, ignoreCase = true)
                        }
                    } else {
                        // The parser supplies the tree in display order with each node's depth.
                        // A collapsed node hides all following nodes at a deeper depth.
                        val result = treeNodes.take(0).toMutableList()
                        val collapsedAncestorLevels = mutableListOf<Int>()
                        treeNodes.forEachIndexed { index, node ->
                            while (collapsedAncestorLevels.isNotEmpty() &&
                                collapsedAncestorLevels.last() >= node.level
                            ) {
                                collapsedAncestorLevels.removeAt(collapsedAncestorLevels.lastIndex)
                            }
                            val hiddenByAncestor = collapsedAncestorLevels.isNotEmpty()
                            if (!hiddenByAncestor) {
                                result.add(node)
                                val hasChildren = treeNodes.getOrNull(index + 1)?.level?.let { it > node.level } == true
                                if (hasChildren && node.nodeGid in collapsedNodeIds) {
                                    collapsedAncestorLevels.add(node.level)
                                }
                            }
                        }
                        result
                    }
                    val hasChildrenByGid = treeNodes.mapIndexed { index, node ->
                        node.nodeGid to (treeNodes.getOrNull(index + 1)?.level?.let { it > node.level } == true)
                    }.toMap()
                    Text(folder?.name ?: "No folders", fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                    Divider(Modifier.padding(vertical = 6.dp))
                    LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        items(visibleNodes, key = { it.nodeGid }) { node ->
                            val note = noteById[node.noteGid]
                            if (note != null) {
                                val isSelected = selectedNoteGid == note.gid
                                val hasChildren = hasChildrenByGid[node.nodeGid] == true
                                val isCollapsed = node.nodeGid in collapsedNodeIds
                                Row(
                                    modifier = Modifier.fillMaxWidth()
                                        .padding(start = (node.level.coerceIn(0, 8) * 14).dp)
                                        .clickable { selectedNoteGid = note.gid }
                                        .padding(horizontal = 10.dp, vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        when {
                                            hasChildren && isCollapsed -> "▸"
                                            hasChildren -> "▾"
                                            isSelected -> "▸"
                                            else -> "•"
                                        },
                                        color = MaterialTheme.colorScheme.primary,
                                        modifier = if (hasChildren) {
                                            Modifier.clickable {
                                                collapsedNodeIds = if (isCollapsed) {
                                                    collapsedNodeIds - node.nodeGid
                                                } else {
                                                    collapsedNodeIds + node.nodeGid
                                                }
                                            }.padding(end = 10.dp)
                                        } else {
                                            Modifier.padding(end = 10.dp)
                                        }
                                    )
                                    Text(note.name.ifBlank { "(Untitled)" }, modifier = Modifier.weight(1f), fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal)
                                    if (isSelected) Text("Selected", color = MaterialTheme.colorScheme.primary, fontSize = 11.sp)
                                }
                                Divider(color = MaterialTheme.colorScheme.surfaceVariant)
                            }
                        }
                    }
                    val selectedNote = current.model.notes.firstOrNull { it.gid == selectedNoteGid }
                    if (selectedNote != null) {
                        val noteHtml = remember(selectedNote, current.model.embeddedImages) {
                            RtfHtmlRenderer.renderNote(selectedNote, current.model.embeddedImages)
                        }
                        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant), shape = RoundedCornerShape(14.dp)) {
                            Column(Modifier.fillMaxWidth().padding(12.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(selectedNote.name, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                                        Text("Note ID ${selectedNote.gid} · ${selectedNote.entries.size} content entries", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                                    }
                                    val editableEntryIndex = selectedNote.entries.indexOfFirst { it.kind == "rtf" }
                                    val rtfSource = selectedNote.entries.firstOrNull()?.rawContent?.toString(Charsets.ISO_8859_1).orEmpty()
                                    val canEditBody = selectedNote.entries.size == 1 && editableEntryIndex == 0 &&
                                        !rtfSource.contains("\\pict") && !rtfSource.contains("img:")
                                    val canAddImage = selectedNote.entries.size == 1 && editableEntryIndex == 0
                                    OutlinedButton(onClick = { editedTitle = selectedNote.name; titleDialog = true }) { Text("Rename") }
                                    Spacer(Modifier.width(6.dp))
                                    OutlinedButton(
                                        enabled = canEditBody,
                                        onClick = {
                                            editedEntryIndex = editableEntryIndex
                                            // Exclude the document head: Android's Html.fromHtml can expose CSS in <style> as note text.
                                            val noteBodyHtml = noteHtml.substringAfter("</head>", noteHtml)
                                            editedBody = Html.fromHtml(noteBodyHtml, Html.FROM_HTML_MODE_LEGACY).toString().trim()
                                            bodyDialog = true
                                        }
                                    ) { Text("Edit") }
                                    Spacer(Modifier.width(6.dp))
                                    OutlinedButton(
                                        enabled = canAddImage && !busy,
                                        onClick = { imageLauncher.launch(arrayOf("image/*")) }
                                    ) { Text("Add image") }
                                }
                                Spacer(Modifier.height(6.dp))
                                if (noteHtml.contains("<body></body>")) {
                                    Text("This note has no text content.", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
                                } else {
                                    AndroidView(
                                        modifier = Modifier.fillMaxWidth().height(250.dp),
                                        factory = { viewContext ->
                                            WebView(viewContext).apply {
                                                settings.javaScriptEnabled = false
                                                settings.allowFileAccess = false
                                                settings.allowContentAccess = false
                                                setBackgroundColor(android.graphics.Color.TRANSPARENT)
                                                loadDataWithBaseURL("about:blank", noteHtml, "text/html", "UTF-8", null)
                                                tag = noteHtml.hashCode()
                                            }
                                        },
                                        update = { webView ->
                                            if (webView.tag != noteHtml.hashCode()) {
                                                webView.loadDataWithBaseURL("about:blank", noteHtml, "text/html", "UTF-8", null)
                                                webView.tag = noteHtml.hashCode()
                                            }
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
                if (busy) {
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.height(20.dp).width(20.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(10.dp)); Text("Working…", fontSize = 13.sp)
                    }
                }
            }
        }
    }

    if (showPasswordDialog) {
        AlertDialog(
            onDismissRequest = { showPasswordDialog = false; pendingBytes = null },
            title = { Text("Notebook password") },
            text = {
                Column {
                    Text("Enter the password for $pendingName")
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        visualTransformation = PasswordVisualTransformation(),
                        label = { Text("Password") }
                    )
                }
            },
            confirmButton = {
                TextButton(enabled = password.isNotEmpty() && !busy, onClick = {
                    val bytes = pendingBytes ?: return@TextButton
                    val entered = password
                    showPasswordDialog = false
                    scope.launch {
                        busy = true
                        try {
                            val opened = withContext(Dispatchers.IO) {
                                val decrypted = KntCrypto.decrypt(bytes, entered.toCharArray())
                                val parsed = KntTextParser.parse(decrypted.payload)
                                val errors = parsed.validate()
                                require(errors.isEmpty()) { errors.joinToString("; ") }
                                OpenNotebook(pendingName, bytes, decrypted.payload, entered, parsed, true)
                            }
                            notebook = opened
                            selectedFolderId = opened.model.folders.firstOrNull()?.folderId
                            selectedNoteGid = null
                            collapsedNodeIds = emptySet()
                            search = ""
                            dirty = false
                            message = "Notebook opened."
                        } catch (e: Exception) {
                            message = e.message ?: "Could not decrypt notebook"
                        } finally { busy = false; password = ""; pendingBytes = null }
                    }
                }) { Text("Open") }
            },
            dismissButton = { TextButton(onClick = { showPasswordDialog = false; pendingBytes = null }) { Text("Cancel") } }
        )
    }

    if (showChangePasswordDialog) {
        val currentForPasswordDialog = notebook
        val passwordsMatch = newPassword.length >= 5 && newPassword == confirmNewPassword
        AlertDialog(
            onDismissRequest = {
                showChangePasswordDialog = false
                newPassword = ""
                confirmNewPassword = ""
            },
            title = {
                Text(if (currentForPasswordDialog?.isEncrypted == true) "Change notebook password" else "Protect notebook")
            },
            text = {
                Column {
                    Text(
                        if (currentForPasswordDialog?.isEncrypted == true)
                            "Enter the new password twice (at least 5 characters). The change will take effect when you save a new copy of this notebook."
                        else
                            "Enter a password twice (at least 5 characters) to protect this notebook. Protection takes effect when you save a new copy."
                    )
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = newPassword,
                        onValueChange = { newPassword = it },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        visualTransformation = PasswordVisualTransformation(),
                        label = { Text("New password") }
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = confirmNewPassword,
                        onValueChange = { confirmNewPassword = it },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        visualTransformation = PasswordVisualTransformation(),
                        label = { Text("Confirm new password") },
                        isError = confirmNewPassword.isNotEmpty() && newPassword != confirmNewPassword
                    )
                    if (newPassword.isNotEmpty() && newPassword.length < 5) {
                        Text("Use at least 5 characters.", color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
                    } else if (confirmNewPassword.isNotEmpty() && newPassword != confirmNewPassword) {
                        Text("The passwords do not match.", color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = passwordsMatch && !busy,
                    onClick = {
                        val current = notebook
                        if (current != null) {
                            val template = if (current.isEncrypted) {
                                current.encryptedBytes
                            } else {
                                KntCrypto.createEncryptionTemplate(current.model.notes.size)
                            }
                            notebook = current.copy(
                                encryptedBytes = template,
                                password = newPassword,
                                isEncrypted = true
                            )
                            dirty = true
                            showChangePasswordDialog = false
                            message = if (current.isEncrypted) {
                                "New password set for this session. Use Save as to create a notebook protected by the new password."
                            } else {
                                "Password protection enabled for this session. Use Save as to create an encrypted copy of this notebook."
                            }
                            newPassword = ""
                            confirmNewPassword = ""
                        }
                    }
                ) { Text("Apply") }
            },
            dismissButton = {
                TextButton(onClick = {
                    showChangePasswordDialog = false
                    newPassword = ""
                    confirmNewPassword = ""
                }) { Text("Cancel") }
            }
        )
    }

    if (bodyDialog) {
        AlertDialog(
            onDismissRequest = { bodyDialog = false },
            title = { Text("Edit note text") },
            text = {
                Column {
                    Text("This first editor handles notes with one RTF entry. Saving replaces that entry's formatting with basic text formatting.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = editedBody,
                        onValueChange = { editedBody = it },
                        modifier = Modifier.fillMaxWidth().height(300.dp),
                        label = { Text("Note contents") }
                    )
                }
            },
            confirmButton = {
                TextButton(enabled = !busy, onClick = {
                    val current = notebook
                    val gid = selectedNoteGid
                    if (current != null && gid != null && editedEntryIndex >= 0) {
                        val bodyToSave = editedBody
                        bodyDialog = false
                        scope.launch {
                            busy = true
                            try {
                                val result = withContext(Dispatchers.IO) {
                                    val replacement = KntTextWriter.makeRtfDocument(bodyToSave)
                                    val edited = KntTextWriter.replaceRtfEntry(current.payload, gid, editedEntryIndex, replacement)
                                    val parsed = KntTextParser.parse(edited.payload)
                                    require(parsed.validate().isEmpty())
                                    edited.payload to parsed
                                }
                                notebook = current.copy(payload = result.first, model = result.second)
                                dirty = true
                                message = "Note text updated in memory. Use Save as to write a new .knt file."
                            } catch (e: Exception) {
                                message = e.message ?: "Could not edit note"
                            } finally {
                                busy = false
                            }
                        }
                    }
                }) { Text("Apply") }
            },
            dismissButton = { TextButton(onClick = { bodyDialog = false }) { Text("Cancel") } }
        )
    }

    if (titleDialog) {
        AlertDialog(
            onDismissRequest = { titleDialog = false },
            title = { Text("Rename note") },
            text = {
                OutlinedTextField(value = editedTitle, onValueChange = { editedTitle = it }, singleLine = true, label = { Text("Note title") })
            },
            confirmButton = {
                TextButton(onClick = {
                    val current = notebook
                    val gid = selectedNoteGid
                    if (current != null && gid != null) {
                        try {
                            val edited = KntTextWriter.replaceNoteName(current.payload, gid, editedTitle)
                            val parsed = KntTextParser.parse(edited.payload)
                            require(parsed.validate().isEmpty())
                            notebook = current.copy(payload = edited.payload, model = parsed)
                            dirty = true
                            titleDialog = false
                        } catch (e: Exception) { message = e.message ?: "Could not rename note" }
                    }
                }) { Text("Apply") }
            },
            dismissButton = { TextButton(onClick = { titleDialog = false }) { Text("Cancel") } }
        )
    }

    message?.let { text ->
        AlertDialog(onDismissRequest = { message = null }, title = { Text("KeyNote Android") }, text = { Text(text) }, confirmButton = { TextButton(onClick = { message = null }) { Text("OK") } })
    }
}
