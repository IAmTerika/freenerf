package dev.freenerf.app.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.freenerf.app.net.SshDirectoryListing
import kotlinx.coroutines.CancellationException

@Composable
fun SshDirectoryPickerDialog(
    initialPath: String,
    loadDirectory: suspend (String) -> SshDirectoryListing,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var directory by remember { mutableStateOf(initialPath) }
    var listing by remember { mutableStateOf<SshDirectoryListing?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    var refreshKey by remember { mutableStateOf(0) }

    LaunchedEffect(directory, refreshKey) {
        loading = true
        error = null
        try {
            listing = loadDirectory(directory)
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: Exception) {
            listing = null
            error = exception.message ?: "Could not read this remote directory."
        } finally {
            loading = false
        }
    }
    val currentListing = listing

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Choose SSH workspace") },
        text = {
            Column(
                Modifier.fillMaxWidth().heightIn(min = 260.dp, max = 460.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = {
                            parentDirectory(currentListing?.path ?: directory)?.let {
                                directory = it
                            }
                        },
                        enabled = !loading &&
                            parentDirectory(currentListing?.path ?: directory) != null,
                    ) {
                        Icon(Icons.Filled.ArrowUpward, contentDescription = "Parent directory")
                    }
                    Text(
                        text = currentListing?.path ?: directory.ifBlank { "SSH home" },
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                error?.let { message ->
                    Text(
                        message,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    TextButton(onClick = { refreshKey++ }) { Text("Retry") }
                }

                when {
                    loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                    currentListing?.directories.isNullOrEmpty() && error == null ->
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text(
                                "No subfolders",
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    currentListing != null -> LazyColumn(Modifier.fillMaxSize()) {
                        items(currentListing.directories, key = { it }) { name ->
                            ListItem(
                                headlineContent = {
                                    Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                },
                                leadingContent = {
                                    Icon(
                                        Icons.Filled.Folder,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                    )
                                },
                                modifier = Modifier.clickable {
                                    directory = joinRemotePath(currentListing.path, name)
                                },
                            )
                            HorizontalDivider()
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { currentListing?.path?.let(onSelect) },
                enabled = !loading && currentListing != null,
            ) { Text("Use this folder") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

private fun parentDirectory(path: String): String? {
    val normalized = path.trimEnd('/')
    if (normalized.isEmpty()) return null
    val separator = normalized.lastIndexOf('/')
    return when {
        separator < 0 -> null
        separator == 0 -> "/"
        else -> normalized.substring(0, separator)
    }
}

private fun joinRemotePath(directory: String, name: String): String =
    if (directory == "/") "/$name" else "${directory.trimEnd('/')}/$name"
