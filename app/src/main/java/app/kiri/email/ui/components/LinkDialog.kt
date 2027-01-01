package app.kiri.email.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.kiri.email.R

/** A link to look at before it opens. [shown] is the other address that its text names, if it does. */
data class LinkQuestion(val url: String, val shown: String? = null)

/** Shows where a link really goes. */
@Composable
fun LinkDialog(question: LinkQuestion, onDismiss: () -> Unit, onOpen: () -> Unit) {
    val context = LocalContext.current
    val shown = question.shown
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(if (shown == null) R.string.link_title else R.string.link_other_title)) },
        text = {
            Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
                if (shown != null) {
                    Text(stringResource(R.string.link_other_body, shown), Modifier.padding(bottom = 12.dp))
                }
                Text(question.url, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyMedium)
            }
        },
        confirmButton = {
            TextButton(onClick = onOpen) {
                Text(stringResource(R.string.open), color = if (shown == null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            Row {
                TextButton(
                    onClick = {
                        context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("", question.url))
                        onDismiss()
                    },
                ) { Text(stringResource(R.string.link_copy)) }
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
            }
        },
    )
}
