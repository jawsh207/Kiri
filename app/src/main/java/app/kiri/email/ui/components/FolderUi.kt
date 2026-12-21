package app.kiri.email.ui.components

import android.content.Context
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.Archive
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Drafts
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Inbox
import androidx.compose.material.icons.outlined.Report
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import app.kiri.email.R
import app.kiri.email.data.Folder

private fun standardLabelRes(folder: Folder): Int? = when (folder.key) {
    Folder.Inbox.key -> R.string.tab_inbox
    Folder.Sent.key -> R.string.tab_sent
    Folder.Outbox.key -> R.string.folder_outbox
    Folder.Archive.key -> R.string.folder_archive
    Folder.Drafts.key -> R.string.folder_drafts
    Folder.Spam.key -> R.string.folder_spam
    Folder.Trash.key -> R.string.folder_trash
    else -> null
}

fun Folder.title(context: Context): String =
    standardLabelRes(this)?.let { context.getString(it) } ?: title ?: key

@Composable
fun Folder.title(): String = title(LocalContext.current)

fun Folder.icon(): ImageVector = when (key) {
    Folder.Inbox.key -> Icons.Outlined.Inbox
    Folder.Sent.key -> Icons.AutoMirrored.Outlined.Send
    Folder.Outbox.key -> Icons.AutoMirrored.Outlined.Send
    Folder.Archive.key -> Icons.Outlined.Archive
    Folder.Drafts.key -> Icons.Outlined.Drafts
    Folder.Spam.key -> Icons.Outlined.Report
    Folder.Trash.key -> Icons.Outlined.Delete
    else -> Icons.Outlined.Folder
}

private fun standardEmptyTitleRes(folder: Folder): Int? = when (folder.key) {
    Folder.Inbox.key -> R.string.inbox_empty_title
    Folder.Sent.key -> R.string.sent_empty_title
    Folder.Outbox.key -> R.string.outbox_empty_title
    Folder.Archive.key -> R.string.archive_empty_title
    Folder.Drafts.key -> R.string.drafts_empty_title
    Folder.Spam.key -> R.string.spam_empty_title
    Folder.Trash.key -> R.string.trash_empty_title
    else -> null
}

private fun standardEmptyBodyRes(folder: Folder): Int? = when (folder.key) {
    Folder.Inbox.key -> R.string.inbox_empty_body
    Folder.Sent.key -> R.string.sent_empty_body
    Folder.Outbox.key -> R.string.outbox_empty_body
    Folder.Archive.key -> R.string.archive_empty_body
    Folder.Drafts.key -> R.string.drafts_empty_body
    Folder.Spam.key -> R.string.spam_empty_body
    Folder.Trash.key -> R.string.trash_empty_body
    else -> null
}

@Composable
fun Folder.emptyTitle(): String =
    standardEmptyTitleRes(this)?.let { stringResource(it) } ?: stringResource(R.string.folder_empty_title)

@Composable
fun Folder.emptyBody(): String =
    standardEmptyBodyRes(this)?.let { stringResource(it) } ?: stringResource(R.string.folder_empty_body)
