package app.kiri.email.ui.home

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Inbox
import androidx.compose.material.icons.outlined.Archive
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.DriveFileMove
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Inbox
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ShortNavigationBarItem
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.kiri.email.R
import app.kiri.email.data.Folder
import app.kiri.email.data.MessageSummary
import app.kiri.email.mail.mailErrorRes
import app.kiri.email.ui.KiriViewModel
import app.kiri.email.ui.components.BottomBar
import app.kiri.email.ui.components.EmptyState
import app.kiri.email.ui.components.ListRow
import app.kiri.email.ui.components.MailRow
import app.kiri.email.ui.components.MoveTargetDialog
import app.kiri.email.ui.components.SearchField
import app.kiri.email.ui.components.SearchPill
import app.kiri.email.ui.components.SectionHeader
import app.kiri.email.ui.components.SEGMENT_GAP
import app.kiri.email.ui.components.emptyBody
import app.kiri.email.ui.components.emptyTitle
import app.kiri.email.ui.components.icon
import app.kiri.email.ui.components.title
import app.kiri.email.ui.components.segmentShape
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId

/**
 * The main screen: a pinned search pill (turning into a search field when tapped) with a
 * settings button, three bottom tabs (Inbox, Folders, Sent), a New message button, pull to
 * refresh, and the message list under Today, Yesterday and Earlier. Search also filters the
 * folder list. Long press or a tap on a sender image starts multi-select for Archive, Delete
 * and Move.
 */
@Composable
fun HomeScreen(
    viewModel: KiriViewModel,
    onOpenMessage: (String) -> Unit,
    onOpenDraft: (String) -> Unit,
    onCompose: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val listState = rememberLazyListState()
    val density = LocalDensity.current
    val swipeThreshold = with(density) { 72.dp.toPx() }
    val folder = ui.folder
    var selectedIds by remember { mutableStateOf(emptySet<String>()) }
    var showMoveDialog by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val selectionMode = selectedIds.isNotEmpty()
    val tabIndex = when {
        !ui.showFolderList && folder == Folder.Inbox -> 0
        !ui.showFolderList && folder == Folder.Sent -> 2
        else -> 1
    }

    fun openTab(index: Int) {
        when (index) {
            0 -> viewModel.selectFolder(Folder.Inbox)
            1 -> viewModel.openFolderList()
            2 -> viewModel.selectFolder(Folder.Sent)
        }
    }

    LaunchedEffect(ui.folder, ui.showFolderList) {
        selectedIds = emptySet()
        showMoveDialog = false
        listState.scrollToItem(0)
    }
    LaunchedEffect(ui.messages) {
        val existing = ui.messages.map { it.id }.toSet()
        if (selectedIds.any { it !in existing }) selectedIds = selectedIds.intersect(existing)
    }

    BackHandler(enabled = ui.searchActive) { viewModel.setSearchActive(false) }
    BackHandler(enabled = !ui.searchActive && (ui.showFolderList || folder != Folder.Inbox)) {
        when {
            ui.showFolderList -> viewModel.selectFolder(Folder.Inbox)
            folder.isOther -> viewModel.openFolderList()
            else -> viewModel.selectFolder(Folder.Inbox)
        }
    }
    val placeholder = when {
        ui.showFolderList -> stringResource(R.string.search_folders)
        folder == Folder.Inbox -> stringResource(R.string.search_inbox)
        folder == Folder.Sent -> stringResource(R.string.search_sent)
        else -> stringResource(R.string.search_folder, folder.title())
    }
    val selectedSummaries = ui.messages.filter { it.id in selectedIds }
    val canServerMove = selectedSummaries.isNotEmpty() && selectedSummaries.all { it.uid != null && !it.folder.isLocalOnly }
    val canArchive = canServerMove && folder != Folder.Archive && ui.folders.any { it == Folder.Archive }

    fun runAction(action: suspend () -> Result<Unit>) {
        if (busy) return
        busy = true
        scope.launch {
            val result = action()
            busy = false
            result.onSuccess {
                selectedIds = emptySet()
                showMoveDialog = false
            }.onFailure { error ->
                snackbar.showSnackbar(context.getString(mailErrorRes(error)))
            }
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            Box(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background).statusBarsPadding()) {
                when {
                    selectionMode -> SelectionTopBar(
                        count = selectedIds.size,
                        folder = folder,
                        canArchive = canArchive,
                        canMove = canServerMove,
                        busy = busy,
                        onClose = { selectedIds = emptySet() },
                        onArchive = { runAction { viewModel.archiveMessages(selectedIds.toList()) } },
                        onDelete = { runAction { viewModel.deleteMessages(selectedIds.toList()) } },
                        onMove = { showMoveDialog = true },
                    )
                    ui.searchActive -> SearchField(
                        value = ui.query,
                        onValueChange = viewModel::setQuery,
                        onClose = { viewModel.setSearchActive(false) },
                        placeholder = placeholder,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                    else -> SearchPill(
                        placeholder = placeholder,
                        onClick = { viewModel.setSearchActive(true) },
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        trailing = {
                            IconButton(onClick = onOpenSettings) {
                                Icon(Icons.Rounded.Settings, stringResource(R.string.settings))
                            }
                        },
                    )
                }
            }
        },
        floatingActionButton = {
            if (!selectionMode) {
                FloatingActionButton(
                    onClick = onCompose,
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                ) {
                    Icon(Icons.Rounded.Add, stringResource(R.string.new_message))
                }
            }
        },
        bottomBar = {
            BottomBar {
                val inboxSelected = !ui.showFolderList && folder == Folder.Inbox
                ShortNavigationBarItem(
                    selected = inboxSelected,
                    onClick = {
                        if (inboxSelected) scope.launch { listState.animateScrollToItem(0) }
                        else viewModel.selectFolder(Folder.Inbox)
                    },
                    icon = { Icon(if (inboxSelected) Icons.Filled.Inbox else Icons.Outlined.Inbox, contentDescription = null) },
                    label = { Text(stringResource(R.string.tab_inbox)) },
                )
                val foldersSelected = ui.showFolderList || folder.isOther
                ShortNavigationBarItem(
                    selected = foldersSelected,
                    onClick = {
                        if (ui.showFolderList) scope.launch { listState.animateScrollToItem(0) }
                        else viewModel.openFolderList()
                    },
                    icon = { Icon(if (foldersSelected) Icons.Filled.Folder else Icons.Outlined.Folder, contentDescription = null) },
                    label = { Text(stringResource(R.string.tab_folders)) },
                )
                val sentSelected = !ui.showFolderList && folder == Folder.Sent
                ShortNavigationBarItem(
                    selected = sentSelected,
                    onClick = {
                        if (sentSelected) scope.launch { listState.animateScrollToItem(0) }
                        else viewModel.selectFolder(Folder.Sent)
                    },
                    icon = {
                        Icon(
                            if (sentSelected) Icons.AutoMirrored.Filled.Send else Icons.AutoMirrored.Outlined.Send,
                            contentDescription = null,
                        )
                    },
                    label = { Text(stringResource(R.string.tab_sent)) },
                )
            }
        },
    ) { padding ->
        Box(
            Modifier.fillMaxSize().padding(top = padding.calculateTopPadding())
                .pointerInput(tabIndex) {
                    var total = 0f
                    detectHorizontalDragGestures(
                        onDragStart = { total = 0f },
                        onHorizontalDrag = { change, dragAmount ->
                            change.consume()
                            total += dragAmount
                        },
                        onDragEnd = {
                            val target = when {
                                total <= -swipeThreshold -> tabIndex + 1
                                total >= swipeThreshold -> tabIndex - 1
                                else -> tabIndex
                            }
                            total = 0f
                            if (target != tabIndex && target in 0..2) openTab(target)
                        },
                        onDragCancel = { total = 0f },
                    )
                },
        ) {
            PullToRefreshBox(
                isRefreshing = ui.syncing,
                onRefresh = viewModel::refresh,
                modifier = Modifier.fillMaxSize(),
            ) {
                LazyColumn(
                    state = listState,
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
                if (ui.showFolderList) {
                    val words = ui.query.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
                    val shownFolders = if (words.isEmpty()) ui.folders else ui.folders.filter { target ->
                        val label = target.title(context).lowercase()
                        words.all { label.contains(it) }
                    }
                    item(key = "folders-top") { Spacer(Modifier.height(8.dp)) }
                    if (shownFolders.isEmpty()) {
                        item(key = "folders-empty") {
                            EmptyState(
                                icon = Icons.Outlined.Search,
                                title = stringResource(R.string.no_results_title),
                                body = stringResource(R.string.no_results_body),
                                modifier = Modifier.padding(top = 32.dp),
                            )
                        }
                    } else {
                        itemsIndexed(
                            items = shownFolders,
                            key = { _, item -> "folder:${item.key}" },
                        ) { index, target ->
                            ListRow(
                                icon = target.icon(),
                                title = target.title(),
                                shape = segmentShape(index, shownFolders.size),
                                onClick = { viewModel.selectFolder(target) },
                                modifier = Modifier.padding(horizontal = 16.dp),
                            )
                        }
                    }
                } else if (ui.messages.isEmpty()) {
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
                            else -> EmptyState(
                                icon = folder.icon(),
                                title = folder.emptyTitle(),
                                body = folder.emptyBody(),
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
                            val selected = message.id in selectedIds
                            MailRow(
                                message = message,
                                folder = folder,
                                shape = segmentShape(index, section.messages.size),
                                selected = selected,
                                onLongClick = { selectedIds = selectedIds + message.id },
                                onAvatarClick = {
                                    selectedIds = if (selected) selectedIds - message.id else selectedIds + message.id
                                },
                                onClick = {
                                    if (selectionMode) {
                                        selectedIds = if (selected) selectedIds - message.id else selectedIds + message.id
                                    } else if (message.folder == Folder.Drafts && message.uid == null) {
                                        onOpenDraft(message.id)
                                    } else {
                                        onOpenMessage(message.id)
                                    }
                                },
                                modifier = Modifier.padding(horizontal = 16.dp).animateItem(),
                            )
                        }
                    }
                }
                }
            }
        }
    }

    if (showMoveDialog) {
        MoveTargetDialog(
            currentFolder = folder,
            folders = ui.folders,
            onDismiss = { showMoveDialog = false },
            onMove = { target -> runAction { viewModel.moveMessages(selectedIds.toList(), target) } },
        )
    }
}

@Composable
private fun SelectionTopBar(
    count: Int,
    folder: Folder,
    canArchive: Boolean,
    canMove: Boolean,
    busy: Boolean,
    onClose: () -> Unit,
    onArchive: () -> Unit,
    onDelete: () -> Unit,
    onMove: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background)
            .height(64.dp).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onClose) {
            Icon(Icons.Rounded.Close, stringResource(R.string.clear_selection))
        }
        Text(
            stringResource(R.string.selected_count, count),
            style = MaterialTheme.typography.titleLarge,
            maxLines = 1,
            modifier = Modifier.weight(1f).padding(start = 8.dp),
        )
        if (canArchive) {
            IconButton(onClick = onArchive, enabled = !busy) {
                Icon(Icons.Outlined.Archive, stringResource(R.string.archive))
            }
        }
        IconButton(onClick = onDelete, enabled = !busy) {
            Icon(
                Icons.Outlined.Delete,
                stringResource(if (folder == Folder.Trash) R.string.delete_forever else R.string.delete),
            )
        }
        if (canMove) {
            IconButton(onClick = onMove, enabled = !busy) {
                Icon(Icons.Outlined.DriveFileMove, stringResource(R.string.move))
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
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.sync_failed_title), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
                Text(message, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}
