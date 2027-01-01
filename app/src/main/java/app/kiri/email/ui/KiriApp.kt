package app.kiri.email.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.kiri.email.KiriApplication
import app.kiri.email.R
import app.kiri.email.background.MailNotifier
import app.kiri.email.data.ComposeSeed
import app.kiri.email.data.FilePick
import app.kiri.email.data.Folder
import app.kiri.email.data.IncomingMails
import app.kiri.email.data.PickedFiles
import app.kiri.email.mail.HtmlSanitizer
import app.kiri.email.mail.Mailto
import app.kiri.email.ui.components.EmptyState
import app.kiri.email.ui.compose.ComposeScreen
import app.kiri.email.ui.home.HomeScreen
import app.kiri.email.ui.message.MessageScreen
import app.kiri.email.ui.settings.LicenseScreen
import app.kiri.email.ui.settings.SecurityDetailsScreen
import app.kiri.email.ui.settings.SettingsScreen
import app.kiri.email.ui.setup.AddAccountScreen
import app.kiri.email.ui.setup.SetupScreen
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Every screen above the tabs, kept on a small back stack in the view model. */
sealed interface Screen {
    /** Names the saved scroll position of this screen. */
    val key: String get() = when (this) {
        is Message -> "message:$id"
        // Two of these can be on screen for a moment, one closing and one opening.
        is Compose -> "compose:${System.identityHashCode(seed)}"
        // The next account must not start with the address typed for the last one.
        is AddAccount -> "add:${System.identityHashCode(this)}"
        else -> javaClass.name
    }

    data object Home : Screen
    data object Settings : Screen
    class AddAccount : Screen
    data object License : Screen
    data object SecurityDetails : Screen
    data class Message(val id: String) : Screen
    data class Compose(val seed: ComposeSeed) : Screen
}

/** A tap on a notification: the account it is about and the folder to show. */
class NotificationTap(val accountId: String?, val folder: Folder)

/** Holds a tapped notification until the app can act on it, for example until it is unlocked. */
object NotificationTaps {
    private val _next = MutableStateFlow<NotificationTap?>(null)
    val next: StateFlow<NotificationTap?> = _next.asStateFlow()

    fun add(tap: NotificationTap) {
        _next.value = tap
    }

    /** Clears [tap] after it is handled, so it runs once. */
    fun consume(tap: NotificationTap) {
        _next.compareAndSet(tap, null)
    }
}

/**
 * The whole app: a loading state while the account is read, the welcome and add-account flow
 * when there is no account, or the signed-in screens. Screens slide and spring in from the side
 * going forward and back out going back, as in Notes and Contacts.
 */
@Composable
fun KiriApp() {
    val context = LocalContext.current
    val container = (context.applicationContext as KiriApplication).container
    val secrets = container.secrets
    // Plain collection keeps these current while the app is stopped, so the first frame
    // after returning is already the lock screen instead of the last unlocked screen.
    val lockEnabled by secrets.lockEnabled.collectAsState()
    val unlocked by secrets.unlocked.collectAsState()
    val lifecycleOwner = LocalLifecycleOwner.current
    val activity = remember(context) { context.findActivity() }
    // Leaving the screen closes the vault, so the next open asks for the screen lock again.
    // A rotation recreates the activity and must not lock the app.
    DisposableEffect(lifecycleOwner, secrets) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP && activity?.isChangingConfigurations != true) {
                container.onLeaveScreen?.invoke()
                if (secrets.isLockEnabled()) {
                    secrets.lock()
                    container.closeDatabaseAsync()
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    // The picker's answer arrives here even when Kiri has locked behind it, so it is kept above the
    // lock screen. Which draft it is for survives a restart of the app.
    var pickingFor by rememberSaveable { mutableStateOf<List<String>?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        pickingFor?.let { (accountId, draftId) -> PickedFiles.add(FilePick(accountId, draftId, uris)) }
        pickingFor = null
    }
    if (lockEnabled && !unlocked) {
        AppLockScreen(secrets)
    } else {
        KiriContent(
            onPickFiles = { accountId, draftId ->
                pickingFor = listOf(accountId, draftId)
                try {
                    picker.launch(arrayOf("*/*"))
                } catch (_: ActivityNotFoundException) {
                    pickingFor = null
                    PickedFiles.add(FilePick(accountId, draftId, emptyList()))
                }
            },
        )
    }
}

@Composable
private fun KiriContent(onPickFiles: (accountId: String, draftId: String) -> Unit, viewModel: KiriViewModel = viewModel()) {
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    when {
        ui.booting -> Scaffold { padding ->
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) { LoadingIndicator() }
        }
        ui.bootError != null -> Scaffold { padding ->
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                EmptyState(
                    icon = Icons.Outlined.ErrorOutline,
                    title = ui.bootError ?: stringResource(R.string.storage_error),
                    body = stringResource(R.string.storage_error_body),
                )
            }
        }
        ui.account == null -> SetupScreen(viewModel)
        else -> SignedInApp(viewModel, accountId = ui.account?.id, onPickFiles = onPickFiles)
    }
}

@Composable
private fun SignedInApp(viewModel: KiriViewModel, accountId: String?, onPickFiles: (accountId: String, draftId: String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val stack = viewModel.screens
    val current = stack.lastOrNull() ?: Screen.Home
    val motion = MaterialTheme.motionScheme
    // Keeps scroll positions while another screen is on top. Only ids and positions are kept.
    val saved = rememberSaveableStateHolder()
    // Back to the tabs from however deep, leaving nothing of the closed screens behind.
    val goHome: () -> Unit = {
        for (screen in stack.drop(1)) saved.removeState(screen.key)
        stack.clear()
        stack.add(Screen.Home)
        viewModel.clearComposeUiState()
    }
    val goBack: () -> Unit = {
        if (stack.size > 1) {
            val removed = stack.removeAt(stack.lastIndex)
            saved.removeState(removed.key)
            if (removed is Screen.Compose) viewModel.clearComposeUiState()
        }
    }
    // A quick second tap must not open the same kind of screen twice.
    fun open(screen: Screen) {
        if (stack.lastOrNull()?.javaClass != screen.javaClass) stack.add(screen)
    }
    val openAddAccount: () -> Unit = {
        // The form may have been left with an error the last time.
        viewModel.clearAddAccountError()
        open(Screen.AddAccount())
    }
    BackHandler(enabled = stack.size > 1) { goBack() }
    val askToNotify = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    // A new notice cancels the one on screen, so "Sending…" gives way to the result at once.
    val notice by viewModel.notice.collectAsStateWithLifecycle()
    LaunchedEffect(notice) {
        val shown = notice ?: return@LaunchedEffect
        // The first time a message has to wait is when the question makes sense.
        if (shown.sendsLater && !MailNotifier.canNotify(context)) askToNotify.launch(Manifest.permission.POST_NOTIFICATIONS)
        val result = snackbar.showSnackbar(
            message = shown.text,
            actionLabel = if (shown.undo == null) null else context.getString(R.string.undo),
            duration = if (shown.undo == null) SnackbarDuration.Short else SnackbarDuration.Long,
        )
        viewModel.clearNotice(shown)
        if (result == SnackbarResult.ActionPerformed && shown.undo != null) viewModel.undo(shown.undo)
    }
    // Not on the first start, where the view model syncs by itself.
    LifecycleStartEffect(viewModel) {
        viewModel.onReturn()
        onStopOrDispose { }
    }
    val notificationTap by NotificationTaps.next.collectAsStateWithLifecycle()
    LaunchedEffect(notificationTap) {
        val tap = notificationTap ?: return@LaunchedEffect
        viewModel.saveOpenDraft()
        goHome()
        viewModel.openFromNotification(tap)
        NotificationTaps.consume(tap)
    }
    val incoming by IncomingMails.next.collectAsStateWithLifecycle()
    LaunchedEffect(incoming) {
        val mail = incoming ?: return@LaunchedEffect
        IncomingMails.consume(mail)
        // What the user was writing stays in Drafts.
        viewModel.saveOpenDraft()
        goHome()
        open(Screen.Compose(mail.seed))
        if (mail.uris.isNotEmpty()) viewModel.addPickedFiles(viewModel.composeUiState(mail.seed), mail.uris)
    }
    val pickedFiles by PickedFiles.next.collectAsStateWithLifecycle()
    LaunchedEffect(pickedFiles) {
        val pick = pickedFiles ?: return@LaunchedEffect
        val seed = viewModel.filesPicked(pick)
        if (seed != null) {
            goHome()
            open(Screen.Compose(seed))
            if (pick.uris.isNotEmpty()) viewModel.addPickedFiles(viewModel.composeUiState(seed), pick.uris)
        }
        PickedFiles.consume(pick)
    }

    val openLink: (String) -> Unit = { url ->
        when {
            url.startsWith("mailto:", ignoreCase = true) -> {
                val seed = Mailto.parse(url)
                if (seed != null) open(Screen.Compose(seed))
            }
            url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true) -> {
                val address = HtmlSanitizer.safeLink(url)
                if (address != null) {
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(address)).addCategory(Intent.CATEGORY_BROWSABLE)
                    try {
                        context.startActivity(intent)
                    } catch (_: Exception) {
                        scope.launch { snackbar.showSnackbar(context.getString(R.string.link_failed)) }
                    }
                }
            }
        }
    }

    Box(Modifier.fillMaxSize()) {
        AnimatedContent(
            targetState = current to stack.size,
            contentKey = { it.first },
            transitionSpec = {
                val forward = targetState.second >= initialState.second
                val slide = motion.defaultSpatialSpec<IntOffset>()
                val transform: ContentTransform = if (forward) {
                    (slideInHorizontally(slide) { it / 3 } + fadeIn(motion.defaultEffectsSpec()) +
                        scaleIn(motion.defaultSpatialSpec(), initialScale = 0.96f)) togetherWith
                        (slideOutHorizontally(slide) { -it / 8 } + fadeOut(motion.fastEffectsSpec()))
                } else {
                    (slideInHorizontally(slide) { -it / 8 } + fadeIn(motion.defaultEffectsSpec())) togetherWith
                        (slideOutHorizontally(slide) { it / 3 } + fadeOut(motion.fastEffectsSpec()) +
                            scaleOut(motion.defaultSpatialSpec(), targetScale = 0.96f))
                }
                transform.apply { targetContentZIndex = if (forward) 1f else 0f }
            },
            label = "screens",
        ) { (screen, _) ->
            saved.SaveableStateProvider(screen.key) {
                when (screen) {
                    // Another account gets its own tab, selection and list positions.
                    Screen.Home -> key(accountId) {
                        HomeScreen(
                            viewModel = viewModel,
                            onOpenMessage = { id -> open(Screen.Message(id)) },
                            onOpenDraft = { id ->
                                scope.launch {
                                    val seed = viewModel.openDraft(id)
                                    if (seed != null) open(Screen.Compose(seed))
                                }
                            },
                            onCompose = { open(Screen.Compose(ComposeSeed())) },
                            onOpenSettings = { open(Screen.Settings) },
                            onAddAccount = openAddAccount,
                        )
                    }
                    is Screen.AddAccount -> AddAccountScreen(viewModel, onBack = goBack)
                    Screen.Settings -> SettingsScreen(
                        viewModel = viewModel,
                        onBack = goBack,
                        onAddAccount = openAddAccount,
                        onOpenLicense = { open(Screen.License) },
                        onOpenSecurity = { open(Screen.SecurityDetails) },
                    )
                    Screen.License -> LicenseScreen(onBack = goBack)
                    Screen.SecurityDetails -> SecurityDetailsScreen(onBack = goBack)
                    is Screen.Message -> MessageScreen(
                        viewModel = viewModel,
                        messageId = screen.id,
                        onBack = goBack,
                        onReply = { seed -> open(Screen.Compose(seed)) },
                        onEditQueued = { id ->
                            scope.launch {
                                val seed = viewModel.editQueued(id) ?: return@launch
                                // The message left the Outbox, so the compose screen takes this one's place.
                                if ((stack.lastOrNull() as? Screen.Message)?.id == id) goBack()
                                open(Screen.Compose(seed))
                            }
                        },
                        onOpenLink = openLink,
                    )
                    is Screen.Compose -> ComposeScreen(
                        viewModel = viewModel,
                        seed = screen.seed,
                        onBack = goBack,
                        onSent = goHome,
                        onPickFiles = onPickFiles,
                    )
                }
            }
        }
        SnackbarHost(
            snackbar,
            Modifier.align(Alignment.BottomCenter).navigationBarsPadding()
                .padding(bottom = if (current == Screen.Home || current is Screen.Message) 80.dp else 16.dp),
        )
    }
}
