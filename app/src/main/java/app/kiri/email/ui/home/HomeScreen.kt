package app.kiri.email.ui.home

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.DriveFileMove
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Inbox
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.Archive
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Inbox
import androidx.compose.material.icons.outlined.MarkEmailRead
import androidx.compose.material.icons.outlined.MarkEmailUnread
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.ShortNavigationBarItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.kiri.email.R
import app.kiri.email.data.Folder
import app.kiri.email.data.FolderInfo
import app.kiri.email.data.FolderList
import app.kiri.email.data.MessageSummary
import app.kiri.email.data.OutboxStatus
import app.kiri.email.mail.MailFlag
import app.kiri.email.ui.KiriUiState
import app.kiri.email.ui.KiriViewModel
import app.kiri.email.ui.components.ActionBar
import app.kiri.email.ui.components.BackTopBar
import app.kiri.email.ui.components.BarAction
import app.kiri.email.ui.components.BottomBar
import app.kiri.email.ui.components.DeleteForeverDialog
import app.kiri.email.ui.components.EmptyState
import app.kiri.email.ui.components.ListRow
import app.kiri.email.ui.components.MailRow
import app.kiri.email.ui.components.MoveTargetDialog
import app.kiri.email.ui.components.moveTargets
import app.kiri.email.ui.components.SearchField
import app.kiri.email.ui.components.SearchPill
import app.kiri.email.ui.components.SectionHeader
import app.kiri.email.ui.components.SEGMENT_GAP
import app.kiri.email.ui.components.deletesForever
import app.kiri.email.ui.components.emptyBody
import app.kiri.email.ui.components.emptyTitle
import app.kiri.email.ui.components.icon
import app.kiri.email.ui.components.title
import app.kiri.email.ui.components.segmentShape
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * The main screen: a pinned search pill (turning into a search field when tapped) with a
 * settings button, three bottom tabs (Inbox, Starred, Folders), a New message button, pull to
 * refresh, and the message list under Today, Yesterday and Earlier. Search also filters the
 * folder list. An open folder shows its name and a back button instead of the pill. Long press
 * or a tap on a sender image starts multi-select, which puts Archive, Move, Star, Unread and
 * Delete where the tabs are and stops swiping, so a stray touch cannot drop the selection. The
 * tabs are hidden during search to leave room for results. Inbox carries its unread count, and
 * Folders a dot when a message in the Outbox could not be sent.
 *
 * The three tabs sit side by side as pages, as the pads do in Calculator: the content slides
 * with the finger, the bottom bar follows it, the ends stop rather than wrap round, and a tap
 * on a tab slides to that page.
 */
@Composable
fun HomeScreen(
    viewModel: KiriViewModel,
    onOpenMessage: (String) -> Unit,
    onOpenDraft: (String) -> Unit,
    onCompose: () -> Unit,
    onOpenSettings: () -> Unit,
    onAddAccount: () -> Unit,
) {
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val folder = ui.folder
    var selectedIds by rememberSaveable(
        stateSaver = listSaver(save = { it.toList() }, restore = { it.toSet() }),
    ) { mutableStateOf(emptySet<String>()) }
    var showAccounts by rememberSaveable { mutableStateOf(false) }
    var showMoveDialog by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    val selectionMode = selectedIds.isNotEmpty()
    val tabIndex = when {
        !ui.showFolderList && folder == Folder.Inbox -> 0
        !ui.showFolderList && folder == Folder.Starred -> 1
        else -> 2
    }
    val pager = rememberPagerState(initialPage = tabIndex) { 3 }
    // targetPage, not currentPage, so the bar shows where a swipe is heading as soon as it is let go.
    val shownTab = pager.targetPage
    val inboxList = rememberLazyListState()
    val starredList = rememberLazyListState()
    val foldersList = rememberLazyListState()
    val openFolderList = rememberLazyListState()
    // The last list seen for Inbox and Starred, so a page has its rows while it slides in.
    var inboxCache by remember { mutableStateOf<List<MessageSummary>?>(null) }
    var starredCache by remember { mutableStateOf<List<MessageSummary>?>(null) }

    fun openTab(index: Int) {
        when (index) {
            0 -> viewModel.selectFolder(Folder.Inbox)
            1 -> viewModel.selectFolder(Folder.Starred)
            2 -> viewModel.openFolderList()
        }
    }

    // A swipe that settles on a tab is choosing it, so the bottom bar and the list follow the swipe.
    // The first value is dropped: coming back from another screen restores the old page, and the
    // tab can have changed meanwhile, for example through a notification.
    val currentTab by rememberUpdatedState(tabIndex)
    LaunchedEffect(pager) {
        snapshotFlow { pager.settledPage }.drop(1).collect { if (it != currentTab) openTab(it) }
    }
    // A tab tap, folder pick or a draft sent slides the pager to that tab.
    LaunchedEffect(tabIndex) {
        if (pager.targetPage != tabIndex) pager.animateScrollToPage(tabIndex)
    }
    // Clearing the selection is keyed to the list itself, so a rotation that recreates the
    // screen keeps the selected rows.
    val listKey = if (ui.showFolderList) "folders" else folder.key
    var selectedIn by rememberSaveable { mutableStateOf(listKey) }
    LaunchedEffect(listKey) {
        if (selectedIn != listKey) {
            selectedIn = listKey
            selectedIds = emptySet()
            showMoveDialog = false
            confirmDelete = false
            // Another folder starts at its top. The folder list itself keeps its place.
            if (!ui.showFolderList && folder.isOther) openFolderList.scrollToItem(0)
        }
    }
    LaunchedEffect(ui.folder, ui.showFolderList, ui.query, ui.messages, ui.listReady) {
        if (ui.showFolderList || ui.query.isNotBlank() || !ui.listReady) return@LaunchedEffect
        when (ui.folder) {
            Folder.Inbox -> inboxCache = ui.messages
            Folder.Starred -> starredCache = ui.messages
            else -> Unit
        }
    }
    LaunchedEffect(ui.messages) {
        val existing = ui.messages.map { it.id }.toSet()
        if (selectedIds.any { it !in existing }) selectedIds = selectedIds.intersect(existing)
    }

    // Without this, a dialog left open by a vanished selection would return with the next one.
    LaunchedEffect(selectionMode) { if (!selectionMode) confirmDelete = false }

    BackHandler(enabled = ui.searchActive) { viewModel.setSearchActive(false) }
    BackHandler(enabled = !ui.searchActive && (ui.showFolderList || folder != Folder.Inbox)) {
        if (!ui.showFolderList && folder.isOther) viewModel.openFolderList() else viewModel.selectFolder(Folder.Inbox)
    }
    BackHandler(enabled = selectionMode) {
        selectedIds = emptySet()
        showMoveDialog = false
    }
    val placeholder = when {
        ui.showFolderList -> stringResource(R.string.search_folders)
        folder == Folder.Inbox -> stringResource(R.string.search_inbox)
        folder == Folder.Starred -> stringResource(R.string.search_starred)
        else -> stringResource(R.string.search_folder, folder.title())
    }
    val selectedSummaries = ui.messages.filter { it.id in selectedIds }
    val canServerMove = selectedSummaries.isNotEmpty() && selectedSummaries.all { it.uid != null && !it.folder.isLocalOnly }
    // Starred mixes folders, so go by where the mail is and not by the list that is open.
    val selectedFolders = selectedSummaries.map { it.folder }.distinct()
    val canMove = canServerMove && moveTargets(selectedFolders.singleOrNull(), ui.folders).isNotEmpty()
    val deleteForever = selectedSummaries.any { deletesForever(it, ui.folders) }
    val canArchive = canServerMove && Folder.Archive !in selectedFolders && Folder.Archive in ui.folders

    // Mail leaves the list at once, so nothing is left to keep selected.
    fun clearSelection() {
        selectedIds = emptySet()
        showMoveDialog = false
        confirmDelete = false
    }

    // A refused password is the one sync error that the user can fix here.
    val onNewPassword: (() -> Unit)? = if (!ui.accountSettings.signInRefused) null else ({
        viewModel.openPasswordChange()
        onOpenSettings()
    })
    val account = ui.account
    val several = ui.accounts.size > 1
    // With one account there is nothing to switch, so the button goes straight to Settings. With
    // more, Settings is in the account list.
    val accountOrSettings: @Composable () -> Unit = {
        if (several && account != null) {
            AccountButton(account, ui.newsElsewhere) { showAccounts = true }
        } else {
            IconButton(onClick = onOpenSettings) {
                Icon(Icons.Rounded.Settings, stringResource(R.string.settings))
            }
        }
    }
    if (showAccounts && several && account != null) {
        AccountSheet(
            accounts = ui.accounts,
            current = account,
            news = ui.news,
            settings = ui.settings,
            onSelect = {
                showAccounts = false
                viewModel.switchAccount(it.id)
            },
            onAdd = {
                showAccounts = false
                onAddAccount()
            },
            onSettings = {
                showAccounts = false
                onOpenSettings()
            },
            onDismiss = { showAccounts = false },
        )
    }

    Scaffold(
        // With the tabs hidden in search, the list itself has to stay clear of the keyboard.
        contentWindowInsets = ScaffoldDefaults.contentWindowInsets.union(WindowInsets.ime),
        topBar = {
            Box(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background).statusBarsPadding()) {
                when {
                    selectionMode -> SelectionTopBar(
                        count = selectedIds.size,
                        onClose = { clearSelection() },
                    )
                    ui.searchActive -> SearchField(
                        value = ui.query,
                        onValueChange = viewModel::setQuery,
                        onClose = { viewModel.setSearchActive(false) },
                        placeholder = placeholder,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                    !ui.showFolderList && folder.isOther -> BackTopBar(
                        title = folder.title(),
                        onBack = viewModel::openFolderList,
                        actions = {
                            IconButton(onClick = { viewModel.setSearchActive(true) }) {
                                Icon(Icons.Rounded.Search, placeholder)
                            }
                            accountOrSettings()
                        },
                    )
                    else -> SearchPill(
                        placeholder = placeholder,
                        onClick = { viewModel.setSearchActive(true) },
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        trailing = {
                            accountOrSettings()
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
                    Icon(Icons.Rounded.Edit, stringResource(R.string.new_message))
                }
            }
        },
        bottomBar = {
            when {
                selectionMode -> ActionBar(
                    actions = buildList {
                        if (canArchive) {
                            add(BarAction(Icons.Outlined.Archive, stringResource(R.string.archive)) {
                                viewModel.archiveMessages(selectedIds.toList())
                                clearSelection()
                            })
                        }
                        if (canMove) {
                            add(BarAction(Icons.AutoMirrored.Outlined.DriveFileMove, stringResource(R.string.move)) {
                                showMoveDialog = true
                            })
                        }
                        if (canServerMove) {
                            val star = selectedSummaries.any { !it.starred }
                            val ids = selectedIds.toList()
                            add(BarAction(
                                if (star) Icons.Outlined.StarBorder else Icons.Filled.Star,
                                stringResource(if (star) R.string.star else R.string.unstar),
                            ) {
                                viewModel.setFlag(ids, MailFlag.Starred, star)
                                selectedIds = emptySet()
                            })
                            val markRead = selectedSummaries.any { !it.read }
                            add(BarAction(
                                if (markRead) Icons.Outlined.MarkEmailRead else Icons.Outlined.MarkEmailUnread,
                                stringResource(if (markRead) R.string.mark_read_short else R.string.mark_unread_short),
                            ) {
                                viewModel.setFlag(ids, MailFlag.Read, markRead)
                                selectedIds = emptySet()
                            })
                        }
                        add(BarAction(
                            Icons.Outlined.Delete,
                            stringResource(R.string.delete),
                        ) {
                            if (deleteForever) {
                                confirmDelete = true
                            } else {
                                viewModel.deleteMessages(selectedIds.toList(), confirmedForever = false)
                                clearSelection()
                            }
                        })
                    },
                )
                !ui.searchActive -> BottomBar {
                    val inboxSelected = shownTab == 0
                    ShortNavigationBarItem(
                        selected = inboxSelected,
                        onClick = {
                            if (inboxSelected && !ui.showFolderList && folder == Folder.Inbox) {
                                scope.launch { inboxList.animateScrollToItem(0) }
                            } else {
                                viewModel.selectFolder(Folder.Inbox)
                            }
                        },
                        icon = {
                            BadgedBox(
                                badge = {
                                    if (ui.inboxUnread > 0) {
                                        Badge(
                                            containerColor = MaterialTheme.colorScheme.primary,
                                            contentColor = MaterialTheme.colorScheme.onPrimary,
                                        ) { Text(if (ui.inboxUnread > 99) "99+" else ui.inboxUnread.toString()) }
                                    }
                                },
                            ) {
                                Icon(if (inboxSelected) Icons.Filled.Inbox else Icons.Outlined.Inbox, contentDescription = null)
                            }
                        },
                        label = {
                            TabLabel(
                                stringResource(R.string.tab_inbox),
                                if (ui.inboxUnread > 0) stringResource(R.string.tab_inbox_unread, ui.inboxUnread) else null,
                            )
                        },
                    )
                    val starredSelected = shownTab == 1
                    ShortNavigationBarItem(
                        selected = starredSelected,
                        onClick = {
                            if (starredSelected && !ui.showFolderList && folder == Folder.Starred) {
                                scope.launch { starredList.animateScrollToItem(0) }
                            } else {
                                viewModel.selectFolder(Folder.Starred)
                            }
                        },
                        icon = { Icon(if (starredSelected) Icons.Filled.Star else Icons.Outlined.StarBorder, contentDescription = null) },
                        label = { Text(stringResource(R.string.tab_starred)) },
                    )
                    val foldersSelected = shownTab == 2
                    ShortNavigationBarItem(
                        selected = foldersSelected,
                        onClick = {
                            if (foldersSelected && ui.showFolderList) {
                                scope.launch { foldersList.animateScrollToItem(0) }
                            } else {
                                viewModel.openFolderList()
                            }
                        },
                        icon = {
                            BadgedBox(badge = { if (ui.outbox.failed.isNotEmpty()) Badge() }) {
                                Icon(if (foldersSelected) Icons.Filled.Folder else Icons.Outlined.Folder, contentDescription = null)
                            }
                        },
                        label = {
                            TabLabel(
                                stringResource(R.string.tab_folders),
                                if (ui.outbox.failed.isNotEmpty()) stringResource(R.string.tab_folders_unsent) else null,
                            )
                        },
                    )
                }
            }
        },
    ) { padding ->
        val contentBottom = padding.calculateBottomPadding() + 96.dp
        val onSelectedIdsChange: (Set<String>) -> Unit = { selectedIds = it }
        HorizontalPager(
            state = pager,
            modifier = Modifier.fillMaxSize().padding(top = padding.calculateTopPadding()),
            userScrollEnabled = !selectionMode,
            key = { it },
        ) { page ->
            when (page) {
                0 -> MessageTab(
                    pageFolder = Folder.Inbox,
                    listState = inboxList,
                    active = !ui.showFolderList && folder == Folder.Inbox,
                    cached = inboxCache,
                    ui = ui,
                    selectedIds = selectedIds,
                    onSelectedIdsChange = onSelectedIdsChange,
                    onRefresh = viewModel::refresh,
                    onNewPassword = onNewPassword,
                    onOpenMessage = onOpenMessage,
                    onOpenDraft = onOpenDraft,
                    onLoadOlder = viewModel::loadOlder,
                    contentBottom = contentBottom,
                )
                2 -> if (!ui.showFolderList && folder.isOther) {
                    MessageTab(
                        pageFolder = folder,
                        listState = openFolderList,
                        active = true,
                        cached = ui.messages,
                        ui = ui,
                        selectedIds = selectedIds,
                        onSelectedIdsChange = onSelectedIdsChange,
                        onRefresh = viewModel::refresh,
                        onNewPassword = onNewPassword,
                        onOpenMessage = onOpenMessage,
                        onOpenDraft = onOpenDraft,
                        onLoadOlder = viewModel::loadOlder,
                        contentBottom = contentBottom,
                    )
                } else {
                    FolderPage(
                        // Outbox is only worth a row while something is in it.
                        folders = ui.folders.filter { it != Folder.Outbox || ui.outbox.ids.isNotEmpty() },
                        info = ui.folderInfo,
                        onPin = viewModel::setPinned,
                        outbox = ui.outbox,
                        query = ui.query,
                        listState = foldersList,
                        syncing = ui.syncing,
                        error = ui.accountSettings.lastSyncError,
                        showError = !ui.searchActive,
                        onRefresh = viewModel::refresh,
                        onNewPassword = onNewPassword,
                        onSelectFolder = viewModel::selectFolder,
                        contentBottom = contentBottom,
                    )
                }
                else -> MessageTab(
                    pageFolder = Folder.Starred,
                    listState = starredList,
                    active = !ui.showFolderList && folder == Folder.Starred,
                    cached = starredCache,
                    ui = ui,
                    selectedIds = selectedIds,
                    onSelectedIdsChange = onSelectedIdsChange,
                    onRefresh = viewModel::refresh,
                    onNewPassword = onNewPassword,
                    onOpenMessage = onOpenMessage,
                    onOpenDraft = onOpenDraft,
                    onLoadOlder = viewModel::loadOlder,
                    contentBottom = contentBottom,
                )
            }
        }
    }

    if (confirmDelete && selectionMode) {
        DeleteForeverDialog(
            hasTrash = ui.folders.any { it == Folder.Trash },
            onDismiss = { confirmDelete = false },
            onConfirm = {
                viewModel.deleteMessages(selectedIds.toList(), confirmedForever = true)
                clearSelection()
            },
        )
    }

    if (showMoveDialog) {
        MoveTargetDialog(
            currentFolder = selectedFolders.singleOrNull(),
            folders = ui.folders,
            onDismiss = { showMoveDialog = false },
            onMove = { target ->
                viewModel.moveMessages(selectedIds.toList(), target)
                clearSelection()
            },
        )
    }
}

@Composable
private fun MessageTab(
    pageFolder: Folder,
    listState: LazyListState,
    active: Boolean,
    cached: List<MessageSummary>?,
    ui: KiriUiState,
    selectedIds: Set<String>,
    onSelectedIdsChange: (Set<String>) -> Unit,
    onRefresh: () -> Unit,
    onNewPassword: (() -> Unit)?,
    onOpenMessage: (String) -> Unit,
    onOpenDraft: (String) -> Unit,
    onLoadOlder: () -> Unit,
    contentBottom: Dp,
) {
    MessagePage(
        folder = pageFolder,
        // Until the list is read, the rows seen last time stand in for it.
        messages = if (active && ui.listReady) ui.messages else cached.orEmpty(),
        ready = !active || ui.listReady,
        listState = listState,
        loading = if (active) ui.syncing else cached == null || ui.syncing,
        syncing = ui.syncing,
        query = ui.query,
        outbox = ui.outbox,
        refusedDrafts = ui.refusedDrafts,
        error = ui.accountSettings.lastSyncError,
        showError = !ui.searchActive,
        selectedIds = selectedIds,
        onSelectedIdsChange = onSelectedIdsChange,
        onRefresh = onRefresh,
        onNewPassword = onNewPassword,
        onOpenMessage = onOpenMessage,
        onOpenDraft = onOpenDraft,
        // While searching, the button at the end would look like more results.
        onLoadOlder = if (active && ui.hasOlder && ui.query.isBlank()) onLoadOlder else null,
        contentBottom = contentBottom,
    )
}

/** The pull-to-refresh list frame shared by the message and folder pages. */
@Composable
private fun ListPage(
    listState: LazyListState,
    syncing: Boolean,
    error: String?,
    showError: Boolean,
    onRefresh: () -> Unit,
    onNewPassword: (() -> Unit)?,
    contentBottom: Dp,
    modifier: Modifier = Modifier,
    content: LazyListScope.() -> Unit,
) {
    val pull = rememberPullToRefreshState()
    PullToRefreshBox(
        isRefreshing = syncing,
        onRefresh = onRefresh,
        modifier = modifier.fillMaxSize(),
        state = pull,
        // The same moving shape as on an empty list, instead of the older round spinner.
        indicator = {
            PullToRefreshDefaults.LoadingIndicator(
                state = pull,
                isRefreshing = syncing,
                modifier = Modifier.align(Alignment.TopCenter),
            )
        },
    ) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = 0.dp, bottom = contentBottom),
            verticalArrangement = Arrangement.spacedBy(SEGMENT_GAP),
        ) {
            if (showError && !error.isNullOrBlank()) {
                item(key = "sync-error") {
                    SyncErrorCard(error, onNewPassword, Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 4.dp))
                }
            }
            content()
        }
    }
}

@Composable
private fun MessagePage(
    folder: Folder,
    messages: List<MessageSummary>,
    ready: Boolean,
    listState: LazyListState,
    loading: Boolean,
    syncing: Boolean,
    query: String,
    outbox: OutboxStatus,
    refusedDrafts: Set<String>,
    error: String?,
    showError: Boolean,
    selectedIds: Set<String>,
    onSelectedIdsChange: (Set<String>) -> Unit,
    onRefresh: () -> Unit,
    onNewPassword: (() -> Unit)?,
    onOpenMessage: (String) -> Unit,
    onOpenDraft: (String) -> Unit,
    onLoadOlder: (() -> Unit)?,
    contentBottom: Dp,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val selectionMode = selectedIds.isNotEmpty()
    // With thousands of messages this is too much work for every tap. A new day moves them on.
    val today = LocalDate.now()
    val daySections = remember(messages, today, context) { sections(messages, today, context) }
    ListPage(
        listState = listState,
        // An empty list has its own loading shape in the middle, so the one at the top stays away.
        syncing = syncing && messages.isNotEmpty(),
        error = error,
        showError = showError,
        onRefresh = onRefresh,
        onNewPassword = onNewPassword,
        contentBottom = contentBottom,
        modifier = modifier,
    ) {
        if (messages.isEmpty()) {
            item(key = "empty") {
                when {
                    // Reading the list takes a moment too short to show anything for.
                    !ready -> Unit
                    loading -> Box(Modifier.fillMaxWidth().padding(top = 72.dp), contentAlignment = Alignment.TopCenter) {
                        LoadingIndicator()
                    }
                    query.isNotBlank() -> EmptyState(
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
            for (section in daySections) {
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
                        folder = message.folder,
                        shape = segmentShape(index, section.messages.size),
                        selected = selected,
                        status = if (folder == Folder.Outbox) {
                            stringResource(
                                when (message.id) {
                                    in outbox.failed -> R.string.not_sent
                                    in outbox.sending -> R.string.sending
                                    else -> R.string.waiting
                                },
                            )
                        } else if (message.id in refusedDrafts) {
                            stringResource(R.string.draft_only_here)
                        } else {
                            null
                        },
                        failed = message.id in outbox.failed,
                        onLongClick = { onSelectedIdsChange(selectedIds + message.id) },
                        onAvatarClick = {
                            onSelectedIdsChange(if (selected) selectedIds - message.id else selectedIds + message.id)
                        },
                        onClick = {
                            if (selectionMode) {
                                onSelectedIdsChange(if (selected) selectedIds - message.id else selectedIds + message.id)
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
            if (onLoadOlder != null && !selectionMode) {
                item(key = "older") {
                    Box(Modifier.fillMaxWidth().padding(top = 8.dp), contentAlignment = Alignment.Center) {
                        TextButton(onClick = onLoadOlder, enabled = !syncing) {
                            Text(stringResource(if (syncing) R.string.sync_working else R.string.load_older))
                        }
                    }
                }
            }
        }
    }
}

/**
 * The Folders tab: pinned folders, then the mailboxes every account has, then the user's own
 * folders in tree order. While searching it is one flat list with full names.
 */
@Composable
private fun FolderPage(
    folders: List<Folder>,
    info: FolderInfo,
    onPin: (Folder, Boolean) -> Unit,
    outbox: OutboxStatus,
    query: String,
    listState: LazyListState,
    syncing: Boolean,
    error: String?,
    showError: Boolean,
    onRefresh: () -> Unit,
    onNewPassword: (() -> Unit)?,
    onSelectFolder: (Folder) -> Unit,
    contentBottom: Dp,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val row: @Composable (Folder, String, Int, Int, Int) -> Unit = { target, label, depth, index, count ->
        FolderRow(
            folder = target,
            label = label,
            shape = segmentShape(index, count),
            depth = depth,
            unread = info.unread[target.key] ?: 0,
            pinned = target.key in info.pinned,
            onPin = onPin,
            outbox = outbox,
            onClick = { onSelectFolder(target) },
        )
    }
    ListPage(
        listState = listState,
        syncing = syncing,
        error = error,
        showError = showError,
        onRefresh = onRefresh,
        onNewPassword = onNewPassword,
        contentBottom = contentBottom,
        modifier = modifier,
    ) {
        val words = query.trim().lowercase().split(WHITESPACE_SPLIT).filter { it.isNotEmpty() }
        if (words.isNotEmpty()) {
            val found = folders.filter { target ->
                val label = target.title(context).lowercase()
                words.all { label.contains(it) }
            }
            item(key = "folders-top") { Spacer(Modifier.height(8.dp)) }
            if (found.isEmpty()) {
                item(key = "folders-empty") {
                    EmptyState(
                        icon = Icons.Outlined.Search,
                        title = stringResource(R.string.no_folders_title),
                        body = stringResource(R.string.no_results_body),
                        modifier = Modifier.padding(top = 32.dp),
                    )
                }
            }
            itemsIndexed(found, key = { _, item -> "folder:${item.key}" }) { index, target ->
                row(target, target.title(), 0, index, found.size)
            }
            return@ListPage
        }
        val (own, mailboxes) = folders.partition { it.isCustom }
        val (pinned, others) = own.partition { it.key in info.pinned }
        if (pinned.isNotEmpty()) {
            item(key = "head:pinned") { SectionHeader(stringResource(R.string.section_pinned)) }
            itemsIndexed(pinned, key = { _, item -> "folder:${item.key}" }) { index, target ->
                row(target, target.title(), 0, index, pinned.size)
            }
        }
        item(key = "head:mailboxes") { SectionHeader(stringResource(R.string.section_mailboxes)) }
        itemsIndexed(mailboxes, key = { _, item -> "folder:${item.key}" }) { index, target ->
            row(target, target.title(), 0, index, mailboxes.size)
        }
        if (others.isNotEmpty()) {
            val nodes = FolderList.tree(others, info.delimiter)
            item(key = "head:own") { SectionHeader(stringResource(R.string.section_own_folders)) }
            itemsIndexed(nodes, key = { _, item -> "folder:${item.folder.key}" }) { index, node ->
                row(node.folder, node.label, node.depth, index, nodes.size)
            }
        }
    }
}

/** One folder with its unread count. The user's own folders also have a pin button. */
@Composable
private fun FolderRow(
    folder: Folder,
    label: String,
    shape: Shape,
    depth: Int,
    unread: Int,
    pinned: Boolean,
    onPin: (Folder, Boolean) -> Unit,
    outbox: OutboxStatus,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val failed = folder == Folder.Outbox && outbox.failed.isNotEmpty()
    ListRow(
        icon = folder.icon(),
        title = label,
        shape = shape,
        summary = when {
            failed -> pluralStringResource(R.plurals.outbox_not_sent, outbox.failed.size, outbox.failed.size)
            folder == Folder.Outbox && outbox.waiting > 0 -> stringResource(R.string.outbox_waiting, outbox.waiting)
            else -> null
        },
        summaryColor = if (failed) scheme.error else null,
        onClick = onClick,
        trailing = {
            if (unread > 0) {
                val spoken = stringResource(R.string.unread_count, unread)
                Text(
                    unread.toString(),
                    style = MaterialTheme.typography.labelLarge,
                    color = scheme.primary,
                    modifier = Modifier.padding(end = 4.dp).semantics { contentDescription = spoken },
                )
            }
            if (folder.isCustom) {
                IconButton(onClick = { onPin(folder, !pinned) }, modifier = Modifier.size(32.dp)) {
                    Icon(
                        if (pinned) Icons.Filled.PushPin else Icons.Outlined.PushPin,
                        stringResource(if (pinned) R.string.unpin else R.string.pin),
                        Modifier.size(18.dp),
                        tint = if (pinned) scheme.primary else scheme.outline,
                    )
                }
            }
        },
        // Deep trees stop moving in, so names stay readable on a narrow screen.
        modifier = Modifier.padding(start = 16.dp + 20.dp * minOf(depth, 3), end = 16.dp),
    )
}

/** A tab's name. [spoken] replaces it for screen readers when the tab has a badge. */
@Composable
private fun TabLabel(text: String, spoken: String?) {
    Text(text, if (spoken != null) Modifier.semantics { contentDescription = spoken } else Modifier)
}

@Composable
private fun SelectionTopBar(
    count: Int,
    onClose: () -> Unit,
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
    }
}

private class DaySection(val title: String, val messages: List<MessageSummary>)

private val WHITESPACE_SPLIT = Regex("\\s+")

/** Splits the already newest-first list into Today, Yesterday and Earlier. */
private fun sections(messages: List<MessageSummary>, today: LocalDate, context: android.content.Context): List<DaySection> {
    val zone = ZoneId.systemDefault()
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
private fun SyncErrorCard(message: String, onNewPassword: (() -> Unit)?, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    Surface(shape = RoundedCornerShape(24.dp), color = scheme.errorContainer, contentColor = scheme.onErrorContainer, modifier = modifier.fillMaxWidth()) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.ErrorOutline, null, Modifier.size(22.dp))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.sync_failed_title), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
                Text(message, style = MaterialTheme.typography.bodyMedium)
                if (onNewPassword != null) {
                    TextButton(
                        onClick = onNewPassword,
                        colors = ButtonDefaults.textButtonColors(contentColor = scheme.onErrorContainer),
                    ) { Text(stringResource(R.string.password_change)) }
                }
            }
        }
    }
}
