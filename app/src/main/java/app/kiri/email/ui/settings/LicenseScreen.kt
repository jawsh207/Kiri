package app.kiri.email.ui.settings

import android.content.Context
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.kiri.email.R
import app.kiri.email.ui.components.BackTopBar
import app.kiri.email.ui.components.SectionHeader

/**
 * The app license and the third-party notices, read from the text files in assets/licenses
 * (copies of LICENSE and NOTICE).
 */
@Composable
fun LicenseScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val license = remember(context) { readAsset(context, "licenses/LICENSE.txt") }
    val notices = remember(context) { readAsset(context, "licenses/NOTICE.txt") }
    Scaffold(topBar = { BackTopBar(stringResource(R.string.license_title), onBack = onBack) }) { padding ->
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = padding.calculateTopPadding(), bottom = padding.calculateBottomPadding() + 24.dp),
        ) {
            item {
                SelectionContainer {
                    Text(
                        license ?: stringResource(R.string.license_missing),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = 24.dp),
                    )
                }
            }
            if (notices != null) {
                item { SectionHeader(stringResource(R.string.license_notices), start = 24.dp) }
                item {
                    SelectionContainer {
                        Text(
                            notices,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(horizontal = 24.dp),
                        )
                    }
                }
            }
        }
    }
}

private fun readAsset(context: Context, path: String): String? =
    runCatching { context.assets.open(path).bufferedReader().use { it.readText() } }.getOrNull()
