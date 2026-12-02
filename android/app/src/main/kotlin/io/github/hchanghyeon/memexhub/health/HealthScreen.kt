package io.github.hchanghyeon.memexhub.health

import android.os.Build
import android.os.Bundle
import android.text.format.DateUtils
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.health.connect.client.PermissionController
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.hchanghyeon.memexhub.R
import io.github.hchanghyeon.memexhub.ui.theme.MemexhubTheme
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/** The Records → Health screen with Health Connect's permission screen wired in. */
@Composable
fun HealthRoute(modifier: Modifier = Modifier, vm: HealthViewModel = viewModel()) {
    val state by vm.state.collectAsState()
    val context = LocalContext.current
    val ask = rememberLauncherForActivityResult(PermissionController.createRequestPermissionResultContract()) { vm.permissionsAnswered(it) }
    LifecycleResumeEffect(Unit) {
        vm.refresh()
        onPauseOrDispose {}
    }
    HealthPanel(
        state,
        modifier = modifier,
        onToggle = { want ->
            if (!want) vm.turnOff() else vm.toRequest().takeIf { it.isNotEmpty() }?.let { ask.launch(it) }
        },
        onAsk = { vm.toRequest().takeIf { it.isNotEmpty() }?.let { ask.launch(it) } },
        onManage = { runCatching { context.startActivity(HealthConnect.manageIntent(context)) } },
        onInstall = { runCatching { context.startActivity(HealthConnect.installIntent()) } },
        onSync = { vm.syncNow() },
    )
}

/** Stateless, so screenshots can show every case. */
@Composable
fun HealthPanel(
    s: HealthUi,
    modifier: Modifier = Modifier,
    onToggle: (Boolean) -> Unit = {},
    onAsk: () -> Unit = {},
    onManage: () -> Unit = {},
    onInstall: () -> Unit = {},
    onSync: () -> Unit = {},
) {
    val sub = MaterialTheme.colorScheme.onSurfaceVariant
    Column(
        modifier.fillMaxHeight().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Icon(Icons.Filled.Favorite, null, tint = MaterialTheme.colorScheme.primary)
        Text(stringResource(R.string.feature_health), style = MaterialTheme.typography.titleLarge)
        Text(stringResource(R.string.feature_health_body))

        if (s.availability != Availability.Ready) {
            Text(
                stringResource(if (s.availability == Availability.NeedsUpdate) R.string.health_needs_update else R.string.health_missing),
                color = MaterialTheme.colorScheme.error,
            )
            // Android 14+ has Health Connect built in; before that it is an app from the Play Store.
            if (s.availability == Availability.NeedsUpdate || Build.VERSION.SDK_INT < 34) {
                OutlinedButton(onClick = onInstall) { Text(stringResource(R.string.health_install)) }
            }
            Text(stringResource(R.string.health_privacy), style = MaterialTheme.typography.bodySmall, color = sub)
            return@Column
        }

        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.record_send), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            Switch(checked = s.on && s.allowed, onCheckedChange = onToggle)
        }
        if (s.on && !s.allowed) {
            Text(stringResource(R.string.health_no_permission), color = MaterialTheme.colorScheme.error)
            OutlinedButton(onClick = onAsk) { Text(stringResource(R.string.health_ask)) }
        }

        if (s.on && s.allowed) {
            Line(stringResource(R.string.health_reads), stringResource(R.string.health_reads_value, s.reads, s.readsTotal), warn = s.reads < s.readsTotal)
            Line(
                stringResource(R.string.health_background),
                stringResource(
                    when (s.background) {
                        Extra.On -> R.string.health_background_on
                        Extra.Off -> R.string.health_background_off
                        Extra.Unsupported -> R.string.health_background_unsupported
                    },
                ),
                warn = s.background != Extra.On,
            )
            Line(
                stringResource(R.string.health_history),
                stringResource(if (s.history == Extra.On) R.string.health_history_on else R.string.health_history_30),
                warn = s.history != Extra.On,
            )
            val from = s.progress.missedFrom
            val to = s.progress.missedTo
            if (from != null && to != null) {
                Text(stringResource(R.string.health_missed, day(from), day(to)), color = MaterialTheme.colorScheme.error)
            }
            if (s.reads < s.readsTotal || s.background == Extra.Off || s.history == Extra.Off) {
                OutlinedButton(onClick = onAsk) { Text(stringResource(R.string.health_ask)) }
            }

            val context = LocalContext.current
            Line(
                stringResource(R.string.health_sent),
                s.progress.sentAt?.let { DateUtils.formatDateTime(context, it, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH) }
                    ?: stringResource(R.string.record_never),
            )
            if (s.progress.totalDays > 0) {
                Line(stringResource(R.string.health_count), stringResource(R.string.health_count_value, s.progress.lastDays, s.progress.totalDays))
            }
            val last = s.last
            if (last != null && !last.ok) {
                Text(stringResource(R.string.health_failed, last.code), color = MaterialTheme.colorScheme.error)
            }
            outcomeText(s.outcome)?.let { Text(it, color = sub) }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = onSync, enabled = !s.syncing) {
                    Text(stringResource(if (s.syncing) R.string.health_syncing else R.string.health_sync))
                }
                OutlinedButton(onClick = onManage) { Text(stringResource(R.string.health_manage)) }
            }
        }
        Text(stringResource(R.string.health_privacy), style = MaterialTheme.typography.bodySmall, color = sub)
    }
}

@Composable
private fun Line(label: String, value: String, warn: Boolean = false) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(label, Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, color = if (warn) MaterialTheme.colorScheme.onSurfaceVariant else Color.Unspecified)
    }
}

@Composable
private fun outcomeText(o: HealthSync.Outcome?): String? = when (o) {
    HealthSync.Outcome.NothingNew -> stringResource(R.string.health_outcome_nothing)
    HealthSync.Outcome.Offline -> stringResource(R.string.health_outcome_offline)
    HealthSync.Outcome.NoPermission -> stringResource(R.string.health_no_permission)
    else -> null
}

private fun day(d: LocalDate): String = d.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM))

/**
 * Health Connect opens this from its permission screen ("why does this app want it") and from
 * Settings → privacy → permission usage. It only says what is read and where it goes.
 */
class HealthPrivacyActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MemexhubTheme {
                Surface(Modifier.fillMaxSize()) {
                    Column(
                        Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp).widthIn(max = 560.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        Text(stringResource(R.string.health_why_title), style = MaterialTheme.typography.titleLarge)
                        Text(stringResource(R.string.health_why_body))
                        Text(stringResource(R.string.health_privacy), color = MaterialTheme.colorScheme.onSurfaceVariant)
                        OutlinedButton(onClick = { finish() }) { Text(stringResource(R.string.health_why_close)) }
                    }
                }
            }
        }
    }
}
