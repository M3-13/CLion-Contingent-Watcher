package io.github.m313.contingentwatcher

import io.github.m313.contingentwatcher.core.ForecastCalc
import io.github.m313.contingentwatcher.core.ForecastOptions
import io.github.m313.contingentwatcher.core.HistoryPoint
import io.github.m313.contingentwatcher.core.PaceStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Port of the VS Code extension's forecast.test.ts (hand-computed for UTC days). */
class ForecastTest : UtcZoneTest() {
    private fun utc(m: Int, d: Int, h: Int = 0) = dateUtc(2026, m - 1, d, h)
    // Nov 2026: 1st is a Sunday, 30 days, 9 weekend days.
    private val nov1 = utc(11, 1)
    private val dec1 = utc(12, 1)
    private val now = utc(11, 16) // Monday, halfway (calendar days)
    private val opts = ForecastOptions(ALL_DAYS, 0.0)

    @Test fun cycleStartIsOneMonthBeforeReset() {
        assertEquals(nov1, ForecastCalc.cycleStart(dec1))
        assertEquals(dateUtc(2026, 11, 1), ForecastCalc.cycleStart(dateUtc(2027, 0, 1)))
    }

    @Test fun budgetDaysWithAndWithoutWeekends() {
        assertEquals(30.0, ForecastCalc.budgetDays(nov1, dec1, ALL_DAYS), 0.0)
        assertEquals(21.0, ForecastCalc.budgetDays(nov1, dec1, WEEKDAYS), 0.0)
        assertEquals(0.0, ForecastCalc.budgetDays(dec1, nov1, ALL_DAYS), 0.0)
        assertEquals(0.0, ForecastCalc.budgetDays(nov1, nov1, ALL_DAYS), 0.0)
    }

    @Test fun budgetDaysCountsPartialDays() {
        assertEquals(1.0, ForecastCalc.budgetDays(utc(11, 6, 12), utc(11, 9, 12), WEEKDAYS), 0.0) // Fri half + Mon half
        assertEquals(3.0, ForecastCalc.budgetDays(utc(11, 6, 12), utc(11, 9, 12), ALL_DAYS), 0.0)
        assertEquals(0.0, ForecastCalc.budgetDays(utc(11, 7, 6), utc(11, 8, 18), WEEKDAYS), 0.0)
    }

    @Test fun addBudgetDaysSkipsWeekends() {
        assertEquals(utc(11, 9, 12), ForecastCalc.addBudgetDays(utc(11, 6, 12), 1.0, WEEKDAYS))
        assertEquals(utc(11, 7, 12), ForecastCalc.addBudgetDays(utc(11, 6, 12), 1.0, ALL_DAYS))
        // From Saturday: all of Monday. Ending exactly at midnight stays on Monday (last ms),
        // so the displayed date is the work day.
        assertEquals(utc(11, 10, 0) - 1, ForecastCalc.addBudgetDays(utc(11, 7, 10), 1.0, WEEKDAYS))
        assertEquals(utc(11, 23, 12), ForecastCalc.addBudgetDays(utc(11, 16), 7.5, ALL_DAYS))
    }

    @Test fun onTrack() {
        val f = ForecastCalc.compute(snap(140.0, now), emptyList(), opts, now)
        assertEquals(PaceStatus.ON_TRACK, f.status)
        close(f.cycleElapsed, 0.5)
        close(f.daysLeft, 15.0)
        close(f.usedPercent, 140.0 / 300 * 100)
        // Day-granular pace: today (Mon 16) counts as a full day → 16 days expected,
        // average 140/16, projected over the 14 days after today.
        close(f.paceRatio, 140.0 / 160)
        close(f.burnRate, 140.0 / 16)
        close(f.projectedUsed, 140 + 140.0 / 16 * 14)
        close(f.dailyBudget, 160.0 / 15)
        assertNull(f.exhaustionDate)
    }

    @Test fun aheadWithoutEarlyExhaustion() {
        // Recent burn is low, so no exhaustion is projected, but the pace ratio is 1.2
        // (192 vs 160 expected through the end of today).
        val hist = listOf(HistoryPoint(utc(11, 9), 190.0), HistoryPoint(utc(11, 16), 192.0))
        val f = ForecastCalc.compute(snap(192.0, now), hist, opts, now)
        assertEquals(PaceStatus.AHEAD, f.status)
        close(f.paceRatio, 1.2)
        assertNull(f.exhaustionDate)
    }

    @Test fun criticalWithExhaustionBeforeReset() {
        val f = ForecastCalc.compute(snap(200.0, now), emptyList(), opts, now)
        assertEquals(PaceStatus.CRITICAL, f.status)
        // 100 left at 200/16 = 12.5/day (today counts fully) = 8 days → end of Mon 23 (last ms).
        assertEquals(utc(11, 24) - 1, f.exhaustionDate)
        assertTrue(f.exhaustionDate!! < dec1 - 3 * DAY)
    }

    @Test fun exhausted() {
        val f = ForecastCalc.compute(snap(300.0, now), emptyList(), opts, now)
        assertEquals(PaceStatus.EXHAUSTED, f.status)
        assertEquals(0.0, f.dailyBudget, 0.0)
        assertNull(f.exhaustionDate)
    }

    @Test fun unlimited() {
        val f = ForecastCalc.compute(snap(0.0, now, entitlement = 0.0, unlimited = true, remaining = 0.0), emptyList(), opts, now)
        assertEquals(PaceStatus.UNLIMITED, f.status)
        assertEquals(0.0, f.usedPercent, 0.0)
    }

    @Test fun reserveReducesDailyBudget() {
        close(ForecastCalc.compute(snap(140.0, now), emptyList(), opts, now).dailyBudget, 160.0 / 15)
        close(ForecastCalc.compute(snap(140.0, now), emptyList(), ForecastOptions(ALL_DAYS, 40.0), now).dailyBudget, 120.0 / 15)
        assertEquals(0.0, ForecastCalc.compute(snap(140.0, now), emptyList(), ForecastOptions(ALL_DAYS, 1000.0), now).dailyBudget, 0.0)
    }

    @Test fun recentBurnRateOverridesAverage() {
        // The window is the last 7 local days incl. today (Nov 10 … 16, today counted fully).
        val hist = listOf(HistoryPoint(utc(11, 10), 130.0), HistoryPoint(utc(11, 16), 200.0))
        val f = ForecastCalc.compute(snap(200.0, now), hist, opts, now)
        close(f.burnRate, 10.0) // 70 over 7 days, the average would be 12.5
        close(f.projectedUsed, 200.0 + 10 * 14) // budget days after today
    }

    @Test fun singleHistoryPointFallsBackToAverage() {
        // A point inside the window gives no usage at its start (Nov 10 00:00) → cycle average
        // over 16 days incl. today.
        close(ForecastCalc.compute(snap(150.0, now), listOf(HistoryPoint(utc(11, 12), 100.0)), opts, now).burnRate, 150.0 / 16)
    }

    @Test fun weekdaysOnlyChangesDaysLeft() {
        val f = ForecastCalc.compute(snap(100.0, now), emptyList(), ForecastOptions(WEEKDAYS, 0.0), now)
        // Nov 16..Dec 1 contains 11 workdays (16-20, 23-27, 30).
        close(f.daysLeft, 11.0)
        close(f.cycleElapsed, 10.0 / 21)
    }

    @Test fun startOfCycleIsOnTrack() {
        val f = ForecastCalc.compute(snap(0.0, nov1), emptyList(), opts, nov1)
        assertEquals(PaceStatus.ON_TRACK, f.status)
        assertEquals(0.0, f.paceRatio, 0.0)
        assertEquals(0.0, f.burnRate, 0.0)
    }

    @Test fun partTimeWorkDays() {
        // November 2026: Mon/Tue/Thu = 13 days (Nov 2 is a Monday).
        assertEquals(13.0, ForecastCalc.budgetDays(nov1, dec1, listOf(1, 2, 4)), 0.0)
        // Wednesday is a day off: one budget day from Tue noon ends Thu noon.
        assertEquals(dateUtc(2026, 10, 5, 12), ForecastCalc.addBudgetDays(dateUtc(2026, 10, 3, 12), 1.0, listOf(1, 2, 4)))
    }
}
