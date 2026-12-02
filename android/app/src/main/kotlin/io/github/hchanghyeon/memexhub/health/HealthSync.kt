package io.github.hchanghyeon.memexhub.health

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import androidx.health.connect.client.permission.HealthPermission
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.github.hchanghyeon.memexhub.server.IngestClient
import io.github.hchanghyeon.memexhub.server.Record
import io.github.hchanghyeon.memexhub.server.Records
import io.github.hchanghyeon.memexhub.server.Server
import io.github.hchanghyeon.memexhub.server.ServerConfig
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.TimeUnit

/** What the health screen shows about sending: the cursor, counts, and days Health Connect would not give. */
data class HealthProgress(
    val sentAt: Long? = null,
    val checkedAt: Long? = null,
    val lastDays: Int = 0,
    val totalDays: Int = 0,
    val missedFrom: LocalDate? = null,
    val missedTo: LocalDate? = null,
)

private val Context.healthStore by preferencesDataStore("health")

private object K {
    val sentAt = longPreferencesKey("sent_at")
    val checkedAt = longPreferencesKey("checked_at")
    val firstGrant = longPreferencesKey("first_grant")
    val lastDays = intPreferencesKey("last_days")
    val totalDays = intPreferencesKey("total_days")
    val missedFrom = longPreferencesKey("missed_from")
    val missedTo = longPreferencesKey("missed_to")
}

/**
 * Reads Health Connect from the day before the last send up to now and posts whole days to
 * `/ingest/health`, a week per request. The cursor only moves once every request went through,
 * so a failed run is simply read again next time.
 */
object HealthSync {
    enum class Outcome { Sent, NothingNew, NoPermission, Unavailable, Offline, Refused }

    private val running = Mutex()

    fun progress(context: Context): Flow<HealthProgress> = context.applicationContext.healthStore.data.map { p ->
        HealthProgress(
            sentAt = p[K.sentAt],
            checkedAt = p[K.checkedAt],
            lastDays = p[K.lastDays] ?: 0,
            totalDays = p[K.totalDays] ?: 0,
            missedFrom = p[K.missedFrom]?.let(LocalDate::ofEpochDay),
            missedTo = p[K.missedTo]?.let(LocalDate::ofEpochDay),
        )
    }

    /** Opening the app reads too, but not more than every [minGapMs]; a worker run passes 0. */
    suspend fun run(context: Context, minGapMs: Long = 0): Outcome = running.withLock {
        val ctx = context.applicationContext
        val store = ctx.healthStore
        val prefs = store.data.first()
        val started = System.currentTimeMillis()
        if (minGapMs > 0 && (prefs[K.checkedAt] ?: 0) > started - minGapMs) return Outcome.NothingNew
        val server = ServerConfig(ctx).server.first() ?: return Outcome.Refused
        val hc = HealthConnect(ctx)
        if (hc.availability != Availability.Ready) return Outcome.Unavailable
        val granted = runCatching { hc.granted() }.getOrElse { return Outcome.Unavailable }
        if (HealthConnect.READS.values.none { it in granted }) return Outcome.NoPermission

        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val firstGrant = prefs[K.firstGrant]?.let(LocalDate::ofEpochDay) ?: today.also { d -> store.edit { it[K.firstGrant] = d.toEpochDay() } }
        val lastSent = prefs[K.sentAt]?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() }
        val client = IngestClient(server)
        val serverLast = if (lastSent == null) serverLastHealth(client, zone) else null
        val plan = HealthWindow.plan(today, lastSent, serverLast, HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY in granted, firstGrant)

        var days = 0
        for ((from, to) in HealthWindow.chunks(plan.from, plan.to)) {
            val body = runCatching {
                val totals = hc.days(from, to, granted)
                val sleep = hc.sleep(from, to, zone, granted)
                val workouts = hc.workouts(from, to, zone, granted)
                days += (totals.map { it.date } + sleep.map { it.end.atZone(zone).toLocalDate() } + workouts.map { it.start.atZone(zone).toLocalDate() }).toSet().size
                HealthBody.json(totals, sleep, workouts, zone)
            }.getOrElse { return Outcome.NoPermission } ?: continue
            val code = runCatching { client.post(PATH, body) }.getOrNull() ?: return Outcome.Offline
            if (code !in 200..299) {
                Records(ctx).delivered(Record.Health, code)
                return if (code == 429 || code >= 500) Outcome.Offline else Outcome.Refused
            }
        }
        store.edit {
            it[K.checkedAt] = started
            it[K.sentAt] = started
            if (days > 0) {
                it[K.lastDays] = days
                it[K.totalDays] = (it[K.totalDays] ?: 0) + days
            }
            if (lastSent == null) {
                plan.missedFrom?.let { d -> it[K.missedFrom] = d.toEpochDay() } ?: it.remove(K.missedFrom)
                plan.missedTo?.let { d -> it[K.missedTo] = d.toEpochDay() } ?: it.remove(K.missedTo)
            }
        }
        if (days == 0) return Outcome.NothingNew
        Records(ctx).delivered(Record.Health, 200, started)
        return Outcome.Sent
    }

    /** Turning health off forgets the cursor, so turning it on again fills the gap once more. */
    suspend fun reset(context: Context) {
        context.applicationContext.healthStore.edit { it.clear() }
    }

    /** When the server last got health records (only known while it counts as stopped). */
    private suspend fun serverLastHealth(client: IngestClient, zone: ZoneId): LocalDate? = runCatching {
        val (code, body) = client.get("/ingest/status")
        if (code !in 200..299) return null
        val stale = JSONObject(body).optJSONArray("stale") ?: return null
        (0 until stale.length()).map { stale.getJSONObject(it) }
            .firstOrNull { it.optString("source") == "health" }
            ?.optString("last")?.takeIf { it.isNotEmpty() }
            ?.let { Instant.parse(it).atZone(zone).toLocalDate() }
    }.getOrNull()

    const val PATH = "/ingest/health"
    private const val WORK = "health"

    /** Hourly reading while the app is closed: only with Health Connect's background permission. */
    fun schedule(context: Context) {
        val work = PeriodicWorkRequestBuilder<HealthWorker>(1, TimeUnit.HOURS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.KEEP, work)
    }

    fun cancel(context: Context) = WorkManager.getInstance(context).cancelUniqueWork(WORK)
}

class HealthWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        if (!Records(applicationContext).isEnabled(Record.Health)) return Result.success()
        return when (HealthSync.run(applicationContext)) {
            HealthSync.Outcome.Offline -> Result.retry()
            else -> Result.success()
        }
    }
}
