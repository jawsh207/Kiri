package app.kiri.email.ui.compose

import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.kiri.email.R
import app.kiri.email.data.ComposeSeed
import app.kiri.email.data.OutgoingDraft
import app.kiri.email.mail.Addresses
import app.kiri.email.mail.mailErrorRes
import app.kiri.email.ui.KiriViewModel
import app.kiri.email.ui.components.BackTopBar
import app.kiri.email.ui.components.ErrorBanner
import kotlinx.coroutines.delay
import java.util.UUID
import kotlinx.coroutines.launch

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
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // Mail content stays in plain memory, not in saveable state that Android may write out.
    var to by remember(seed) { mutableStateOf(seed.to) }
    var cc by remember(seed) { mutableStateOf(seed.cc) }
    var bcc by remember(seed) { mutableStateOf(seed.bcc) }
    var subject by remember(seed) { mutableStateOf(seed.subject) }
    var body by remember(seed) { mutableStateOf(seed.body) }
    var showCcBcc by remember(seed) { mutableStateOf(seed.cc.isNotBlank() || seed.bcc.isNotBlank()) }
    var sending by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var leaving by remember { mutableStateOf(false) }
    // One stable key for this draft, so autosave, Back and Send always update the same row.
    val draftKey = remember(seed) { seed.draftId ?: UUID.randomUUID().toString() }
    var hasDraft by remember(seed) { mutableStateOf(seed.draftId != null) }

    fun hasContent(): Boolean = to.isNotBlank() || cc.isNotBlank() || bcc.isNotBlank() || subject.isNotBlank() || body.isNotBlank()
    fun seedForSave(): ComposeSeed = ComposeSeed(
        to = to,
        cc = cc,
        bcc = bcc,
        subject = subject.replace('\n', ' '),
        body = body,
        inReplyTo = seed.inReplyTo,
        references = seed.references,
        draftId = draftKey,
    )

    val dirty = to != seed.to || cc != seed.cc || bcc != seed.bcc || subject != seed.subject || body != seed.body
    val requestBack: () -> Unit = {
        if (!sending && !leaving) {
            // A saved new draft cleared back to empty is not dirty, but must still be removed.
            if (!dirty && !(hasDraft && !hasContent())) {
                onBack()
            } else {
                leaving = true
                scope.launch {
                    if (hasContent()) {
                        if (!dirty) {
                            leaving = false
                            onBack()
                        } else {
                            viewModel.saveDraft(draftKey, seedForSave())
                                .onSuccess { hasDraft = true; leaving = false; onBack() }
                                .onFailure { leaving = false; error = context.getString(mailErrorRes(it)) }
                        }
                    } else {
                        if (hasDraft) viewModel.deleteDraft(draftKey)
                        hasDraft = false
                        leaving = false
                        onBack()
                    }
                }
            }
        }
    }
    // While sending, keep the screen (and the send coroutine) alive even if Back is pressed.
    BackHandler(enabled = true) { requestBack() }

    // Save as the user types, after a short pause. Empty drafts are removed instead.
    LaunchedEffect(to, cc, bcc, subject, body, sending, leaving) {
        if (sending || leaving) return@LaunchedEffect
        val needsDelete = !hasContent() && hasDraft
        if (!dirty && !needsDelete) return@LaunchedEffect
        delay(900)
        if (hasContent()) {
            if (dirty) viewModel.saveDraft(draftKey, seedForSave()).onSuccess { hasDraft = true }
        } else if (hasDraft) {
            viewModel.deleteDraft(draftKey)
            hasDraft = false
        }
    }

    fun submit() {
        if (sending) return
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
        sending = true
        val draft = OutgoingDraft(
            to = toList,
            cc = ccList,
            bcc = bccList,
            subject = subject.replace('\n', ' ').trim(),
            body = body,
            inReplyTo = seed.inReplyTo.takeIf { it.isNotBlank() },
            references = seed.references.takeIf { it.isNotBlank() },
        )
        scope.launch {
            // Keep a draft copy if sending fails. Sends and deletes use the same draft key.
            if (viewModel.saveDraft(draftKey, seedForSave()).isSuccess) hasDraft = true
            val result = viewModel.send(draft)
            result.onSuccess {
                // Keep sending on until the draft is gone, so a second tap cannot send again.
                viewModel.deleteDraft(draftKey)
                hasDraft = false
                sending = false
                onSent()
            }.onFailure {
                sending = false
                error = context.getString(mailErrorRes(it))
            }
        }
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
            Spacer(Modifier.height(12.dp))
            Surface(shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.surfaceBright, modifier = Modifier.fillMaxWidth()) {
                Box(Modifier.padding(16.dp)) {
                    val scheme = MaterialTheme.colorScheme
                    if (body.isEmpty()) {
                        Text(
                            stringResource(R.string.field_body),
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
                        modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 220.dp),
                    )
                }
            }
            if (sending) {
                Text(
                    stringResource(R.string.sending),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 16.dp).align(Alignment.CenterHorizontally),
                )
            }
            Spacer(Modifier.height(32.dp))
        }
    }

}

@Composable
private fun ComposeDivider() {
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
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
            modifier = Modifier.fillMaxWidth().padding(top = 3.dp),
        )
        if (trailing != null) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = androidx.compose.foundation.layout.Arrangement.End) { trailing() }
        }
    }
}
