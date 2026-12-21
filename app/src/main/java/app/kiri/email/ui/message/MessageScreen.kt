package app.kiri.email.ui.message

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material.icons.automirrored.rounded.Reply
import androidx.compose.material.icons.automirrored.rounded.ReplyAll
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.kiri.email.R
import app.kiri.email.data.ComposeSeed
import app.kiri.email.data.FullMessage
import app.kiri.email.mail.Addresses
import app.kiri.email.mail.RemoteImage
import app.kiri.email.mail.RemoteImageLoader
import app.kiri.email.mail.mailErrorRes
import app.kiri.email.ui.KiriViewModel
import app.kiri.email.ui.components.BackTopBar
import app.kiri.email.ui.components.EmptyState
import app.kiri.email.ui.components.InitialAvatar
import app.kiri.email.ui.components.MailHtmlView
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
 * HTML is drawn with native Compose text (no WebView); remote images stay blocked until the
 * user taps the button. Opening marks the message read locally and tells the server in the
 * background.
 */
@Composable
fun MessageScreen(
    viewModel: KiriViewModel,
    messageId: String,
    onBack: () -> Unit,
    onReply: (ComposeSeed) -> Unit,
    onOpenLink: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var state by remember(messageId) { mutableStateOf<LoadState>(LoadState.Loading) }
    var attempt by remember(messageId) { mutableIntStateOf(0) }
    var loadedImages by remember(messageId) { mutableStateOf<Map<Int, ImageBitmap>>(emptyMap()) }
    var imagesLoading by remember(messageId) { mutableStateOf(false) }
    var imagesAttempted by remember(messageId) { mutableStateOf(false) }
    var imagesFailed by remember(messageId) { mutableStateOf(false) }
    val loadImages: (List<RemoteImage>) -> Unit = { list ->
        if (!imagesLoading) {
            imagesLoading = true
            imagesAttempted = true
            imagesFailed = false
            scope.launch {
                val (bitmaps, failed) = withContext(Dispatchers.IO) {
                    val out = mutableMapOf<Int, ImageBitmap>()
                    var anyFailed = false
                    for ((index, image) in list.withIndex()) {
                        try {
                            out[index] = RemoteImageLoader.load(image.url).asImageBitmap()
                        } catch (error: CancellationException) {
                            throw error
                        } catch (_: Exception) {
                            anyFailed = true
                        }
                    }
                    out to anyFailed
                }
                loadedImages = bitmaps
                imagesFailed = failed
                imagesLoading = false
            }
        }
    }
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
                    if (ready != null) {
                        IconButton(onClick = { onReply(viewModel.replySeed(ready.message, all = false)) }) {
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
                padding = padding,
                onReply = onReply,
                onOpenLink = onOpenLink,
                loadedImages = loadedImages,
                imagesLoading = imagesLoading,
                imagesAttempted = imagesAttempted,
                imagesFailed = imagesFailed,
                onShowImages = { loadImages(current.message.remoteImages) },
            )
        }
    }
}

@Composable
private fun MessageContent(
    viewModel: KiriViewModel,
    message: FullMessage,
    padding: androidx.compose.foundation.layout.PaddingValues,
    onReply: (ComposeSeed) -> Unit,
    onOpenLink: (String) -> Unit,
    loadedImages: Map<Int, ImageBitmap>,
    imagesLoading: Boolean,
    imagesAttempted: Boolean,
    imagesFailed: Boolean,
    onShowImages: () -> Unit,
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
        Spacer(Modifier.height(12.dp))
        Surface(shape = RoundedCornerShape(24.dp), color = scheme.surfaceBright, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                when {
                    message.bodyHtml.isNotBlank() -> {
                        MailHtmlView(
                            html = message.bodyHtml,
                            onOpenLink = onOpenLink,
                            images = loadedImages,
                            imageAlts = message.remoteImages.map { it.alt },
                        )
                        Spacer(Modifier.height(14.dp))
                        val hasImages = message.remoteImages.isNotEmpty()
                        if (!(hasImages && imagesLoading)) {
                            val note = when {
                                hasImages && imagesFailed -> R.string.remote_images_failed
                                hasImages && !imagesAttempted -> R.string.remote_blocked_note
                                hasImages -> R.string.scripts_blocked_note
                                summary.remoteBlocked -> R.string.remote_blocked_note
                                else -> R.string.scripts_blocked_note
                            }
                            SecurityNote(icon = Icons.Outlined.Lock, text = stringResource(note))
                        }
                        if (hasImages && (imagesLoading || !imagesAttempted || imagesFailed)) {
                            Spacer(Modifier.height(10.dp))
                            OutlinedButton(onClick = onShowImages, enabled = !imagesLoading) {
                                if (imagesLoading) {
                                    CircularProgressIndicator(
                                        Modifier.size(16.dp),
                                        strokeWidth = 2.dp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Spacer(Modifier.width(8.dp))
                                }
                                Text(
                                    stringResource(
                                        if (imagesLoading) R.string.remote_images_loading else R.string.show_remote_images,
                                    ),
                                )
                            }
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
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { onReply(viewModel.replySeed(message, all = false)) },
                modifier = Modifier.weight(1f),
            ) {
                Icon(Icons.AutoMirrored.Rounded.Reply, null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.reply))
            }
            if (showReplyAll) {
                OutlinedButton(
                    onClick = { onReply(viewModel.replySeed(message, all = true)) },
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.AutoMirrored.Rounded.ReplyAll, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.reply_all))
                }
            }
        }
        Spacer(Modifier.height(32.dp))
    }
}

@Composable
private fun SecurityNote(icon: ImageVector, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(8.dp))
        Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, fontWeight = FontWeight.Normal)
    }
}
