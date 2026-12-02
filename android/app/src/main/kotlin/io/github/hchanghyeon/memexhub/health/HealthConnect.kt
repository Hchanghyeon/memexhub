package io.github.hchanghyeon.memexhub.health

import android.content.Context
import android.content.Intent
import androidx.core.net.toUri
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.HealthConnectFeatures
import androidx.health.connect.client.aggregate.AggregateMetric
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.RestingHeartRateRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.WeightRecord
import androidx.health.connect.client.request.AggregateGroupByPeriodRequest
import androidx.health.connect.client.request.AggregateRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.Period
import java.time.ZoneId
import java.util.Locale
import kotlin.reflect.KClass

/** Is Health Connect on this phone, and can it be used yet. */
enum class Availability { Ready, NeedsUpdate, Missing }

/** The phone side of Health Connect: what is installed, which permissions there are, and reading. */
class HealthConnect(private val context: Context) {
    val availability: Availability
        get() = when (HealthConnectClient.getSdkStatus(context, PROVIDER)) {
            HealthConnectClient.SDK_AVAILABLE -> Availability.Ready
            HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED -> Availability.NeedsUpdate
            else -> Availability.Missing
        }

    private val client by lazy { HealthConnectClient.getOrCreate(context) }

    suspend fun granted(): Set<String> = client.permissionController.getGrantedPermissions()

    /** Background and history reading came in later Health Connect versions: ask only where they exist. */
    fun supports(feature: Int): Boolean =
        client.features.getFeatureStatus(feature) == HealthConnectFeatures.FEATURE_STATUS_AVAILABLE

    val backgroundSupported get() = supports(HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_IN_BACKGROUND)
    val historySupported get() = supports(HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_HISTORY)

    /** Everything to ask for at once: the reads, plus background and history where the phone has them. */
    fun toRequest(): Set<String> = buildSet {
        addAll(READS.values)
        if (backgroundSupported) add(HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND)
        if (historySupported) add(HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY)
    }

    /** Per-day totals for [from]..[to] in the phone's time zone; only the kinds the user allowed. */
    suspend fun days(from: LocalDate, to: LocalDate, granted: Set<String>): List<DayTotals> {
        val metrics = buildSet<AggregateMetric<*>> {
            if (READS.getValue(StepsRecord::class) in granted) add(StepsRecord.COUNT_TOTAL)
            if (READS.getValue(DistanceRecord::class) in granted) add(DistanceRecord.DISTANCE_TOTAL)
            if (READS.getValue(ActiveCaloriesBurnedRecord::class) in granted) add(ActiveCaloriesBurnedRecord.ACTIVE_CALORIES_TOTAL)
            if (READS.getValue(ExerciseSessionRecord::class) in granted) add(ExerciseSessionRecord.EXERCISE_DURATION_TOTAL)
            if (READS.getValue(HeartRateRecord::class) in granted) add(HeartRateRecord.BPM_AVG)
            if (READS.getValue(RestingHeartRateRecord::class) in granted) add(RestingHeartRateRecord.BPM_AVG)
            if (READS.getValue(WeightRecord::class) in granted) add(WeightRecord.WEIGHT_AVG)
        }
        if (metrics.isEmpty()) return emptyList()
        val groups = client.aggregateGroupByPeriod(
            AggregateGroupByPeriodRequest(
                metrics = metrics,
                timeRangeFilter = TimeRangeFilter.between(from.atStartOfDay(), to.plusDays(1).atStartOfDay()),
                timeRangeSlicer = Period.ofDays(1),
            ),
        )
        return groups.map { g ->
            val r = g.result
            DayTotals(
                date = g.startTime.toLocalDate(),
                steps = r[StepsRecord.COUNT_TOTAL],
                distanceKm = r[DistanceRecord.DISTANCE_TOTAL]?.inKilometers,
                activeKcal = r[ActiveCaloriesBurnedRecord.ACTIVE_CALORIES_TOTAL]?.inKilocalories,
                exerciseMin = r[ExerciseSessionRecord.EXERCISE_DURATION_TOTAL]?.let { it.seconds / 60.0 },
                avgHr = r[HeartRateRecord.BPM_AVG],
                restingHr = r[RestingHeartRateRecord.BPM_AVG],
                weightKg = r[WeightRecord.WEIGHT_AVG]?.inKilograms,
            )
        }.filterNot { it.empty }
    }

    /** Sleep sessions that ended within [from]..[to]: a night belongs to the day you woke up. */
    suspend fun sleep(from: LocalDate, to: LocalDate, zone: ZoneId, granted: Set<String>): List<SleepNight> {
        if (READS.getValue(SleepSessionRecord::class) !in granted) return emptyList()
        // Start the read a day early so a night that began before [from] is still found by its end.
        val start = from.minusDays(1).atStartOfDay(zone).toInstant()
        val end = to.plusDays(1).atStartOfDay(zone).toInstant()
        return readAll(SleepSessionRecord::class, start, end)
            .filter { !it.endTime.isBefore(from.atStartOfDay(zone).toInstant()) && it.endTime.isBefore(end) }
            .map(::night)
    }

    suspend fun workouts(from: LocalDate, to: LocalDate, zone: ZoneId, granted: Set<String>): List<Workout> {
        if (READS.getValue(ExerciseSessionRecord::class) !in granted) return emptyList()
        val kcal = READS.getValue(ActiveCaloriesBurnedRecord::class) in granted
        val korean = Locale.getDefault().language == "ko"
        return readAll(ExerciseSessionRecord::class, from.atStartOfDay(zone).toInstant(), to.plusDays(1).atStartOfDay(zone).toInstant())
            .take(MAX_WORKOUTS)
            .map { s ->
                val burned = if (kcal) {
                    runCatching {
                        client.aggregate(AggregateRequest(setOf(ActiveCaloriesBurnedRecord.ACTIVE_CALORIES_TOTAL), TimeRangeFilter.between(s.startTime, s.endTime)))[ActiveCaloriesBurnedRecord.ACTIVE_CALORIES_TOTAL]?.inKilocalories
                    }.getOrNull()
                } else null
                Workout(WorkoutNames.of(s.exerciseType, s.title, korean), s.startTime, s.endTime, burned, titled = !s.title.isNullOrBlank())
            }
    }

    private suspend fun <T : Record> readAll(type: KClass<T>, start: Instant, end: Instant): List<T> {
        val out = mutableListOf<T>()
        var page: String? = null
        do {
            val res = client.readRecords(ReadRecordsRequest(type, TimeRangeFilter.between(start, end), pageToken = page))
            out += res.records
            page = res.pageToken
        } while (page != null && out.size < MAX_RECORDS)
        return out
    }

    companion object {
        const val PROVIDER = "com.google.android.apps.healthdata"
        private const val MAX_RECORDS = 5_000
        private const val MAX_WORKOUTS = 200

        val READS: Map<KClass<out Record>, String> = listOf(
            StepsRecord::class, DistanceRecord::class, ActiveCaloriesBurnedRecord::class, ExerciseSessionRecord::class,
            SleepSessionRecord::class, HeartRateRecord::class, RestingHeartRateRecord::class, WeightRecord::class,
        ).associateWith { HealthPermission.getReadPermission(it) }

        /** The Play Store page that installs or updates Health Connect (Android 13 and older). */
        fun installIntent(): Intent =
            Intent(Intent.ACTION_VIEW, "market://details?id=$PROVIDER&url=healthconnect%3A%2F%2Fonboarding".toUri())
                .setPackage("com.android.vending")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        /** Health Connect's own screen, where permissions and data can be checked or taken back. */
        fun manageIntent(context: Context): Intent =
            HealthConnectClient.getHealthConnectManageDataIntent(context).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        /** Stage minutes from Health Connect's sleep stages; no stages means the whole session was sleep. */
        fun night(s: SleepSessionRecord): SleepNight {
            if (s.stages.isEmpty()) return SleepNight(s.startTime, s.endTime, Duration.between(s.startTime, s.endTime).seconds / 60.0)
            fun sum(vararg kinds: Int) = s.stages.filter { it.stage in kinds }.sumOf { Duration.between(it.startTime, it.endTime).seconds / 60.0 }
            val deep = sum(SleepSessionRecord.STAGE_TYPE_DEEP)
            val rem = sum(SleepSessionRecord.STAGE_TYPE_REM)
            val light = sum(SleepSessionRecord.STAGE_TYPE_LIGHT)
            val plain = sum(SleepSessionRecord.STAGE_TYPE_SLEEPING, SleepSessionRecord.STAGE_TYPE_UNKNOWN)
            val awake = sum(SleepSessionRecord.STAGE_TYPE_AWAKE, SleepSessionRecord.STAGE_TYPE_AWAKE_IN_BED)
            return SleepNight(s.startTime, s.endTime, deep + rem + light + plain, deep, rem, light, awake)
        }
    }
}
