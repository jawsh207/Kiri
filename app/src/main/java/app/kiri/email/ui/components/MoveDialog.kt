package app.kiri.email.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.kiri.email.R
import app.kiri.email.data.Folder

/** Lets the user move selected mail to a server folder other than its current folder. */
@Composable
fun MoveTargetDialog(
    currentFolder: Folder?,
    onDismiss: () -> Unit,
    onMove: (Folder) -> Unit,
) {
    val targets = listOf(Folder.Inbox, Folder.Archive, Folder.Drafts, Folder.Spam, Folder.Trash)
        .filter { it != currentFolder }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.move_to)) },
        text = {
            Column {
                for (target in targets) {
                    TextButton(
                        onClick = { onMove(target) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(target.icon(), null, Modifier.size(20.dp))
                            Spacer(Modifier.width(12.dp))
                            Text(stringResource(target.labelRes()), style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}
