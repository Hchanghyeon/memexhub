package io.github.hchanghyeon.memexhub

import io.github.hchanghyeon.memexhub.health.DayTotals
import io.github.hchanghyeon.memexhub.health.HealthBody
import io.github.hchanghyeon.memexhub.health.HealthWindow
import io.github.hchanghyeon.memexhub.health.SleepNight
import io.github.hchanghyeon.memexhub.health.Workout
import io.github.hchanghyeon.memexhub.health.WorkoutNames
import io.github.hchanghyeon.memexhub.health.Workouts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

class HealthBodyTest {
    private val seoul = ZoneId.of("Asia/Seoul")
    private fun at(y: Int, m: Int, d: Int, h: Int, mi: Int) = ZonedDateTime.of(y, m, d, h, mi, 0, 0, seoul).toInstant()

    @Test
    fun daysGoAsHealthAutoExportMetrics() {
        val json = HealthBody.json(
            listOf(
                DayTotals(LocalDate.of(2026, 10, 18), steps = 8240, distanceKm = 6.123, activeKcal = 312.456, avgHr = 74, weightKg = 70.25),
                DayTotals(LocalDate.of(2026, 10, 19), steps = 1200),
            ),
            emptyList(), emptyList(), seoul,
        )!!
        assertTrue(json.startsWith("""{"data":{"metrics":["""))
        assertTrue(json.contains("""{"name":"step_count","units":"count","data":[{"date":"2026-10-18","qty":8240},{"date":"2026-10-19","qty":1200}]}"""))
        assertTrue(json.contains("""{"name":"walking_running_distance","units":"km","data":[{"date":"2026-10-18","qty":6.12}]}"""))
        assertTrue(json.contains("""{"name":"active_energy","units":"kcal","data":[{"date":"2026-10-18","qty":312.46}]}"""))
        assertTrue(json.contains("""{"name":"heart_rate","units":"count/min","data":[{"date":"2026-10-18","qty":74}]}"""))
        assertTrue(json.contains("""{"name":"weight_body_mass","units":"kg","data":[{"date":"2026-10-18","qty":70.25}]}"""))
        // Kinds with no value are left out, not sent as zero.
        assertTrue(!json.contains("resting_heart_rate"))
        assertTrue(json.endsWith(""""workouts":[]}}"""))
    }

    @Test
    fun sleepGoesAsOneSummaryPerNightInHours() {
        val night = SleepNight(at(2026, 10, 18, 23, 40), at(2026, 10, 19, 7, 10), asleepMin = 420.0, deepMin = 60.0, remMin = 90.0, lightMin = 270.0, awakeMin = 30.0)
        val json = HealthBody.json(emptyList(), listOf(night), emptyList(), seoul)!!
        assertTrue(json.contains("""{"name":"sleep_analysis","units":"hr","data":[{"sleepStart":"2026-10-18T23:40:00+09:00","sleepEnd":"2026-10-19T07:10:00+09:00","totalSleep":7,"deep":1,"rem":1.5,"core":4.5,"awake":0.5}]}"""))
    }

    @Test
    fun sleepWithoutStagesSendsOnlyTheTotal() {
        val night = SleepNight(at(2026, 10, 18, 23, 0), at(2026, 10, 19, 6, 30), asleepMin = 450.0)
        val json = HealthBody.json(emptyList(), listOf(night), emptyList(), seoul)!!
        assertTrue(json.contains(""""totalSleep":7.5}"""))
    }

    @Test
    fun workoutsCarryMinutesAndCalories() {
        val json = HealthBody.json(
            emptyList(), emptyList(),
            listOf(
                Workout("러닝 \"아침\"", at(2026, 10, 19, 7, 0), at(2026, 10, 19, 7, 32), kcal = 280.4),
                Workout("걷기", at(2026, 10, 19, 6, 0), at(2026, 10, 19, 6, 20)),
            ),
            seoul,
        )!!
        assertTrue(json.contains(""""metrics":[]"""))
        // Oldest first; quotes escaped.
        assertTrue(json.contains("""{"name":"걷기","start":"2026-10-19T06:00:00+09:00","end":"2026-10-19T06:20:00+09:00","duration":20}"""))
        assertTrue(json.contains("""{"name":"러닝 \"아침\"","start":"2026-10-19T07:00:00+09:00","end":"2026-10-19T07:32:00+09:00","duration":32,"activeEnergyBurned":{"qty":280.4,"units":"kcal"}}"""))
        assertTrue(json.indexOf("걷기") < json.indexOf("러닝"))
    }

    @Test
    fun theSameRunFromTwoAppsIsSentOnce() {
        val samsung = Workout("달리기", at(2026, 12, 3, 7, 0), at(2026, 12, 3, 7, 20), kcal = 190.0)
        val runApp = Workout("목요일 아침 러닝", at(2026, 12, 3, 7, 1), at(2026, 12, 3, 7, 19), kcal = 182.0, titled = true)
        val walk = Workout("걷기", at(2026, 12, 3, 18, 0), at(2026, 12, 3, 18, 30))
        assertEquals(listOf(runApp, walk), Workouts.distinct(listOf(samsung, walk, runApp)))
        val json = HealthBody.json(emptyList(), emptyList(), listOf(samsung, runApp), seoul)!!
        assertTrue(json.contains("목요일 아침 러닝"))
        assertTrue(!json.contains("\"달리기\""))
    }

    @Test
    fun withNoNamesTheOneWithCaloriesThenTheLongerWins() {
        val a = Workout("달리기", at(2026, 12, 3, 7, 0), at(2026, 12, 3, 7, 20))
        val b = Workout("달리기", at(2026, 12, 3, 7, 0), at(2026, 12, 3, 7, 18), kcal = 180.0)
        assertEquals(listOf(b), Workouts.distinct(listOf(a, b)))
        val c = Workout("달리기", at(2026, 12, 3, 7, 0), at(2026, 12, 3, 7, 30))
        assertEquals(listOf(c), Workouts.distinct(listOf(a, c)))
    }

    @Test
    fun backToBackOrBarelyTouchingSessionsStaySeparate() {
        val run = Workout("달리기", at(2026, 12, 3, 7, 0), at(2026, 12, 3, 7, 30))
        val cooldown = Workout("걷기", at(2026, 12, 3, 7, 28), at(2026, 12, 3, 7, 45))
        val next = Workout("근력 운동", at(2026, 12, 3, 7, 45), at(2026, 12, 3, 8, 15))
        assertEquals(3, Workouts.distinct(listOf(run, cooldown, next)).size)
    }

    @Test
    fun nothingToSendIsNull() {
        assertNull(HealthBody.json(emptyList(), emptyList(), emptyList(), seoul))
    }

    private val today = LocalDate.of(2026, 12, 2)

    @Test
    fun laterRunsReadFromTheDayBeforeTheLastSend() {
        val p = HealthWindow.plan(today, lastSent = LocalDate.of(2026, 12, 1), serverLast = null, history = false)
        assertEquals(LocalDate.of(2026, 11, 30), p.from)
        assertEquals(today, p.to)
        assertNull(p.missedFrom)
    }

    @Test
    fun firstRunWithHistoryFillsTheGapSinceTheServerLastHeard() {
        val p = HealthWindow.plan(today, lastSent = null, serverLast = LocalDate.of(2026, 10, 18), history = true)
        assertEquals(LocalDate.of(2026, 10, 18), p.from)
        assertNull(p.missedFrom)
    }

    @Test
    fun firstRunWithoutHistoryStopsAt30DaysAndSaysWhatIsMissing() {
        val p = HealthWindow.plan(today, lastSent = null, serverLast = LocalDate.of(2026, 10, 18), history = false)
        assertEquals(LocalDate.of(2026, 11, 2), p.from)
        assertEquals(LocalDate.of(2026, 10, 18), p.missedFrom)
        assertEquals(LocalDate.of(2026, 11, 1), p.missedTo)
    }

    @Test
    fun firstRunWithNoServerHintReads30Days() {
        val p = HealthWindow.plan(today, lastSent = null, serverLast = null, history = false)
        assertEquals(LocalDate.of(2026, 11, 2), p.from)
        assertNull(p.missedFrom)
    }

    @Test
    fun aServerDateInTheFutureOrFarPastIsClamped() {
        assertEquals(today, HealthWindow.plan(today, null, LocalDate.of(2027, 1, 1), history = true).from)
        assertEquals(today.minusDays(HealthWindow.MAX_BACKFILL_DAYS), HealthWindow.plan(today, null, LocalDate.of(2020, 1, 1), history = true).from)
    }

    @Test
    fun weeksPerRequest() {
        val c = HealthWindow.chunks(LocalDate.of(2026, 10, 18), today)
        assertEquals(7, c.size)
        assertEquals(LocalDate.of(2026, 10, 18) to LocalDate.of(2026, 10, 24), c.first())
        assertEquals(LocalDate.of(2026, 11, 29) to today, c.last())
        assertEquals(listOf(today to today), HealthWindow.chunks(today, today))
    }

    @Test
    fun workoutNames() {
        assertEquals("걷기", WorkoutNames.of(androidx.health.connect.client.records.ExerciseSessionRecord.EXERCISE_TYPE_WALKING, null, korean = true))
        assertEquals("Walking", WorkoutNames.of(androidx.health.connect.client.records.ExerciseSessionRecord.EXERCISE_TYPE_WALKING, " ", korean = false))
        assertEquals("저녁 산책", WorkoutNames.of(0, "저녁 산책", korean = true))
        assertEquals("운동", WorkoutNames.of(-1, null, korean = true))
    }
}
