package app.kiri.email.ui

import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.SystemClock
import android.text.format.Formatter
import android.util.Log
import androidx.annotation.PluralsRes
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.kiri.email.KiriApplication
import app.kiri.email.R
import app.kiri.email.background.MailNotifier
import app.kiri.email.background.OutboxScheduler
import app.kiri.email.background.SyncScheduler
import app.kiri.email.data.Account
import app.kiri.email.data.AccountForm
import app.kiri.email.data.AccountSettings
import app.kiri.email.data.AppSettings
import app.kiri.email.data.ComposeSeed
import app.kiri.email.data.Downloads
import app.kiri.email.data.DraftFile
import app.kiri.email.data.FilePick
import app.kiri.email.data.Folder
import app.kiri.email.data.FolderInfo
import app.kiri.email.data.FolderList
import app.kiri.email.data.ForwardSource
import app.kiri.email.data.FullMessage
import app.kiri.email.data.MailRepository
import app.kiri.email.data.MessageSummary
import app.kiri.email.data.MovedMail
import app.kiri.email.data.OutboxStatus
import app.kiri.email.data.PickedFiles
import app.kiri.email.data.UnsentMail
import app.kiri.email.mail.Attachments
import app.kiri.email.mail.MailErrorKind
import app.kiri.email.mail.MailException
import app.kiri.email.mail.MailFlag
import app.kiri.email.mail.Reply
import app.kiri.email.mail.mailErrorRes
import java.util.UUID
import javax.crypto.Cipher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** What the account list and the tab badges tell about one account. */
data class AccountNews(val unread: Int = 0, val outbox: OutboxStatus = OutboxStatus()) {
    /** Something here waits for the user: new mail, or a message that could not be sent. */
    val needsLook: Boolean get() = unread > 0 || outbox.failed.isNotEmpty()
}

/** The open window for a new password: whether it is being checked, and why the last one failed. */
data class PasswordChange(val checking: Boolean = false, val error: String? = null)

/**
 * Everything the main screens show. Screens with local input keep it in their own state. The lists,
 * folders and search all belong to [account], the one that is open; [news] covers every account.
 */
data class KiriUiState(
    val booting: Boolean = true,
    val bootError: String? = null,
    val accounts: List<Account> = emptyList(),
    val account: Account? = null,
    val news: Map<String, AccountNews> = emptyMap(),
    val settings: AppSettings = AppSettings(),
    val folder: Folder = Folder.Inbox,
    val folders: List<Folder> = FolderList.ordered(emptyList()),
    val folderInfo: FolderInfo = FolderInfo(),
    val showFolderList: Boolean = false,
    val messages: List<MessageSummary> = emptyList(),
    /** False until [messages] has been read for [folder], so an unread list does not look empty. */
    val listReady: Boolean = false,
    /** True when the server has older mail in [folder] than this phone. */
    val hasOlder: Boolean = false,
    /** Drafts that the mail server did not take, so they are only on this phone. */
    val refusedDrafts: Set<String> = emptySet(),
    val syncing: Boolean = false,
    val searchActive: Boolean = false,
    val query: String = "",
    val addingAccount: Boolean = false,
    val addAccountError: String? = null,
    val appLock: Boolean = false,
    val signOutError: String? = null,
    /** Not null while the user is entering a new password for [account]. */
    val passwordChange: PasswordChange? = null,
) {
    val inboxUnread: Int get() = news[account?.id]?.unread ?: 0
    val outbox: OutboxStatus get() = news[account?.id]?.outbox ?: OutboxStatus()

    /** The choices and the last sync of the open account. */
    val accountSettings: AccountSettings get() = settings.of(account?.id)

    /**
     * True when an account that is not open has something for the user. A refused sign-in counts,
     * because that account gets no more mail and nothing else on screen would say so.
     */
    val newsElsewhere: Boolean get() = accounts.any { other ->
        other.id != account?.id && (news[other.id]?.needsLook == true || settings.of(other.id).signInRefused)
    }
}

/**
 * Editable fields of one compose screen. They live in the view model so a rotation keeps the
 * message being written, but stay in memory only and are never written to saved state.
 */
class ComposeUiState(private val seed: ComposeSeed, accountId: String) {
    /** The account this message is saved in and sent from. */
    val accountId = mutableStateOf(accountId)

    /** An answer stays with the account that got the mail. Only other mail can change its sender. */
    val canChangeFrom: Boolean = seed.inReplyTo.isBlank() && seed.references.isBlank()

    /** One save, send or change of sender at a time, so none works with half of another. */
    val storing = Mutex()
    val to = mutableStateOf(seed.to)
    val cc = mutableStateOf(seed.cc)
    val bcc = mutableStateOf(seed.bcc)
    val subject = mutableStateOf(seed.subject)
    val body = mutableStateOf(seed.body)

    /** The text of a long forwarded message, which is sent after [body]. */
    val quote = mutableStateOf(seed.quote)
    val files = mutableStateOf(seed.files)

    /** True while picked or forwarded files are being read. */
    val addingFiles = mutableStateOf(false)

    /** How many jobs add files now. Picked files can follow forwarded ones. */
    var addingJobs = 0

    /** The forwarded message whose files are still missing here. Kept with the draft until they are added. */
    val filesOf = mutableStateOf(seed.filesOf)

    /** The download of those files. Leaving the screen stops it; the note above lets it start again. */
    var forwardJob: Job? = null
    val showCcBcc = mutableStateOf(seed.cc.isNotBlank() || seed.bcc.isNotBlank())
    val sending = mutableStateOf(false)
    val error = mutableStateOf<String?>(null)
    val leaving = mutableStateOf(false)
    val sent = mutableStateOf(false)
    val closed = mutableStateOf(false)
    val hasDraft = mutableStateOf(seed.draftId != null)

    /** The id of the draft on this phone. A draft that moves to another account gets a new one. */
    @Volatile
    var draftKey: String = seed.draftId ?: UUID.randomUUID().toString()
        private set

    /** What the saved draft holds, or for a new message what it started with. */
    val saved = mutableStateOf(current())

    /** The fields as they are now, ready to save. */
    fun current(): ComposeSeed = ComposeSeed(
        to = to.value,
        cc = cc.value,
        bcc = bcc.value,
        subject = subject.value.replace('\n', ' '),
        body = body.value,
        quote = quote.value,
        inReplyTo = seed.inReplyTo,
        references = seed.references,
        draftId = draftKey,
        files = files.value,
        filesOf = filesOf.value,
    )

    /** Makes this a message of another account, which has no draft of it yet. */
    fun moveTo(newAccountId: String, newDraftKey: String = UUID.randomUUID().toString()) {
        accountId.value = newAccountId
        draftKey = newDraftKey
    }

    fun hasContent(): Boolean = files.value.isNotEmpty() || listOf(to, cc, bcc, subject, body, quote).any { it.value.isNotBlank() }
}

/** One archive, delete or move that is on its way to the server. */
class MailMove(val accountId: String, val ids: List<String>, val result: Deferred<Result<List<MovedMail>>>) {
    /** Set when the user taps Undo, which can be before the server is done. */
    var undone = false
}

/**
 * A short message at the bottom of the screen. With [undo] it offers to move that mail back.
 * [sendsLater] marks a message that waits, which is when a notification can become useful.
 */
data class Notice(val text: String, val undo: MailMove? = null, val sendsLater: Boolean = false)

/** Where saving one attachment stands. [uri] is set once the file is in Downloads. */
data class AttachmentSave(val uri: Uri? = null)

/**
 * The single view model for Kiri, as in Notes and Contacts. It loads the accounts, lists,
 * sync and send results, and connects the UI to [app.kiri.email.data.MailRepository].
 */
class KiriViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application
    private val container = (application as KiriApplication).container
    private val _ui = MutableStateFlow(KiriUiState())
    val ui: StateFlow<KiriUiState> = _ui.asStateFlow()
    private val _notice = MutableStateFlow<Notice?>(null)

    /** How sending or moving mail went, for a short message at the bottom of any screen. */
    val notice: StateFlow<Notice?> = _notice.asStateFlow()

    /** Attachments being saved or saved since the app opened, by [attachmentKey]. */
    val attachmentSaves = mutableStateMapOf<String, AttachmentSave>()
    private var searchJob: Job? = null
    private var syncingNow = false
    private var activeSyncFolder: Folder? = null
    private var pendingSync: Pair<String, Folder>? = null
    private var signingOut = false
    private var othersJob: Job? = null
    private var syncJob: Job? = null
    private var syncGeneration = 0
    private var followJob: Job? = null
    private var folderInfoJob: Job? = null
    private var draftUploadJob: Job? = null
    private var pendingDraftUpload: Pair<String, String>? = null
    private var draftUploadNow = false
    private var draftUploading = false
    private var dataScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var lockedOut = false
    private var lastSyncSchedule: Pair<Boolean, Boolean>? = null

    /** Screens above the tabs. Kept here so rotation does not throw the back stack away. */
    val screens = mutableStateListOf<Screen>(Screen.Home)
    @Volatile
    private var composeState: ComposeUiState? = null
    private var composeSeed: ComposeSeed? = null

    /** Mail that is leaving its folder. It is off the lists at once, before the server is done. */
    private var hidden = emptySet<String>()
    private val connectivity = application.getSystemService(ConnectivityManager::class.java)

    /** Sends the Outbox when the phone comes back online while Kiri is open. */
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            viewModelScope.launch { flushOutbox(tell = true) }
        }
    }

    private var lastSyncAt = 0L

    /** Counts the times the list was read, so that an older answer never replaces a newer one. */
    private var listReads = 0
    private var listShown = 0

    /** True while Android's file picker is in front, so the user is still working on the message. */
    private var picking = false

    /** Kiri leaves the screen: the open draft is saved, and a message on its way gets a job that keeps it going. */
    private fun leaveScreen() {
        if (picking) storeOpenDraft() else saveOpenDraft()
        // Android soon freezes an app that is not on screen. While a job runs, it does not.
        if (container.repository.isSending || _ui.value.news.values.any { it.outbox.unfinished }) OutboxScheduler.schedule(app, appIsSending = false)
    }

    /**
     * Saves the open draft right away, without the usual pause after typing. It runs when Kiri
     * leaves the screen. App lock closes the database then, so this has to wait for the write;
     * it is one small local row.
     */
    fun saveOpenDraft() {
        storeOpenDraft()
        // The usual pause before an upload is for someone who is still typing.
        pendingDraftUpload?.let { scheduleDraftUpload(it.first, it.second, now = true) }
    }

    private fun storeOpenDraft() {
        val compose = composeState ?: return
        val now = compose.current()
        if (compose.sent.value || compose.closed.value || !compose.hasContent() || now == compose.saved.value) return
        runCatching { runBlocking { container.repository.saveDraft(compose.accountId.value, compose.draftKey, now) } }.onSuccess {
            compose.saved.value = now
            compose.hasDraft.value = true
            pendingDraftUpload = compose.accountId.value to compose.draftKey
        }
    }

    /** Kiri is on screen again: shows what the background job found, and syncs if it was a while. */
    fun onReturn() {
        picking = false
        MailNotifier.clear(app)
        if (_ui.value.account == null) return
        dataScope.launch {
            attempt { container.repository.markSeen() }
            loadMessages()
        }
        if (SystemClock.elapsedRealtime() - lastSyncAt > RESYNC_AFTER_MS) {
            refresh()
            syncOthers()
        }
    }

    fun composeUiState(seed: ComposeSeed): ComposeUiState {
        val current = composeState
        if (current != null && composeSeed === seed) return current
        return ComposeUiState(seed, seed.accountId ?: _ui.value.account?.id.orEmpty()).also {
            // A message that failed opens with the reason, so the user knows what to change.
            it.error.value = seed.sendError?.let { kind -> app.getString(mailErrorRes(MailException(kind))) }
            composeState = it
            composeSeed = seed
            container.repository.openDraft = { composeState?.draftKey }
            addForwardedFiles(it)
        }
    }

    fun clearComposeUiState() {
        composeState = null
        composeSeed = null
    }

    override fun onCleared() {
        container.onLeaveScreen = null
        if (composeState != null) container.repository.openDraft = { null }
        runCatching { connectivity.unregisterNetworkCallback(networkCallback) }
        dataScope.cancel()
        super.onCleared()
    }

    init {
        container.onLeaveScreen = ::leaveScreen
        // Without this the background job still sends the Outbox, only later.
        runCatching { connectivity.registerDefaultNetworkCallback(networkCallback) }
        // Settings arrive as they change. WorkManager is updated only when a sync choice changes.
        viewModelScope.launch {
            container.settings.settings.collect { settings ->
                _ui.update { it.copy(settings = settings) }
                val scheduleKey = settings.backgroundSync to settings.wifiOnly
                if (_ui.value.account != null && scheduleKey != lastSyncSchedule) {
                    lastSyncSchedule = scheduleKey
                    SyncScheduler.schedule(app, settings)
                }
            }
        }
        viewModelScope.launch {
            combine(container.secrets.lockEnabled, container.secrets.unlocked) { enabled, unlocked -> enabled to unlocked }
                .collect { (enabled, unlocked) ->
                    _ui.update { it.copy(appLock = enabled) }
                    if (enabled && !unlocked) {
                        clearForLock()
                    } else if (enabled && unlocked && lockedOut) {
                        lockedOut = false
                        dataScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
                        dataScope.launch { boot() }
                    }
                }
        }
        dataScope.launch { boot() }
    }

    /** Cancels UI work, clears loaded mail and closes the database while app lock is on. */
    private suspend fun clearForLock() {
        if (lockedOut) return
        lockedOut = true
        dataScope.cancel()
        searchJob = null
        syncJob = null
        othersJob = null
        draftUploadJob = null
        syncingNow = false
        activeSyncFolder = null
        pendingSync = null
        pendingDraftUpload = null
        draftUploadNow = false
        signingOut = false
        syncGeneration++
        screens.clear()
        screens.add(Screen.Home)
        clearComposeUiState()
        hidden = emptySet()
        _notice.value = null
        attachmentSaves.clear()
        _ui.value = KiriUiState(booting = true, appLock = true, settings = _ui.value.settings)
        try {
            io {
                container.repository.closeConnections()
                container.closeDatabase()
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // The next unlock opens the store again.
        }
    }

    private suspend fun <T> io(block: suspend () -> T): T = withContext(Dispatchers.IO) { block() }

    /** Like runCatching, but lets coroutine cancellation through. */
    private suspend fun <T> attempt(block: suspend () -> T): Result<T> = try {
        Result.success(block())
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        Result.failure(error)
    }

    private suspend fun boot() {
        try {
            val accounts = container.repository.accounts()
            val lastOpen = container.settings.settings.first().currentAccount
            val account = accounts.firstOrNull { it.id == lastOpen } ?: accounts.firstOrNull()
            // A message accepted while Kiri was locking is still in the Outbox. Move it to Sent.
            for (each in accounts) attempt { container.repository.completeSends(each.id) }
            attempt { container.repository.removeStrayFiles() }
            val folders = if (account != null) {
                attempt { container.repository.folders(account.id) }
                    .getOrDefault(FolderList.ordered(emptyList()))
            } else {
                FolderList.ordered(emptyList())
            }
            _ui.update { it.copy(booting = false, bootError = null, accounts = accounts, account = account, folders = folders) }
            if (account != null) {
                SyncScheduler.schedule(app, _ui.value.settings)
                followChanges()
                refresh()
                syncOthers()
                flushOutbox(tell = false)
                loadMessages()
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            // The stack trace holds no mail or secrets, only where opening the store failed.
            Log.e("Kiri", "Could not open storage", error)
            _ui.update { it.copy(booting = false, bootError = app.getString(R.string.storage_error)) }
        }
    }

    /** Lists the current folder, filtered by the current search text. */
    private suspend fun loadMessages() {
        val state = _ui.value
        val account = state.account ?: return
        val folder = state.folder
        val query = state.query
        val turn = ++listReads
        val list = try {
            container.repository.messages(account.id, folder, query)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.e("Kiri", "Could not list messages", error)
            emptyList()
        }
        val hasOlder = attempt { container.repository.hasOlder(account.id, folder) }.getOrDefault(false)
        val refused = if (folder == Folder.Drafts) attempt { container.repository.refusedDrafts(account.id) }.getOrDefault(emptySet()) else emptySet()
        // Another read that started later was quicker.
        if (turn < listShown) return
        listShown = turn
        _ui.update { current ->
            if (current.account?.id == account.id && current.folder == folder && current.query == query) {
                current.copy(refusedDrafts = refused, messages = list.filter { it.id !in hidden }, listReady = true, hasOlder = hasOlder)
            } else {
                current
            }
        }
        loadNews()
    }

    /** Updates the unread count and the state of the Outbox of every account. */
    private suspend fun loadNews() {
        val news = _ui.value.accounts.associate { account ->
            account.id to (attempt {
                AccountNews(container.repository.inboxUnread(account.id), container.repository.outboxStatus(account.id))
            }.getOrNull() ?: return)
        }
        // An account can have been added or removed meanwhile.
        _ui.update { state -> state.copy(news = news.filterKeys { id -> state.accounts.any { it.id == id } }) }
    }

    /**
     * Opens another account: its Inbox, or the [folder] a notification is about. The screens show
     * one account at a time, so everything on them is replaced.
     */
    fun switchAccount(accountId: String, folder: Folder = Folder.Inbox) {
        val account = _ui.value.accounts.firstOrNull { it.id == accountId } ?: return
        if (account.id != _ui.value.account?.id) enter(account, folder)
    }

    private fun enter(account: Account, folder: Folder) {
        searchJob?.cancel()
        folderInfoJob?.cancel()
        stopSync()
        _ui.update {
            it.copy(
                account = account,
                folders = FolderList.ordered(emptyList()),
                folderInfo = FolderInfo(),
                folder = folder,
                showFolderList = false,
                messages = emptyList(),
                listReady = false,
                hasOlder = false,
                query = "",
                searchActive = false,
                passwordChange = null,
            )
        }
        viewModelScope.launch { container.settings.setCurrentAccount(account.id) }
        dataScope.launch {
            val folders = attempt { container.repository.folders(account.id) }.getOrNull()
            if (folders != null) _ui.update { if (it.account?.id == account.id) it.copy(folders = folders) else it }
        }
        refresh()
        dataScope.launch { loadMessages() }
    }

    /** Lets go of the running sync, so the next one does not wait for the account that is left. */
    private fun stopSync() {
        syncGeneration++
        syncJob?.cancel()
        syncJob = null
        syncingNow = false
        activeSyncFolder = null
        pendingSync = null
        _ui.update { it.copy(syncing = false) }
    }

    /** Syncs the Inbox of the accounts that are not open, so their unread counts are right. */
    private fun syncOthers() {
        if (othersJob?.isActive == true) return
        val state = _ui.value
        othersJob = dataScope.launch {
            for (account in state.accounts) {
                if (account.id == state.account?.id) continue
                launch {
                    val synced = attempt { container.repository.syncFolder(account.id, Folder.Inbox) }
                    recordSync(account.id, synced)
                    loadMessages()
                    if (synced.isSuccess) attempt { container.repository.syncDrafts(account.id) }
                }
            }
        }
    }

    /** Saves how a sync went, unless the account was removed while it ran. */
    private suspend fun recordSync(accountId: String, result: Result<*>) {
        if (_ui.value.accounts.none { it.id == accountId }) return
        container.settings.setSyncResult(accountId, result.exceptionOrNull())
    }

    /**
     * Syncs the current folder. If another sync is running, the folder waits in a one-slot
     * queue and syncs as soon as the current sync ends, so a fast tap on Archive, Drafts,
     * Spam, Trash or a user-made folder never drops its sync.
     */
    fun refresh() {
        val state = _ui.value
        val account = state.account ?: return
        val target = if (state.showFolderList) Folder.Inbox else state.folder
        if (target == Folder.Outbox) {
            dataScope.launch { loadMessages() }
            flushOutbox(tell = true)
            return
        }
        if (state.showFolderList) refreshFolderInfo()
        requestSync(account.id, target)
    }

    private fun requestSync(accountId: String, folder: Folder) {
        if (syncingNow) {
            if (activeSyncFolder != folder) pendingSync = accountId to folder
            return
        }
        lastSyncAt = SystemClock.elapsedRealtime()
        val generation = ++syncGeneration
        syncingNow = true
        activeSyncFolder = folder
        _ui.update { it.copy(syncing = true) }
        syncJob = dataScope.launch {
            try {
                val synced = attempt { container.repository.syncFolder(accountId, folder) }
                // Drafts are not synced while one is being uploaded. Then that follows the upload.
                val held = synced.getOrNull() == false
                if (!held) recordSync(accountId, synced)
                if (synced.isSuccess) syncDrafts(accountId, thenList = held)
                if (_ui.value.account?.id == accountId) {
                    val folders = attempt { container.repository.folders(accountId) }.getOrNull()
                    if (folders != null) _ui.update { if (it.account?.id == accountId) it.copy(folders = folders) else it }
                    loadMessages()
                }
            } finally {
                if (generation == syncGeneration) {
                    syncingNow = false
                    activeSyncFolder = null
                    syncJob = null
                    val next = pendingSync
                    pendingSync = null
                    val state = _ui.value
                    if (next != null && state.account?.id == accountId && (
                            if (state.showFolderList) next.second == Folder.Inbox else state.folder == next.second
                        )
                    ) {
                        // Keep the sync indicator on while the queued folder syncs.
                        requestSync(next.first, next.second)
                    } else {
                        _ui.update { it.copy(syncing = false) }
                    }
                }
            }
        }
    }

    /**
     * Uploads the drafts that still have to go to the server, behind everything else. With [thenList] the
     * Drafts folder had to wait for that and is synced after it.
     */
    private fun syncDrafts(accountId: String, thenList: Boolean) {
        dataScope.launch {
            attempt { container.repository.syncDrafts(accountId) }
            val state = _ui.value
            if (state.folder != Folder.Drafts) return@launch
            loadMessages()
            if (thenList && state.account?.id == accountId && !state.showFolderList) requestSync(accountId, Folder.Drafts)
        }
    }

    /** Brings the next older mail of the open folder to the phone. */
    fun loadOlder() {
        val state = _ui.value
        val account = state.account ?: return
        // A sync that is running would take the tap and not the older mail.
        if (state.syncing || !state.hasOlder || state.showFolderList) return
        dataScope.launch {
            attempt { container.repository.keepOlder(account.id, state.folder) }
            if (_ui.value.account?.id == account.id && _ui.value.folder == state.folder) refresh()
        }
    }

    /** What signing out of the open account would lose. */
    suspend fun unsentMail(): UnsentMail {
        val account = _ui.value.account ?: return UnsentMail(0, 0)
        return attempt { container.repository.unsentMail(account.id) }.getOrDefault(UnsentMail(0, 0))
    }

    fun selectFolder(folder: Folder) {
        if (_ui.value.folder == folder && !_ui.value.showFolderList && !_ui.value.searchActive) return
        switchTo(folder)
        if (folder != Folder.Outbox) refresh()
        dataScope.launch { loadMessages() }
    }

    private fun switchTo(folder: Folder) {
        searchJob?.cancel()
        _ui.update {
            it.copy(folder = folder, showFolderList = false, searchActive = false, query = "", messages = emptyList(), listReady = false, hasOlder = false)
        }
    }

    /** Shows the last tab: the mailboxes and the user's folders, with fresh unread counts. */
    fun openFolderList() {
        searchJob?.cancel()
        _ui.update { it.copy(showFolderList = true, searchActive = false, query = "") }
        refreshFolderInfo()
    }

    /** Shows the saved counts and pins at once, then asks the server for new counts. */
    private fun refreshFolderInfo() {
        val account = _ui.value.account ?: return
        folderInfoJob?.cancel()
        folderInfoJob = dataScope.launch {
            loadFolderInfo(account.id)
            // Mail read a moment ago must reach the server first, or it is still counted.
            container.repository.pushFlags(account.id)
            attempt { container.repository.refreshUnreadCounts(account.id) }.onSuccess { loadFolderInfo(account.id) }
        }
    }

    private suspend fun loadFolderInfo(accountId: String) {
        val info = attempt { container.repository.folderInfo(accountId) }.getOrNull() ?: return
        _ui.update { if (it.account?.id == accountId) it.copy(folderInfo = info) else it }
    }

    /** Pins one of the user's folders to the top of the list, or unpins it. */
    fun setPinned(folder: Folder, pinned: Boolean) {
        val account = _ui.value.account ?: return
        dataScope.launch {
            attempt { container.repository.setPinned(account.id, folder, pinned) }
            loadFolderInfo(account.id)
        }
    }

    /** Goes where a notification points: the Inbox or Outbox of its account. */
    fun openFromNotification(tap: NotificationTap) {
        val accountId = tap.accountId
        if (accountId != null && accountId != _ui.value.account?.id) switchAccount(accountId, tap.folder)
        else showFolder(tap.folder)
    }

    /** Goes to [folder] with no search and reloads it. */
    private fun showFolder(folder: Folder) {
        closePasswordChange()
        switchTo(folder)
        dataScope.launch { loadMessages() }
    }

    fun setSearchActive(active: Boolean) {
        if (!active) {
            searchJob?.cancel()
            _ui.update { it.copy(searchActive = false, query = "") }
            if (!_ui.value.showFolderList) dataScope.launch { loadMessages() }
        } else {
            _ui.update { it.copy(searchActive = true) }
        }
    }

    fun setQuery(text: String) {
        val clean = text.replace('\n', ' ').take(120)
        _ui.update { it.copy(query = clean) }
        searchJob?.cancel()
        if (_ui.value.showFolderList) return
        searchJob = dataScope.launch {
            delay(140)
            loadMessages()
        }
    }

    /** Checks the servers, saves the account, then opens it and runs its first inbox sync. */
    fun addAccount(form: AccountForm) {
        if (_ui.value.addingAccount) return
        _ui.update { it.copy(addingAccount = true, addAccountError = null) }
        dataScope.launch {
            try {
                val account = container.repository.addAccount(form)
                _ui.update { it.copy(addingAccount = false, addAccountError = null, accounts = it.accounts + account) }
                // A notification can have led the user away from the form to write something.
                saveOpenDraft()
                closeScreens()
                SyncScheduler.schedule(app, _ui.value.settings)
                followChanges()
                enter(account, Folder.Inbox)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _ui.update { it.copy(addingAccount = false, addAccountError = app.getString(mailErrorRes(error))) }
            }
        }
    }

    /** Back to the tabs, whatever is open. */
    private fun closeScreens() {
        screens.clear()
        screens.add(Screen.Home)
        clearComposeUiState()
    }

    fun clearAddAccountError() {
        _ui.update { it.copy(addAccountError = null) }
    }

    fun clearSignOutError() {
        _ui.update { it.copy(signOutError = null) }
    }

    /**
     * Removes the open account, its saved mail and its password, and opens another one if there is
     * one. Mail on the server is untouched.
     */
    fun signOut() {
        val account = _ui.value.account ?: return
        if (signingOut) return
        signingOut = true
        _ui.update { it.copy(signOutError = null) }
        searchJob?.cancel()
        stopSync()
        dataScope.launch {
            // Delete storage and the password before leaving the account, so a process death
            // cannot leave a half-signed-out account behind.
            val removed = attempt { container.repository.removeAccount(account.id) }
            signingOut = false
            val error = removed.exceptionOrNull()
            if (error != null) {
                Log.e("Kiri", "Could not remove account", error)
                _ui.update { it.copy(signOutError = app.getString(mailErrorRes(error))) }
                return@launch
            }
            _ui.update { state ->
                state.copy(accounts = state.accounts.filter { it.id != account.id }, news = state.news - account.id)
            }
            attempt { container.settings.clearAccount(account.id) }
            val next = _ui.value.accounts.firstOrNull()
            if (next == null) {
                SyncScheduler.cancel(app)
                OutboxScheduler.cancel(app)
            }
            // A notification can have opened another account while this one was being removed.
            if (_ui.value.account?.id != account.id) return@launch
            closeScreens()
            if (next != null) enter(next, Folder.Inbox)
            else _ui.value = KiriUiState(booting = false, appLock = _ui.value.appLock, settings = _ui.value.settings)
        }
    }

    /** Opens the window for a new password of the open account. */
    fun openPasswordChange() {
        _ui.update { it.copy(passwordChange = PasswordChange()) }
    }

    fun closePasswordChange() {
        _ui.update { it.copy(passwordChange = null) }
    }

    /** Checks [password] with both servers, saves it, and catches up on what the old one had stopped. */
    fun changePassword(password: String) {
        val state = _ui.value
        val account = state.account ?: return
        if (state.passwordChange == null || state.passwordChange.checking) return
        val mine = PasswordChange(checking = true)
        _ui.update { it.copy(passwordChange = mine) }
        dataScope.launch {
            val error = attempt { container.repository.updatePassword(account.id, password) }.exceptionOrNull()
            // A notification can have led the user away from the window meanwhile.
            val stillOpen = _ui.value.passwordChange === mine
            if (error != null) {
                val text = app.getString(mailErrorRes(error))
                if (stillOpen) _ui.update { it.copy(passwordChange = PasswordChange(error = text)) } else showNotice(text)
                return@launch
            }
            if (stillOpen) closePasswordChange()
            showNotice(app.getString(R.string.password_updated))
            if (_ui.value.account?.id == account.id) {
                // A sync that is still running signed in with the old password.
                stopSync()
                refresh()
            } else {
                syncOthers()
            }
            flushOutbox(tell = false)
        }
    }

    /** Changes the user's own name for the open account. */
    fun setAccountLabel(label: String) {
        val account = _ui.value.account ?: return
        dataScope.launch {
            val saved = attempt { container.repository.setLabel(account.id, label) }.getOrNull() ?: return@launch
            fun Account.renamed() = if (id == account.id) copy(label = saved) else this
            _ui.update { state -> state.copy(accounts = state.accounts.map { it.renamed() }, account = state.account?.renamed()) }
        }
    }

    /** Loads a message (fetching its body if needed) and marks it read. */
    suspend fun openMessage(id: String): FullMessage? {
        val message = container.repository.openMessage(id)
        if (message != null) {
            _ui.update { state ->
                state.copy(messages = state.messages.map { if (it.id == id) it.copy(read = true) else it })
            }
            dataScope.launch {
                loadNews()
                container.repository.pushFlags(message.summary.accountId)
            }
        }
        return message
    }

    /** Saves or updates a local draft, then uploads it in the background: soon, or at once with [uploadNow]. */
    suspend fun saveDraft(compose: ComposeUiState, uploadNow: Boolean = false): Result<Unit> = compose.storing.withLock {
        val seed = compose.current()
        val draftId = compose.draftKey
        val accountId = compose.accountId.value
        attempt {
            container.repository.saveDraft(accountId, draftId, seed)
            compose.saved.value = seed
            compose.hasDraft.value = true
            loadMessages()
            scheduleDraftUpload(accountId, draftId, uploadNow)
        }
    }

    /**
     * Sends the message from another account. A draft belongs to one mailbox, so it is saved in the
     * new account first and only then removed from the old one, here and on the server.
     */
    fun changeFrom(compose: ComposeUiState, accountId: String) {
        dataScope.launch {
            compose.storing.withLock {
                val oldAccount = compose.accountId.value
                val oldKey = compose.draftKey
                // A tap on Send or Back meanwhile does not stop this. They wait for the lock, so the
                // message still goes from the account that was picked.
                if (compose.sent.value || compose.closed.value || !compose.canChangeFrom || accountId == oldAccount) return@withLock
                compose.error.value = null
                compose.moveTo(accountId)
                val seed = compose.current()
                if (compose.hasContent()) {
                    val error = attempt { container.repository.saveDraft(accountId, compose.draftKey, seed) }.exceptionOrNull()
                    if (error != null) {
                        compose.moveTo(oldAccount, oldKey)
                        compose.error.value = app.getString(mailErrorRes(error))
                        return@withLock
                    }
                    scheduleDraftUpload(accountId, compose.draftKey, now = false)
                }
                compose.saved.value = seed
                compose.hasDraft.value = compose.hasContent()
                // Said now, and not only when the message is sent.
                if (!filesFit(compose)) compose.error.value = overLimitText(accountId)
                deleteDraft(oldAccount, oldKey)
            }
        }
    }

    /**
     * Uploads the latest draft state in the background; failures keep the draft for retry. Every
     * upload replaces the whole draft on the server, so while the user types it waits for a longer
     * pause. The text itself is safe on the phone before that. With [now] it does not wait.
     */
    private fun scheduleDraftUpload(accountId: String, draftId: String, now: Boolean) {
        pendingDraftUpload = accountId to draftId
        if (now) draftUploadNow = true
        // A draft with files is too big to upload over and over. It goes when the user leaves it.
        val open = composeState
        if (!now && open != null && open.draftKey == draftId && open.files.value.isNotEmpty()) {
            if (!draftUploading) draftUploadJob?.cancel()
            return
        }
        // A running upload picks this up when it is done. A waiting one is only cut short.
        if (draftUploadJob?.isActive == true && (draftUploading || !now)) return
        draftUploadJob?.cancel()
        draftUploadJob = dataScope.launch {
            while (pendingDraftUpload != null) {
                if (!draftUploadNow) delay(DRAFT_UPLOAD_PAUSE_MS)
                draftUploadNow = false
                val next = pendingDraftUpload ?: break
                pendingDraftUpload = null
                draftUploading = true
                try {
                    container.repository.uploadDraft(next.first, next.second)
                    loadMessages()
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    // The local draft is safe; [syncDrafts] retries the upload.
                    if (_ui.value.folder == Folder.Drafts) loadMessages()
                } finally {
                    draftUploading = false
                }
            }
        }
    }

    /** Loads a local draft for editing. Returns null if the draft can no longer be read. */
    suspend fun openDraft(id: String): ComposeSeed? = try {
        val seed = container.repository.draftSeed(id)
        // It was sent or deleted meanwhile, so the list on screen is out of date.
        if (seed == null) loadMessages()
        seed
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        Log.e("Kiri", "Could not open draft", error)
        null
    }

    /**
     * Saves the draft and then runs [open] to show the file picker. The draft must be saved even when
     * it is empty: Kiri may lock or be closed meanwhile, and the files need a message to go to.
     */
    fun pickFiles(compose: ComposeUiState, open: (accountId: String, draftId: String) -> Unit) {
        if (compose.addingFiles.value || compose.sending.value || compose.leaving.value || compose.sent.value || compose.closed.value) return
        compose.error.value = null
        dataScope.launch {
            compose.storing.withLock {
                val seed = compose.current()
                attempt { container.repository.saveDraft(compose.accountId.value, compose.draftKey, seed) }.onSuccess {
                    compose.saved.value = seed
                    compose.hasDraft.value = true
                    picking = true
                    open(compose.accountId.value, compose.draftKey)
                }.onFailure { error -> compose.error.value = app.getString(mailErrorRes(error)) }
            }
        }
    }

    /**
     * Adds the files of [pick] to its draft when that is still open. Otherwise Kiri locked or was
     * closed meanwhile, and this returns the draft to open first.
     */
    suspend fun filesPicked(pick: FilePick): ComposeSeed? {
        picking = false
        val compose = composeState
        if (compose != null && compose.draftKey == pick.draftId) {
            if (pick.uris.isNotEmpty()) {
                addPickedFiles(compose, pick.uris)
            } else if (!compose.hasContent()) {
                compose.hasDraft.value = false
                deleteDraft(pick.accountId, pick.draftId)
            }
            return null
        }
        val seed = openDraft(pick.draftId)?.copy(accountId = pick.accountId) ?: return null
        val empty = seed.files.isEmpty() && listOf(seed.to, seed.cc, seed.bcc, seed.subject, seed.text).all { it.isBlank() }
        if (pick.uris.isNotEmpty() || !empty) return seed
        deleteDraft(pick.accountId, pick.draftId)
        return null
    }

    fun addPickedFiles(compose: ComposeUiState, uris: List<Uri>) = addFiles(compose) {
        for (uri in uris) {
            if (compose.files.value.size >= Attachments.MAX_FILES) throw MailException(MailErrorKind.TooLargeToSend)
            val room = container.repository.fileRoom(compose.accountId.value) - compose.files.value.sumOf { it.info.sizeBytes }
            val (info, bytes) = io { PickedFiles.read(app, uri, room) }
            compose.files.value += container.repository.addFile(compose.draftKey, info, bytes)
        }
    }

    /**
     * Adds the files of the forwarded message, if any are still missing. The draft is saved first with
     * a note of them: when Kiri locks or the download fails, opening the draft again carries on.
     */
    fun addForwardedFiles(compose: ComposeUiState) {
        if (compose.filesOf.value == null || compose.addingFiles.value) return
        compose.error.value = null
        compose.forwardJob = addFiles(compose) {
            val source = compose.filesOf.value ?: return@addFiles
            val seed = compose.current()
            container.repository.saveDraft(compose.accountId.value, compose.draftKey, seed)
            compose.saved.value = seed
            compose.hasDraft.value = true
            val added = container.repository.copyFiles(ForwardSource.decode(source), compose.draftKey, container.repository.fileRoom(compose.accountId.value))
            compose.filesOf.value = null
            compose.files.value += added
        }
    }

    /** The user sends the forward without the files that could not be added. */
    fun leaveOutForwardedFiles(compose: ComposeUiState) {
        if (compose.addingFiles.value || compose.sending.value || compose.leaving.value || compose.sent.value || compose.closed.value) return
        compose.error.value = null
        compose.filesOf.value = null
        dataScope.launch { saveDraft(compose) }
    }

    /** Runs [add] while nothing else can save, send or move the message, then saves it. */
    private fun addFiles(compose: ComposeUiState, add: suspend () -> Unit): Job {
        compose.addingJobs++
        compose.addingFiles.value = true
        return dataScope.launch {
            try {
                compose.storing.withLock {
                    // A tap on Send meanwhile waits for this, and does not send when it failed.
                    val error = attempt { add() }.exceptionOrNull() ?: return@withLock
                    compose.error.value = when ((error as? MailException)?.kind) {
                        MailErrorKind.TooLargeToSend -> tooLargeText(compose.accountId.value)
                        null -> app.getString(R.string.file_unreadable)
                        else -> app.getString(mailErrorRes(error))
                    }
                }
                if (compose.current() != compose.saved.value && !compose.sent.value && !compose.closed.value) saveDraft(compose)
            } finally {
                compose.addingFiles.value = --compose.addingJobs > 0
            }
        }
    }

    private suspend fun tooLargeText(accountId: String): String {
        val room = attempt { container.repository.fileRoom(accountId) }.getOrDefault(Attachments.MAX_TOTAL_BYTES)
        return if (room >= Attachments.MAX_TOTAL_BYTES) app.getString(R.string.files_too_large)
        else app.getString(R.string.files_over_server_limit, Formatter.formatShortFileSize(app, room))
    }

    /** False when the files are more than the mail server of the chosen account takes. */
    private suspend fun filesFit(compose: ComposeUiState): Boolean {
        val total = compose.files.value.sumOf { it.info.sizeBytes }
        return total == 0L || total <= attempt { container.repository.fileRoom(compose.accountId.value) }.getOrDefault(Attachments.MAX_TOTAL_BYTES)
    }

    private suspend fun overLimitText(accountId: String): String {
        val room = attempt { container.repository.fileRoom(accountId) }.getOrDefault(Attachments.MAX_TOTAL_BYTES)
        return app.getString(R.string.files_over_limit_of_account, Formatter.formatShortFileSize(app, room))
    }

    fun removeFile(compose: ComposeUiState, file: DraftFile) {
        if (compose.sending.value || compose.leaving.value || compose.sent.value || compose.closed.value) return
        compose.error.value = null
        compose.files.value -= file
        dataScope.launch {
            compose.storing.withLock { attempt { container.repository.removeFile(file.id) } }
            if (compose.hasContent() && !compose.sent.value && !compose.closed.value) saveDraft(compose)
        }
    }

    /** Puts the message in the Outbox, which closes the compose screen, and starts sending it. */
    fun sendCompose(compose: ComposeUiState) {
        if (compose.sending.value || compose.sent.value) return
        compose.sending.value = true
        compose.error.value = null
        dataScope.launch {
            val accountId = compose.storing.withLock {
                // The sender was being changed and that failed. Nothing may go from the old account.
                if (compose.error.value != null) {
                    compose.sending.value = false
                    return@launch
                }
                if (compose.filesOf.value != null) {
                    compose.sending.value = false
                    compose.error.value = app.getString(R.string.forward_files_missing)
                    return@launch
                }
                val from = compose.accountId.value
                if (!filesFit(compose)) {
                    compose.sending.value = false
                    compose.error.value = overLimitText(from)
                    return@launch
                }
                attempt { container.repository.queueMessage(from, compose.draftKey, compose.current()) }.onFailure { error ->
                    compose.sending.value = false
                    compose.error.value = app.getString(mailErrorRes(error))
                    return@launch
                }
                compose.hasDraft.value = false
                compose.sending.value = false
                compose.sent.value = true
                from
            }
            flushOutbox(tell = true)
            flushDraftDeletes(accountId)
        }
    }

    /** Keeps the lists current when messages leave the Outbox or the background job finds mail. */
    private fun followChanges() {
        followJob?.cancel()
        followJob = dataScope.launch { container.repository.changes.drop(1).collect { loadMessages() } }
    }

    /**
     * Sends what waits in the Outbox of every account. A background job is set up first, so the
     * mail still goes out if the app is closed or offline. [tell] shows how it went, for sends the
     * user asked for.
     */
    private fun flushOutbox(tell: Boolean) {
        dataScope.launch {
            val accounts = _ui.value.accounts.filter { account -> outboxHas(account) { it.waiting > 0 } }
            if (accounts.isEmpty()) return@launch
            OutboxScheduler.schedule(app, appIsSending = true)
            if (tell) _notice.value = Notice(app.getString(R.string.sending))
            val results = accounts.map { account ->
                async {
                    attempt {
                        container.repository.sendOutbox(account.id) { if (tell) showNotice(app.getString(R.string.message_sent)) }
                    }.getOrNull()
                }
            }.awaitAll()
            val waiting = results.any { it == null || it.waiting }
            // Set up again, because an earlier send that ended just now may have dropped the job.
            // It is dropped only when no account needs it. Another account can still be sending.
            if (waiting) OutboxScheduler.schedule(app, appIsSending = false)
            else if (_ui.value.accounts.none { account -> outboxHas(account) { it.unfinished } }) OutboxScheduler.cancel(app)
            if (!tell) return@launch
            _notice.value = when {
                results.any { it?.failed != null } -> R.string.message_not_sent
                waiting -> R.string.message_waiting
                // Already shown when the server took the message.
                results.any { it != null && it.sent > 0 } -> return@launch
                else -> null
            }?.let { Notice(app.getString(it), sendsLater = it == R.string.message_waiting) }
        }
    }

    private suspend fun outboxHas(account: Account, check: (OutboxStatus) -> Boolean): Boolean =
        attempt { check(container.repository.outboxStatus(account.id)) }.getOrDefault(false)

    /** Tries a message again that had stopped with an error. */
    fun retryQueued(id: String) {
        val account = _ui.value.account ?: return
        dataScope.launch {
            attempt { container.repository.retryQueued(account.id, id) }.onSuccess { flushOutbox(tell = true) }
        }
    }

    /** Moves a message from the Outbox back to Drafts and returns it for the compose screen. */
    suspend fun editQueued(id: String): ComposeSeed? {
        val account = _ui.value.account ?: return null
        val seed = attempt { container.repository.editQueued(account.id, id) }.getOrNull()
        if (seed == null) showNotice(app.getString(R.string.error_sending))
        else scheduleDraftUpload(account.id, id, now = false)
        return seed
    }

    fun showNotice(text: String) {
        _notice.value = Notice(text)
    }

    /** Clears [shown] once it has left the screen, unless a newer notice has taken its place. */
    fun clearNotice(shown: Notice) {
        _notice.compareAndSet(shown, null)
    }

    /** Moves mail back after Archive, Move or Delete. */
    fun undo(move: MailMove) {
        // Its account was removed meanwhile, and the mail must not come back without it.
        if (_ui.value.accounts.none { it.id == move.accountId }) return
        move.undone = true
        hidden = hidden - move.ids.toSet()
        dataScope.launch {
            // Shows the mail again at once. Until the move is done, its rows are still there.
            loadMessages()
            val moves = move.result.await().getOrNull() ?: return@launch
            attempt { container.repository.restoreMoved(moves) }
            loadMessages()
            val result = attempt { container.repository.undoMoves(move.accountId, moves) }
            loadMessages()
            showNotice(app.getString(if (result.isSuccess) R.string.undo_done else R.string.undo_failed))
        }
    }

    /** Stars or unstars mail, or marks it read or unread: here at once, then on the server. */
    fun setFlag(ids: List<String>, flag: MailFlag, on: Boolean) {
        val account = _ui.value.account ?: return
        dataScope.launch {
            attempt { container.repository.setFlag(account.id, ids, flag, on) }
            loadMessages()
            container.repository.pushFlags(account.id)
        }
    }

    fun attachmentKey(messageId: String, index: Int): String = "$messageId#$index"

    /** Downloads one attachment and puts it in the phone's Downloads folder. */
    fun saveAttachment(message: FullMessage, index: Int) {
        val attachment = message.attachments.getOrNull(index) ?: return
        val key = attachmentKey(message.summary.id, index)
        if (key in attachmentSaves) return
        attachmentSaves[key] = AttachmentSave()
        dataScope.launch {
            attempt {
                io {
                    Downloads.save(app, attachment) { file ->
                        container.repository.readAttachment(message.summary.id, index) { file.write(it) }
                    }
                }
            }.onSuccess { uri ->
                attachmentSaves[key] = AttachmentSave(uri)
                showNotice(app.getString(R.string.attachment_saved))
            }.onFailure { error ->
                attachmentSaves.remove(key)
                showNotice(app.getString(mailErrorRes(error)))
            }
        }
    }

    /**
     * Runs [open] to show a saved attachment in another app. When the user has removed the file from
     * Downloads, its Save button comes back instead.
     */
    fun openAttachment(key: String, uri: Uri, open: () -> Unit) {
        dataScope.launch {
            val here = io { runCatching { app.contentResolver.openFileDescriptor(uri, "r")?.use { true } }.getOrNull() == true }
            if (here) {
                open()
            } else {
                attachmentSaves.remove(key)
                showNotice(app.getString(R.string.attachment_gone))
            }
        }
    }

    /** Saves or removes the draft and closes the composer, without being stopped by rotation. */
    fun leaveCompose(compose: ComposeUiState) {
        if (compose.sending.value || compose.leaving.value || compose.sent.value || compose.closed.value) return
        compose.leaving.value = true
        compose.forwardJob?.cancel()
        dataScope.launch {
            if (compose.hasContent()) {
                val result = saveDraft(compose, uploadNow = true)
                result.onSuccess {
                    compose.leaving.value = false
                    compose.closed.value = true
                }.onFailure { error ->
                    compose.leaving.value = false
                    compose.error.value = app.getString(mailErrorRes(error))
                }
            } else {
                if (compose.hasDraft.value) deleteDraft(compose.accountId.value, compose.draftKey)
                compose.hasDraft.value = false
                compose.leaving.value = false
                compose.closed.value = true
            }
        }
    }

    /** Removes a local draft from the Drafts folder. */
    suspend fun deleteDraft(accountId: String, id: String) {
        try {
            container.repository.deleteDraft(accountId, id)
            loadMessages()
            flushDraftDeletes(accountId)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // A draft that is already gone needs no error.
        }
    }

    /** Removes server copies of sent or deleted drafts in the background. A sync retries it. */
    private fun flushDraftDeletes(accountId: String) {
        dataScope.launch { attempt { container.repository.flushDraftDeletes(accountId) } }
    }

    /** Archives messages. */
    fun archiveMessages(ids: List<String>) = startMove(ids, R.plurals.archived, canUndo = true) { accountId ->
        container.repository.archiveMessages(accountId, ids)
    }

    /**
     * Deletes messages. Server mail goes to Trash. Mail in Trash, or on a server without a Trash
     * folder, is removed for good, and only when the user confirmed that with [confirmedForever].
     */
    fun deleteMessages(ids: List<String>, confirmedForever: Boolean) = startMove(ids, R.plurals.deleted, canUndo = !confirmedForever) { accountId ->
        container.repository.deleteMessages(accountId, ids, confirmedForever)
    }

    /** Moves messages to another server folder. */
    fun moveMessages(ids: List<String>, target: Folder) = startMove(ids, R.plurals.moved, canUndo = true) { accountId ->
        container.repository.moveMessages(accountId, ids, target)
    }

    /**
     * Takes mail off the lists at once and does the work on the server behind it, in the retained
     * scope so rotation cannot stop it. If the server refuses, the mail comes back with a notice.
     */
    private fun startMove(ids: List<String>, @PluralsRes text: Int, canUndo: Boolean, block: suspend (String) -> List<MovedMail>) {
        val account = _ui.value.account ?: return
        // A second tap while the first is on its way.
        if (ids.all { it in hidden }) return
        hidden = hidden + ids
        _ui.update { state -> state.copy(messages = state.messages.filter { it.id !in hidden }) }
        dataScope.launch {
            val undoable = canUndo && attempt { container.repository.canMoveBack(ids) }.getOrDefault(false)
            val move = MailMove(account.id, ids, async { attempt { block(account.id) } })
            _notice.value = Notice(app.resources.getQuantityString(text, ids.size, ids.size), move.takeIf { undoable })
            val error = move.result.await().exceptionOrNull()
            // After Undo, the undo itself shows the list again.
            if (!move.undone || error != null) {
                hidden = hidden - ids.toSet()
                loadMessages()
            }
            if (error != null) showNotice(app.getString(R.string.move_failed, app.getString(mailErrorRes(error))))
        }
    }

    /** The starting fields for Reply or Reply all. */
    fun replySeed(message: FullMessage, all: Boolean): ComposeSeed {
        val account = _ui.value.accounts.firstOrNull { it.id == message.summary.accountId } ?: return ComposeSeed()
        return Reply.seed(message, account, all)
    }

    /** The starting fields for Forward. */
    fun forwardSeed(message: FullMessage): ComposeSeed {
        // Files that can never fit in one message are only named.
        val files = message.attachments
        return Reply.forward(message, withFiles = files.size <= Attachments.MAX_FILES && files.sumOf { it.sizeBytes } <= Attachments.MAX_TOTAL_BYTES)
    }

    fun setBackgroundSync(enabled: Boolean) {
        viewModelScope.launch { container.settings.setBackgroundSync(enabled) }
    }

    fun setWifiOnly(enabled: Boolean) {
        viewModelScope.launch { container.settings.setWifiOnly(enabled) }
    }

    /** Notifications for the open account. The other accounts keep their own choice. */
    fun setNotifyNewMail(enabled: Boolean) {
        val account = _ui.value.account ?: return
        viewModelScope.launch { container.settings.setNotifyNewMail(account.id, enabled) }
    }

    /** A cipher that wraps the new app-lock data key. The screen lock prompt must authorize it. */
    suspend fun newAppLockCipher(): Cipher = io { container.secrets.newLockEncryptCipher() }

    /** Moves all secrets under the device-locked Keystore key. */
    suspend fun enableAppLock(cipher: Cipher): Boolean = io {
        try {
            container.secrets.enableLock(cipher)
            true
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            false
        }
    }

    /** Moves all secrets back to the normal key and removes app lock. */
    suspend fun disableAppLock(): Boolean = io {
        try {
            container.secrets.disableLock()
            true
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            false
        }
    }

    private companion object {
        /** A return sooner than this after a sync shows saved mail only. */
        const val RESYNC_AFTER_MS = 60_000L
        const val DRAFT_UPLOAD_PAUSE_MS = 20_000L
    }
}
