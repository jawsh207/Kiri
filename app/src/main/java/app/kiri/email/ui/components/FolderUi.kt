package app.kiri.email.ui.components

import android.content.Context
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.Archive
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Drafts
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Inbox
import androidx.compose.material.icons.outlined.Outbox
import androidx.compose.material.icons.outlined.Report
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import app.kiri.email.R
import app.kiri.email.data.Folder

/** Text and icon for one standard folder. Custom folders use the defaults. */
private data class FolderMeta(
    val labelRes: Int,
    val icon: ImageVector,
    val emptyTitleRes: Int,
    val emptyBodyRes: Int,
)

private fun Folder.meta(): FolderMeta? = when (key) {
    Folder.Inbox.key -> FolderMeta(R.string.tab_inbox, Icons.Outlined.Inbox, R.string.inbox_empty_title, R.string.inbox_empty_body)
    Folder.Starred.key -> FolderMeta(R.string.tab_starred, Icons.Outlined.StarBorder, R.string.starred_empty_title, R.string.starred_empty_body)
    Folder.Sent.key -> FolderMeta(R.string.folder_sent, Icons.AutoMirrored.Outlined.Send, R.string.sent_empty_title, R.string.sent_empty_body)
    Folder.Outbox.key -> FolderMeta(R.string.folder_outbox, Icons.Outlined.Outbox, R.string.outbox_empty_title, R.string.outbox_empty_body)
    Folder.Archive.key -> FolderMeta(R.string.folder_archive, Icons.Outlined.Archive, R.string.archive_empty_title, R.string.archive_empty_body)
    Folder.Drafts.key -> FolderMeta(R.string.folder_drafts, Icons.Outlined.Drafts, R.string.drafts_empty_title, R.string.drafts_empty_body)
    Folder.Spam.key -> FolderMeta(R.string.folder_spam, Icons.Outlined.Report, R.string.spam_empty_title, R.string.spam_empty_body)
    Folder.Trash.key -> FolderMeta(R.string.folder_trash, Icons.Outlined.Delete, R.string.trash_empty_title, R.string.trash_empty_body)
    else -> null
}

fun Folder.title(context: Context): String =
    meta()?.let { context.getString(it.labelRes) } ?: title ?: key

@Composable
fun Folder.title(): String = title(LocalContext.current)

fun Folder.icon(): ImageVector = meta()?.icon ?: Icons.Outlined.Folder

@Composable
fun Folder.emptyTitle(): String =
    meta()?.let { stringResource(it.emptyTitleRes) } ?: stringResource(R.string.folder_empty_title)

@Composable
fun Folder.emptyBody(): String =
    meta()?.let { stringResource(it.emptyBodyRes) } ?: stringResource(R.string.folder_empty_body)
