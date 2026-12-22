package app.kiri.email.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.kiri.email.R
import app.kiri.email.ui.components.BackTopBar
import app.kiri.email.ui.components.ListRow
import app.kiri.email.ui.components.SEGMENT_GAP
import app.kiri.email.ui.components.segmentShape

/** The three protections built into Kiri, shown in one card opened from Settings. */
@Composable
fun SecurityDetailsScreen(onBack: () -> Unit) {
    Scaffold(topBar = { BackTopBar(stringResource(R.string.security_details_title), onBack = onBack) }) { padding ->
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = padding.calculateTopPadding() + 8.dp, bottom = padding.calculateBottomPadding() + 24.dp),
            verticalArrangement = Arrangement.spacedBy(SEGMENT_GAP),
        ) {
            item {
                ListRow(
                    icon = Icons.Outlined.Lock,
                    title = stringResource(R.string.security_storage_title),
                    summary = stringResource(R.string.security_storage_summary),
                    shape = segmentShape(0, 3),
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
            item {
                ListRow(
                    icon = Icons.Outlined.Code,
                    title = stringResource(R.string.security_html_title),
                    summary = stringResource(R.string.security_html_summary),
                    shape = segmentShape(1, 3),
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
            item {
                ListRow(
                    icon = Icons.Outlined.Lock,
                    title = stringResource(R.string.security_tls_title),
                    summary = stringResource(R.string.security_tls_summary),
                    shape = segmentShape(2, 3),
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
        }
    }
}
