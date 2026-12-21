package app.kiri.email.ui.components

import androidx.annotation.StringRes
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.Archive
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Drafts
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Inbox
import androidx.compose.material.icons.outlined.Report
import androidx.compose.ui.graphics.vector.ImageVector
import app.kiri.email.R
import app.kiri.email.data.Folder

@StringRes
fun Folder.labelRes(): Int = when (this) {
    Folder.Inbox -> R.string.tab_inbox
    Folder.Sent -> R.string.tab_sent
    Folder.Outbox -> R.string.folder_outbox
    Folder.Archive -> R.string.folder_archive
    Folder.Drafts -> R.string.folder_drafts
    Folder.Spam -> R.string.folder_spam
    Folder.Trash -> R.string.folder_trash
}

fun Folder.icon(): ImageVector = when (this) {
    Folder.Inbox -> Icons.Outlined.Inbox
    Folder.Sent -> Icons.AutoMirrored.Outlined.Send
    Folder.Outbox -> Icons.AutoMirrored.Outlined.Send
    Folder.Archive -> Icons.Outlined.Archive
    Folder.Drafts -> Icons.Outlined.Drafts
    Folder.Spam -> Icons.Outlined.Report
    Folder.Trash -> Icons.Outlined.Delete
}

@StringRes
fun Folder.emptyTitleRes(): Int = when (this) {
    Folder.Inbox -> R.string.inbox_empty_title
    Folder.Sent -> R.string.sent_empty_title
    Folder.Outbox -> R.string.outbox_empty_title
    Folder.Archive -> R.string.archive_empty_title
    Folder.Drafts -> R.string.drafts_empty_title
    Folder.Spam -> R.string.spam_empty_title
    Folder.Trash -> R.string.trash_empty_title
}

@StringRes
fun Folder.emptyBodyRes(): Int = when (this) {
    Folder.Inbox -> R.string.inbox_empty_body
    Folder.Sent -> R.string.sent_empty_body
    Folder.Outbox -> R.string.outbox_empty_body
    Folder.Archive -> R.string.archive_empty_body
    Folder.Drafts -> R.string.drafts_empty_body
    Folder.Spam -> R.string.spam_empty_body
    Folder.Trash -> R.string.trash_empty_body
}

/** Folders in the middle tab, in order. */
val OTHER_FOLDERS = listOf(Folder.Outbox, Folder.Archive, Folder.Drafts, Folder.Spam, Folder.Trash)

