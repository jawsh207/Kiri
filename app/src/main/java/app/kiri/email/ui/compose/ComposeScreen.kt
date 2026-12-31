package app.kiri.email.ui.compose

import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.AttachFile
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.kiri.email.R
import app.kiri.email.data.Account
import app.kiri.email.data.ComposeSeed
import app.kiri.email.data.DraftFile
import app.kiri.email.mail.Addresses
import app.kiri.email.ui.KiriViewModel
import app.kiri.email.ui.components.BackTopBar
import app.kiri.email.ui.components.ErrorBanner
import app.kiri.email.ui.components.ListRow
import app.kiri.email.ui.components.segmentShape
import kotlinx.coroutines.delay

/**
 * Writes and sends a new message, a reply, a reply all or an edited local draft. Changes are
 * saved to the Drafts folder on this phone after a short pause and when Back is pressed. A
 * sent draft is removed from Drafts. Sending checks every address, sends over SMTP TLS and
 * keeps a copy in Sent.
 */
@Composable
fun ComposeScreen(
    viewModel: KiriViewModel,
    seed: ComposeSeed,
    onBack: () -> Unit,
    onSent: () -> Unit,
    onPickFiles: (accountId: String, draftId: String) -> Unit,
) {
    val context = LocalContext.current
    // Mail content stays in plain memory in the view model, not in saveable state that
    // Android may write out, and a rotation keeps the message being written.
    // Remembered, because the view model lets go of it on Back or Send. While the screen slides away
    // it would otherwise get a fresh one and show the starting text again.
    val compose = remember(seed) { viewModel.composeUiState(seed) }
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    val from by compose.accountId
    var to by compose.to
    var cc by compose.cc
    var bcc by compose.bcc
    var subject by compose.subject
    var body by compose.body
    var quote by compose.quote
    val files by compose.files
    val addingFiles by compose.addingFiles
    val filesOf by compose.filesOf
    var showCcBcc by compose.showCcBcc
    val sending by compose.sending
    var error by compose.error
    val leaving by compose.leaving
    val sent by compose.sent
    val closed by compose.closed
    var hasDraft by compose.hasDraft

    LaunchedEffect(sent) { if (sent) onSent() }
    LaunchedEffect(closed) { if (closed) onBack() }

    // Compared with what is saved, not with the start: undoing a change must be saved as well.
    val dirty = compose.current() != compose.saved.value
    val requestBack: () -> Unit = {
        if (!sending && !leaving && !sent && !closed) {
            // A saved new draft cleared back to empty is not dirty, but must still be removed.
            if (!dirty && !(hasDraft && !compose.hasContent())) {
                // It is saved already, and its upload need not wait for a pause any more.
                viewModel.saveOpenDraft()
                onBack()
            } else {
                viewModel.leaveCompose(compose)
            }
        }
    }
    // Back is handled here while the composer is open, including during a send or draft save.
    BackHandler(enabled = true) { requestBack() }

    // Save as the user types, after a short pause. Empty drafts are removed instead.
    LaunchedEffect(from, to, cc, bcc, subject, body, quote, files, filesOf, sending, leaving, sent, closed) {
        if (sending || leaving || sent || closed) return@LaunchedEffect
        val needsDelete = !compose.hasContent() && hasDraft
        if (!dirty && !needsDelete) return@LaunchedEffect
        delay(900)
        if (compose.hasContent()) {
            if (dirty) viewModel.saveDraft(compose)
        } else if (hasDraft) {
            viewModel.deleteDraft(compose.accountId.value, compose.draftKey)
            hasDraft = false
            compose.saved.value = compose.current()
        }
    }

    fun submit() {
        if (sending || sent || leaving) return
        val toList = Addresses.parseUserList(to)
        val ccList = Addresses.parseUserList(cc)
        val bccList = Addresses.parseUserList(bcc)
        if (toList == null || ccList == null || bccList == null) {
            error = context.getString(R.string.error_address)
            return
        }
        if (toList.isEmpty() && ccList.isEmpty() && bccList.isEmpty()) {
            error = context.getString(R.string.error_recipients)
            return
        }
        error = null
        viewModel.sendCompose(compose)
    }

    Scaffold(
        topBar = {
            BackTopBar(
                title = stringResource(if (hasDraft) R.string.draft_title else R.string.compose_title),
                onBack = { requestBack() },
                actions = {
                    if (sending || leaving) {
                        Row(Modifier.padding(end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        }
                    } else {
                        IconButton(onClick = { viewModel.pickFiles(compose, onPickFiles) }, enabled = !addingFiles) {
                            Icon(Icons.Rounded.AttachFile, stringResource(R.string.attach_files))
                        }
                        TextButton(onClick = { submit() }) {
                            Icon(Icons.AutoMirrored.Rounded.Send, null, Modifier.padding(end = 6.dp).size(18.dp))
                            Text(stringResource(R.string.send))
                        }
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize()
                .padding(top = padding.calculateTopPadding(), bottom = padding.calculateBottomPadding())
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
        ) {
            val message = error
            if (message != null) {
                ErrorBanner(message, Modifier.padding(top = 8.dp))
            }
            Spacer(Modifier.height(8.dp))
            Surface(shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.surfaceBright, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                    // With one account there is nothing to tell apart.
                    if (ui.accounts.size > 1) {
                        FromField(
                            accounts = ui.accounts,
                            selectedId = from,
                            enabled = compose.canChangeFrom && !sending && !leaving,
                            onSelect = { viewModel.changeFrom(compose, it.id) },
                        )
                        ComposeDivider()
                    }
                    ComposeField(
                        label = stringResource(R.string.field_to),
                        value = to,
                        onValueChange = { to = it.replace('\n', ' '); error = null },
                        enabled = !sending,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Next),
                    )
                    ComposeDivider()
                    if (showCcBcc) {
                        ComposeField(
                            label = stringResource(R.string.field_cc),
                            value = cc,
                            onValueChange = { cc = it.replace('\n', ' '); error = null },
                            enabled = !sending,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Next),
                        )
                        ComposeDivider()
                        ComposeField(
                            label = stringResource(R.string.field_bcc),
                            value = bcc,
                            onValueChange = { bcc = it.replace('\n', ' '); error = null },
                            enabled = !sending,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Next),
                        )
                        ComposeDivider()
                    }
                    ComposeField(
                        label = stringResource(R.string.field_subject),
                        value = subject,
                        onValueChange = { subject = it.replace('\n', ' '); error = null },
                        enabled = !sending,
                        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Next),
                        trailing = {
                            if (!showCcBcc) {
                                TextButton(onClick = { showCcBcc = true }, enabled = !sending) {
                                    Text(stringResource(R.string.show_cc_bcc))
                                }
                            }
                        },
                    )
                }
            }
            if (files.isNotEmpty() || addingFiles || filesOf != null) {
                Spacer(Modifier.height(12.dp))
                FileList(
                    files = files,
                    adding = addingFiles,
                    missing = filesOf != null && !addingFiles,
                    enabled = !sending && !leaving,
                    onRemove = { viewModel.removeFile(compose, it) },
                    onRetry = { viewModel.addForwardedFiles(compose) },
                    onLeaveOut = { viewModel.leaveOutForwardedFiles(compose) },
                )
            }
            Spacer(Modifier.height(12.dp))
            Surface(shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.surfaceBright, modifier = Modifier.fillMaxWidth()) {
                Box(Modifier.padding(16.dp)) {
                    val scheme = MaterialTheme.colorScheme
                    val bodyLabel = stringResource(R.string.field_body)
                    if (body.isEmpty()) {
                        Text(
                            bodyLabel,
                            style = MaterialTheme.typography.bodyLarge,
                            color = scheme.onSurfaceVariant.copy(alpha = 0.6f),
                        )
                    }
                    BasicTextField(
                        value = body,
                        onValueChange = { body = it; error = null },
                        enabled = !sending,
                        textStyle = MaterialTheme.typography.bodyLarge.copy(color = scheme.onSurface),
                        cursorBrush = SolidColor(scheme.primary),
                        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                        modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 220.dp)
                            .semantics { contentDescription = bodyLabel },
                    )
                }
            }
            if (quote.isNotEmpty()) {
                Spacer(Modifier.height(12.dp))
                QuotedText(
                    text = quote,
                    enabled = !sending && !leaving,
                    onEdit = {
                        body += quote
                        quote = ""
                    },
                    onRemove = { quote = "" },
                )
            }
            Spacer(Modifier.height(32.dp))
        }
    }

}

/** The start of a long forwarded text, which is sent as it is unless the user wants to change it. */
@Composable
private fun QuotedText(text: String, enabled: Boolean, onEdit: () -> Unit, onRemove: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Surface(shape = RoundedCornerShape(24.dp), color = scheme.surfaceBright, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp)) {
            Text(stringResource(R.string.forwarded_text), style = MaterialTheme.typography.labelLarge, color = scheme.onSurface)
            Text(
                remember(text) { text.take(1_000).trim() },
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onSurfaceVariant,
                maxLines = 8,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 8.dp),
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onRemove, enabled = enabled) { Text(stringResource(R.string.forwarded_text_remove)) }
                TextButton(onClick = onEdit, enabled = enabled) { Text(stringResource(R.string.edit)) }
            }
        }
    }
}

/** The files that go with the message, each with a button to take it off again. */
@Composable
private fun FileList(
    files: List<DraftFile>,
    adding: Boolean,
    missing: Boolean,
    enabled: Boolean,
    onRemove: (DraftFile) -> Unit,
    onRetry: () -> Unit,
    onLeaveOut: () -> Unit,
) {
    val context = LocalContext.current
    val rows = files.size + if (adding || missing) 1 else 0
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        files.forEachIndexed { index, file ->
            ListRow(
                icon = Icons.Rounded.AttachFile,
                title = file.info.name,
                summary = Formatter.formatShortFileSize(context, file.info.sizeBytes),
                shape = segmentShape(index, rows),
                trailing = {
                    IconButton(onClick = { onRemove(file) }, enabled = enabled) {
                        Icon(Icons.Rounded.Close, stringResource(R.string.remove_file, file.info.name))
                    }
                },
            )
        }
        if (adding) {
            ListRow(
                icon = Icons.Rounded.AttachFile,
                title = stringResource(R.string.adding_files),
                shape = segmentShape(files.size, rows),
                trailing = { CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp) },
            )
        }
        // A forward whose files could not be loaded. It is only sent once this is settled.
        if (missing) {
            ListRow(
                icon = Icons.Rounded.AttachFile,
                title = stringResource(R.string.forward_files_title),
                summary = stringResource(R.string.forward_files_summary),
                shape = segmentShape(files.size, rows),
                trailing = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = onRetry, enabled = enabled) { Text(stringResource(R.string.forward_files_retry)) }
                        IconButton(onClick = onLeaveOut, enabled = enabled) {
                            Icon(Icons.Rounded.Close, stringResource(R.string.forward_files_leave_out))
                        }
                    }
                },
            )
        }
    }
}

@Composable
private fun ComposeDivider() {
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
}

/** The account the message is sent from. A tap opens the list, unless this answers a message. */
@Composable
private fun FromField(accounts: List<Account>, selectedId: String, enabled: Boolean, onSelect: (Account) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val selected = accounts.firstOrNull { it.id == selectedId } ?: return
    var open by remember { mutableStateOf(false) }
    Box {
        Row(
            Modifier.fillMaxWidth().clickable(enabled = enabled, role = Role.DropdownList) { open = true }.padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.field_from), style = MaterialTheme.typography.labelMedium, color = scheme.onSurfaceVariant)
                Text(selected.email, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(top = 3.dp))
            }
            if (enabled) Icon(Icons.Rounded.ArrowDropDown, null, tint = scheme.onSurfaceVariant)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            for (account in accounts) {
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(account.title, style = MaterialTheme.typography.bodyLarge)
                            Text(account.email, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
                        }
                    },
                    onClick = {
                        open = false
                        onSelect(account)
                    },
                )
            }
        }
    }
}

@Composable
private fun ComposeField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    enabled: Boolean,
    keyboardOptions: KeyboardOptions,
    trailing: (@Composable () -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = scheme.onSurfaceVariant)
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            enabled = enabled,
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = if (enabled) scheme.onSurface else scheme.onSurfaceVariant),
            cursorBrush = SolidColor(scheme.primary),
            keyboardOptions = keyboardOptions,
            modifier = Modifier.fillMaxWidth().padding(top = 3.dp).semantics { contentDescription = label },
        )
        if (trailing != null) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { trailing() }
        }
    }
}
