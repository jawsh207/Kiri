package app.kiri.email.ui

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.ContextWrapper
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import app.kiri.email.R
import app.kiri.email.data.SecureStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.crypto.Cipher

/** Finds the Activity that owns a Compose context, so a system prompt can attach to it. */
internal fun Context.findActivity(): Activity? {
    var current: Context? = this
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return null
}

/** True when the phone has a PIN, pattern, password or fingerprint that can open app lock. */
internal fun Context.hasSecureScreenLock(): Boolean {
    val keyguard = getSystemService(KeyguardManager::class.java) ?: return false
    return keyguard.isDeviceSecure
}

/**
 * Shows Android's screen lock or fingerprint prompt for [cipher]. [onResult] gets the
 * authorized cipher on success, or null when the user cancels or the check fails.
 */
internal fun authenticateWithDeviceLock(
    activity: Activity,
    title: String,
    subtitle: String,
    cipher: Cipher,
    onResult: (Cipher?) -> Unit,
) {
    val executor = ContextCompat.getMainExecutor(activity)
    val callback = object : BiometricPrompt.AuthenticationCallback() {
        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
            onResult(result.cryptoObject?.cipher)
        }

        override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
            onResult(null)
        }
    }
    val prompt = BiometricPrompt.Builder(activity)
        .setTitle(title)
        .setSubtitle(subtitle)
        .setAllowedAuthenticators(
            BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL,
        )
        .build()
    try {
        prompt.authenticate(BiometricPrompt.CryptoObject(cipher), CancellationSignal(), executor, callback)
    } catch (_: Exception) {
        onResult(null)
    }
}

/**
 * Covers the app while app lock is on and the vault is closed. The phone's screen lock or
 * fingerprint opens the Keystore key; without it no saved mail can be shown or synced.
 */
@Composable
fun AppLockScreen(secrets: SecureStore) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    fun unlock() {
        if (busy) return
        val host = activity ?: return
        if (!context.hasSecureScreenLock()) {
            error = context.getString(R.string.lock_no_screen_lock)
            return
        }
        busy = true
        error = null
        scope.launch {
            val cipher = withContext(Dispatchers.IO) {
                runCatching { secrets.newLockUnlockCipher() }.getOrNull()
            }
            if (cipher == null) {
                busy = false
                error = context.getString(R.string.lock_failed_body)
                return@launch
            }
            authenticateWithDeviceLock(
                activity = host,
                title = context.getString(R.string.lock_prompt_title),
                subtitle = context.getString(R.string.lock_prompt_subtitle),
                cipher = cipher,
            ) { unlockedCipher ->
                if (unlockedCipher == null) {
                    busy = false
                    return@authenticateWithDeviceLock
                }
                scope.launch {
                    val ok = withContext(Dispatchers.IO) {
                        runCatching {
                            secrets.unlockWith(unlockedCipher)
                            true
                        }.getOrDefault(false)
                    }
                    busy = false
                    if (!ok) error = context.getString(R.string.lock_failed_body)
                }
            }
        }
    }

    LaunchedEffect(Unit) { unlock() }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            Modifier.fillMaxSize().navigationBarsPadding().padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Box(
                Modifier.size(96.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Outlined.Lock,
                    null,
                    Modifier.size(44.dp),
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                )
            }
            Spacer(Modifier.height(28.dp))
            Text(stringResource(R.string.lock_title), style = MaterialTheme.typography.headlineMedium, textAlign = TextAlign.Center)
            Spacer(Modifier.height(12.dp))
            Text(
                stringResource(R.string.lock_body),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.widthIn(max = 480.dp),
            )
            val message = error
            if (message != null) {
                Spacer(Modifier.height(16.dp))
                Text(
                    message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.widthIn(max = 480.dp),
                )
            }
            Spacer(Modifier.height(32.dp))
            Button(
                onClick = { unlock() },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().widthIn(max = 480.dp).heightIn(min = 56.dp),
            ) {
                if (busy) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = LocalContentColor.current)
                } else {
                    Text(stringResource(R.string.lock_unlock), style = MaterialTheme.typography.titleMedium)
                }
            }
        }
    }
}
