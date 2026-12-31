package app.kiri.email.ui.settings

import android.Manifest
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Label
import androidx.compose.material.icons.automirrored.outlined.Logout
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.MailOutline
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Password
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material.icons.outlined.Wifi
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.kiri.email.R
import app.kiri.email.background.MailNotifier
import app.kiri.email.data.MailRepository
import app.kiri.email.data.UnsentMail
import app.kiri.email.ui.KiriViewModel
import app.kiri.email.ui.PasswordChange
import app.kiri.email.ui.authenticateWithDeviceLock
import app.kiri.email.ui.components.BackTopBar
import app.kiri.email.ui.components.ListRow
import app.kiri.email.ui.components.SEGMENT_GAP
import app.kiri.email.ui.components.SectionHeader
import app.kiri.email.ui.components.segmentShape
import app.kiri.email.ui.findActivity
import app.kiri.email.ui.hasSecureScreenLock
import app.kiri.email.ui.syncStatusText
import kotlinx.coroutines.launch

/**
 * Settings in grouped cards, in the same style as Notes' Settings: the open account with its
 * name, password, notifications, last sync and sign out, a way to add another account, then what all accounts share: background sync
 * choices (WorkManager), app lock, a row that opens the security
 * details, and the app version. Turning on notifications asks for Android's notification
 * permission.
 */
@Composable
fun SettingsScreen(
    viewModel: KiriViewModel,
    onBack: () -> Unit,
    onAddAccount: () -> Unit,
    onOpenLicense: () -> Unit,
    onOpenSecurity: () -> Unit,
) {
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    val account = ui.account ?: return
    val settings = ui.settings
    // The choices of the open account. The rest of this screen is shared by all accounts.
    val own = ui.accountSettings
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var editName by remember { mutableStateOf(false) }
    var confirmSignOut by remember { mutableStateOf(false) }
    var notifyDenied by remember { mutableStateOf(false) }
    var confirmDisableLock by remember { mutableStateOf(false) }
    var lockBusy by remember { mutableStateOf(false) }
    var lockNotice by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    var notifyAllowed by remember { mutableStateOf(true) }

    LifecycleResumeEffect(Unit) {
        notifyAllowed = MailNotifier.canNotify(context)
        if (notifyAllowed) notifyDenied = false
        onPauseOrDispose { }
    }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        notifyAllowed = granted
        if (granted) {
            notifyDenied = false
            viewModel.setNotifyNewMail(true)
        } else {
            notifyDenied = true
        }
    }
    val openNotificationSettings: () -> Unit = {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        runCatching { context.startActivity(intent) }
    }
    val onNotifyChange: (Boolean) -> Unit = { enabled ->
        when {
            !enabled -> {
                notifyDenied = false
                viewModel.setNotifyNewMail(false)
            }
            MailNotifier.canNotify(context) -> {
                notifyAllowed = true
                notifyDenied = false
                viewModel.setNotifyNewMail(true)
            }
            notifyDenied -> openNotificationSettings()
            else -> permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    val version = remember {
        runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull().orEmpty()
    }

    val requestAppLockChange: (Boolean) -> Unit = { enabled ->
        if (!lockBusy) {
            if (!enabled) {
                confirmDisableLock = true
            } else if (!context.hasSecureScreenLock()) {
                lockNotice = R.string.app_lock_no_screen_title to R.string.app_lock_no_screen_body
            } else {
                val host = context.findActivity()
                if (host == null) {
                    lockNotice = R.string.app_lock_failed_title to R.string.app_lock_failed_body
                } else {
                    lockBusy = true
                    scope.launch {
                        val cipher = runCatching { viewModel.newAppLockCipher() }.getOrNull()
                        if (cipher == null) {
                            lockBusy = false
                            lockNotice = R.string.app_lock_failed_title to R.string.app_lock_failed_body
                            return@launch
                        }
                        authenticateWithDeviceLock(
                            activity = host,
                            title = context.getString(R.string.app_lock_prompt_title),
                            subtitle = context.getString(R.string.app_lock_prompt_subtitle),
                            cipher = cipher,
                        ) { unlockedCipher ->
                            if (unlockedCipher == null) {
                                lockBusy = false
                                return@authenticateWithDeviceLock
                            }
                            scope.launch {
                                val ok = viewModel.enableAppLock(unlockedCipher)
                                lockBusy = false
                                if (!ok) lockNotice = R.string.app_lock_failed_title to R.string.app_lock_failed_body
                            }
                        }
                    }
                }
            }
        }
    }

    if (confirmDisableLock) {
        AlertDialog(
            onDismissRequest = { confirmDisableLock = false },
            title = { Text(stringResource(R.string.app_lock_off_title)) },
            text = { Text(stringResource(R.string.app_lock_off_body)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmDisableLock = false
                    lockBusy = true
                    scope.launch {
                        val ok = viewModel.disableAppLock()
                        lockBusy = false
                        if (!ok) lockNotice = R.string.app_lock_remove_failed_title to R.string.app_lock_remove_failed_body
                    }
                }) {
                    Text(stringResource(R.string.app_lock_turn_off), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDisableLock = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }

    val notice = lockNotice
    if (notice != null) {
        AlertDialog(
            onDismissRequest = { lockNotice = null },
            title = { Text(stringResource(notice.first)) },
            text = { Text(stringResource(notice.second)) },
            confirmButton = {
                TextButton(onClick = { lockNotice = null }) { Text(stringResource(R.string.ok)) }
            },
        )
    }

    val signOutError = ui.signOutError
    if (signOutError != null) {
        AlertDialog(
            onDismissRequest = viewModel::clearSignOutError,
            title = { Text(stringResource(R.string.sign_out_failed_title)) },
            text = { Text(signOutError) },
            confirmButton = {
                TextButton(onClick = viewModel::clearSignOutError) { Text(stringResource(R.string.ok)) }
            },
        )
    }

    val passwordChange = ui.passwordChange
    if (passwordChange != null) {
        PasswordDialog(
            email = account.email,
            change = passwordChange,
            onDismiss = viewModel::closePasswordChange,
            onSave = viewModel::changePassword,
        )
    }

    if (editName) {
        AccountNameDialog(
            name = account.label,
            onDismiss = { editName = false },
            onSave = {
                editName = false
                viewModel.setAccountLabel(it)
            },
        )
    }

    if (confirmSignOut) {
        var unsent by remember { mutableStateOf<UnsentMail?>(null) }
        LaunchedEffect(Unit) { unsent = viewModel.unsentMail() }
        val lost = unsent
        AlertDialog(
            onDismissRequest = { confirmSignOut = false },
            title = { Text(stringResource(R.string.sign_out_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.sign_out_body, account.email))
                    if (lost != null && lost.outbox > 0) {
                        Text(pluralStringResource(R.plurals.sign_out_outbox, lost.outbox, lost.outbox), color = MaterialTheme.colorScheme.error)
                    }
                    if (lost != null && lost.drafts > 0) {
                        Text(pluralStringResource(R.plurals.sign_out_drafts, lost.drafts, lost.drafts), color = MaterialTheme.colorScheme.error)
                    }
                    if (lost != null && lost.sent > 0) {
                        Text(pluralStringResource(R.plurals.sign_out_sent, lost.sent, lost.sent), color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            confirmButton = {
                // Not before the check is done, or a quick tap would miss the warning.
                TextButton(onClick = { confirmSignOut = false; viewModel.signOut() }, enabled = lost != null) {
                    Text(stringResource(R.string.settings_sign_out), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmSignOut = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }

    Scaffold(topBar = { BackTopBar(stringResource(R.string.settings_title), onBack = onBack) }) { padding ->
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = padding.calculateTopPadding(), bottom = padding.calculateBottomPadding() + 24.dp),
            verticalArrangement = Arrangement.spacedBy(SEGMENT_GAP),
        ) {
            item { SectionHeader(stringResource(R.string.section_mailbox)) }
            item {
                ListRow(
                    icon = Icons.Outlined.Person,
                    title = account.displayName,
                    summary = account.email,
                    shape = segmentShape(0, 7),
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
            item {
                ListRow(
                    icon = Icons.AutoMirrored.Outlined.Label,
                    title = stringResource(R.string.account_name_title),
                    summary = account.label.ifBlank { stringResource(R.string.account_name_none) },
                    shape = segmentShape(1, 7),
                    onClick = { editName = true },
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
            item {
                ListRow(
                    icon = Icons.Outlined.Password,
                    title = stringResource(R.string.password_title),
                    summary = stringResource(if (own.signInRefused) R.string.password_refused else R.string.password_summary),
                    summaryColor = if (own.signInRefused) MaterialTheme.colorScheme.error else null,
                    shape = segmentShape(2, 7),
                    onClick = viewModel::openPasswordChange,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
            item {
                ListRow(
                    icon = Icons.Outlined.MailOutline,
                    title = stringResource(R.string.servers_title),
                    summary = stringResource(
                        R.string.account_servers,
                        "${account.imapHost}:${account.imapPort} ${account.imapTls.label}",
                        "${account.smtpHost}:${account.smtpPort} ${account.smtpTls.label}",
                    ),
                    shape = segmentShape(3, 7),
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
            item {
                ListRow(
                    icon = Icons.Outlined.Notifications,
                    title = stringResource(R.string.settings_notify_title),
                    summary = stringResource(
                        if (notifyDenied || (own.notifyNewMail && !notifyAllowed)) {
                            R.string.settings_notify_blocked
                        } else {
                            R.string.settings_notify_summary
                        },
                    ),
                    summaryColor = if (notifyDenied || (own.notifyNewMail && !notifyAllowed)) {
                        MaterialTheme.colorScheme.error
                    } else {
                        null
                    },
                    shape = segmentShape(4, 7),
                    onClick = { onNotifyChange(!own.notifyNewMail) },
                    trailing = {
                        Switch(checked = own.notifyNewMail, onCheckedChange = onNotifyChange)
                    },
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
            item {
                ListRow(
                    icon = Icons.Outlined.Sync,
                    title = stringResource(R.string.sync_last_title),
                    summary = syncStatusText(own, ui.syncing, context),
                    shape = segmentShape(5, 7),
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
            item {
                ListRow(
                    icon = Icons.AutoMirrored.Outlined.Logout,
                    title = stringResource(R.string.settings_sign_out),
                    summary = stringResource(R.string.settings_sign_out_summary),
                    summaryColor = MaterialTheme.colorScheme.error,
                    shape = segmentShape(6, 7),
                    onClick = { confirmSignOut = true },
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }

            // With one account the search bar leads here and not to the account list.
            item {
                ListRow(
                    icon = Icons.Rounded.Add,
                    title = stringResource(R.string.add_account_title),
                    summary = stringResource(R.string.add_account_summary),
                    shape = segmentShape(0, 1),
                    onClick = onAddAccount,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp),
                )
            }

            item { SectionHeader(stringResource(R.string.section_sync)) }
            item {
                ListRow(
                    icon = Icons.Outlined.Sync,
                    title = stringResource(R.string.settings_background_title),
                    summary = stringResource(R.string.settings_background_summary),
                    shape = segmentShape(0, 2),
                    onClick = { viewModel.setBackgroundSync(!settings.backgroundSync) },
                    trailing = {
                        Switch(checked = settings.backgroundSync, onCheckedChange = viewModel::setBackgroundSync)
                    },
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
            item {
                ListRow(
                    icon = Icons.Outlined.Wifi,
                    title = stringResource(R.string.settings_wifi_title),
                    summary = stringResource(R.string.settings_wifi_summary),
                    shape = segmentShape(1, 2),
                    onClick = if (settings.backgroundSync) ({ viewModel.setWifiOnly(!settings.wifiOnly) }) else null,
                    trailing = {
                        Switch(
                            checked = settings.wifiOnly,
                            onCheckedChange = viewModel::setWifiOnly,
                            enabled = settings.backgroundSync,
                        )
                    },
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }

            item { SectionHeader(stringResource(R.string.section_security)) }
            item {
                ListRow(
                    icon = Icons.Outlined.Lock,
                    title = stringResource(R.string.security_app_lock_title),
                    summary = stringResource(
                        if (ui.appLock) R.string.security_app_lock_summary_on else R.string.security_app_lock_summary_off,
                    ),
                    shape = segmentShape(0, 1),
                    onClick = { requestAppLockChange(!ui.appLock) },
                    trailing = {
                        Switch(checked = ui.appLock, onCheckedChange = requestAppLockChange, enabled = !lockBusy)
                    },
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
            // One card that opens the three protections built into Kiri.
            item {
                ListRow(
                    icon = Icons.Outlined.Security,
                    title = stringResource(R.string.security_details_title),
                    summary = stringResource(R.string.security_details_summary),
                    shape = segmentShape(0, 1),
                    onClick = onOpenSecurity,
                    trailing = {
                        Icon(Icons.Rounded.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    },
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }

            item { SectionHeader(stringResource(R.string.section_about)) }
            item {
                ListRow(
                    icon = Icons.Outlined.Info,
                    title = stringResource(R.string.about_title),
                    summary = stringResource(R.string.about_body, version),
                    shape = segmentShape(0, 1),
                    onClick = onOpenLicense,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
        }
    }
}

/** Asks for the user's own name for the account. An empty name removes it. */
@Composable
private fun AccountNameDialog(name: String, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var text by remember { mutableStateOf(name) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.account_name_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.account_name_note))
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it.replace('\n', ' ').take(MailRepository.MAX_LABEL) },
                    singleLine = true,
                    label = { Text(stringResource(R.string.account_name_title)) },
                )
            }
        },
        confirmButton = { TextButton(onClick = { onSave(text) }) { Text(stringResource(R.string.save)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

/**
 * Asks for a new password for the account. It stays open while the servers check it and shows why
 * they refused it. The password is kept in memory only, never in saved state.
 */
@Composable
private fun PasswordDialog(email: String, change: PasswordChange, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var text by remember { mutableStateOf("") }
    var visible by remember { mutableStateOf(false) }
    val canSave = text.isNotEmpty() && !change.checking
    AlertDialog(
        onDismissRequest = { if (!change.checking) onDismiss() },
        title = { Text(stringResource(R.string.password_change)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.password_change_note, email))
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it.replace("\n", "") },
                    enabled = !change.checking,
                    singleLine = true,
                    isError = change.error != null,
                    label = { Text(stringResource(R.string.field_password)) },
                    supportingText = change.error?.let { error -> { Text(error) } },
                    visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { if (canSave) onSave(text) }),
                    trailingIcon = {
                        IconButton(onClick = { visible = !visible }) {
                            Icon(
                                if (visible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                stringResource(if (visible) R.string.hide_password else R.string.show_password),
                            )
                        }
                    },
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(text) }, enabled = canSave) {
                Text(stringResource(if (change.checking) R.string.adding_account else R.string.save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !change.checking) { Text(stringResource(R.string.cancel)) }
        },
    )
}
