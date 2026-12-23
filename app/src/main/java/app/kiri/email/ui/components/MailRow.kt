package app.kiri.email.ui.components

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.kiri.email.R
import app.kiri.email.data.Folder
import app.kiri.email.data.MessageSummary
import app.kiri.email.mail.Addresses
import app.kiri.email.ui.listTime

/** A round initial badge, like the avatars in Contacts. */
@Composable
fun InitialAvatar(name: String, address: String, size: Dp = 44.dp, onClick: (() -> Unit)? = null) {
    val scheme = MaterialTheme.colorScheme
    val key = address.lowercase().ifBlank { name.lowercase() }
    val pick = if (key.isEmpty()) 0 else (key.sumOf { it.code } % 4)
    val (background, foreground) = when (pick) {
        0 -> scheme.primaryContainer to scheme.onPrimaryContainer
        1 -> scheme.secondaryContainer to scheme.onSecondaryContainer
        2 -> scheme.tertiaryContainer to scheme.onTertiaryContainer
        else -> scheme.surfaceContainerHighest to scheme.onSurfaceVariant
    }
    val letter = (name.trim().firstOrNull() ?: address.firstOrNull() ?: '?').uppercaseChar().toString()
    Box(
        Modifier.size(size).clip(CircleShape).background(background).then(
            if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier,
        ),
        contentAlignment = Alignment.Center,
    ) {
        Text(letter, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = foreground)
    }
}

/**
 * One message in a folder list. Unread mail is bold and has a small dot. The sender (or, in
 * Sent, the recipients) comes first, then the subject and a preview. Long press or a tap on
 * the sender image starts multi-select; selected rows use the container colour. In the
 * Outbox, [status] says whether the message is waiting, being sent or needs the user ([failed]).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun MailRow(
    message: MessageSummary,
    folder: Folder,
    shape: Shape,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    status: String? = null,
    failed: Boolean = false,
    onLongClick: (() -> Unit)? = null,
    onAvatarClick: (() -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val context = LocalContext.current
    val outgoing = folder == Folder.Sent || folder == Folder.Outbox || (folder == Folder.Drafts && message.uid == null)
    val title = if (outgoing) {
        val names = Addresses.parseList(message.to).map { it.name.ifBlank { it.address } }
            .ifEmpty { Addresses.parseList(message.cc).map { it.name.ifBlank { it.address } } }
        stringResource(R.string.to_prefix, names.joinToString(", ").ifBlank { stringResource(R.string.no_recipient) })
    } else {
        message.fromName.ifBlank { message.fromAddress.ifBlank { stringResource(R.string.no_sender) } }
    }
    val avatarName = if (outgoing) message.to else message.fromName
    val avatarAddress = if (outgoing) message.to else message.fromAddress
    val unread = !message.read
    val unreadLabel = stringResource(R.string.unread)
    val bodyWeight = if (unread) FontWeight.SemiBold else FontWeight.Normal
    val rowModifier = modifier.fillMaxWidth().combinedClickable(onClick = onClick, onLongClick = onLongClick)
    Surface(shape = shape, color = if (selected) scheme.secondaryContainer else scheme.surfaceBright, modifier = rowModifier) {
        Row(Modifier.padding(start = 14.dp, end = 14.dp, top = 12.dp, bottom = 12.dp)) {
            InitialAvatar(avatarName, avatarAddress, size = 42.dp, onClick = onAvatarClick)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        title,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = if (unread) FontWeight.Bold else FontWeight.Medium,
                        color = scheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        listTime(message.dateMillis, context),
                        style = MaterialTheme.typography.labelMedium,
                        color = if (unread) scheme.primary else scheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
                Spacer(Modifier.height(2.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        message.subject.ifBlank { stringResource(R.string.no_subject) },
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = bodyWeight,
                        color = scheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (status != null) {
                        Spacer(Modifier.width(6.dp))
                        Text(
                            status,
                            style = MaterialTheme.typography.labelMedium,
                            color = if (failed) scheme.error else scheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                    if (message.starred) {
                        Spacer(Modifier.width(6.dp))
                        Icon(
                            Icons.Rounded.Star,
                            stringResource(R.string.starred),
                            Modifier.size(16.dp),
                            tint = scheme.tertiary,
                        )
                    }
                    if (unread) {
                        Spacer(Modifier.width(6.dp))
                        Box(
                            Modifier.size(8.dp).clip(CircleShape).background(scheme.primary)
                                .semantics { contentDescription = unreadLabel },
                        )
                    }
                }
                if (message.preview.isNotBlank()) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        message.preview,
                        style = MaterialTheme.typography.bodyMedium,
                        color = scheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
