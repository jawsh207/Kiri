package app.kiri.email.ui.message

import android.content.Intent
import android.text.format.Formatter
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
import androidx.compose.material.icons.automirrored.rounded.Forward
import androidx.compose.material.icons.automirrored.rounded.Reply
import androidx.compose.material.icons.automirrored.rounded.ReplyAll
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.Archive
import androidx.compose.material.icons.outlined.AttachFile
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.MarkEmailUnread
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.kiri.email.R
import app.kiri.email.data.ComposeSeed
import app.kiri.email.data.Folder
import app.kiri.email.data.FullMessage
import app.kiri.email.data.MailRepository
import app.kiri.email.data.OutboxStatus
import app.kiri.email.mail.Addresses
import app.kiri.email.mail.LinkCheck
import app.kiri.email.mail.MailException
import app.kiri.email.mail.MailFlag
import app.kiri.email.mail.TextLinks
import app.kiri.email.mail.mailErrorRes
import app.kiri.email.ui.KiriViewModel
import app.kiri.email.ui.components.ActionBar
import app.kiri.email.ui.components.BackTopBar
import app.kiri.email.ui.components.BarAction
import app.kiri.email.ui.components.DeleteForeverDialog
import app.kiri.email.ui.components.EmptyState
import app.kiri.email.ui.components.ErrorBanner
import app.kiri.email.ui.components.InitialAvatar
import app.kiri.email.ui.components.LinkDialog
import app.kiri.email.ui.components.LinkQuestion
import app.kiri.email.ui.components.ListRow
import app.kiri.email.ui.components.MailHtmlView
import app.kiri.email.ui.components.MoveTargetDialog
import app.kiri.email.ui.components.SEGMENT_GAP
import app.kiri.email.ui.components.deletesForever
import app.kiri.email.ui.components.moveTargets
import app.kiri.email.ui.components.segmentShape
import app.kiri.email.ui.fullTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private sealed interface LoadState {
    data object Loading : LoadState
    data class Ready(val message: FullMessage) : LoadState
    data class Failed(val text: String) : LoadState
}

/**
 * One message. The body is fetched and cleaned on a background thread if it is not cached yet.
 * HTML is drawn in a locked WebView; remote images stay blocked until the user taps the button
 * near the sender card. Opening marks the message read locally and tells the server in the
 * background. The actions stay in a bar at the bottom, so a long message needs no scrolling to
 * reach them. A message in the Outbox has Send now and Edit in place of the reply buttons.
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
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    var state by remember(messageId) { mutableStateOf<LoadState>(LoadState.Loading) }
    var attempt by remember(messageId) { mutableIntStateOf(0) }
    // What the star was set to here. The loaded message keeps the value it had when it opened.
    var starChoice by remember(messageId) { mutableStateOf<Boolean?>(null) }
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

    Scaffold(
        topBar = {
            BackTopBar(
                title = stringResource(R.string.message_title),
                onBack = onBack,
                actions = {
                    val summary = ready?.message?.summary
                    // Only mail on the server has these flags.
                    if (summary != null && summary.uid != null && !summary.folder.isLocalOnly) {
                        val starred = starChoice ?: summary.starred
                        IconButton(
                            onClick = {
                                starChoice = !starred
                                viewModel.setFlag(listOf(messageId), MailFlag.Starred, !starred)
                            },
                        ) {
                            Icon(
                                if (starred) Icons.Filled.Star else Icons.Outlined.StarBorder,
                                stringResource(if (starred) R.string.unstar else R.string.star),
                            )
                        }
                        // Goes back to the list, since a message that stays open counts as read.
                        IconButton(
                            onClick = {
                                viewModel.setFlag(listOf(messageId), MailFlag.Read, false)
                                onBack()
                            },
                        ) {
                            Icon(Icons.Outlined.MarkEmailUnread, stringResource(R.string.mark_unread))
                        }
                    }
                },
            )
        },
        bottomBar = {
            if (ready != null) {
                ActionBar(
                    actions = messageActions(
                        message = ready.message,
                        folders = ui.folders,
                        outbox = ui.outbox,
                        onReply = { all -> onReply(viewModel.replySeed(ready.message, all)) },
                        onForward = { onReply(viewModel.forwardSeed(ready.message)) },
                        onSendNow = { viewModel.retryQueued(messageId) },
                        onEditQueued = { onEditQueued(messageId) },
                        onArchive = { viewModel.archiveMessages(listOf(messageId)); onBack() },
                        onMove = { showMoveDialog = true },
                        onDelete = {
                            if (deletesForever(ready.message.summary, ui.folders)) {
                                confirmDelete = true
                            } else {
                                viewModel.deleteMessages(listOf(messageId), confirmedForever = false)
                                onBack()
                            }
                        },
                    ),
                    enabled = messageId !in ui.outbox.sending,
                )
            }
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
                outbox = ui.outbox,
                padding = padding,
                onOpenLink = onOpenLink,
                imagesRequested = imagesRequested,
                onShowImages = { imagesRequested = true },
            )
        }
    }

    if (confirmDelete && ready != null) {
        DeleteForeverDialog(
            hasTrash = ui.folders.any { it == Folder.Trash },
            onDismiss = { confirmDelete = false },
            onConfirm = {
                confirmDelete = false
                viewModel.deleteMessages(listOf(messageId), confirmedForever = true)
                onBack()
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
                viewModel.moveMessages(listOf(messageId), target)
                onBack()
            },
        )
    }
}

@Composable
private fun MessageContent(
    viewModel: KiriViewModel,
    message: FullMessage,
    outbox: OutboxStatus,
    padding: PaddingValues,
    onOpenLink: (String) -> Unit,
    imagesRequested: Boolean,
    onShowImages: () -> Unit,
) {
    val summary = message.summary
    val scheme = MaterialTheme.colorScheme
    val subject = summary.subject.ifBlank { stringResource(R.string.no_subject) }
    val senderName = summary.fromName.ifBlank { summary.fromAddress.ifBlank { stringResource(R.string.no_sender) } }
    val toLine = summary.to.takeIf { it.isNotBlank() }?.let { stringResource(R.string.message_to, it) }
    val ccLine = summary.cc.takeIf { it.isNotBlank() }?.let { stringResource(R.string.message_cc, it) }
    val recipients = listOfNotNull(toLine, ccLine).joinToString(" · ")
    val hasImages = message.bodyHtml.isNotBlank() && message.remoteImages.isNotEmpty()
    // A very long text holds up the screen while it is laid out, so all of it is only shown on request.
    var showAll by remember(summary.id) { mutableStateOf(false) }
    val shownText = remember(message.bodyText, showAll) { if (showAll) message.bodyText else startOfText(message.bodyText) }
    val scope = rememberCoroutineScope()
    var linkQuestion by remember(summary.id) { mutableStateOf<LinkQuestion?>(null) }
    linkQuestion?.let { question ->
        LinkDialog(
            question = question,
            onDismiss = { linkQuestion = null },
            onOpen = {
                linkQuestion = null
                onOpenLink(question.url)
            },
        )
    }
    // The WebView could not draw this message, so its text is shown instead.
    var plainOnly by remember(summary.id) { mutableStateOf(false) }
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
        if (message.attachments.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            AttachmentList(viewModel, message)
        }
        if (summary.sizeBytes > MailRepository.MAX_BODY_BYTES) {
            Spacer(Modifier.height(8.dp))
            Text(
                stringResource(R.string.message_cut),
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 8.dp),
            )
        }
        if (hasImages && !imagesRequested && !plainOnly) {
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
                    message.bodyHtml.isNotBlank() && !plainOnly -> {
                        MailHtmlView(
                            html = message.bodyHtml,
                            imagesAllowed = imagesRequested,
                            imageUrls = imageUrls,
                            onOpenLink = { url ->
                                scope.launch {
                                    // Most phishing mail names one address and opens another.
                                    val shown = withContext(Dispatchers.Default) { LinkCheck.otherAddressShown(message.bodyHtml, url) }
                                    if (shown == null) onOpenLink(url) else linkQuestion = LinkQuestion(url, shown)
                                }
                            },
                            onHoldLink = { linkQuestion = LinkQuestion(it) },
                            onFailed = { plainOnly = true },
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
                            Text(linkedText(shownText, onOpenLink), style = MaterialTheme.typography.bodyLarge, color = scheme.onSurface)
                        }
                        if (shownText.length < message.bodyText.length) {
                            TextButton(onClick = { showAll = true }) { Text(stringResource(R.string.show_all_text)) }
                        }
                    }
                    else -> {
                        Text(stringResource(R.string.message_no_body), style = MaterialTheme.typography.bodyLarge, color = scheme.onSurfaceVariant)
                    }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        if (summary.folder == Folder.Outbox) {
            // It can be sent while it is open here.
            val inOutbox = summary.id in outbox.ids
            val failure = outbox.failed[summary.id]
            if (inOutbox && failure != null) {
                ErrorBanner(stringResource(mailErrorRes(MailException(failure))))
            } else {
                Text(
                    stringResource(
                        when {
                            !inOutbox -> R.string.outbox_gone
                            summary.id in outbox.sending -> R.string.sending
                            else -> R.string.outbox_waiting_note
                        },
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 8.dp),
                )
            }
        }
        Spacer(Modifier.height(32.dp))
    }
}

/** How much of a long text is shown at first. */
private const val FIRST_CHARS = 40_000

/** The first part of a long text, up to the end of a line, or all of a shorter one. */
private fun startOfText(text: String): String {
    if (text.length <= FIRST_CHARS) return text
    val lineEnd = text.lastIndexOf('\n', FIRST_CHARS)
    if (lineEnd > FIRST_CHARS / 2) return text.substring(0, lineEnd)
    return text.substring(0, if (text[FIRST_CHARS - 1].isHighSurrogate()) FIRST_CHARS - 1 else FIRST_CHARS)
}

/**
 * [text] with its web and email addresses as links. They open the same way as links in HTML mail. They
 * are looked for in the background, and the plain text is there meanwhile.
 */
@Composable
private fun linkedText(text: String, onOpenLink: (String) -> Unit): AnnotatedString {
    val open by rememberUpdatedState(onOpenLink)
    val color = MaterialTheme.colorScheme.primary
    val links by produceState(emptyList<TextLinks.Link>(), text) { value = withContext(Dispatchers.Default) { TextLinks.find(text) } }
    return remember(text, color, links) {
        val styles = TextLinkStyles(SpanStyle(color = color, textDecoration = TextDecoration.Underline))
        buildAnnotatedString {
            append(text)
            for (link in links) {
                // For a moment after a change these can still be the links of the text before.
                if (link.end > text.length) continue
                addLink(LinkAnnotation.Clickable(link.url, styles) { open(link.url) }, link.start, link.end)
            }
        }
    }
}

/** The buttons for the bar at the bottom. What a message cannot do is left out. */
@Composable
private fun messageActions(
    message: FullMessage,
    folders: List<Folder>,
    outbox: OutboxStatus,
    onReply: (Boolean) -> Unit,
    onForward: () -> Unit,
    onSendNow: () -> Unit,
    onEditQueued: () -> Unit,
    onArchive: () -> Unit,
    onMove: () -> Unit,
    onDelete: () -> Unit,
): List<BarAction> {
    val summary = message.summary
    val delete = BarAction(Icons.Outlined.Delete, stringResource(R.string.delete), onDelete)
    if (summary.folder == Folder.Outbox) {
        // Once it is sent, nothing is left to edit, send or delete.
        if (summary.id !in outbox.ids) return emptyList()
        return listOf(
            BarAction(Icons.AutoMirrored.Rounded.Send, stringResource(R.string.send_now), onSendNow),
            BarAction(Icons.Rounded.Edit, stringResource(R.string.edit), onEditQueued),
            delete,
        )
    }
    val everyone = (Addresses.parseList(summary.to) + Addresses.parseList(summary.cc))
        .filter { it.address.isNotBlank() }.distinctBy { it.address.lowercase() }
    val onServer = summary.uid != null
    return buildList {
        add(BarAction(Icons.AutoMirrored.Rounded.Reply, stringResource(R.string.reply)) { onReply(false) })
        if (everyone.size > 1) {
            add(BarAction(Icons.AutoMirrored.Rounded.ReplyAll, stringResource(R.string.reply_all)) { onReply(true) })
        }
        add(BarAction(Icons.AutoMirrored.Rounded.Forward, stringResource(R.string.forward), onForward))
        if (onServer && summary.folder != Folder.Archive && Folder.Archive in folders) {
            add(BarAction(Icons.Outlined.Archive, stringResource(R.string.archive), onArchive))
        }
        if (onServer && moveTargets(summary.folder, folders).isNotEmpty()) {
            add(BarAction(Icons.AutoMirrored.Outlined.DriveFileMove, stringResource(R.string.move), onMove))
        }
        add(delete)
    }
}

/** The files sent with a message. Save puts one in Downloads, and Open hands it to another app. */
@Composable
private fun AttachmentList(viewModel: KiriViewModel, message: FullMessage) {
    val context = LocalContext.current
    Column(verticalArrangement = Arrangement.spacedBy(SEGMENT_GAP)) {
        // Pictures in the text are seen already, and there can be many small ones.
        val pictures = message.attachments.count { it.inText }
        var showPictures by remember(message.summary.id) { mutableStateOf(false) }
        val files = message.attachments.size - pictures
        val rows = files + if (pictures == 0) 0 else if (showPictures) pictures else 1
        message.attachments.forEachIndexed { index, attachment ->
            if (attachment.inText && !showPictures) {
                if (index == files) {
                    ListRow(
                        icon = Icons.Outlined.Image,
                        title = pluralStringResource(R.plurals.pictures_in_text, pictures, pictures),
                        shape = segmentShape(index, rows),
                        trailing = { TextButton(onClick = { showPictures = true }) { Text(stringResource(R.string.pictures_show)) } },
                    )
                }
                return@forEachIndexed
            }
            val key = viewModel.attachmentKey(message.summary.id, index)
            val save = viewModel.attachmentSaves[key]
            val uri = save?.uri
            ListRow(
                icon = if (attachment.inText) Icons.Outlined.Image else Icons.Outlined.AttachFile,
                title = attachment.name,
                summary = Formatter.formatShortFileSize(context, attachment.sizeBytes),
                shape = segmentShape(index, rows),
                trailing = {
                    when {
                        uri != null -> TextButton(onClick = {
                            val open = Intent(Intent.ACTION_VIEW).setDataAndType(uri, attachment.type)
                                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            viewModel.openAttachment(key, uri) {
                                try {
                                    context.startActivity(open)
                                } catch (_: Exception) {
                                    viewModel.showNotice(context.getString(R.string.attachment_no_app))
                                }
                            }
                        }) { Text(stringResource(R.string.open)) }
                        save != null -> CircularProgressIndicator(Modifier.padding(end = 12.dp).size(20.dp), strokeWidth = 2.dp)
                        else -> TextButton(onClick = { viewModel.saveAttachment(message, index) }) {
                            Text(stringResource(R.string.save))
                        }
                    }
                },
            )
        }
    }
}
