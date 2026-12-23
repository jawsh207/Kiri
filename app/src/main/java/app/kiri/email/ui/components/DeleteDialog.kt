package app.kiri.email.ui.components

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import app.kiri.email.R
import app.kiri.email.data.Folder
import app.kiri.email.data.MessageSummary

/**
 * True when deleting [message] removes it from the server for good: it is already in Trash, or
 * the server has no Trash folder to move it to. A Sent copy counts too, because deleting it also
 * deletes the server's copy. Drafts are not on this list.
 */
fun deletesForever(message: MessageSummary, folders: List<Folder>): Boolean =
    (message.uid != null || message.folder == Folder.Sent) && !message.folder.isLocalOnly &&
        (message.folder == Folder.Trash || folders.none { it == Folder.Trash })

/** Asks before mail is removed from the server for good. */
@Composable
fun DeleteForeverDialog(hasTrash: Boolean, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.delete_forever_title)) },
        text = { Text(stringResource(if (hasTrash) R.string.delete_forever_body else R.string.delete_forever_no_trash)) },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(stringResource(R.string.delete_forever), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}
