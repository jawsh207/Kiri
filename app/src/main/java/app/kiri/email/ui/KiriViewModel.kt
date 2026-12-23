package app.kiri.email.ui

import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import android.util.Log
import android.net.Uri
import android.os.SystemClock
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
import app.kiri.email.data.AppSettings
import app.kiri.email.data.ComposeSeed
import app.kiri.email.data.Downloads
import app.kiri.email.data.Folder
import app.kiri.email.data.FolderInfo
import app.kiri.email.data.FolderList
import app.kiri.email.data.FullMessage
import app.kiri.email.data.MessageSummary
import app.kiri.email.data.MovedMail
import app.kiri.email.data.OutboxStatus
import app.kiri.email.mail.MailErrorKind
import app.kiri.email.mail.MailException
import app.kiri.email.mail.MailFlag
import app.kiri.email.mail.Reply
import app.kiri.email.mail.mailErrorRes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import javax.crypto.Cipher

/** Everything the main screens show. Screens with local input keep it in their own state. */
data class KiriUiState(
    val booting: Boolean = true,
    val bootError: String? = null,
    val account: Account? = null,
    val settings: AppSettings = AppSettings(),
    val folder: Folder = Folder.Inbox,
    val folders: List<Folder> = FolderList.ordered(emptyList()),
    val folderInfo: FolderInfo = FolderInfo(),
    val showFolderList: Boolean = false,
    val messages: List<MessageSummary> = emptyList(),
    /** False until [messages] has been read for [folder], so an unread list does not look empty. */
    val listReady: Boolean = false,
    val inboxUnread: Int = 0,
    val outbox: OutboxStatus = OutboxStatus(),
    val syncing: Boolean = false,
    val searchActive: Boolean = false,
    val query: String = "",
    val addingAccount: Boolean = false,
    val addAccountError: String? = null,
    val appLock: Boolean = false,
    val signOutError: String? = null,
)

/**
 * Editable fields of one compose screen. They live in the view model so a rotation keeps the
 * message being written, but stay in memory only and are never written to saved state.
 */
class ComposeUiState(private val seed: ComposeSeed) {
    val to = mutableStateOf(seed.to)
    val cc = mutableStateOf(seed.cc)
    val bcc = mutableStateOf(seed.bcc)
    val subject = mutableStateOf(seed.subject)
    val body = mutableStateOf(seed.body)
    val showCcBcc = mutableStateOf(seed.cc.isNotBlank() || seed.bcc.isNotBlank())
    val sending = mutableStateOf(false)
    val error = mutableStateOf<String?>(null)
    val leaving = mutableStateOf(false)
    val sent = mutableStateOf(false)
    val closed = mutableStateOf(false)
    val hasDraft = mutableStateOf(seed.draftId != null)
    val draftKey: String = seed.draftId ?: java.util.UUID.randomUUID().toString()

    /** What the saved draft holds, or for a new message what it started with. */
    val saved = mutableStateOf(current())

    /** The fields as they are now, ready to save. */
    fun current(): ComposeSeed = ComposeSeed(
        to = to.value,
        cc = cc.value,
        bcc = bcc.value,
        subject = subject.value.replace('\n', ' '),
        body = body.value,
        inReplyTo = seed.inReplyTo,
        references = seed.references,
        draftId = draftKey,
    )

    fun hasContent(): Boolean = listOf(to, cc, bcc, subject, body).any { it.value.isNotBlank() }
}

/** One archive, delete or move that is on its way to the server. */
class MailMove(val ids: List<String>, val result: Deferred<Result<List<MovedMail>>>) {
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
 * The single view model for Kiri, as in Notes and Contacts. It loads the account, lists,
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
    private var signingOutAccountId: String? = null
    private var syncJob: Job? = null
    private var syncGeneration = 0
    private var followJob: Job? = null
    private var folderInfoJob: Job? = null
    private var draftUploadJob: Job? = null
    private var pendingDraftUpload: Pair<String, String>? = null
    private var dataScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var lockedOut = false
    private var lastSyncSchedule: Pair<Boolean, Boolean>? = null

    /** Screens above the tabs. Kept here so rotation does not throw the back stack away. */
    val screens = mutableStateListOf<Screen>(Screen.Home)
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

    /**
     * Saves the open draft right away, without the usual pause after typing. It runs when Kiri
     * leaves the screen. App lock closes the database then, so this has to wait for the write;
     * it is one small local row.
     */
    fun saveOpenDraft() {
        val compose = composeState ?: return
        val account = _ui.value.account ?: return
        val now = compose.current()
        if (compose.sent.value || compose.closed.value || !compose.hasContent() || now == compose.saved.value) return
        runCatching { runBlocking { container.repository.saveDraft(account.id, compose.draftKey, now) } }.onSuccess {
            compose.saved.value = now
            compose.hasDraft.value = true
        }
    }

    /** Kiri is on screen again: shows what the background job found, and syncs if it was a while. */
    fun onReturn() {
        MailNotifier.clear(app)
        if (_ui.value.account == null) return
        dataScope.launch { loadMessages() }
        if (SystemClock.elapsedRealtime() - lastSyncAt > RESYNC_AFTER_MS) refresh()
    }

    fun composeUiState(seed: ComposeSeed): ComposeUiState {
        val current = composeState
        if (current != null && composeSeed === seed) return current
        return ComposeUiState(seed).also {
            // A message that failed opens with the reason, so the user knows what to change.
            it.error.value = seed.sendError?.let { kind -> app.getString(mailErrorRes(MailException(kind))) }
            composeState = it
            composeSeed = seed
        }
    }

    fun clearComposeUiState() {
        composeState = null
        composeSeed = null
    }

    override fun onCleared() {
        container.onLeaveScreen = null
        runCatching { connectivity.unregisterNetworkCallback(networkCallback) }
        dataScope.cancel()
        super.onCleared()
    }

    init {
        container.onLeaveScreen = ::saveOpenDraft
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
        draftUploadJob = null
        syncingNow = false
        activeSyncFolder = null
        pendingSync = null
        pendingDraftUpload = null
        syncGeneration++
        screens.clear()
        screens.add(Screen.Home)
        clearComposeUiState()
        hidden = emptySet()
        _notice.value = null
        attachmentSaves.clear()
        _ui.value = KiriUiState(booting = true, appLock = true, settings = _ui.value.settings)
        try {
            io { container.closeDatabase() }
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
            val account = container.repository.accounts().firstOrNull()
            // A message accepted while Kiri was locking is still in the Outbox. Move it to Sent.
            if (account != null) attempt { container.repository.completeSends(account.id) }
            val folders = if (account != null) {
                attempt { container.repository.folders(account.id) }
                    .getOrDefault(FolderList.ordered(emptyList()))
            } else {
                FolderList.ordered(emptyList())
            }
            _ui.update { it.copy(booting = false, bootError = null, account = account, folders = folders) }
            if (account != null) {
                SyncScheduler.schedule(app, _ui.value.settings)
                followChanges()
                refresh()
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
        val list = try {
            container.repository.messages(account.id, folder, query)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.e("Kiri", "Could not list messages", error)
            emptyList()
        }
        _ui.update { current ->
            if (current.account?.id == account.id && current.folder == folder && current.query == query) {
                current.copy(messages = list.filter { it.id !in hidden }, listReady = true)
            } else {
                current
            }
        }
        loadBadges(account.id)
    }

    /** Updates the unread count and the state of the Outbox. */
    private suspend fun loadBadges(accountId: String) {
        val unread = attempt { container.repository.inboxUnread(accountId) }.getOrNull() ?: return
        val outbox = attempt { container.repository.outboxStatus(accountId) }.getOrNull() ?: return
        _ui.update { if (it.account?.id == accountId) it.copy(inboxUnread = unread, outbox = outbox) else it }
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
                val result = try {
                    container.repository.syncFolder(accountId, folder)
                    Result.success(Unit)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    Result.failure(error)
                }
                if (_ui.value.account?.id == accountId) {
                    result.onSuccess { container.settings.setSyncResult(ok = true, error = null) }
                        .onFailure { error ->
                            container.settings.setSyncResult(ok = false, error = app.getString(mailErrorRes(error)))
                        }
                    val folders = attempt { container.repository.folders(accountId) }.getOrNull()
                    if (folders != null) _ui.update { it.copy(folders = folders) }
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

    fun selectFolder(folder: Folder) {
        if (_ui.value.folder == folder && !_ui.value.showFolderList && !_ui.value.searchActive) return
        switchTo(folder)
        if (folder != Folder.Outbox) refresh()
        dataScope.launch { loadMessages() }
    }

    private fun switchTo(folder: Folder) {
        searchJob?.cancel()
        _ui.update {
            it.copy(folder = folder, showFolderList = false, searchActive = false, query = "", messages = emptyList(), listReady = false)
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

    /** Goes to the Inbox tab with no search and reloads it. */
    fun showInbox() {
        switchTo(Folder.Inbox)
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

    /** Checks the servers, saves the account, then runs the first inbox sync. */
    fun addAccount(form: AccountForm) {
        if (_ui.value.addingAccount) return
        _ui.update { it.copy(addingAccount = true, addAccountError = null) }
        dataScope.launch {
            try {
                val account = container.repository.addAccount(form)
                val folders = attempt { container.repository.folders(account.id) }
                    .getOrDefault(FolderList.ordered(emptyList()))
                searchJob?.cancel()
                _ui.update {
                    it.copy(
                        addingAccount = false,
                        addAccountError = null,
                        account = account,
                        folders = folders,
                        folder = Folder.Inbox,
                        showFolderList = false,
                        messages = emptyList(),
                        query = "",
                        searchActive = false,
                    )
                }
                screens.clear()
                screens.add(Screen.Home)
                clearComposeUiState()
                hidden = emptySet()
                SyncScheduler.schedule(app, _ui.value.settings)
                followChanges()
                refresh()
                loadMessages()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _ui.update { it.copy(addingAccount = false, addAccountError = app.getString(mailErrorRes(error))) }
            }
        }
    }

    fun clearAddAccountError() {
        _ui.update { it.copy(addAccountError = null) }
    }

    fun clearSignOutError() {
        _ui.update { it.copy(signOutError = null) }
    }

    /** Removes the account, its saved mail and its password. Mail on the server is untouched. */
    fun signOut() {
        val account = _ui.value.account ?: return
        if (signingOutAccountId == account.id) return
        signingOutAccountId = account.id
        _ui.update { it.copy(signOutError = null) }
        searchJob?.cancel()
        syncGeneration++
        syncJob?.cancel()
        syncJob = null
        draftUploadJob?.cancel()
        draftUploadJob = null
        pendingDraftUpload = null
        syncingNow = false
        activeSyncFolder = null
        pendingSync = null
        SyncScheduler.cancel(app)
        OutboxScheduler.cancel(app)
        dataScope.launch {
            // Delete storage and the password before leaving the account, so a process death
            // cannot leave a half-signed-out account behind.
            val removed = attempt { container.repository.removeAccount(account.id) }
            signingOutAccountId = null
            if (removed.isFailure) {
                Log.e("Kiri", "Could not remove account", removed.exceptionOrNull())
                val reason = removed.exceptionOrNull()?.let { app.getString(mailErrorRes(it)) }
                    ?: app.getString(R.string.error_generic)
                _ui.update { it.copy(syncing = false, signOutError = reason) }
                SyncScheduler.schedule(app, _ui.value.settings)
                OutboxScheduler.schedule(app, appIsSending = false)
                return@launch
            }
            attempt { container.settings.clearSyncResult() }
            screens.clear()
            screens.add(Screen.Home)
            clearComposeUiState()
            hidden = emptySet()
            _ui.update { state ->
                if (state.account?.id != account.id) {
                    state
                } else {
                    state.copy(
                        account = null,
                        folders = FolderList.ordered(emptyList()),
                        folderInfo = FolderInfo(),
                        messages = emptyList(),
                        inboxUnread = 0,
                        outbox = OutboxStatus(),
                        folder = Folder.Inbox,
                        showFolderList = false,
                        query = "",
                        searchActive = false,
                        syncing = false,
                    )
                }
            }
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
                loadBadges(message.summary.accountId)
                container.repository.pushFlags(message.summary.accountId)
            }
        }
        return message
    }

    /** Saves or updates a local draft, then uploads it in the background. */
    suspend fun saveDraft(compose: ComposeUiState): Result<Unit> {
        val seed = compose.current()
        val draftId = compose.draftKey
        val account = _ui.value.account ?: return Result.failure(MailException(MailErrorKind.NotConfigured))
        return try {
            container.repository.saveDraft(account.id, draftId, seed)
            compose.saved.value = seed
            compose.hasDraft.value = true
            loadMessages()
            scheduleDraftUpload(account.id, draftId)
            Result.success(Unit)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Result.failure(error)
        }
    }

    /** Uploads the latest draft state in the background; failures keep the draft for retry. */
    private fun scheduleDraftUpload(accountId: String, draftId: String) {
        pendingDraftUpload = accountId to draftId
        if (draftUploadJob?.isActive == true) return
        draftUploadJob = dataScope.launch {
            while (true) {
                val next = pendingDraftUpload ?: break
                pendingDraftUpload = null
                try {
                    container.repository.uploadDraft(next.first, next.second)
                    loadMessages()
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    // The local draft is safe; the Drafts sync retries the upload.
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

    /** Puts the message in the Outbox, which closes the compose screen, and starts sending it. */
    fun sendCompose(compose: ComposeUiState) {
        if (compose.sending.value || compose.sent.value) return
        val account = _ui.value.account ?: return
        compose.sending.value = true
        compose.error.value = null
        dataScope.launch {
            attempt { container.repository.queueMessage(account.id, compose.draftKey, compose.current()) }
                .onSuccess {
                    compose.hasDraft.value = false
                    compose.sending.value = false
                    compose.sent.value = true
                    flushOutbox(tell = true)
                    flushDraftDeletes(account.id)
                }.onFailure { error ->
                    compose.sending.value = false
                    compose.error.value = app.getString(mailErrorRes(error))
                }
        }
    }

    /** Keeps the lists current when messages leave the Outbox or the background job finds mail. */
    private fun followChanges() {
        followJob?.cancel()
        followJob = dataScope.launch { container.repository.changes.drop(1).collect { loadMessages() } }
    }

    /**
     * Sends what waits in the Outbox. A background job is set up first, so the mail still goes out
     * if the app is closed or offline. [tell] shows how it went, for sends the user asked for.
     */
    private fun flushOutbox(tell: Boolean) {
        val account = _ui.value.account ?: return
        dataScope.launch {
            val status = attempt { container.repository.outboxStatus(account.id) }.getOrNull() ?: return@launch
            if (status.waiting == 0) return@launch
            OutboxScheduler.schedule(app, appIsSending = true)
            if (tell) _notice.value = Notice(app.getString(R.string.sending))
            val result = attempt {
                container.repository.sendOutbox(account.id) { if (tell) showNotice(app.getString(R.string.message_sent)) }
            }.getOrNull()
            // Set up again, because an earlier send that ended just now may have dropped the job.
            if (result == null || result.waiting) OutboxScheduler.schedule(app, appIsSending = false) else OutboxScheduler.cancel(app)
            if (!tell) return@launch
            _notice.value = when {
                result == null || result.waiting -> R.string.message_waiting
                result.failed != null -> R.string.message_not_sent
                // Already shown when the server took the message.
                result.sent > 0 -> return@launch
                else -> null
            }?.let { Notice(app.getString(it), sendsLater = it == R.string.message_waiting) }
        }
    }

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
        else scheduleDraftUpload(account.id, id)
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
        val account = _ui.value.account ?: return
        move.undone = true
        hidden = hidden - move.ids.toSet()
        dataScope.launch {
            // Shows the mail again at once. Until the move is done, its rows are still there.
            loadMessages()
            val moves = move.result.await().getOrNull() ?: return@launch
            attempt { container.repository.restoreMoved(moves) }
            loadMessages()
            val result = attempt { container.repository.undoMoves(account.id, moves) }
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
                val bytes = container.repository.attachmentBytes(message.summary.id, index)
                io { Downloads.save(app, attachment, bytes) }
            }.onSuccess { uri ->
                attachmentSaves[key] = AttachmentSave(uri)
                showNotice(app.getString(R.string.attachment_saved))
            }.onFailure { error ->
                attachmentSaves.remove(key)
                showNotice(app.getString(mailErrorRes(error)))
            }
        }
    }

    /** Saves or removes the draft and closes the composer, without being stopped by rotation. */
    fun leaveCompose(compose: ComposeUiState) {
        if (compose.sending.value || compose.leaving.value || compose.sent.value || compose.closed.value) return
        if (_ui.value.account == null) return
        compose.leaving.value = true
        dataScope.launch {
            if (compose.hasContent()) {
                val result = saveDraft(compose)
                result.onSuccess {
                    compose.leaving.value = false
                    compose.closed.value = true
                }.onFailure { error ->
                    compose.leaving.value = false
                    compose.error.value = app.getString(mailErrorRes(error))
                }
            } else {
                if (compose.hasDraft.value) deleteDraft(compose.draftKey)
                compose.hasDraft.value = false
                compose.leaving.value = false
                compose.closed.value = true
            }
        }
    }

    /** Removes a local draft from the Drafts folder. */
    suspend fun deleteDraft(id: String) {
        val account = _ui.value.account ?: return
        try {
            container.repository.deleteDraft(account.id, id)
            loadMessages()
            flushDraftDeletes(account.id)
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
            val move = MailMove(ids, async { attempt { block(account.id) } })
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
        val account = _ui.value.account ?: return ComposeSeed()
        return Reply.seed(message, account, all)
    }

    fun setBackgroundSync(enabled: Boolean) {
        viewModelScope.launch { container.settings.setBackgroundSync(enabled) }
    }

    fun setWifiOnly(enabled: Boolean) {
        viewModelScope.launch { container.settings.setWifiOnly(enabled) }
    }

    fun setNotifyNewMail(enabled: Boolean) {
        viewModelScope.launch { container.settings.setNotifyNewMail(enabled) }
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
    }
}
