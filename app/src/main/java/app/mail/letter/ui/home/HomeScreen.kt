package app.mail.letter.ui.home

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.filled.Inbox
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Inbox
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ShortNavigationBarItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.mail.letter.R
import app.mail.letter.data.Folder
import app.mail.letter.data.MessageSummary
import app.mail.letter.ui.LetterViewModel
import app.mail.letter.ui.components.BottomBar
import app.mail.letter.ui.components.EmptyState
import app.mail.letter.ui.components.MailRow
import app.mail.letter.ui.components.SearchField
import app.mail.letter.ui.components.SearchPill
import app.mail.letter.ui.components.SectionHeader
import app.mail.letter.ui.components.SEGMENT_GAP
import app.mail.letter.ui.components.segmentShape
import java.time.Instant
import java.time.ZoneId

/** The two bottom tabs, in order. Inbox is home. */
private enum class MailTab(
    val folder: Folder,
    @param:StringRes val label: Int,
    val icon: ImageVector,
    val selectedIcon: ImageVector,
) {
    Inbox(Folder.Inbox, R.string.tab_inbox, Icons.Outlined.Inbox, Icons.Filled.Inbox),
    Sent(Folder.Sent, R.string.tab_sent, Icons.AutoMirrored.Outlined.Send, Icons.AutoMirrored.Filled.Send),
}

/**
 * The main screen: a pinned search pill (turning into a search field when tapped) with sync
 * and settings buttons, the Inbox and Sent tabs in the short bottom bar, a New message button,
 * pull to refresh, and the message list in grouped cards under Today, Yesterday and Earlier.
 */
@Composable
fun HomeScreen(
    viewModel: LetterViewModel,
    onOpenMessage: (String) -> Unit,
    onCompose: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val folder = ui.folder
    BackHandler(enabled = ui.searchActive) { viewModel.setSearchActive(false) }
    BackHandler(enabled = !ui.searchActive && folder != Folder.Inbox) { viewModel.selectFolder(Folder.Inbox) }
    val placeholder = stringResource(if (folder == Folder.Inbox) R.string.search_inbox else R.string.search_sent)

    Scaffold(
        topBar = {
            Box(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background).statusBarsPadding()) {
                if (ui.searchActive) {
                    SearchField(
                        value = ui.query,
                        onValueChange = viewModel::setQuery,
                        onClose = { viewModel.setSearchActive(false) },
                        placeholder = placeholder,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                } else {
                    SearchPill(
                        placeholder = placeholder,
                        onClick = { viewModel.setSearchActive(true) },
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        trailing = {
                            Row {
                                IconButton(onClick = viewModel::refresh, enabled = !ui.syncing) {
                                    if (ui.syncing) {
                                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                                    } else {
                                        Icon(Icons.Rounded.Refresh, stringResource(R.string.sync_now))
                                    }
                                }
                                IconButton(onClick = onOpenSettings) {
                                    Icon(Icons.Rounded.Settings, stringResource(R.string.settings))
                                }
                            }
                        },
                    )
                }
            }
        },
        floatingActionButton = {
            FloatingActionButton(
                onClick = onCompose,
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            ) {
                Icon(Icons.Rounded.Add, stringResource(R.string.new_message))
            }
        },
        bottomBar = {
            BottomBar {
                MailTab.entries.forEach { tab ->
                    val selected = tab.folder == folder
                    ShortNavigationBarItem(
                        selected = selected,
                        onClick = { viewModel.selectFolder(tab.folder) },
                        icon = { Icon(if (selected) tab.selectedIcon else tab.icon, contentDescription = null) },
                        label = { Text(stringResource(tab.label)) },
                    )
                }
            }
        },
    ) { padding ->
        PullToRefreshBox(
            isRefreshing = ui.syncing,
            onRefresh = viewModel::refresh,
            modifier = Modifier.fillMaxSize().padding(top = padding.calculateTopPadding()),
        ) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(top = 0.dp, bottom = padding.calculateBottomPadding() + 96.dp),
                verticalArrangement = Arrangement.spacedBy(SEGMENT_GAP),
            ) {
                val error = ui.settings.lastSyncError
                if (!error.isNullOrBlank() && !ui.searchActive) {
                    item(key = "sync-error") {
                        SyncErrorCard(error, Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 4.dp))
                    }
                }
                if (ui.messages.isEmpty()) {
                    item(key = "empty") {
                        when {
                            ui.syncing -> Box(Modifier.fillMaxWidth().padding(top = 72.dp), contentAlignment = Alignment.TopCenter) {
                                LoadingIndicator()
                            }
                            ui.query.isNotBlank() -> EmptyState(
                                icon = Icons.Outlined.Search,
                                title = stringResource(R.string.no_results_title),
                                body = stringResource(R.string.no_results_body),
                                modifier = Modifier.padding(top = 32.dp),
                            )
                            folder == Folder.Inbox -> EmptyState(
                                icon = Icons.Outlined.Inbox,
                                title = stringResource(R.string.inbox_empty_title),
                                body = stringResource(R.string.inbox_empty_body),
                                modifier = Modifier.padding(top = 32.dp),
                            )
                            else -> EmptyState(
                                icon = Icons.AutoMirrored.Outlined.Send,
                                title = stringResource(R.string.sent_empty_title),
                                body = stringResource(R.string.sent_empty_body),
                                modifier = Modifier.padding(top = 32.dp),
                            )
                        }
                    }
                } else {
                    val sections = sections(ui.messages, context)
                    for (section in sections) {
                        item(key = "header:${section.title}") {
                            SectionHeader(section.title, modifier = Modifier.animateItem())
                        }
                        itemsIndexed(
                            items = section.messages,
                            key = { _, message -> message.id },
                        ) { index, message ->
                            MailRow(
                                message = message,
                                folder = folder,
                                shape = segmentShape(index, section.messages.size),
                                onClick = { onOpenMessage(message.id) },
                                modifier = Modifier.padding(horizontal = 16.dp).animateItem(),
                            )
                        }
                    }
                }
            }
        }
    }
}

private class DaySection(val title: String, val messages: List<MessageSummary>)

/** Splits the already newest-first list into Today, Yesterday and Earlier. */
private fun sections(messages: List<MessageSummary>, context: android.content.Context): List<DaySection> {
    val zone = ZoneId.systemDefault()
    val today = Instant.now().atZone(zone).toLocalDate()
    val yesterday = today.minusDays(1)
    val todayLabel = context.getString(R.string.section_today)
    val yesterdayLabel = context.getString(R.string.section_yesterday)
    val earlierLabel = context.getString(R.string.section_earlier)
    val map = LinkedHashMap<String, MutableList<MessageSummary>>()
    for (message in messages) {
        val date = Instant.ofEpochMilli(message.dateMillis).atZone(zone).toLocalDate()
        val label = when (date) {
            today -> todayLabel
            yesterday -> yesterdayLabel
            else -> earlierLabel
        }
        map.getOrPut(label) { mutableListOf() }.add(message)
    }
    return map.map { DaySection(it.key, it.value) }
}

@Composable
private fun SyncErrorCard(message: String, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    Surface(shape = RoundedCornerShape(24.dp), color = scheme.errorContainer, contentColor = scheme.onErrorContainer, modifier = modifier.fillMaxWidth()) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.ErrorOutline, null, Modifier.size(22.dp))
            Spacer(Modifier.width(12.dp))
            androidx.compose.foundation.layout.Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.sync_failed_title), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
                Text(message, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}
