package io.github.m313.contingentwatcher

import io.github.m313.contingentwatcher.core.ForecastCalc
import io.github.m313.contingentwatcher.core.ForecastOptions
import io.github.m313.contingentwatcher.core.HistoryPoint
import io.github.m313.contingentwatcher.core.MetricsCalc
import io.github.m313.contingentwatcher.core.PaceStatus
import io.github.m313.contingentwatcher.core.RefreshTiming
import io.github.m313.contingentwatcher.core.Time
import io.github.m313.contingentwatcher.core.WorkDays
import io.github.m313.contingentwatcher.services.ContingentStore
import io.github.m313.contingentwatcher.services.Format
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneOffset
import java.util.Locale

/**
 * QA (port of the VS Code extension's qa-bugs.test.ts): regression tests for
 * the bugs found during testing. Each test asserts the expected behaviour.
 */
class QaBugsTest {
    private val mtt = listOf(1, 2, 4) // Mon, Tue, Thu

    private fun localWeekday(t: Long) = Instant.ofEpochMilli(t).atZone(Time.zone).dayOfWeek.value % 7

    @Test fun emptyOnDateFallsOnAWorkDayLosAngeles() = withZone("America/Los_Angeles") {
        // Tue 24 Nov 12:00 PST. 6 more budget hours until empty.
        val now = dateUtc(2026, 10, 24, 20)
        val e = ForecastCalc.addBudgetDays(now, 6.0 / 24, mtt)
        // Was 2026-11-26T02:00Z = Wed 25 Nov 18:00 PST, a day off.
        assertTrue("local weekday ${localWeekday(e)} is not a work day", localWeekday(e) in mtt)
    }

    @Test fun workDayEveningCountsTheRestOfTodayLosAngeles() = withZone("America/Los_Angeles") {
        val now = dateUtc(2026, 10, 27, 1) // Thu 26 Nov 17:00 PST
        val opts = ForecastOptions(mtt, 0.0)
        val m = MetricsCalc.compute(snap(200.0, now), emptyList(), opts, now)
        val f = ForecastCalc.compute(snap(200.0, now), emptyList(), opts, now)
        // The chart says today is a work day …
        assertFalse(m.daily.last().offDay)
        // … so the rest of today (7 h) plus Mon 30 until 16:00 PST (reset, 1 Dec 00:00Z) are left.
        close(f.daysLeft, (7 + 16) / 24.0)
    }

    @Test fun localDayOffCountsNoBudgetTimeLosAngeles() = withZone("America/Los_Angeles") {
        val now = dateUtc(2026, 10, 23, 2) // Sun 22 Nov 18:00 PST
        val opts = ForecastOptions(mtt, 0.0)
        val m = MetricsCalc.compute(snap(200.0, now), emptyList(), opts, now)
        val f = ForecastCalc.compute(snap(200.0, now), emptyList(), opts, now)
        assertTrue("chart: today is a day off", m.daily.last().offDay)
        // Work days left in local time: Mon 23, Tue 24, Thu 26 and Mon 30 until 16:00 PST (reset).
        close(f.daysLeft, 3 + 16 / 24.0)
    }

    @Test fun exhaustionAtTheEndOfAWorkDayStaysOnThatDay() = withZone("UTC") {
        // Mon 23 Nov 12:00Z, work days Mon/Wed, half a budget day left → empty at the end of Monday.
        val e = ForecastCalc.addBudgetDays(dateUtc(2026, 10, 23, 12), 0.5, listOf(1, 3))
        assertEquals(23, Instant.ofEpochMilli(e).atZone(ZoneOffset.UTC).dayOfMonth)
    }

    private class OnPlan(val snap: io.github.m313.contingentwatcher.core.QuotaSnapshot, val history: List<HistoryPoint>, val opts: ForecastOptions, val now: Long)

    /**
     * A user who spends exactly the plan (300 / 21 per Mon–Fri work day) during
     * office hours 09–17 UTC, the IDE open 08–18 and refreshed every 10 minutes.
     */
    private fun onPlanUser(nowIso: String): OnPlan {
        val ent = 300.0
        val wd = listOf(1, 2, 3, 4, 5)
        val plan = ent / 21
        val start = dateUtc(2026, 10, 1)
        fun isWork(t: Long) = Instant.ofEpochMilli(t).atZone(ZoneOffset.UTC).let { it.dayOfWeek.value % 7 in wd }
        fun hour(t: Long) = Instant.ofEpochMilli(t).atZone(ZoneOffset.UTC).hour
        fun used(t: Long): Double {
            var u = 0.0
            var h = start
            while (h < t) {
                if (isWork(h) && hour(h) in 9..16) u += plan / 8 * minOf(1.0, (t - h).toDouble() / HOUR)
                h += HOUR
            }
            return u
        }
        val now = Instant.parse(nowIso).toEpochMilli()
        val history = ArrayList<HistoryPoint>()
        var t = start
        while (t <= now) {
            if (isWork(t) && hour(t) in 8..17) {
                val u = used(t)
                val last = history.lastOrNull()
                if (last == null || last.used != u || t - last.t > HOUR) history.add(HistoryPoint(t, u))
            }
            t += 10 * 60_000L
        }
        history.add(HistoryPoint(now, used(now)))
        return OnPlan(snap(used(now), now), history, ForecastOptions(wd, 0.0), now)
    }

    @Test fun onPlanUserIsNotCriticalInTheFirstWeek() = withZone("UTC") {
        for (nowIso in listOf("2026-11-03T17:00:00Z", "2026-11-04T17:00:00Z", "2026-11-06T17:00:00Z")) {
            val u = onPlanUser(nowIso)
            val f = ForecastCalc.compute(u.snap, u.history, u.opts, u.now)
            assertNotEquals("$nowIso: burnRate ${f.burnRate}, empty ${f.exhaustionDate}", PaceStatus.CRITICAL, f.status)
        }
    }

    @Test fun onPlanUserSeesNoEmptyOnDateMidMonth() = withZone("UTC") {
        val u = onPlanUser("2026-11-18T17:00:00Z")
        val f = ForecastCalc.compute(u.snap, u.history, u.opts, u.now)
        assertNull("projected ${f.projectedUsed}", f.exhaustionDate)
    }

    @Test fun onPlanOnDayOneIsNotFasterThanPlanned() = withZone("UTC") {
        val u = onPlanUser("2026-11-02T17:00:00Z")
        val f = ForecastCalc.compute(u.snap, u.history, u.opts, u.now)
        assertEquals("paceRatio ${f.paceRatio}", PaceStatus.ON_TRACK, f.status)
    }

    @Test fun paceWarningAtMostOncePerLocalDayLosAngeles() = withZone("America/Los_Angeles") {
        val store = ContingentStore()
        store.markPaceWarned(dateUtc(2026, 10, 24, 23)) // Tue 15:00 PST
        assertTrue(store.paceWarnedToday(dateUtc(2026, 10, 25, 1))) // Tue 17:00 PST, same local day (another UTC date)
        assertFalse(store.paceWarnedToday(dateUtc(2026, 10, 25, 9))) // Wed 01:00 PST
    }

    @Test fun reviewMonthLabelsAreFormattedInUtc() = withZone("America/Los_Angeles") {
        // 1 Nov 00:00Z is still October in Los Angeles; the label is built and formatted in UTC.
        val ms = dateUtc(2026, 10, 1)
        assertTrue(Format.monthLabel(ms, ZoneOffset.UTC).contains("2026"))
        assertNotEquals(Format.monthLabel(ms, ZoneOffset.UTC), Format.monthLabel(ms))
    }

    @Test fun numbersAreLocaleAwareWithoutTrailingZero() {
        assertEquals("1,300", Format.fmt(1300.0, Locale.ENGLISH))
        assertEquals("1.300", Format.fmt(1300.0, Locale.GERMAN))
        assertEquals("2,5", Format.fmt(2.5, Locale.GERMAN))
        assertEquals("48", Format.fmt(47.99999, Locale.ENGLISH))
        assertEquals("12.3", Format.fmt(12.34, Locale.ENGLISH))
        assertEquals("∞", Format.fmt(Double.POSITIVE_INFINITY, Locale.ENGLISH))
    }

    @Test fun autoRefreshIsDueByElapsedTimeNotTimerTicks() {
        val t = dateUtc(2026, 10, 24, 12)
        assertTrue("never refreshed", RefreshTiming.isDue(0, t, 10))
        assertFalse(RefreshTiming.isDue(t, t + 9 * 60_000L, 10))
        assertTrue(RefreshTiming.isDue(t, t + 10 * 60_000L, 10))
        // After standby the next minute check refreshes at once.
        assertTrue(RefreshTiming.isDue(t, t + 8 * HOUR, 10))
    }

    @Test fun workDaysSettingMigratesFromCountWeekends() {
        assertEquals(listOf(1, 2, 3, 4, 5), WorkDays.read(emptyList(), false))
        assertEquals(listOf(0, 1, 2, 3, 4, 5, 6), WorkDays.read(emptyList(), true))
        assertEquals(listOf(1, 2, 4), WorkDays.read(listOf("thu", "MON", "tue", "mon", "bogus"), true))
        assertEquals(listOf(1, 2, 3, 4, 5), WorkDays.read(listOf("bogus", null), false))
        assertEquals(listOf("mon", "tue", "thu"), WorkDays.idsOf(listOf(4.0, 1.0, 2, 2, 9, -1, 1.5)))
        assertNull("at least one work day", WorkDays.idsOf(emptyList<Int>()))
        assertNull(WorkDays.idsOf("mon"))
    }
}
