package io.github.m313.contingentwatcher

import io.github.m313.contingentwatcher.core.ActivityBook
import io.github.m313.contingentwatcher.core.ActivityKey
import io.github.m313.contingentwatcher.core.Appearance
import io.github.m313.contingentwatcher.core.CommitInfo
import io.github.m313.contingentwatcher.core.Cycles
import io.github.m313.contingentwatcher.core.ForecastCalc
import io.github.m313.contingentwatcher.core.ForecastOptions
import io.github.m313.contingentwatcher.core.HistoryPoint
import io.github.m313.contingentwatcher.core.IconStyle
import io.github.m313.contingentwatcher.core.PaceStatus
import io.github.m313.contingentwatcher.core.Surplus
import io.github.m313.contingentwatcher.core.TIPS
import io.github.m313.contingentwatcher.core.Tips
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FeaturesTest : UtcZoneTest() {
    private val opts = ForecastOptions(ALL_DAYS, 0.0)

    @Test fun surplusShownInLastWeek() {
        val now = dateUtc(2026, 10, 27)
        val s = snap(100.0, now)
        val unused = Surplus.expected(s, ForecastCalc.compute(s, emptyList(), opts, now), now)
        assertTrue(unused != null && unused > 100)
    }

    @Test fun surplusNotShownEarlyOrOnPlan() {
        val early = dateUtc(2026, 10, 10)
        val s1 = snap(10.0, early)
        assertNull(Surplus.expected(s1, ForecastCalc.compute(s1, emptyList(), opts, early), early))
        val late = dateUtc(2026, 10, 27)
        val s2 = snap(270.0, late)
        assertNull(Surplus.expected(s2, ForecastCalc.compute(s2, emptyList(), opts, late), late))
    }

    @Test fun cycleSummaryAndAddCycle() {
        val now = dateUtc(2026, 10, 30, 20)
        val history = listOf(
            HistoryPoint(dateUtc(2026, 10, 28, 1), 100.0),
            HistoryPoint(dateUtc(2026, 10, 28, 23), 140.0),
            HistoryPoint(dateUtc(2026, 10, 29, 23), 150.0),
        )
        val sum = Cycles.summarize(snap(150.0, now), history, opts, now)
        assertEquals(150.0, sum.used, 0.0)
        assertTrue(sum.peakDay != null && sum.peakDay!!.used >= 30)
        assertTrue(sum.activeDays >= 1)
        val older = sum.copy(resetDate = "2026-11-01T00:00:00.000Z")
        val list = Cycles.add(Cycles.add(listOf(older), sum), sum.copy(used = 151.0))
        assertEquals(2, list.size)
        assertEquals(151.0, list[0].used, 0.0)
    }

    @Test fun activityTimeAccumulatesUntilACommitClosesTheUnit() {
        val t0 = dateLocal(2026, 10, 20, 10)
        val main = ActivityKey("app", "main")
        var s = ActivityBook.addActiveTime(ActivityBook.emptyState(), main, t0, 30_000)
        s = ActivityBook.addActiveTime(s, main, t0 + DAY, 30_000)
        s = ActivityBook.addActiveTime(s, ActivityKey("app", "feature/login"), t0, 30_000)
        assertEquals(2, s.open.size)
        assertEquals(60_000L, s.open.first { it.branch == "main" }.activeMs)
        s = ActivityBook.closeWithCommit(s, main, CommitInfo("b", "Add login form", listOf("a")), t0 + DAY)
        assertEquals(1, s.units.size)
        assertEquals(60_000L, s.units[0].activeMs)
        assertEquals("feature branch unit stays open", 1, s.open.size)
        assertTrue(ActivityBook.compileTicketPattern(null).containsMatchIn("PROJ-1"))
    }

    @Test fun activityUsageOnlyForPositiveAmounts() {
        val t0 = dateLocal(2026, 10, 20, 10)
        val key = ActivityKey("app", "feature/x")
        var s = ActivityBook.addUsage(ActivityBook.emptyState(), key, t0, 3.0)
        s = ActivityBook.addUsage(s, key, t0, 0.0)
        s = ActivityBook.addUsage(s, key, t0, -2.0)
        assertEquals(3.0, s.open[0].used, 0.0)
    }

    @Test fun appearance() {
        assertNull(Appearance.resolveColor("auto"))
        assertEquals("#14b8a6", Appearance.resolveColor("teal"))
        assertEquals("#ABC", Appearance.resolveColor("#ABC"))
        assertNull(Appearance.resolveColor("red; injection"))
        assertEquals(4, Appearance.fillLevel(300.0, 300.0))
        assertEquals(1, Appearance.fillLevel(1.0, 300.0))
        assertEquals(0, Appearance.fillLevel(0.0, 300.0))
        assertEquals("contingent-level-3", Appearance.iconFor(IconStyle.GAUGE, 3))
        assertEquals("contingent-battery-2", Appearance.iconFor(IconStyle.BATTERY, 2))
        assertNull(Appearance.iconFor(IconStyle.NONE, 2))
        assertEquals("#aabbcc", Appearance.hex6("#ABC"))
    }

    @Test fun tipIdsUnique() {
        assertEquals(TIPS.size, TIPS.map { it.id }.toSet().size)
        TIPS.forEach { assertTrue(it.id, it.`when`.isNotEmpty()) }
    }

    @Test fun situations() {
        assertEquals(listOf("surplus", "onTrack", "lateMonth"), Tips.situationsFor(Tips.SituationInput(PaceStatus.ON_TRACK, 0.9, true)))
        assertEquals(listOf("ahead", "earlyMonth"), Tips.situationsFor(Tips.SituationInput(PaceStatus.AHEAD, 0.1, false)))
        assertEquals(listOf("critical"), Tips.situationsFor(Tips.SituationInput(PaceStatus.CRITICAL, 0.5, false)))
    }

    @Test fun relevantTipsBounds() {
        for (s in listOf("onTrack", "ahead", "critical", "exhausted", "unlimited", "surplus")) {
            for (seed in 0 until 31) {
                val tips = Tips.relevant(listOf(s), seed.toDouble())
                assertTrue("$s: ${tips.size}", tips.size in 3..5)
                assertEquals(tips.size, tips.map { it.id }.toSet().size)
                if (TIPS.any { s in it.`when` }) assertTrue("$s seed $seed", s in tips[0].`when`)
            }
        }
    }

    @Test fun relevantTipsDeterministicAndRotating() {
        assertEquals(Tips.relevant(listOf("ahead"), 4.0).map { it.id }, Tips.relevant(listOf("ahead"), 4.0).map { it.id })
        assertTrue((0 until 31).map { Tips.relevant(listOf("general"), it.toDouble())[0].id }.toSet().size > 1)
        assertTrue(Tips.pick(listOf("critical"), 2.0).id.isNotEmpty())
        assertTrue(Tips.pick(listOf("ahead"), -7.5).id.isNotEmpty())
    }

    @Test fun tipsAreUnitNeutral() {
        // Tips are shown for both billing units, so none may name one ("spare credits").
        val word = Regex("""\bcredits?\b""", RegexOption.IGNORE_CASE)
        TIPS.forEach { assertFalse(it.id, word.containsMatchIn(it.text)) }
        val de = json(FeaturesTest::class.java.getResourceAsStream("/l10n/bundle.l10n.de.json")!!.reader(Charsets.UTF_8).readText()).asJsonObject
        val tip = TIPS.first { it.id == "surplusInstructions" }
        assertTrue(tip.text.contains("spare allowance"))
        // German translation exists for the new wording and is neutral too.
        val text = de.get(tip.text)?.asString
        assertTrue("German translation for surplusInstructions", text != null)
        assertFalse(text!!.contains("Credits"))
    }

    @Test fun everyTipHasAGermanTranslation() {
        val de = json(FeaturesTest::class.java.getResourceAsStream("/l10n/bundle.l10n.de.json")!!.reader(Charsets.UTF_8).readText()).asJsonObject
        assertEquals(40, TIPS.size)
        TIPS.forEach { assertTrue(it.id, de.has(it.text)) }
    }
}
