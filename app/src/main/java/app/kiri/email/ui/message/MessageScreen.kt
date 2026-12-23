package app.kiri.email.ui.message

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.DriveFileMove
import androidx.compose.material.icons.automirrored.rounded.Reply
import androidx.compose.material.icons.automirrored.rounded.ReplyAll
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.outlined.Archive
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.kiri.email.R
import app.kiri.email.data.ComposeSeed
import app.kiri.email.data.Folder
import app.kiri.email.data.FullMessage
import app.kiri.email.data.OutboxStatus
import app.kiri.email.mail.Addresses
import app.kiri.email.mail.MailException
import app.kiri.email.mail.mailErrorRes
import app.kiri.email.ui.KiriViewModel
import app.kiri.email.ui.components.BackTopBar
import app.kiri.email.ui.components.DeleteForeverDialog
import app.kiri.email.ui.components.EmptyState
import app.kiri.email.ui.components.ErrorBanner
import app.kiri.email.ui.components.InitialAvatar
import app.kiri.email.ui.components.MailHtmlView
import app.kiri.email.ui.components.MoveTargetDialog
import app.kiri.email.ui.components.deletesForever
import app.kiri.email.ui.components.moveTargets
import app.kiri.email.ui.fullTime
import kotlinx.coroutines.CancellationException

private sealed interface LoadState {
    data object Loading : LoadState
    data class Ready(val message: FullMessage) : LoadState
    data class Failed(val text: String) : LoadState
}

/**
 * One message. The body is fetched and cleaned on a background thread if it is not cached yet.
 * HTML is drawn in a locked WebView; remote images stay blocked until the user taps the button
 * near the sender card. Opening marks the message read locally and tells the server in the
 * background. A message in the Outbox has Edit and Send now in place of the reply buttons.
 */
@Composable
fun MessageScreen(
    viewModel: KiriViewModel,
    messageId: String,
    onBack: () -> Unit,
    onReply: (ComposeSeed) -> Unit,
    onEditQueued: (String) -> Unit,
    onOpenLink: (String) -> Unit,
) {
    val context = LocalContext.current
    val snackbar = remember { SnackbarHostState() }
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    val action = remember(messageId) { viewModel.messageActionState(messageId) }
    val busy by action.busy
    val actionDone by action.done
    val actionError by action.error
    var state by remember(messageId) { mutableStateOf<LoadState>(LoadState.Loading) }
    var attempt by remember(messageId) { mutableIntStateOf(0) }
    var imagesRequested by remember(messageId) { mutableStateOf(false) }
    var showMoveDialog by remember(messageId) { mutableStateOf(false) }
    var confirmDelete by remember(messageId) { mutableStateOf(false) }
    LaunchedEffect(messageId, attempt) {
        state = LoadState.Loading
        state = try {
            val message = viewModel.openMessage(messageId)
            if (message != null) LoadState.Ready(message) else LoadState.Failed(context.getString(R.string.message_body_error))
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            LoadState.Failed(context.getString(mailErrorRes(error)))
        }
    }
    val ready = state as? LoadState.Ready

    // The action runs in the view model, so rotation keeps it going. Show its result here.
    LaunchedEffect(actionDone) {
        if (actionDone) {
            viewModel.clearMessageAction(messageId)
            onBack()
        }
    }
    LaunchedEffect(actionError) {
        val message = actionError ?: return@LaunchedEffect
        snackbar.showSnackbar(message)
        action.error.value = null
    }
    // While an archive, delete or move runs, keep this screen open so it can show the result.
    BackHandler(enabled = busy) { }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            BackTopBar(
                title = stringResource(R.string.message_title),
                onBack = { if (!busy) onBack() },
                actions = {
                    if (ready != null && ready.message.summary.folder != Folder.Outbox) {
                        IconButton(
                            onClick = { onReply(viewModel.replySeed(ready.message, all = false)) },
                            enabled = !busy,
                        ) {
                            Icon(Icons.AutoMirrored.Rounded.Reply, stringResource(R.string.reply))
                        }
                    }
                },
            )
        },
    ) { padding ->
        when (val current = state) {
            LoadState.Loading -> Box(
                Modifier.fillMaxSize().padding(top = padding.calculateTopPadding(), bottom = padding.calculateBottomPadding()),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    LoadingIndicator()
                    Spacer(Modifier.height(16.dp))
                    Text(stringResource(R.string.message_loading), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            is LoadState.Failed -> Box(
                Modifier.fillMaxSize().padding(top = padding.calculateTopPadding(), bottom = padding.calculateBottomPadding()),
                contentAlignment = Alignment.TopCenter,
            ) {
                EmptyState(
                    icon = Icons.Outlined.ErrorOutline,
                    title = current.text,
                    body = "",
                    modifier = Modifier.padding(top = 32.dp),
                    action = {
                        OutlinedButton(onClick = { attempt++ }) { Text(stringResource(R.string.retry)) }
                    },
                )
            }
            is LoadState.Ready -> MessageContent(
                viewModel = viewModel,
                message = current.message,
                folders = ui.folders,
                outbox = ui.outbox,
                onEditQueued = { onEditQueued(messageId) },
                padding = padding,
                onReply = onReply,
                onOpenLink = onOpenLink,
                imagesRequested = imagesRequested,
                onShowImages = { imagesRequested = true },
                busy = busy,
                onArchive = { viewModel.archiveMessages(action, listOf(messageId)) },
                onDelete = {
                    if (deletesForever(current.message.summary, ui.folders)) confirmDelete = true
                    else viewModel.deleteMessages(action, listOf(messageId), confirmedForever = false)
                },
                onMoveRequest = { showMoveDialog = true },
            )
        }
    }

    if (confirmDelete && ready != null) {
        DeleteForeverDialog(
            hasTrash = ui.folders.any { it == Folder.Trash },
            onDismiss = { confirmDelete = false },
            onConfirm = {
                confirmDelete = false
                viewModel.deleteMessages(action, listOf(messageId), confirmedForever = true)
            },
        )
    }

    if (showMoveDialog && ready != null) {
        MoveTargetDialog(
            currentFolder = ready.message.summary.folder,
            folders = ui.folders,
            onDismiss = { showMoveDialog = false },
            onMove = { target ->
                showMoveDialog = false
                viewModel.moveMessages(action, listOf(messageId), target)
            },
        )
    }
}

@Composable
private fun MessageContent(
    viewModel: KiriViewModel,
    message: FullMessage,
    folders: List<Folder>,
    outbox: OutboxStatus,
    onEditQueued: () -> Unit,
    padding: PaddingValues,
    onReply: (ComposeSeed) -> Unit,
    onOpenLink: (String) -> Unit,
    imagesRequested: Boolean,
    onShowImages: () -> Unit,
    busy: Boolean,
    onArchive: () -> Unit,
    onDelete: () -> Unit,
    onMoveRequest: () -> Unit,
) {
    val summary = message.summary
    val scheme = MaterialTheme.colorScheme
    val subject = summary.subject.ifBlank { stringResource(R.string.no_subject) }
    val senderName = summary.fromName.ifBlank { summary.fromAddress.ifBlank { stringResource(R.string.no_sender) } }
    val toLine = summary.to.takeIf { it.isNotBlank() }?.let { stringResource(R.string.message_to, it) }
    val ccLine = summary.cc.takeIf { it.isNotBlank() }?.let { stringResource(R.string.message_cc, it) }
    val recipients = listOfNotNull(toLine, ccLine).joinToString(" · ")
    val everyone = (Addresses.parseList(summary.to) + Addresses.parseList(summary.cc))
        .filter { it.address.isNotBlank() }.distinctBy { it.address.lowercase() }
    val showReplyAll = everyone.size > 1
    val hasImages = message.bodyHtml.isNotBlank() && message.remoteImages.isNotEmpty()
    val imageUrls = remember(message.remoteImages) { message.remoteImages.map { it.url }.toSet() }

    Column(
        Modifier.fillMaxSize()
            .padding(top = padding.calculateTopPadding(), bottom = padding.calculateBottomPadding())
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp),
    ) {
        Spacer(Modifier.height(8.dp))
        Text(
            subject,
            style = MaterialTheme.typography.headlineSmall,
            color = scheme.onSurface,
            modifier = Modifier.padding(horizontal = 8.dp),
        )
        Spacer(Modifier.height(16.dp))
        Surface(shape = RoundedCornerShape(24.dp), color = scheme.surfaceBright, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    InitialAvatar(summary.fromName, summary.fromAddress, size = 44.dp)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            senderName,
                            style = MaterialTheme.typography.titleMedium,
                            color = scheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (summary.fromAddress.isNotBlank() && summary.fromName.isNotBlank()) {
                            Text(summary.fromAddress, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                Column(Modifier.padding(start = 56.dp)) {
                    if (recipients.isNotBlank()) {
                        Text(recipients, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant, maxLines = 3, overflow = TextOverflow.Ellipsis)
                        Spacer(Modifier.height(2.dp))
                    }
                    Text(fullTime(summary.dateMillis), style = MaterialTheme.typography.labelMedium, color = scheme.onSurfaceVariant)
                }
            }
        }
        if (hasImages && !imagesRequested) {
            Spacer(Modifier.height(8.dp))
            OutlinedButton(onClick = onShowImages, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Outlined.Image, null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.show_remote_images))
            }
            Spacer(Modifier.height(6.dp))
            Text(
                stringResource(R.string.remote_blocked_note),
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 8.dp),
            )
        }
        Spacer(Modifier.height(12.dp))
        Surface(shape = RoundedCornerShape(24.dp), color = scheme.surfaceBright, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                when {
                    message.bodyHtml.isNotBlank() -> {
                        MailHtmlView(
                            html = message.bodyHtml,
                            imagesAllowed = imagesRequested,
                            imageUrls = imageUrls,
                            onOpenLink = onOpenLink,
                        )
                        Spacer(Modifier.height(14.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Outlined.Lock, null, Modifier.size(16.dp), tint = scheme.onSurfaceVariant)
                            Spacer(Modifier.width(8.dp))
                            Text(
                                stringResource(R.string.scripts_blocked_note),
                                style = MaterialTheme.typography.bodySmall,
                                color = scheme.onSurfaceVariant,
                            )
                        }
                    }
                    message.bodyText.isNotBlank() -> {
                        SelectionContainer {
                            Text(message.bodyText, style = MaterialTheme.typography.bodyLarge, color = scheme.onSurface)
                        }
                    }
                    else -> {
                        Text(stringResource(R.string.message_no_body), style = MaterialTheme.typography.bodyLarge, color = scheme.onSurfaceVariant)
                    }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        val queued = summary.folder == Folder.Outbox
        // It can be sent while it is open here. Then nothing is left to edit, send or delete.
        val inOutbox = summary.id in outbox.ids
        val sendingNow = summary.id in outbox.sending
        if (queued) {
            val failure = outbox.failed[summary.id]
            if (inOutbox && failure != null) {
                ErrorBanner(stringResource(mailErrorRes(MailException(failure))))
            } else {
                Text(
                    stringResource(
                        when {
                            !inOutbox -> R.string.outbox_gone
                            sendingNow -> R.string.sending
                            else -> R.string.outbox_waiting_note
                        },
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 8.dp),
                )
            }
            Spacer(Modifier.height(12.dp))
        }
        if (queued && inOutbox) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { viewModel.retryQueued(summary.id) },
                    enabled = !busy && !sendingNow,
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.AutoMirrored.Rounded.Send, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.send_now))
                }
                OutlinedButton(
                    onClick = onEditQueued,
                    enabled = !busy && !sendingNow,
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Rounded.Edit, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.edit))
                }
            }
        }
        if (!queued) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { onReply(viewModel.replySeed(message, all = false)) },
                enabled = !busy,
                modifier = Modifier.weight(1f),
            ) {
                Icon(Icons.AutoMirrored.Rounded.Reply, null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.reply))
            }
            if (showReplyAll) {
                OutlinedButton(
                    onClick = { onReply(viewModel.replySeed(message, all = true)) },
                    enabled = !busy,
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.AutoMirrored.Rounded.ReplyAll, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.reply_all))
                }
            }
        }
        val canServerMove = summary.uid != null && !summary.folder.isLocalOnly
        val canMove = canServerMove && moveTargets(summary.folder, folders).isNotEmpty()
        val canDelete = canServerMove || summary.folder == Folder.Sent || (inOutbox && !sendingNow) || (summary.folder == Folder.Drafts && summary.uid == null)
        val canArchive = canServerMove && summary.folder != Folder.Archive && folders.any { it == Folder.Archive }
        if (canServerMove || canDelete) {
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (canArchive) {
                    OutlinedButton(
                        onClick = onArchive,
                        enabled = !busy,
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp),
                    ) {
                        Icon(Icons.Outlined.Archive, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.archive), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                if (canDelete) {
                    OutlinedButton(
                        onClick = onDelete,
                        enabled = !busy,
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp),
                    ) {
                        Icon(Icons.Outlined.Delete, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            stringResource(if (deletesForever(summary, folders)) R.string.delete_forever else R.string.delete),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (canMove) {
                    OutlinedButton(
                        onClick = onMoveRequest,
                        enabled = !busy,
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp),
                    ) {
                        Icon(Icons.AutoMirrored.Outlined.DriveFileMove, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.move), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
        Spacer(Modifier.height(32.dp))
    }
}

