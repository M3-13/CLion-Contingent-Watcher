package io.github.m313.contingentwatcher.core

import io.github.m313.contingentwatcher.core.Time.DAY

/*
 * Day logic uses LOCAL time throughout (local weekday, local midnight, see
 * Time.zone), the same as the chart and every date shown to the user. Only
 * the cycle start and the reset are absolute instants (GitHub resets at
 * 00:00 UTC), so a cycle may begin or end part-way through a local day.
 */
object ForecastCalc {
    /** Window used to compute the recent burn rate (local days, incl. today). */
    private const val RECENT_WINDOW_DAYS = 7L

    /** Tolerance for floating-point comparisons of budget-day counts. */
    private const val EPS = 1e-9

    /** Monday–Friday (0 = Sunday … 6 = Saturday). */
    val DEFAULT_WORK_DAYS: List<Int> = listOf(1, 2, 3, 4, 5)

    /** Every day of the week. */
    val ALL_DAYS: List<Int> = listOf(0, 1, 2, 3, 4, 5, 6)

    /** Local weekday of t like JavaScript's Date.getDay(): 0 = Sunday … 6 = Saturday. */
    fun localWeekday(t: Long): Int = Time.local(t).dayOfWeek.value % 7

    /** True if the local day of t is a work day. An empty list counts every day. */
    fun isWorkDay(t: Long, workDays: List<Int>): Boolean = workDays.isEmpty() || localWeekday(t) in workDays

    /** Cycle start = reset date minus one calendar month (UTC), with JavaScript Date overflow semantics. */
    fun cycleStart(reset: Long): Long {
        val d = Time.utc(reset)
        return Time.utcDate(d.year, d.monthValue - 1, d.dayOfMonth)
    }

    /**
     * Budget days between [from, to): work time on local work days, in units of
     * 24 h (a full day counts 1, a partial day its fraction).
     */
    fun budgetDays(from: Long, to: Long, workDays: List<Int>): Double {
        if (to <= from) return 0.0
        var total = 0.0
        var day = Time.localDayStart(from)
        while (day < to) {
            val next = Time.nextLocalDay(day)
            if (isWorkDay(day, workDays)) {
                val start = maxOf(day, from)
                val end = minOf(next, to)
                total += maxOf(0L, end - start).toDouble() / DAY
            }
            day = next
        }
        return total
    }

    /**
     * Adds n budget days to t (skipping local days off). If the budget ends
     * exactly at the end of a work day, the result stays on that day (1 ms
     * before midnight) so the displayed date is the work day, not the next day.
     */
    fun addBudgetDays(t: Long, n: Double, workDays: List<Int>): Long {
        var cursor = t
        var left = n
        // Hard cap to avoid infinite loops on bad input.
        var i = 0
        while (i < 400 && left > 0) {
            i++
            val dayEnd = Time.nextLocalDay(cursor)
            if (!isWorkDay(cursor, workDays)) {
                cursor = dayEnd
                continue
            }
            val avail = (dayEnd - cursor).toDouble() / DAY
            if (left <= avail) {
                // Like `new Date(ms)` in JavaScript: fractional milliseconds are truncated.
                return minOf((cursor + left * DAY).toLong(), dayEnd - 1)
            }
            left -= avail
            cursor = dayEnd
        }
        return cursor
    }

    /**
     * End of the pace period: the end of today's local day (capped at reset).
     * Pace is day-granular: today counts as a full budget day, since work is
     * done in office hours, not spread evenly over 24 h.
     */
    private fun paceEnd(now: Long, resetMs: Long): Long = minOf(resetMs, Time.nextLocalDay(now))

    /** Budget days from cycle start through the end of today (today counts fully). */
    fun paceDays(cycleStartMs: Long, resetMs: Long, now: Long, workDays: List<Int>): Double =
        budgetDays(cycleStartMs, paceEnd(now, resetMs), workDays)

    /**
     * Units per budget day over the last RECENT_WINDOW_DAYS local days (incl.
     * today, counted as a full budget day): usage since local midnight at the
     * window start, divided by the budget days of those whole days. Null without
     * history from before the window (unless it starts at cycle start, where
     * usage is 0 by definition) or with too few budget days.
     */
    fun recentBurnRate(
        history: List<HistoryPoint>,
        now: Long,
        cycleStartMs: Long,
        workDays: List<Int>,
        usedNow: Double? = null,
        resetMs: Long = Long.MAX_VALUE,
    ): Double? {
        val today = Time.local(now).toLocalDate()
        val windowStart = maxOf(
            cycleStartMs,
            today.minusDays(RECENT_WINDOW_DAYS - 1).atStartOfDay(Time.zone).toInstant().toEpochMilli(),
        )
        val pts = history.filter { it.t <= now }.sortedBy { it.t }
        val current = usedNow ?: pts.lastOrNull()?.used ?: return null
        val base: Double? = if (windowStart <= cycleStartMs) {
            0.0
        } else {
            // Usage at the window start, interpolated between the surrounding points.
            val i = pts.indexOfFirst { it.t > windowStart }
            val a = if (i == -1) pts.lastOrNull() else pts.getOrNull(i - 1)
            val b = if (i == -1) null else pts[i]
            when {
                a == null -> null
                b != null -> a.used + (b.used - a.used) * (windowStart - a.t).toDouble() / (b.t - a.t).toDouble()
                else -> a.used
            }
        }
        if (base == null) return null
        val days = budgetDays(windowStart, paceEnd(now, resetMs), workDays)
        // Need at least ~half a budget day to be meaningful.
        if (days < 0.5) return null
        return maxOf(0.0, current - base) / days
    }

    fun compute(snap: QuotaSnapshot, history: List<HistoryPoint>, opts: ForecastOptions, now: Long = System.currentTimeMillis()): Forecast {
        val resetMs = Time.parse(snap.resetDate) ?: now
        val startMs = cycleStart(resetMs)

        val totalDays = maxOf(budgetDays(startMs, resetMs, opts.workDays), 1e-6)
        val elapsedDays = budgetDays(startMs, minOf(now, resetMs), opts.workDays)
        val daysLeft = budgetDays(maxOf(now, startMs), resetMs, opts.workDays)
        val cycleElapsed = minOf(1.0, elapsedDays / totalDays)

        // Day-granular pace (see paceEnd): budget days through the end of today,
        // completed budget days before today, and budget days after today.
        val todayStart = Time.localDayStart(now)
        val paceElapsed = paceDays(startMs, resetMs, now, opts.workDays)
        val completedDays = budgetDays(startMs, minOf(todayStart, resetMs), opts.workDays)
        val daysAfterToday = budgetDays(maxOf(paceEnd(now, resetMs), startMs), resetMs, opts.workDays)

        val usedPercent = if (snap.entitlement > 0) snap.used / snap.entitlement * 100 else 0.0
        val expectedUsed = snap.entitlement * minOf(1.0, paceElapsed / totalDays)
        val paceRatio = when {
            expectedUsed > 0 -> snap.used / expectedUsed
            snap.used > 0 -> Double.POSITIVE_INFINITY
            else -> 0.0
        }

        val spendable = maxOf(0.0, snap.remaining - opts.reserve)
        val dailyBudget = if (daysLeft > 0) spendable / maxOf(daysLeft, 1.0) else 0.0

        val average = if (paceElapsed >= 1 - EPS) snap.used / paceElapsed else null
        val burnRate = recentBurnRate(history, now, startMs, opts.workDays, snap.used, resetMs) ?: average ?: 0.0
        // Today is already accounted for as a full day in the rate, so only the
        // budget days after today are projected.
        val projectedUsed = snap.used + burnRate * daysAfterToday

        // Only when the allowance would run out at least half a budget day before
        // reset: below that the day-granular forecast can't tell (e.g. a reset at
        // 01:00 local time leaves a one-hour sliver of budget on the last day).
        var exhaustion: Long? = null
        if (burnRate > 0 && snap.remaining > 0 && snap.remaining / burnRate < daysAfterToday - 0.5) {
            exhaustion = addBudgetDays(now, snap.remaining / burnRate, opts.workDays)
        }

        // Warnings about the pace need at least one completed budget day of data.
        val enoughData = completedDays >= 1 - EPS
        val status = when {
            snap.unlimited -> PaceStatus.UNLIMITED
            snap.remaining <= 0 -> PaceStatus.EXHAUSTED
            enoughData && exhaustion != null && exhaustion < resetMs - 3 * DAY -> PaceStatus.CRITICAL
            enoughData && paceRatio > 1.15 && snap.used >= 5 -> PaceStatus.AHEAD
            else -> PaceStatus.ON_TRACK
        }

        return Forecast(usedPercent, cycleElapsed, paceRatio, daysLeft, dailyBudget, burnRate, projectedUsed, exhaustion, status)
    }
}

/** The `budget.workDays` setting: stored as ids (mon, tue, …), used as 0 = Sunday … 6 = Saturday. */
object WorkDays {
    val IDS: List<String> = listOf("sun", "mon", "tue", "wed", "thu", "fri", "sat")

    /** Reads stored work-day ids; falls back to the old countWeekends flag, then Mon–Fri. */
    fun read(ids: List<String?>?, countWeekends: Boolean): List<Int> {
        val days = ids.orEmpty().mapNotNull { id -> IDS.indexOf(id?.trim()?.lowercase()).takeIf { it >= 0 } }.distinct().sorted()
        if (days.isNotEmpty()) return days
        return if (countWeekends) ForecastCalc.ALL_DAYS else ForecastCalc.DEFAULT_WORK_DAYS
    }

    /** Work days (0 = Sunday … 6 = Saturday) from the dashboard → ids to store; null if none is valid (at least one work day). */
    fun idsOf(value: Any?): List<String>? {
        val days = (value as? List<*>).orEmpty()
            .mapNotNull { (it as? Number)?.toDouble() ?: it?.toString()?.toDoubleOrNull() }
            .filter { it == Math.floor(it) && it in 0.0..6.0 }
            .map { it.toInt() }
            .distinct()
            .sorted()
        return if (days.isEmpty()) null else days.map { IDS[it] }
    }
}

/** Auto-refresh timing. */
object RefreshTiming {
    /** True if `intervalMinutes` have passed since `lastAttempt` (0 = never refreshed). */
    fun isDue(lastAttempt: Long, now: Long, intervalMinutes: Int): Boolean = now - lastAttempt >= intervalMinutes * 60_000L
}
