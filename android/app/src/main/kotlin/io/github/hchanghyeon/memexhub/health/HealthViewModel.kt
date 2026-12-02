package io.github.hchanghyeon.memexhub.health

import android.app.Application
import androidx.health.connect.client.permission.HealthPermission
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.hchanghyeon.memexhub.server.Delivery
import io.github.hchanghyeon.memexhub.server.Record
import io.github.hchanghyeon.memexhub.server.Records
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** A permission that only some Health Connect versions have. */
enum class Extra { Unsupported, Off, On }

data class HealthUi(
    val availability: Availability = Availability.Ready,
    val on: Boolean = false,
    val reads: Int = 0,
    val readsTotal: Int = HealthConnect.READS.size,
    val background: Extra = Extra.Unsupported,
    val history: Extra = Extra.Unsupported,
    val progress: HealthProgress = HealthProgress(),
    val last: Delivery? = null,
    val syncing: Boolean = false,
    val outcome: HealthSync.Outcome? = null,
) {
    val allowed get() = reads > 0
}

class HealthViewModel(app: Application) : AndroidViewModel(app) {
    private val records = Records(app)
    private val hc = HealthConnect(app)
    private val _state = MutableStateFlow(HealthUi())
    val state: StateFlow<HealthUi> = _state

    init {
        viewModelScope.launch {
            combine(records.enabled(Record.Health), records.last(Record.Health), HealthSync.progress(app)) { on, last, p -> Triple(on, last, p) }
                .collect { (on, last, p) -> _state.update { it.copy(on = on, last = last, progress = p) } }
        }
        refresh()
    }

    /** Permissions can change in Health Connect while the app is away: read them again on return. */
    fun refresh() {
        viewModelScope.launch {
            val availability = hc.availability
            if (availability != Availability.Ready) {
                _state.update { it.copy(availability = availability, reads = 0) }
                return@launch
            }
            val granted = runCatching { hc.granted() }.getOrDefault(emptySet())
            fun extra(supported: Boolean, permission: String) = when {
                !supported -> Extra.Unsupported
                permission in granted -> Extra.On
                else -> Extra.Off
            }
            val background = extra(hc.backgroundSupported, HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND)
            _state.update {
                it.copy(
                    availability = availability,
                    reads = HealthConnect.READS.values.count { p -> p in granted },
                    background = background,
                    history = extra(hc.historySupported, HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY),
                )
            }
            if (_state.value.on && background == Extra.On) HealthSync.schedule(getApplication()) else HealthSync.cancel(getApplication())
        }
    }

    fun toRequest(): Set<String> = if (hc.availability == Availability.Ready) hc.toRequest() else emptySet()

    /** After the permission screen: on only if at least one kind can be read, then send right away. */
    fun permissionsAnswered(granted: Set<String>) {
        viewModelScope.launch {
            val ok = HealthConnect.READS.values.any { it in granted }
            records.setEnabled(Record.Health, ok)
            refresh()
            if (ok) syncNow()
        }
    }

    fun turnOff() {
        viewModelScope.launch {
            records.setEnabled(Record.Health, false)
            HealthSync.cancel(getApplication())
            HealthSync.reset(getApplication())
        }
    }

    /** The app is open: read now (the only way without the background permission), at most every 15 minutes. */
    fun syncNow(minGapMs: Long = 0) {
        if (_state.value.syncing) return
        viewModelScope.launch {
            if (!records.isEnabled(Record.Health)) return@launch
            _state.update { it.copy(syncing = true) }
            val outcome = runCatching { HealthSync.run(getApplication(), minGapMs) }.getOrDefault(HealthSync.Outcome.Offline)
            _state.update { it.copy(syncing = false, outcome = outcome) }
        }
    }

    companion object {
        const val OPEN_GAP_MS = 15 * 60_000L
    }
}
