package app.kiri.email.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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

/**
 * Folders offered as move targets: Inbox and every server folder except the current one.
 * Sent, Drafts and Outbox are not move targets.
 */
fun moveTargets(currentFolder: Folder?, folders: List<Folder>): List<Folder> = buildList {
    add(Folder.Inbox)
    for (folder in folders) {
        if (folder == Folder.Inbox || folder == Folder.Sent || folder == Folder.Outbox || folder == Folder.Drafts) continue
        add(folder)
    }
}.filter { it != currentFolder }.distinctBy { it.key }

/**
 * Lets the user move selected mail to Inbox or any server folder, including folders the user
 * made on the server.
 */
@Composable
fun MoveTargetDialog(
    currentFolder: Folder?,
    folders: List<Folder>,
    onDismiss: () -> Unit,
    onMove: (Folder) -> Unit,
) {
    val targets = moveTargets(currentFolder, folders)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.move_to)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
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
                            Text(target.title(), style = MaterialTheme.typography.bodyLarge)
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
