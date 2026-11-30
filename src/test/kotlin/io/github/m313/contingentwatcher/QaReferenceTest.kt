package io.github.m313.contingentwatcher

import io.github.m313.contingentwatcher.core.Cycles
import io.github.m313.contingentwatcher.core.ForecastCalc
import io.github.m313.contingentwatcher.core.ForecastOptions
import io.github.m313.contingentwatcher.core.HistoryPoint
import io.github.m313.contingentwatcher.core.MetricsCalc
import io.github.m313.contingentwatcher.core.PaceStatus
import io.github.m313.contingentwatcher.core.QuotaSnapshot
import io.github.m313.contingentwatcher.core.QuotaUnit
import io.github.m313.contingentwatcher.core.Surplus
import io.github.m313.contingentwatcher.core.Time
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

/**
 * QA (port of the VS Code extension's qa-reference.test.ts): an independent
 * reference calculation for the forecast / metrics / cycle / surplus maths,
 * written from the documented meaning of each value and not reusing any core
 * function. Budget days are integrated hour by hour instead of day by day,
 * the usage curve is evaluated piecewise and the exhaustion date is found by
 * walking hour segments.
 *
 * Every scenario runs in three time zones (Time.zone is the injectable "local"
 * zone), because budget days and daily buckets use local days while cycle
 * start and reset are UTC instants. The pace is day-granular: today counts as
 * a full budget day for expected usage, averages and the recent burn rate
 * (last 7 whole local days), the projection only covers the budget days after
 * today, an exhaustion date needs a shortfall of at least half a budget day,
 * and "ahead"/"critical" need one completed budget day.
 */
class QaReferenceTest {
    private companion object {
        const val H = 3_600_000L
        const val D = 24 * H
        val TZS = listOf("UTC", "Europe/Berlin", "America/Los_Angeles")
        const val NOV_RESET = "2026-12-01T00:00:00.000Z"
        const val FEB_RESET = "2027-03-01T00:00:00.000Z"
    }

    // ------------------------------------------------------------------ reference

    private fun localDate(t: Long): LocalDate = Instant.ofEpochMilli(t).atZone(Time.zone).toLocalDate()

    /** 0 = Sunday … 6 = Saturday, in the local zone. */
    private fun localWeekday(t: Long): Int = localDate(t).dayOfWeek.value % 7

    private fun localWork(t: Long, wd: List<Int>): Boolean = wd.isEmpty() || localWeekday(t) in wd

    /** Local midnight `offset` days after the local day of t. */
    private fun localMidnight(t: Long, offset: Long = 0): Long =
        localDate(t).plusDays(offset).atStartOfDay(Time.zone).toInstant().toEpochMilli()

    /** Work time in [from, to) in days, integrated over UTC hour segments (local day boundaries fall on whole UTC hours here). */
    private fun refBudgetDays(from: Long, to: Long, wd: List<Int>): Double = refBudgetDays(from.toDouble(), to.toDouble(), wd)

    private fun refBudgetDays(from: Double, to: Double, wd: List<Int>): Double {
        var ms = 0.0
        var t = from
        while (t < to) {
            val end = minOf(to, (Math.floor(t / H) + 1) * H)
            if (localWork(Math.floor(t).toLong(), wd)) ms += end - t
            t = end
        }
        return ms / D
    }

    /** Instant at which `days` budget days have passed after t (walks hour segments). */
    private fun refAddBudgetDays(t: Long, days: Double, wd: List<Int>): Double {
        var need = days * D
        var cur = t
        for (i in 0 until 24 * 400) {
            val end = (Math.floorDiv(cur, H) + 1) * H
            if (localWork(cur, wd)) {
                if (need <= end - cur) {
                    val e = cur + need
                    // Ending exactly at the end of a work day stays on that day.
                    return if (e == localMidnight(e.toLong()).toDouble()) e - 1 else e
                }
                need -= end - cur
            }
            cur = end
        }
        return cur.toDouble()
    }

    private fun refCycleStart(resetIso: String): Long {
        val r = Instant.parse(resetIso).atZone(ZoneOffset.UTC)
        // One calendar month earlier, same day, 00:00 UTC (GitHub resets on the 1st).
        return r.toLocalDate().minusMonths(1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
    }

    private class RefIn(val snap: QuotaSnapshot, val history: List<HistoryPoint>, val wd: List<Int>, val reserve: Double, val now: Long)

    private class Curve(val start: Long, val firstReal: Long, val pts: List<HistoryPoint>) {
        fun at(t: Long): Double {
            if (t <= start) return 0.0
            for (k in 1 until pts.size) {
                val a = pts[k - 1]
                val b = pts[k]
                if (t <= b.t) return if (b.t == a.t) b.used else a.used + (b.used - a.used) * (t - a.t) / (b.t - a.t)
            }
            return pts.last().used
        }

        /** Exact first instant the curve reaches `level`. */
        fun reach(level: Double): Double? {
            for (k in 1 until pts.size) {
                val a = pts[k - 1]
                val b = pts[k]
                if (b.used >= level) {
                    if (a.used >= level) return a.t.toDouble()
                    return a.t + (level - a.used) / (b.used - a.used) * (b.t - a.t)
                }
            }
            return null
        }
    }

    private fun refCurve(i: RefIn): Curve {
        val start = refCycleStart(i.snap.resetDate)
        val pts = ArrayList<HistoryPoint>()
        pts.add(HistoryPoint(start, 0.0))
        i.history.sortedBy { it.t }.filter { it.t > start && it.t <= i.now }.forEach { pts.add(it) }
        pts.add(HistoryPoint(i.now, i.snap.used))
        var hi = 0.0
        for (k in pts.indices) {
            hi = maxOf(hi, pts[k].used)
            pts[k] = HistoryPoint(pts[k].t, hi)
        }
        val firstReal = if (pts.size > 2) pts[1].t else i.now
        return Curve(start, firstReal, pts)
    }

    private class RefForecast(
        val total: Double,
        val elapsed: Double,
        val paceElapsed: Double,
        val daysLeft: Double,
        val cycleElapsed: Double,
        val paceRatio: Double,
        val dailyBudget: Double,
        val burnRate: Double,
        val projectedUsed: Double,
        val exhaustion: Double?,
        val status: PaceStatus,
    )

    private fun refForecast(i: RefIn): RefForecast {
        val snap = i.snap
        val wd = i.wd
        val now = i.now
        val start = refCycleStart(snap.resetDate)
        val reset = Instant.parse(snap.resetDate).toEpochMilli()
        val total = refBudgetDays(start, reset, wd)
        val elapsed = refBudgetDays(start, minOf(now, reset), wd)
        val daysLeft = refBudgetDays(maxOf(now, start), reset, wd)
        val cycleElapsed = minOf(1.0, elapsed / total)
        // Day-granular pace: today counts as a full budget day.
        val todayEnd = minOf(reset, localMidnight(now, 1))
        val paceElapsed = refBudgetDays(start, todayEnd, wd)
        val completed = refBudgetDays(start, minOf(reset, localMidnight(now)), wd)
        val after = refBudgetDays(maxOf(todayEnd, start), reset, wd)
        val expected = snap.entitlement * minOf(1.0, paceElapsed / total)
        val paceRatio = if (expected > 0) snap.used / expected else if (snap.used > 0) Double.POSITIVE_INFINITY else 0.0
        val spendable = maxOf(0.0, snap.remaining - i.reserve)
        val dailyBudget = if (daysLeft > 0) spendable / maxOf(1.0, daysLeft) else 0.0
        // Recent burn: usage since local midnight 6 days before today (or cycle
        // start, where usage is 0), per budget day of those whole local days.
        val ws = maxOf(start, localMidnight(now, -6))
        var base: Double? = null
        if (ws <= start) {
            base = 0.0
        } else {
            val before = i.history.filter { it.t <= ws && it.t <= now }.maxByOrNull { it.t }
            val afterPt = i.history.filter { it.t > ws && it.t <= now }.minByOrNull { it.t }
            if (before != null) {
                base = if (afterPt != null) before.used + (afterPt.used - before.used) * (ws - before.t) / (afterPt.t - before.t) else before.used
            }
        }
        var burn: Double? = null
        val winDays = refBudgetDays(ws, todayEnd, wd)
        if (base != null && winDays >= 0.5) burn = maxOf(0.0, snap.used - base) / winDays
        val burnRate = burn ?: if (paceElapsed >= 1 - 1e-9) snap.used / paceElapsed else 0.0
        val projectedUsed = snap.used + burnRate * after
        val exhaustion = if (burnRate > 0 && snap.remaining > 0 && snap.remaining / burnRate < after - 0.5) {
            refAddBudgetDays(now, snap.remaining / burnRate, wd)
        } else {
            null
        }
        val enough = completed >= 1 - 1e-9
        val status = when {
            snap.unlimited -> PaceStatus.UNLIMITED
            snap.remaining <= 0 -> PaceStatus.EXHAUSTED
            enough && exhaustion != null && exhaustion < reset - 3 * D -> PaceStatus.CRITICAL
            enough && paceRatio > 1.15 && snap.used >= 5 -> PaceStatus.AHEAD
            else -> PaceStatus.ON_TRACK
        }
        return RefForecast(total, elapsed, paceElapsed, daysLeft, cycleElapsed, paceRatio, dailyBudget, burnRate, projectedUsed, exhaustion, status)
    }

    private data class RefDay(val date: String, val used: Double, val offDay: Boolean, val estimated: Boolean, val exhausted: Boolean)

    private class RefDemand(val estimate: Double, val overBy: Double, val exhaustedOn: Double?)

    private class RefMetrics(
        val today: Double,
        val last7Days: Double,
        val cycleAverage: Double,
        val buffer: Double,
        val bufferDays: Double,
        val streak: Int,
        val daily: List<RefDay>,
        val planPerDay: Double,
        val demand: RefDemand?,
    )

    private fun refMetrics(i: RefIn): RefMetrics {
        val snap = i.snap
        val wd = i.wd
        val now = i.now
        val c = refCurve(i)
        val f = refForecast(i)
        val planPerDay = snap.entitlement / f.total
        val today = maxOf(0.0, snap.used - c.at(maxOf(c.start, localMidnight(now))))
        val last7Days = maxOf(0.0, snap.used - c.at(maxOf(c.start, now - 7 * D)))
        val cycleAverage = snap.used / maxOf(1.0, f.paceElapsed)
        val buffer = snap.entitlement * minOf(1.0, f.elapsed / f.total) - snap.used
        val bufferDays = if (planPerDay > 0) buffer / planPerDay else 0.0
        val daily = ArrayList<RefDay>()
        var k = 0L
        while (true) {
            val dayStart = localMidnight(c.start, k)
            if (dayStart > now) break
            val next = localMidnight(c.start, k + 1)
            val from = maxOf(dayStart, c.start)
            val to = minOf(next, now)
            daily.add(
                RefDay(
                    date = localDate(dayStart).toString(),
                    used = maxOf(0.0, c.at(to) - c.at(from)),
                    offDay = wd.isNotEmpty() && localWeekday(dayStart) !in wd,
                    estimated = to <= c.firstReal,
                    exhausted = snap.entitlement > 0 && c.at(from) >= snap.entitlement - 1e-6,
                ),
            )
            k++
        }
        var streak = 0
        for (j in daily.size - 2 downTo 0) {
            val d = daily[j]
            if (d.estimated || d.exhausted) break
            if (d.offDay && d.used == 0.0) continue
            if (d.used > planPerDay + 1e-9) break
            streak++
        }
        var demand: RefDemand? = null
        if (!snap.unlimited && snap.entitlement > 0) {
            var exhaustedOn: Double? = null
            val rate: Double? = when {
                snap.overageCount > 0 -> if (f.paceElapsed >= 1 - 1e-9) (snap.used + snap.overageCount) / f.paceElapsed else null
                snap.remaining <= 0 -> {
                    exhaustedOn = c.reach(snap.entitlement - 1e-6)
                    val days = exhaustedOn?.let { refBudgetDays(c.start.toDouble(), it, wd) } ?: 0.0
                    if (days >= 0.5) snap.entitlement / days else null
                }
                else -> if (f.paceElapsed >= 1 - 1e-9) snap.used / f.paceElapsed else null
            }
            if (rate != null) {
                val estimate = maxOf(snap.used, rate * f.total)
                demand = RefDemand(estimate, estimate - snap.entitlement, exhaustedOn)
            }
        }
        return RefMetrics(today, last7Days, cycleAverage, buffer, bufferDays, streak, daily, planPerDay, demand)
    }

    // ------------------------------------------------------------------ scenarios

    private fun mkSnap(
        resetDate: String,
        entitlement: Double,
        used: Double,
        now: Long,
        unit: QuotaUnit = QuotaUnit.REQUESTS,
        overagePermitted: Boolean = false,
        overageCount: Double = 0.0,
        unlimited: Boolean = false,
    ): QuotaSnapshot {
        val u = minOf(used, entitlement)
        return QuotaSnapshot(
            entitlement = entitlement,
            used = u,
            remaining = maxOf(0.0, entitlement - u),
            unlimited = unlimited,
            overagePermitted = overagePermitted,
            overageCount = overageCount,
            resetDate = resetDate,
            unit = unit,
            quotaId = if (unit == QuotaUnit.CREDITS) "ai_credits" else "premium_interactions",
            fetchedAt = now,
        )
    }

    /** True usage: `perHour` during 09:00–17:00 UTC on UTC work days, capped (cumulative per hour, precomputed). */
    private class TrueUsage(val start: Long, wd: List<Int>, val perHour: Double, val cap: Double) {
        private val hours = 24 * 62
        private val work = BooleanArray(hours)
        private val cum = DoubleArray(hours + 1)

        init {
            for (h in 0 until hours) {
                val d = Instant.ofEpochMilli(start + h * H).atZone(ZoneOffset.UTC)
                val hr = d.hour
                work[h] = hr in 9..16 && (wd.isEmpty() || d.dayOfWeek.value % 7 in wd)
                cum[h + 1] = cum[h] + if (work[h]) perHour else 0.0
            }
        }

        fun at(t: Long): Double {
            if (t <= start) return 0.0
            val idx = ((t - start) / H).toInt()
            val partial = if (work[idx]) perHour * ((t - start) - idx * H).toDouble() / H else 0.0
            return minOf(cap, cum[idx] + partial)
        }
    }

    private fun mkHistory(kind: String, start: Long, now: Long, f: (Long) -> Double): List<HistoryPoint> {
        val out = ArrayList<HistoryPoint>()
        if (kind == "none") return out
        when (kind) {
            "hourly" -> {
                var t = start + H
                while (t <= now) {
                    out.add(HistoryPoint(t, f(t)))
                    t += H
                }
            }
            "daily17" -> {
                var t = start + 17 * H
                while (t <= now) {
                    out.add(HistoryPoint(t, f(t)))
                    t += D
                }
            }
            else -> {
                // Installed mid-cycle: points every 3h from 10 days before now.
                var t = maxOf(start + H, now - 10 * D)
                while (t <= now) {
                    out.add(HistoryPoint(t, f(t)))
                    t += 3 * H
                }
            }
        }
        if (out.isEmpty() || out.last().t != now) out.add(HistoryPoint(now, f(now)))
        return out
    }

    private val workdaySets = linkedMapOf(
        "Mon-Fri" to listOf(1, 2, 3, 4, 5),
        "Mon/Tue/Thu" to listOf(1, 2, 4),
        "Sat only" to listOf(6),
        "all 7" to listOf(0, 1, 2, 3, 4, 5, 6),
    )

    private val nows = linkedMapOf(
        NOV_RESET to listOf(
            "Nov cycle start" to dateUtc(2026, 10, 1, 0, 0),
            "Sun Nov 1 13:00 (day off)" to dateUtc(2026, 10, 1, 13),
            "Mon Nov 2 09:30" to dateUtc(2026, 10, 2, 9, 30),
            "Mon Nov 16 00:00 (mid)" to dateUtc(2026, 10, 16),
            "Wed Nov 18 15:45" to dateUtc(2026, 10, 18, 15, 45),
            "Wed Nov 25 12:00 (today)" to dateUtc(2026, 10, 25, 12),
            "Thu Nov 26 12:00" to dateUtc(2026, 10, 26, 12),
            "Sat Nov 28 10:00" to dateUtc(2026, 10, 28, 10),
            "Mon Nov 30 23:00 (last day)" to dateUtc(2026, 10, 30, 23),
        ),
        FEB_RESET to listOf(
            "Feb 1 00:00" to dateUtc(2027, 1, 1),
            "Sun Feb 14 12:00" to dateUtc(2027, 1, 14, 12),
            "Mon Feb 15 08:00" to dateUtc(2027, 1, 15, 8),
            "Sun Feb 28 18:00 (last day)" to dateUtc(2027, 1, 28, 18),
        ),
    )

    private class Scenario(val name: String, val input: RefIn)

    private fun scenarios(): List<Scenario> {
        val out = ArrayList<Scenario>()
        for ((reset, list) in nows) {
            val start = refCycleStart(reset)
            for ((wdName, wd) in workdaySets) {
                // perHour: 1.5/h → ~12/work day; 8/h → exhausts 300 mid-cycle.
                for (perHour in listOf(0.0, 1.5, 8.0)) {
                    val usage = TrueUsage(start, wd, perHour, 300.0)
                    for ((nowName, now) in list) {
                        for (hist in listOf("none", "hourly", "daily17", "lateInstall")) {
                            for (reserve in listOf(0.0, 50.0)) {
                                val snap = mkSnap(reset, 300.0, usage.at(now), now)
                                out.add(
                                    Scenario(
                                        "${reset.take(7)} $wdName @ $nowName perHour=$perHour hist=$hist reserve=$reserve",
                                        RefIn(snap, mkHistory(hist, start, now, usage::at), wd, reserve, now),
                                    ),
                                )
                            }
                        }
                    }
                }
            }
        }
        // Credits, overage, unlimited variants (Mon/Tue/Thu, mid-month).
        val now = dateUtc(2026, 10, 18, 15, 45)
        val start = refCycleStart(NOV_RESET)
        val wd = listOf(1, 2, 4)
        val usage = TrueUsage(start, wd, 6.0, 1000.0)
        val hist = mkHistory("hourly", start, now, usage::at)
        out.add(Scenario("credits 1000", RefIn(mkSnap(NOV_RESET, 1000.0, usage.at(now), now, unit = QuotaUnit.CREDITS), hist, wd, 0.0, now)))
        out.add(
            Scenario(
                "overage",
                RefIn(
                    mkSnap(NOV_RESET, 300.0, 300.0, now, overagePermitted = true, overageCount = 42.0),
                    hist.map { HistoryPoint(it.t, minOf(300.0, it.used)) },
                    wd,
                    0.0,
                    now,
                ),
            ),
        )
        out.add(Scenario("unlimited", RefIn(mkSnap(NOV_RESET, 0.0, 0.0, now, unlimited = true), emptyList(), wd, 0.0, now)))
        return out
    }

    private fun near(actual: Double?, expected: Double?, what: String, eps: Double = 1e-6) {
        if (expected == null || actual == null) {
            assertEquals(what, expected, actual)
            return
        }
        if (!expected.isFinite()) {
            assertEquals(what, expected, actual, 0.0)
            return
        }
        val tol = eps * maxOf(1.0, Math.abs(expected))
        assertTrue("$what: got $actual, expected $expected", Math.abs(actual - expected) <= tol)
    }

    private fun checkScenario(s: Scenario, tz: String) {
        val i = s.input
        val snap = i.snap
        val now = i.now
        val label = "[$tz] ${s.name}"
        val opts = ForecastOptions(i.wd, i.reserve)
        val fc = ForecastCalc.compute(snap, i.history, opts, now)
        val rf = refForecast(i)
        near(fc.daysLeft, rf.daysLeft, "$label daysLeft")
        near(fc.cycleElapsed, rf.cycleElapsed, "$label cycleElapsed")
        near(fc.paceRatio, rf.paceRatio, "$label paceRatio")
        near(fc.dailyBudget, rf.dailyBudget, "$label dailyBudget")
        near(fc.burnRate, rf.burnRate, "$label burnRate")
        near(fc.projectedUsed, rf.projectedUsed, "$label projectedUsed")
        near(fc.exhaustionDate?.toDouble(), rf.exhaustion, "$label exhaustionDate", 1e-9)
        if (!snap.unlimited) assertEquals("$label status", rf.status, fc.status)
        near(fc.usedPercent, if (snap.entitlement > 0) snap.used / snap.entitlement * 100 else 0.0, "$label usedPercent")

        // Semantic invariants (independent of the formulas above).
        fc.exhaustionDate?.let { e ->
            assertTrue("$label exhaustion within cycle", e > now && e <= Instant.parse(snap.resetDate).toEpochMilli())
            // Lands inside a (local) work day: the instant just before it is work time …
            assertTrue("$label exhaustion on a work day", localWork(e - 1, i.wd))
            // … and its displayed local date is a work day.
            assertTrue("$label exhaustion date is a work day", localWork(e, i.wd))
        }
        if (fc.daysLeft >= 1) near(fc.dailyBudget * fc.daysLeft, maxOf(0.0, snap.remaining - i.reserve), "$label budget*daysLeft = spendable")
        assertTrue("$label non-negative", fc.dailyBudget >= 0 && fc.daysLeft >= 0)

        val m = MetricsCalc.compute(snap, i.history, opts, now)
        val rm = refMetrics(i)
        near(m.today, rm.today, "$label today")
        near(m.last7Days, rm.last7Days, "$label last7Days")
        near(m.cycleAverage, rm.cycleAverage, "$label cycleAverage")
        near(m.buffer, rm.buffer, "$label buffer")
        near(m.bufferDays, rm.bufferDays, "$label bufferDays")
        near(m.planPerDay, rm.planPerDay, "$label planPerDay")
        assertEquals("$label streak", rm.streak, m.streakDays)
        assertEquals("$label daily length", rm.daily.size, m.daily.size)
        m.daily.forEachIndexed { k, d ->
            val r = rm.daily[k]
            assertEquals("$label daily[$k].date", r.date, d.date)
            near(d.used, r.used, "$label daily[$k].used")
            assertEquals("$label daily[$k].offDay", r.offDay, d.offDay)
            assertEquals("$label daily[$k].estimated", r.estimated, d.estimated)
            assertEquals("$label daily[$k].exhausted", r.exhausted, d.exhausted)
        }
        // Buckets add up to the used value; today is the last bucket.
        near(m.daily.sumOf { it.used }, snap.used, "$label sum(daily) = used")
        near(m.daily.last().used, m.today, "$label today = last bucket")
        // Local dates are consecutive.
        for (k in 1 until m.daily.size) {
            val a = LocalDate.parse(m.daily[k - 1].date)
            val b = LocalDate.parse(m.daily[k].date)
            assertEquals("$label consecutive dates $a → $b", 1L, ChronoUnit.DAYS.between(a, b))
        }
        val rd = rm.demand
        if (rd == null) {
            assertNull("$label demand undefined", m.demand)
        } else {
            val md = m.demand
            assertNotNull("$label demand defined", md)
            // exhaustedOn comes from a binary search with 60 s resolution.
            near(md!!.estimate, rd.estimate, "$label demand.estimate", 1e-3)
            near(md.overBy, rd.overBy, "$label demand.overBy", 1e-3)
            if (rd.exhaustedOn != null) {
                assertNotNull("$label exhaustedOn set", md.exhaustedOn)
                val got = Instant.parse(md.exhaustedOn).toEpochMilli()
                assertTrue("$label exhaustedOn ${md.exhaustedOn}", Math.abs(got - rd.exhaustedOn) <= 61_000)
            } else {
                assertNull("$label exhaustedOn undefined", md.exhaustedOn)
            }
        }

        // Surplus: last 7 days before reset and >= max(10, 10 %) expected unused.
        val sur = Surplus.expected(snap, fc, now)
        val untilReset = Instant.parse(snap.resetDate).toEpochMilli() - now
        val unused = snap.entitlement - rf.projectedUsed
        val expSur = if (snap.unlimited || snap.entitlement <= 0 || untilReset <= 0 || untilReset > 7 * D || unused < maxOf(10.0, snap.entitlement * 0.1)) {
            null
        } else {
            Math.floor(unused)
        }
        assertEquals("$label surplus", expSur, sur)

        // Cycle summary (archived when the cycle ends).
        val sum = Cycles.summarize(snap, i.history, opts, now)
        val real = rm.daily.filter { !it.estimated }
        val active = real.filter { it.used >= 0.5 }
        assertEquals("$label cycle.activeDays", active.size, sum.activeDays)
        near(sum.avgPerActiveDay, if (active.isNotEmpty()) active.sumOf { it.used } / active.size else 0.0, "$label cycle.avg")
        if (rd != null) {
            // Rounded estimate; exhaustedOn has 60 s resolution, so allow ±1.
            assertTrue("$label cycle.demand ${sum.demand}", sum.demand != null && Math.abs(sum.demand!! - rd.estimate) <= 1)
        } else {
            assertNull("$label cycle.demand", sum.demand)
        }
    }

    private fun matrix(tz: String) = withZone(tz) {
        val list = scenarios()
        assertTrue(list.size > 1000)
        val failures = ArrayList<String>()
        for (s in list) {
            try {
                checkScenario(s, tz)
            } catch (e: AssertionError) {
                failures.add(e.message?.lineSequence()?.first() ?: e.toString())
            }
        }
        assertEquals("${failures.size} of ${list.size} scenarios differ", emptyList<String>(), failures.take(20))
    }

    @Test fun referenceMatrixUtc() = matrix(TZS[0])

    @Test fun referenceMatrixBerlin() = matrix(TZS[1])

    @Test fun referenceMatrixLosAngeles() = matrix(TZS[2])

    // ------------------------------------------------------------- hand-computed

    @Test fun novemberBudgetDays() = withZone("UTC") {
        // Nov 2026 has 21 Mon–Fri, 13 Mon/Tue/Thu, 4 Sat, 30 calendar budget days.
        val now = dateUtc(2026, 10, 1)
        for ((wd, n) in listOf(listOf(1, 2, 3, 4, 5) to 21, listOf(1, 2, 4) to 13, listOf(6) to 4, listOf(0, 1, 2, 3, 4, 5, 6) to 30, emptyList<Int>() to 30)) {
            val f = ForecastCalc.compute(mkSnap(NOV_RESET, 300.0, 0.0, now), emptyList(), ForecastOptions(wd, 0.0), now)
            near(f.daysLeft, n.toDouble(), "daysLeft $wd")
            near(f.dailyBudget, 300.0 / n, "dailyBudget $wd")
        }
    }

    @Test fun februaryBudgetDays() = withZone("UTC") {
        val now = dateUtc(2027, 1, 1)
        for ((wd, n) in listOf(listOf(1, 2, 3, 4, 5) to 20, listOf(1, 2, 4) to 12, listOf(6) to 4, listOf(0, 1, 2, 3, 4, 5, 6) to 28)) {
            val f = ForecastCalc.compute(mkSnap(FEB_RESET, 300.0, 0.0, now), emptyList(), ForecastOptions(wd, 0.0), now)
            near(f.daysLeft, n.toDouble(), "daysLeft $wd")
        }
    }

    @Test fun partTimeMidMonthWithReserve() = withZone("UTC") {
        val now = dateUtc(2026, 10, 25, 12)
        val f = ForecastCalc.compute(mkSnap(NOV_RESET, 300.0, 150.0, now), emptyList(), ForecastOptions(listOf(1, 2, 4), 50.0), now)
        // Elapsed work days: 2,3,5,9,10,12,16,17,19,23,24 = 11 of 13; left: Thu 26, Mon 30.
        near(f.cycleElapsed, 11.0 / 13, "cycleElapsed")
        near(f.daysLeft, 2.0, "daysLeft")
        near(f.dailyBudget, (150.0 - 50) / 2, "dailyBudget")
        near(f.burnRate, 150.0 / 11, "burnRate (cycle average)")
        near(f.projectedUsed, 150 + 150.0 / 11 * 2, "projectedUsed")
        near(f.paceRatio, 150 / (300 * (11.0 / 13)), "paceRatio")
        assertEquals(PaceStatus.ON_TRACK, f.status)
        assertNull(f.exhaustionDate)
    }

    @Test fun saturdayOnlyWorker() = withZone("UTC") {
        val now = dateUtc(2026, 10, 28, 10)
        val f = ForecastCalc.compute(mkSnap(NOV_RESET, 300.0, 200.0, now), emptyList(), ForecastOptions(listOf(6), 0.0), now)
        near(f.daysLeft, 14.0 / 24, "daysLeft")
        // daysLeft < 1: the rest is spendable today.
        near(f.dailyBudget, 100.0, "dailyBudget")
        near(f.cycleElapsed, (3 + 10.0 / 24) / 4, "cycleElapsed")
    }

    @Test fun lastDayLastHour() {
        val now = dateUtc(2026, 10, 30, 23)
        val f = ForecastCalc.compute(mkSnap(NOV_RESET, 300.0, 290.0, now), emptyList(), ForecastOptions(listOf(0, 1, 2, 3, 4, 5, 6), 0.0), now)
        near(f.daysLeft, 1.0 / 24, "daysLeft")
        near(f.dailyBudget, 10.0, "dailyBudget")
    }

    @Test fun exhaustedMidMonth() = withZone("UTC") {
        // All days, 20/day from Nov 1 → empty after 15 days (Nov 16 00:00Z).
        val start = dateUtc(2026, 10, 1)
        val now = dateUtc(2026, 10, 20, 12)
        val history = ArrayList<HistoryPoint>()
        var t = start + 6 * H
        while (t <= now) {
            history.add(HistoryPoint(t, minOf(300.0, (t - start).toDouble() / D * 20)))
            t += 6 * H
        }
        val snap = mkSnap(NOV_RESET, 300.0, 300.0, now)
        val m = MetricsCalc.compute(snap, history, ForecastOptions(emptyList(), 0.0), now)
        assertEquals("streak ends when exhausted", 0, m.streakDays)
        near(m.demand!!.estimate, 20.0 * 30, "demand = 20/day × 30", 1e-3)
        assertEquals("2026-11-16T00", m.demand!!.exhaustedOn?.take(13))
        val idx = m.daily.indexOfFirst { it.date == "2026-11-16" }
        assertTrue(m.daily[idx].exhausted)
        assertTrue(!m.daily[idx - 1].exhausted)
        val f = ForecastCalc.compute(snap, history, ForecastOptions(emptyList(), 0.0), now)
        assertEquals(PaceStatus.EXHAUSTED, f.status)
        assertEquals(0.0, f.dailyBudget, 0.0)
        assertNull(f.exhaustionDate)
    }

    @Test fun daysOffWithoutUsageKeepTheStreak() = withZone("UTC") {
        // 5 per work day at 12:00 (plan is 300/13 ≈ 23), nothing on days off.
        val start = dateUtc(2026, 10, 1)
        val now = dateUtc(2026, 10, 25, 12)
        val wd = listOf(1, 2, 4)
        val history = ArrayList<HistoryPoint>()
        var used = 0.0
        var t = start
        while (t <= now) {
            val day = Instant.ofEpochMilli(t).atZone(ZoneOffset.UTC).dayOfWeek.value % 7
            history.add(HistoryPoint(t + 11 * H, used))
            if (day in wd) used += 5
            history.add(HistoryPoint(t + 13 * H, used))
            t += D
        }
        val real = history.filter { it.t <= now }
        val m = MetricsCalc.compute(mkSnap(NOV_RESET, 300.0, real.last().used, now), real, ForecastOptions(wd, 0.0), now)
        // Nov 2 … Nov 24: 11 work days within plan; the 12 days off (no usage) are skipped.
        assertEquals(11, m.streakDays)
    }
}
