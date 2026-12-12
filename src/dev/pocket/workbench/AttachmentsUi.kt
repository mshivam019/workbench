package dev.pocket.workbench

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Locale

/** Attachment previews read only the bounded private copies, never the provider's source. */
internal object AttachmentsUi {
    fun blocked(attachments: JSONArray, engine: String): JSONObject? {
        for (index in 0 until attachments.length()) {
            val item = attachments.getJSONObject(index)
            if (AttachmentPolicy.action(item.getString("mime"), engine) != AttachmentPolicy.Action.SEND) return item
        }
        return null
    }

    @Composable fun Composer(a: MainActivity, project: String, attachments: JSONArray, blocked: JSONObject?, engine: String,
                             enabled: Boolean, chooseEngine: () -> Unit) {
        Rows(a, attachments, enabled) { path -> ChatAttachments.remove(a, project, path) }
        val error = ChatAttachments.error(a, project)
        if (error.isNotBlank()) Text(error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        if (blocked == null) return
        val action = AttachmentPolicy.action(blocked.getString("mime"), engine)
        val name = blocked.optString("name")
        val switchable = action == AttachmentPolicy.Action.IMAGE_TEXT &&
            AttachmentPolicy.action(blocked.getString("mime"), "omp") == AttachmentPolicy.Action.SEND
        val message = when {
            action == AttachmentPolicy.Action.UNSUPPORTED -> "Remove $name. Chat accepts text, code, PDFs and images."
            action == AttachmentPolicy.Action.PDF_TEXT -> "Review the PDF text before sending."
            switchable -> "Antigravity needs text. Switch CLI to send the picture."
            else -> "This image format needs text extraction. To send the picture, use PNG, JPEG, GIF or WebP."
        }
        Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (action == AttachmentPolicy.Action.UNSUPPORTED) return
        Text("Text stays on this device until you send it. Google receives ML Kit usage and performance metrics.",
            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        var extracting by remember(project, blocked.optString("path")) { mutableStateOf(false) }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FilledTonalButton(onClick = { extracting = true }, enabled = enabled, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)) {
                Text("Extract text")
            }
            if (switchable) TextButton(onClick = chooseEngine, enabled = enabled) { Text("Switch CLI") }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        if (extracting) Extract(a, project, blocked, action == AttachmentPolicy.Action.PDF_TEXT) { extracting = false }
    }

    @Composable private fun Extract(context: Context, project: String, entry: JSONObject, pdf: Boolean, close: () -> Unit) {
        val path = entry.getString("path")
        val result by produceState<PreviewData?>(null, path) {
            value = withContext(Dispatchers.IO) {
                try {
                    PreviewData(text = AttachmentText.read(ChatAttachments.privateFile(context, path), pdf))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: SecurityException) {
                    PreviewData(note = "Cannot open this file. For a protected PDF, choose an unlocked copy.")
                } catch (error: Exception) {
                    PreviewData(note = error.message ?: "Could not extract text. Try another file.")
                }
            }
        }
        val text = result?.text
        AlertDialog(
            onDismissRequest = close,
            title = { Text("Review extracted text") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(entry.optString("name"), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelMedium)
                    when {
                        result == null -> { Loading.Spinner(size = 24.dp); Text("Reading on this device…") }
                        text == null -> Text(result!!.note, color = MaterialTheme.colorScheme.error)
                        else -> {
                            Text("Check names and numbers. Only this text will replace the attachment in your draft.", style = MaterialTheme.typography.bodySmall)
                            SelectionContainer(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                                Text(text, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                if (text != null) TextButton(onClick = { ChatAttachments.useText(context, project, entry, text); close() }) { Text("Use text") }
            },
            dismissButton = { TextButton(onClick = close) { Text("Cancel") } }
        )
    }

    @Composable fun Review(context: Context, attachments: JSONArray) {
        Rows(context, attachments, false, null)
    }

    @Composable private fun Rows(context: Context, attachments: JSONArray, removable: Boolean, onRemove: ((String) -> Unit)?) {
        var selected by remember { mutableStateOf<JSONObject?>(null) }
        if (attachments.length() > 0) Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            for (i in 0 until attachments.length()) {
                val entry = attachments.optJSONObject(i) ?: continue
                Row(verticalAlignment = Alignment.CenterVertically) {
                    AssistChip(
                        onClick = { selected = entry },
                        label = {
                            Column(Modifier.widthIn(max = 210.dp)) {
                                Text(entry.optString("name", "Attachment"), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(size(entry.optLong("size")), style = MaterialTheme.typography.labelSmall)
                            }
                        },
                        leadingIcon = {
                            Icon(if (entry.optString("mime").startsWith("image/")) Icons.Default.Image else Icons.Default.InsertDriveFile,
                                null, Modifier.size(18.dp))
                        }
                    )
                    if (onRemove != null) IconButton(
                        onClick = { onRemove(entry.optString("path")) }, enabled = removable, modifier = Modifier.size(40.dp)
                    ) { Icon(Icons.Default.Close, "Remove ${entry.optString("name")}", Modifier.size(18.dp)) }
                }
            }
        }
        selected?.let { entry -> Preview(context, entry) { selected = null } }
    }

    private data class PreviewData(val bitmap: Bitmap? = null, val text: String? = null, val note: String = "")

    @Composable private fun Preview(context: Context, entry: JSONObject, onClose: () -> Unit) {
        val path = entry.optString("path")
        val mime = entry.optString("mime")
        val preview by produceState<PreviewData?>(null, path, mime) {
            value = withContext(Dispatchers.IO) {
                try {
                    val file = ChatAttachments.privateFile(context, path)
                    if (file.length() > ChatAttachments.MAX_FILE_BYTES) throw IllegalStateException("The private copy exceeds the attachment size limit.")
                    when {
                        mime.startsWith("image/") -> {
                            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                            BitmapFactory.decodeFile(file.path, bounds)
                            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) PreviewData(note = "This image format cannot be previewed on this device.")
                            else {
                                var sample = 1
                                while (bounds.outWidth.toLong() / sample * (bounds.outHeight.toLong() / sample) > 2_000_000L) sample *= 2
                                val options = BitmapFactory.Options().apply { inSampleSize = sample }
                                val bitmap = BitmapFactory.decodeFile(file.path, options)
                                PreviewData(bitmap = bitmap, note = if (bitmap == null) "This image could not be decoded." else "")
                            }
                        }
                        isText(mime) -> {
                            val bytes = ByteArrayOutputStream()
                            file.inputStream().use { input ->
                                val buffer = ByteArray(4096)
                                var remaining = 32769
                                while (remaining > 0) {
                                    val count = input.read(buffer, 0, minOf(buffer.size, remaining))
                                    if (count < 0) break
                                    bytes.write(buffer, 0, count)
                                    remaining -= count
                                }
                            }
                            val content = bytes.toByteArray()
                            PreviewData(text = String(content, 0, minOf(content.size, 32768), Charsets.UTF_8),
                                note = if (content.size > 32768) "Preview shows the first 32 KiB. The full private copy will be attached." else "")
                        }
                        else -> PreviewData(note = "No preview for this file type.")
                    }
                } catch (error: Exception) {
                    PreviewData(note = "Preview unavailable: ${error.message ?: error.javaClass.simpleName}")
                }
            }
        }
        AlertDialog(
            onDismissRequest = onClose,
            title = { Text(entry.optString("name", "Attachment"), maxLines = 3, overflow = TextOverflow.Ellipsis) },
            text = {
                Column(Modifier.fillMaxWidth().heightIn(max = 460.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("${size(entry.optLong("size"))} · $mime", style = MaterialTheme.typography.labelMedium)
                    val data = preview
                    if (data == null) Loading.Spinner(size = 32.dp)
                    data?.bitmap?.let { bitmap ->
                        Image(bitmap.asImageBitmap(), entry.optString("name"), Modifier.fillMaxWidth().heightIn(max = 320.dp), contentScale = ContentScale.Fit)
                    }
                    data?.text?.let { text -> SelectionContainer { Text(text, style = MaterialTheme.typography.bodySmall) } }
                    if (!data?.note.isNullOrBlank()) Text(data!!.note, style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = { TextButton(onClick = onClose) { Text("Close") } }
        )
    }

    private fun isText(mime: String) = mime.startsWith("text/") || mime in setOf(
        "application/json", "application/xml", "application/javascript", "application/x-javascript",
        "application/yaml", "application/x-yaml", "application/toml", "application/sql"
    ) || mime.endsWith("+json") || mime.endsWith("+xml")

    private fun size(bytes: Long): String = when {
        bytes >= 1024 * 1024 -> String.format(Locale.ROOT, "%.1f MiB", bytes / (1024.0 * 1024))
        bytes >= 1024 -> String.format(Locale.ROOT, "%.1f KiB", bytes / 1024.0)
        else -> "$bytes B"
    }
}
