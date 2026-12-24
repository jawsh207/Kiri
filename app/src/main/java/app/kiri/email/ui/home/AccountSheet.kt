package app.kiri.email.ui.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.kiri.email.R
import app.kiri.email.data.Account
import app.kiri.email.data.AppSettings
import app.kiri.email.ui.AccountNews
import app.kiri.email.ui.components.InitialAvatar
import app.kiri.email.ui.components.ListRow
import app.kiri.email.ui.components.SEGMENT_GAP
import app.kiri.email.ui.components.SectionHeader
import app.kiri.email.ui.components.segmentShape

/**
 * The picture of the open account at the end of the search bar, once there is more than one. A dot says that another account
 * has unread mail, a message that could not be sent or a refused sign-in, because nothing else on screen would.
 */
@Composable
fun AccountButton(account: Account, newsElsewhere: Boolean, onClick: () -> Unit) {
    val label = stringResource(if (newsElsewhere) R.string.accounts_open_news else R.string.accounts_open, account.title)
    IconButton(onClick = onClick, modifier = Modifier.semantics { contentDescription = label }) {
        BadgedBox(badge = { if (newsElsewhere) Badge() }) {
            // The label above already says whose picture this is, so the letter is not read out.
            Box(Modifier.clearAndSetSemantics { }) { InitialAvatar(account.title, account.email, size = 32.dp) }
        }
    }
}

/** Lists the accounts to switch between, with what waits in each, and leads to a new account and Settings. */
@Composable
fun AccountSheet(
    accounts: List<Account>,
    current: Account,
    news: Map<String, AccountNews>,
    settings: AppSettings,
    onSelect: (Account) -> Unit,
    onAdd: () -> Unit,
    onSettings: () -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).navigationBarsPadding()
                .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(SEGMENT_GAP),
        ) {
            SectionHeader(stringResource(R.string.accounts_title), start = 16.dp)
            accounts.forEachIndexed { index, account ->
                AccountRow(
                    account = account,
                    open = account.id == current.id,
                    news = news[account.id] ?: AccountNews(),
                    syncError = settings.of(account.id).lastSyncError,
                    shape = segmentShape(index, accounts.size + 1),
                    onClick = { onSelect(account) },
                )
            }
            ListRow(
                icon = Icons.Rounded.Add,
                title = stringResource(R.string.add_account_title),
                shape = segmentShape(accounts.size, accounts.size + 1),
                onClick = onAdd,
            )
            Spacer(Modifier.height(12.dp))
            ListRow(
                icon = Icons.Outlined.Settings,
                title = stringResource(R.string.settings),
                shape = segmentShape(0, 1),
                onClick = onSettings,
            )
        }
    }
}

@Composable
private fun AccountRow(account: Account, open: Boolean, news: AccountNews, syncError: String?, shape: Shape, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val notSent = news.outbox.failed.size
    Surface(
        onClick = onClick,
        shape = shape,
        color = if (open) scheme.secondaryContainer else scheme.surfaceBright,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            InitialAvatar(account.title, account.email, size = 40.dp)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(account.title, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    account.email,
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!syncError.isNullOrBlank()) {
                    Text(syncError, style = MaterialTheme.typography.bodyMedium, color = scheme.error)
                }
                if (notSent > 0) {
                    Text(
                        pluralStringResource(R.plurals.outbox_not_sent, notSent, notSent),
                        style = MaterialTheme.typography.bodyMedium,
                        color = scheme.error,
                    )
                }
            }
            if (news.unread > 0) {
                Spacer(Modifier.width(8.dp))
                Text(
                    pluralStringResource(R.plurals.account_unread, news.unread, news.unread),
                    style = MaterialTheme.typography.labelLarge,
                    color = scheme.primary,
                )
            }
            if (open) {
                Spacer(Modifier.width(8.dp))
                Icon(Icons.Rounded.Check, stringResource(R.string.account_current), Modifier.size(24.dp))
            }
        }
    }
}
