package app.kiri.email.ui

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.kiri.email.KiriApplication
import app.kiri.email.R
import app.kiri.email.data.ComposeSeed
import app.kiri.email.mail.HtmlSanitizer
import app.kiri.email.mail.Mailto
import app.kiri.email.ui.components.EmptyState
import app.kiri.email.ui.compose.ComposeScreen
import app.kiri.email.ui.home.HomeScreen
import app.kiri.email.ui.message.MessageScreen
import app.kiri.email.ui.settings.LicenseScreen
import app.kiri.email.ui.settings.SecurityDetailsScreen
import app.kiri.email.ui.settings.SettingsScreen
import app.kiri.email.ui.setup.SetupScreen
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Every screen above the tabs, kept on a small back stack in the view model. */
sealed interface Screen {
    data object Home : Screen
    data object Settings : Screen
    data object License : Screen
    data object SecurityDetails : Screen
    data class Message(val id: String) : Screen
    data class Compose(val seed: ComposeSeed) : Screen
}

/** Tapping the new-mail notification asks the app to go back to the Inbox tab. */
object InboxRequest {
    private val _count = MutableStateFlow(0)
    val count: StateFlow<Int> = _count.asStateFlow()

    fun trigger() {
        _count.update { it + 1 }
    }

    /** Clears the request after it is handled, so it runs once. */
    fun consume() {
        _count.value = 0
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
            if (event == Lifecycle.Event.ON_STOP && secrets.isLockEnabled() && activity?.isChangingConfigurations != true) {
                secrets.lock()
                container.closeDatabaseAsync()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    if (lockEnabled && !unlocked) {
        AppLockScreen(secrets)
    } else {
        KiriContent()
    }
}

@Composable
private fun KiriContent(viewModel: KiriViewModel = viewModel()) {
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
        else -> SignedInApp(viewModel)
    }
}

@Composable
private fun SignedInApp(viewModel: KiriViewModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val stack = viewModel.screens
    val current = stack.lastOrNull() ?: Screen.Home
    val motion = MaterialTheme.motionScheme
    val goBack: () -> Unit = {
        if (stack.size > 1) {
            val removed = stack.removeAt(stack.lastIndex)
            when (removed) {
                is Screen.Compose -> viewModel.clearComposeUiState()
                is Screen.Message -> viewModel.clearMessageAction(removed.id)
                else -> Unit
            }
        }
    }
    BackHandler(enabled = stack.size > 1) { goBack() }
    // A new notice cancels the one on screen, so "Sending…" gives way to the result at once.
    val notice by viewModel.notice.collectAsStateWithLifecycle()
    LaunchedEffect(notice) {
        val shown = notice ?: return@LaunchedEffect
        val result = snackbar.showSnackbar(
            message = shown.text,
            actionLabel = if (shown.undo.isEmpty()) null else context.getString(R.string.undo),
            duration = if (shown.undo.isEmpty()) SnackbarDuration.Short else SnackbarDuration.Long,
        )
        viewModel.clearNotice(shown)
        if (result == SnackbarResult.ActionPerformed) viewModel.undo(shown.undo)
    }
    val inboxRequest by InboxRequest.count.collectAsStateWithLifecycle()
    LaunchedEffect(inboxRequest) {
        if (inboxRequest > 0) {
            stack.clear()
            stack.add(Screen.Home)
            viewModel.clearComposeUiState()
            viewModel.clearMessageAction()
            viewModel.showInbox()
            InboxRequest.consume()
        }
    }

    val openLink: (String) -> Unit = { url ->
        when {
            url.startsWith("mailto:", ignoreCase = true) -> {
                val seed = Mailto.parse(url)
                if (seed != null) stack.add(Screen.Compose(seed))
            }
            url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true) -> {
                if (HtmlSanitizer.isSafeLink(url)) {
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE)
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
            when (screen) {
                Screen.Home -> HomeScreen(
                    viewModel = viewModel,
                    onOpenMessage = { id -> stack.add(Screen.Message(id)) },
                    onOpenDraft = { id ->
                        scope.launch {
                            val seed = viewModel.openDraft(id)
                            if (seed != null) stack.add(Screen.Compose(seed))
                        }
                    },
                    onCompose = { stack.add(Screen.Compose(ComposeSeed())) },
                    onOpenSettings = { stack.add(Screen.Settings) },
                )
                Screen.Settings -> SettingsScreen(
                    viewModel = viewModel,
                    onBack = goBack,
                    onOpenLicense = { stack.add(Screen.License) },
                    onOpenSecurity = { stack.add(Screen.SecurityDetails) },
                )
                Screen.License -> LicenseScreen(onBack = goBack)
                Screen.SecurityDetails -> SecurityDetailsScreen(onBack = goBack)
                is Screen.Message -> MessageScreen(
                    viewModel = viewModel,
                    messageId = screen.id,
                    onBack = goBack,
                    onReply = { seed -> stack.add(Screen.Compose(seed)) },
                    onEditQueued = { id ->
                        scope.launch {
                            val seed = viewModel.editQueued(id) ?: return@launch
                            // The message left the Outbox, so the compose screen takes this one's place.
                            if ((stack.lastOrNull() as? Screen.Message)?.id == id) goBack()
                            stack.add(Screen.Compose(seed))
                        }
                    },
                    onOpenLink = openLink,
                )
                is Screen.Compose -> ComposeScreen(
                    viewModel = viewModel,
                    seed = screen.seed,
                    onBack = goBack,
                    onSent = {
                        stack.clear()
                        stack.add(Screen.Home)
                        viewModel.clearComposeUiState()
                        viewModel.clearMessageAction()
                    },
                )
            }
        }
        SnackbarHost(
            snackbar,
            Modifier.align(Alignment.BottomCenter).navigationBarsPadding()
                .padding(bottom = if (current == Screen.Home || current is Screen.Message) 80.dp else 16.dp),
        )
    }
}
