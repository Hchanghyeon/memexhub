package io.github.hchanghyeon.memexhub.health

import androidx.health.connect.client.records.ExerciseSessionRecord
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

/**
 * What Health Connect gave for one day, already summed or averaged on the phone. The server keeps
 * the last value per day and key, so the phone always sends whole days, never a part of one.
 */
data class DayTotals(
    val date: LocalDate,
    val steps: Long? = null,
    val distanceKm: Double? = null,
    val activeKcal: Double? = null,
    val exerciseMin: Double? = null,
    val avgHr: Long? = null,
    val restingHr: Long? = null,
    val weightKg: Double? = null,
) {
    val empty get() = listOf(steps, distanceKm, activeKcal, exerciseMin, avgHr, restingHr, weightKg).all { it == null }
}

/** One night (or nap). Stages in minutes; with no stages, the whole session counts as asleep. */
data class SleepNight(
    val start: Instant,
    val end: Instant,
    val asleepMin: Double,
    val deepMin: Double = 0.0,
    val remMin: Double = 0.0,
    val lightMin: Double = 0.0,
    val awakeMin: Double = 0.0,
)

/** [titled]: the app that wrote it gave it a name (a running app's "Morning run"), not only a type. */
data class Workout(val name: String, val start: Instant, val end: Instant, val kcal: Double? = null, val titled: Boolean = false)

/**
 * The same run is often written by two apps (Samsung Health and a running app). Sessions that
 * overlap for at least half of the shorter one count as one; the named one wins, then the one
 * with calories, then the longer one.
 */
object Workouts {
    fun distinct(list: List<Workout>): List<Workout> {
        val ranked = list.sortedWith(
            compareByDescending<Workout> { it.titled }
                .thenByDescending { it.kcal != null }
                .thenByDescending { Duration.between(it.start, it.end) },
        )
        val kept = mutableListOf<Workout>()
        for (w in ranked) if (kept.none { same(it, w) }) kept += w
        return kept.sortedBy { it.start }
    }

    private fun same(a: Workout, b: Workout): Boolean {
        val overlap = Duration.between(maxOf(a.start, b.start), minOf(a.end, b.end))
        if (overlap.isNegative || overlap.isZero) return false
        val shorter = minOf(Duration.between(a.start, a.end), Duration.between(b.start, b.end))
        return overlap.multipliedBy(2) >= shorter
    }
}

/**
 * Turns Health Connect data into the body `/ingest/health` already takes from the Health Auto
 * Export app: `{ data: { metrics: [...], workouts: [...] } }`. Sums are sent as one value per day, so
 * the server's per-day sum or average is that value. Sleep goes as one summary per session; the
 * server files it under the day it ended and keeps the longest.
 */
object HealthBody {
    /** Days per request: about 7 nights of sleep and workouts stay far below the server's 512 KB. */
    const val DAYS_PER_POST = 7

    fun json(days: List<DayTotals>, sleep: List<SleepNight>, workouts: List<Workout>, zone: ZoneId): String? {
        val metrics = buildList {
            metric("step_count", "count", days) { it.steps?.toDouble() }?.let(::add)
            metric("walking_running_distance", "km", days) { it.distanceKm }?.let(::add)
            metric("active_energy", "kcal", days) { it.activeKcal }?.let(::add)
            metric("apple_exercise_time", "min", days) { it.exerciseMin }?.let(::add)
            metric("heart_rate", "count/min", days) { it.avgHr?.toDouble() }?.let(::add)
            metric("resting_heart_rate", "count/min", days) { it.restingHr?.toDouble() }?.let(::add)
            metric("weight_body_mass", "kg", days) { it.weightKg }?.let(::add)
            if (sleep.isNotEmpty()) add(sleepMetric(sleep, zone))
        }
        if (metrics.isEmpty() && workouts.isEmpty()) return null
        val ws = Workouts.distinct(workouts).joinToString(",") { w ->
            val min = Duration.between(w.start, w.end).seconds / 60.0
            val kcal = w.kcal?.let { ""","activeEnergyBurned":{"qty":${n(it)},"units":"kcal"}""" }.orEmpty()
            """{"name":${str(w.name)},"start":${str(time(w.start, zone))},"end":${str(time(w.end, zone))},"duration":${n(min)}$kcal}"""
        }
        return """{"data":{"metrics":[${metrics.joinToString(",")}],"workouts":[$ws]}}"""
    }

    private fun metric(name: String, units: String, days: List<DayTotals>, value: (DayTotals) -> Double?): String? {
        val rows = days.mapNotNull { d -> value(d)?.takeIf { it.isFinite() }?.let { """{"date":"${d.date}","qty":${n(it)}}""" } }
        if (rows.isEmpty()) return null
        return """{"name":"$name","units":"$units","data":[${rows.joinToString(",")}]}"""
    }

    private fun sleepMetric(nights: List<SleepNight>, zone: ZoneId): String {
        val h = { m: Double -> n(m / 60.0) }
        val rows = nights.sortedBy { it.end }.joinToString(",") { s ->
            val stages = listOfNotNull(
                s.deepMin.takeIf { it > 0 }?.let { ""","deep":${h(it)}""" },
                s.remMin.takeIf { it > 0 }?.let { ""","rem":${h(it)}""" },
                s.lightMin.takeIf { it > 0 }?.let { ""","core":${h(it)}""" },
                s.awakeMin.takeIf { it > 0 }?.let { ""","awake":${h(it)}""" },
            ).joinToString("")
            """{"sleepStart":${str(time(s.start, zone))},"sleepEnd":${str(time(s.end, zone))},"totalSleep":${h(s.asleepMin)}$stages}"""
        }
        return """{"name":"sleep_analysis","units":"hr","data":[$rows]}"""
    }

    private val stamp = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX")
    private fun time(t: Instant, zone: ZoneId) = stamp.format(t.truncatedTo(ChronoUnit.SECONDS).atZone(zone))

    /** Two decimals, no exponent: the server rounds to two anyway. */
    private fun n(v: Double): String = java.math.BigDecimal(v).setScale(2, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()

    private fun str(s: String): String = buildString {
        append('"')
        for (c in s) when {
            c == '"' -> append("\\\"")
            c == '\\' -> append("\\\\")
            c < ' ' -> append(String.format("\\u%04x", c.code))
            else -> append(c)
        }
        append('"')
    }
}

/**
 * Which days to read. Each run re-reads from the day before the last send (sleep and late watch
 * syncs land hours after the fact) to today. The first run tries to fill the gap since the
 * server last heard about health; without the history permission Health Connect only gives 30 days.
 */
object HealthWindow {
    /** Health Connect's limit for data other apps wrote, counted from the first grant. */
    const val FREE_DAYS = 30L

    /** Never reach back further than this on a first run, whatever the server says. */
    const val MAX_BACKFILL_DAYS = 400L

    data class Plan(val from: LocalDate, val to: LocalDate, val missedFrom: LocalDate? = null, val missedTo: LocalDate? = null)

    fun plan(today: LocalDate, lastSent: LocalDate?, serverLast: LocalDate?, history: Boolean, firstGrant: LocalDate = today): Plan {
        if (lastSent != null) return Plan(minOf(lastSent.minusDays(1), today), today)
        val wanted = (serverLast ?: today.minusDays(FREE_DAYS)).coerceIn(today.minusDays(MAX_BACKFILL_DAYS), today)
        if (history) return Plan(wanted, today)
        val limit = firstGrant.minusDays(FREE_DAYS)
        return if (wanted < limit) Plan(limit, today, missedFrom = wanted, missedTo = limit.minusDays(1)) else Plan(wanted, today)
    }

    /** [from, to] split into chunks of [size] days, oldest first. */
    fun chunks(from: LocalDate, to: LocalDate, size: Int = HealthBody.DAYS_PER_POST): List<Pair<LocalDate, LocalDate>> {
        val out = mutableListOf<Pair<LocalDate, LocalDate>>()
        var d = from
        while (!d.isAfter(to)) {
            val end = minOf(d.plusDays(size - 1L), to)
            out += d to end
            d = end.plusDays(1)
        }
        return out
    }
}

/** Exercise types worth naming; the rest go by the session title or "운동" / "Workout". */
object WorkoutNames {
    private val names: Map<Int, Pair<String, String>> = with(ExerciseSessionRecord) {
        mapOf(
            EXERCISE_TYPE_WALKING to ("걷기" to "Walking"),
            EXERCISE_TYPE_RUNNING to ("달리기" to "Running"),
            EXERCISE_TYPE_RUNNING_TREADMILL to ("러닝머신" to "Treadmill"),
            EXERCISE_TYPE_BIKING to ("자전거" to "Cycling"),
            EXERCISE_TYPE_BIKING_STATIONARY to ("실내 자전거" to "Indoor cycling"),
            EXERCISE_TYPE_HIKING to ("하이킹" to "Hiking"),
            EXERCISE_TYPE_SWIMMING_POOL to ("수영" to "Swimming"),
            EXERCISE_TYPE_SWIMMING_OPEN_WATER to ("수영" to "Swimming"),
            EXERCISE_TYPE_STRENGTH_TRAINING to ("근력 운동" to "Strength"),
            EXERCISE_TYPE_WEIGHTLIFTING to ("웨이트" to "Weightlifting"),
            EXERCISE_TYPE_YOGA to ("요가" to "Yoga"),
            EXERCISE_TYPE_PILATES to ("필라테스" to "Pilates"),
            EXERCISE_TYPE_ELLIPTICAL to ("일립티컬" to "Elliptical"),
            EXERCISE_TYPE_ROWING_MACHINE to ("로잉 머신" to "Rowing machine"),
            EXERCISE_TYPE_STAIR_CLIMBING to ("계단 오르기" to "Stair climbing"),
            EXERCISE_TYPE_HIGH_INTENSITY_INTERVAL_TRAINING to ("인터벌 운동" to "Interval training"),
            EXERCISE_TYPE_BADMINTON to ("배드민턴" to "Badminton"),
            EXERCISE_TYPE_TENNIS to ("테니스" to "Tennis"),
            EXERCISE_TYPE_SOCCER to ("축구" to "Soccer"),
            EXERCISE_TYPE_BASKETBALL to ("농구" to "Basketball"),
            EXERCISE_TYPE_STRETCHING to ("스트레칭" to "Stretching"),
        )
    }

    fun of(type: Int, title: String?, korean: Boolean): String =
        title?.trim()?.takeIf { it.isNotEmpty() }?.take(30)
            ?: names[type]?.let { if (korean) it.first else it.second }
            ?: if (korean) "운동" else "Workout"
}
