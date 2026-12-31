package app.kiri.email.ui.setup

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.MailOutline
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.kiri.email.R
import app.kiri.email.data.AccountForm
import app.kiri.email.data.TlsMode
import app.kiri.email.mail.Addresses
import app.kiri.email.mail.PasswordHint
import app.kiri.email.mail.Presets
import app.kiri.email.ui.KiriViewModel
import app.kiri.email.ui.components.BackTopBar
import app.kiri.email.ui.components.ErrorBanner
import app.kiri.email.ui.components.ListRow
import app.kiri.email.ui.components.SEGMENT_GAP
import app.kiri.email.ui.components.SectionHeader
import app.kiri.email.ui.components.segmentShape
import kotlinx.coroutines.delay

/**
 * The first screens. A welcome in the same style as Notes' first screen explains the app in
 * three short points, with the Add account button at the bottom. Tapping it opens the form.
 */
@Composable
fun SetupScreen(viewModel: KiriViewModel) {
    var adding by rememberSaveable { mutableStateOf(false) }
    if (adding) {
        AddAccountScreen(viewModel, onBack = {
            viewModel.clearAddAccountError()
            adding = false
        })
    } else {
        WelcomeScreen(onAdd = { adding = true })
    }
}

@Composable
private fun WelcomeScreen(onAdd: () -> Unit) {
    Scaffold(
        bottomBar = {
            Column(
                Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 24.dp, vertical = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Appear(order = 4) {
                    Button(
                        onClick = onAdd,
                        modifier = Modifier.fillMaxWidth().widthIn(max = 480.dp).heightIn(min = 56.dp),
                    ) {
                        Icon(Icons.Rounded.Add, null, Modifier.padding(end = 8.dp))
                        Text(stringResource(R.string.setup_add_account), style = MaterialTheme.typography.titleMedium)
                    }
                }
                Text(
                    stringResource(R.string.password_note_generic),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(top = 12.dp).widthIn(max = 480.dp),
                )
            }
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(Modifier.height(56.dp))
            Appear(order = 0) { Badge(Icons.Outlined.MailOutline) }
            Spacer(Modifier.height(32.dp))
            Appear(order = 1) {
                Text(stringResource(R.string.setup_title), style = MaterialTheme.typography.headlineMedium, textAlign = TextAlign.Center)
            }
            Spacer(Modifier.height(12.dp))
            Appear(order = 2) {
                Text(
                    stringResource(R.string.setup_body),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.widthIn(max = 480.dp),
                )
            }
            Spacer(Modifier.height(32.dp))
            Appear(order = 3) {
                Column(Modifier.widthIn(max = 480.dp), verticalArrangement = Arrangement.spacedBy(SEGMENT_GAP)) {
                    val points = listOf(
                        Triple(Icons.Outlined.Lock, R.string.setup_point_encrypted, R.string.setup_point_encrypted_body),
                        Triple(Icons.Outlined.MailOutline, R.string.setup_point_control, R.string.setup_point_control_body),
                    )
                    points.forEachIndexed { index, (icon, title, body) ->
                        ListRow(
                            icon = icon,
                            title = stringResource(title),
                            summary = stringResource(body),
                            shape = segmentShape(index, points.size),
                        )
                    }
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

/** The big icon at the top, on a slowly turning scalloped shape, as in Notes. */
@Composable
private fun Badge(icon: ImageVector) {
    val turn by rememberInfiniteTransition(label = "badge").animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(40_000, easing = LinearEasing), RepeatMode.Restart),
        label = "turn",
    )
    val shape = MaterialShapes.Cookie9Sided.toShape()
    Box(Modifier.size(144.dp), contentAlignment = Alignment.Center) {
        Box(
            Modifier.size(144.dp).graphicsLayer { rotationZ = turn }.clip(shape)
                .background(MaterialTheme.colorScheme.primaryContainer),
        )
        Icon(icon, null, Modifier.size(56.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer)
    }
}

/** Springs [content] in shortly after the screen opens, later for a higher [order]. */
@Composable
private fun Appear(order: Int, content: @Composable () -> Unit) {
    val state = remember { MutableTransitionState(false) }
    LaunchedEffect(Unit) {
        delay(order * 80L)
        state.targetState = true
    }
    AnimatedVisibility(
        visibleState = state,
        enter = fadeIn(tween(300)) +
            slideInVertically(spring(Spring.DampingRatioLowBouncy, Spring.StiffnessLow)) { it / 3 } +
            scaleIn(spring(Spring.DampingRatioLowBouncy, Spring.StiffnessLow), initialScale = 0.92f),
    ) {
        content()
    }
}

/**
 * The account form, for the first account and for more of them later. Common providers fill in their IMAP and SMTP servers from the email domain;
 * every server field can be changed. The fields stay hidden while the suggestion is used, and
 * open by themselves for an unknown provider. The button first checks both sign-ins, then saves the
 * account. The password is kept in memory only (not in saved state) until it is wrapped.
 */
@Composable
fun AddAccountScreen(viewModel: KiriViewModel, onBack: () -> Unit) {
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val busy = ui.addingAccount
    var displayName by rememberSaveable { mutableStateOf("") }
    var email by rememberSaveable { mutableStateOf("") }
    // Passwords are deliberately not in saveable state: that state can outlive the process.
    var password by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    var imapHost by rememberSaveable { mutableStateOf("") }
    var imapPort by rememberSaveable { mutableStateOf("") }
    var imapTls by rememberSaveable { mutableStateOf(TlsMode.Implicit) }
    var smtpHost by rememberSaveable { mutableStateOf("") }
    var smtpPort by rememberSaveable { mutableStateOf("") }
    var smtpTls by rememberSaveable { mutableStateOf(TlsMode.Implicit) }
    var login by rememberSaveable { mutableStateOf("") }
    var serversEdited by rememberSaveable { mutableStateOf(false) }
    var localError by remember { mutableStateOf<String?>(null) }

    var showServers by rememberSaveable { mutableStateOf(false) }
    val preset = Presets.forEmail(email)
    // The pause keeps the fields from flashing up while an address such as me@gmail.co is typed.
    LaunchedEffect(email) {
        delay(800)
        if (Addresses.isValid(email.trim()) && Presets.forEmail(email) == null && !Presets.needsOAuth(email)) showServers = true
    }
    val needsOAuth = Presets.needsOAuth(email)
    val noteRes = when {
        needsOAuth -> R.string.password_note_outlook
        preset?.hint == PasswordHint.Gmail -> R.string.password_note_gmail
        preset?.hint == PasswordHint.AppPassword -> R.string.password_note_app
        else -> R.string.password_note_generic
    }

    // Fill the server fields from the domain until the user changes a server field by hand.
    LaunchedEffect(email, serversEdited) {
        if (serversEdited) return@LaunchedEffect
        val suggested = Presets.forEmail(email)
        if (suggested != null) {
            imapHost = suggested.imapHost
            imapPort = suggested.imapPort.toString()
            imapTls = suggested.imapTls
            smtpHost = suggested.smtpHost
            smtpPort = suggested.smtpPort.toString()
            smtpTls = suggested.smtpTls
        } else {
            imapHost = ""
            imapPort = ""
            imapTls = TlsMode.Implicit
            smtpHost = ""
            smtpPort = ""
            smtpTls = TlsMode.Implicit
        }
    }

    fun edited() {
        localError = null
        if (ui.addAccountError != null) viewModel.clearAddAccountError()
    }

    fun submit() {
        if (busy) return
        val cleanEmail = email.trim()
        if (!Addresses.isValid(cleanEmail)) {
            localError = context.getString(R.string.error_email)
            return
        }
        if (needsOAuth) {
            localError = context.getString(R.string.password_note_outlook)
            return
        }
        if (password.isEmpty()) {
            localError = context.getString(R.string.error_password)
            return
        }
        val iPort = imapPort.toIntOrNull()
        val sPort = smtpPort.toIntOrNull()
        if (imapHost.isBlank() || smtpHost.isBlank() || iPort == null || sPort == null || iPort !in 1..65535 || sPort !in 1..65535) {
            showServers = true
            localError = context.getString(R.string.error_server)
            return
        }
        localError = null
        viewModel.addAccount(
            AccountForm(
                displayName = displayName.trim(),
                email = cleanEmail,
                password = password,
                imapHost = imapHost.trim(),
                imapPort = iPort,
                imapTls = imapTls,
                smtpHost = smtpHost.trim(),
                smtpPort = sPort,
                smtpTls = smtpTls,
                login = login,
            ),
        )
    }

    // System Back returns to the screen before; while checking servers it does nothing.
    BackHandler { if (!busy) onBack() }

    Scaffold(topBar = { BackTopBar(stringResource(R.string.add_account_title), onBack = { if (!busy) onBack() }) }) { padding ->
        Column(
            Modifier.fillMaxSize()
                .padding(top = padding.calculateTopPadding(), bottom = padding.calculateBottomPadding())
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
        ) {
            SectionHeader(stringResource(R.string.section_account), start = 16.dp)
            Surface(shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.surfaceBright, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                    FormField(
                        label = stringResource(R.string.field_display_name),
                        value = displayName,
                        onValueChange = { displayName = it.replace('\n', ' '); edited() },
                        enabled = !busy,
                        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words, imeAction = ImeAction.Next),
                    )
                    FormDivider()
                    FormField(
                        label = stringResource(R.string.field_email),
                        value = email,
                        onValueChange = { email = it.trim().replace("\n", ""); edited() },
                        enabled = !busy,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Next),
                    )
                    FormDivider()
                    FormField(
                        label = stringResource(R.string.field_password),
                        value = password,
                        onValueChange = { password = it; edited() },
                        enabled = !busy,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                        visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                        trailing = {
                            IconButton(onClick = { showPassword = !showPassword }, enabled = !busy) {
                                Icon(
                                    if (showPassword) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                    stringResource(if (showPassword) R.string.hide_password else R.string.show_password),
                                )
                            }
                        },
                    )
                }
            }
            Text(
                stringResource(noteRes),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 8.dp, end = 8.dp, top = 8.dp),
            )

            if (!showServers && preset != null) {
                ListRow(
                    icon = Icons.Outlined.Dns,
                    title = stringResource(R.string.servers_found),
                    summary = preset.imapHost,
                    shape = segmentShape(0, 1),
                    trailing = {
                        TextButton(onClick = { showServers = true }, enabled = !busy) {
                            Text(stringResource(R.string.servers_change))
                        }
                    },
                    modifier = Modifier.padding(top = 16.dp),
                )
            }
            if (showServers) {
                SectionHeader(stringResource(R.string.section_servers), start = 16.dp)
                Surface(shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.surfaceBright, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                        FormField(
                            label = stringResource(R.string.field_login),
                            value = login,
                            onValueChange = { login = it.trim(); edited() },
                            enabled = !busy,
                            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Email, imeAction = ImeAction.Next),
                        )
                        FormDivider()
                        FormField(
                            label = stringResource(R.string.imap_host),
                            value = imapHost,
                            onValueChange = { serversEdited = true; imapHost = it.trim(); edited() },
                            enabled = !busy,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
                        )
                        FormDivider()
                        FormField(
                            label = stringResource(R.string.imap_port),
                            value = imapPort,
                            onValueChange = { serversEdited = true; imapPort = it.filter(Char::isDigit).take(5); edited() },
                            enabled = !busy,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next),
                        )
                        Spacer(Modifier.height(10.dp))
                        SecurityChoice(stringResource(R.string.imap_security), imapTls, enabled = !busy) {
                            serversEdited = true
                            imapTls = it
                            edited()
                        }
                        FormDivider(Modifier.padding(vertical = 6.dp))
                        FormField(
                            label = stringResource(R.string.smtp_host),
                            value = smtpHost,
                            onValueChange = { serversEdited = true; smtpHost = it.trim(); edited() },
                            enabled = !busy,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
                        )
                        FormDivider()
                        FormField(
                            label = stringResource(R.string.smtp_port),
                            value = smtpPort,
                            onValueChange = { serversEdited = true; smtpPort = it.filter(Char::isDigit).take(5); edited() },
                            enabled = !busy,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                        )
                        Spacer(Modifier.height(10.dp))
                        SecurityChoice(stringResource(R.string.smtp_security), smtpTls, enabled = !busy) {
                            serversEdited = true
                            smtpTls = it
                            edited()
                        }
                        Spacer(Modifier.height(6.dp))
                    }
                }
                Text(
                    stringResource(R.string.server_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 8.dp, end = 8.dp, top = 8.dp),
                )
                if (preset != null && serversEdited) {
                    TextButton(onClick = {
                        serversEdited = false
                        localError = null
                    }, enabled = !busy) {
                        Text(stringResource(R.string.server_suggested))
                    }
                }

            }

            val error = localError ?: ui.addAccountError
            if (error != null) {
                ErrorBanner(error, Modifier.padding(top = 12.dp))
            }
            Button(
                onClick = { submit() },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(top = 20.dp),
            ) {
                if (busy) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = LocalContentColor.current)
                    Spacer(Modifier.width(10.dp))
                    Text(stringResource(R.string.adding_account), style = MaterialTheme.typography.titleMedium)
                } else {
                    Icon(Icons.Rounded.Add, null, Modifier.padding(end = 8.dp))
                    Text(stringResource(R.string.setup_add_account), style = MaterialTheme.typography.titleMedium)
                }
            }
            Spacer(Modifier.height(32.dp))
        }
    }
}

@Composable
private fun FormDivider(modifier: Modifier = Modifier) {
    HorizontalDivider(modifier, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
}

@Composable
private fun SecurityChoice(label: String, value: TlsMode, enabled: Boolean, onChange: (TlsMode) -> Unit) {
    Column {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(6.dp))
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            TlsMode.entries.forEachIndexed { index, mode ->
                SegmentedButton(
                    selected = value == mode,
                    onClick = { if (enabled) onChange(mode) },
                    enabled = enabled,
                    shape = SegmentedButtonDefaults.itemShape(index, TlsMode.entries.size),
                    label = {
                        Text(stringResource(if (mode == TlsMode.Implicit) R.string.security_tls else R.string.security_starttls))
                    },
                )
            }
        }
    }
}

@Composable
private fun FormField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    trailing: (@Composable () -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    Column(modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = scheme.onSurfaceVariant)
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            enabled = enabled,
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = if (enabled) scheme.onSurface else scheme.onSurfaceVariant),
            cursorBrush = SolidColor(scheme.primary),
            keyboardOptions = keyboardOptions,
            visualTransformation = visualTransformation,
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp).semantics { contentDescription = label },
            decorationBox = { field ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) { field() }
                    trailing?.invoke()
                }
            },
        )
    }
}
