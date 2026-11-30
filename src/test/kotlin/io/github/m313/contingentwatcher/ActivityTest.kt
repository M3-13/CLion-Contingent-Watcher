package io.github.m313.contingentwatcher

import com.google.gson.Gson
import io.github.m313.contingentwatcher.core.ActivityBook
import io.github.m313.contingentwatcher.core.ActivityBook.MAX_UNITS
import io.github.m313.contingentwatcher.core.ActivityKey
import io.github.m313.contingentwatcher.core.ActivityState
import io.github.m313.contingentwatcher.core.CommitInfo
import io.github.m313.contingentwatcher.core.DisplayOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Port of the VS Code extension's activity.test.ts (activity v2: work units end with a commit). */
class ActivityTest {
    private val t0 = dateLocal(2026, 10, 20, 10)
    private val min = 60_000L
    private val re = ActivityBook.compileTicketPattern(ActivityBook.DEFAULT_TICKET_PATTERN)
    private val main = ActivityKey("app", "main")
    private val me = "me@example.com"

    private fun commit(hash: String, parents: List<String>, message: String, email: String? = me, time: Long? = t0) =
        CommitInfo(hash, message, parents, email, time)

    private fun commit(hash: String, parent: String, message: String, email: String? = me, time: Long? = t0) =
        commit(hash, listOf(parent), message, email, time)

    /** Works `minutes` on key (in 30 s ticks), starting at t. */
    private fun work(s0: ActivityState, key: ActivityKey?, t: Long, minutes: Int): ActivityState {
        var s = s0
        for (i in 1..minutes * 2) s = ActivityBook.addActiveTime(s, key, t + i * 30_000L, 30_000)
        return s
    }

    private fun view(s: ActivityState, ticketUrl: String = "") = ActivityBook.buildItems(s.units, DisplayOptions(re, ticketUrl))

    private fun opts(ticketUrl: String? = null) = DisplayOptions(re, ticketUrl)

    // ------------------------------------------------------------------ commit detection

    @Test fun ownCommit() {
        assertTrue(ActivityBook.isOwnCommit(commit("b", "a", "x"), "a", me, t0))
        assertTrue(ActivityBook.isOwnCommit(commit("b", "a", "x", email = " Me@Example.COM "), "a", me, t0))
        assertTrue("unknown date is fine", ActivityBook.isOwnCommit(commit("b", "a", "x", time = null), "a", me, t0))
    }

    @Test fun notAnOwnCommit() {
        // Checkout to an unrelated commit / branch.
        assertFalse(ActivityBook.isOwnCommit(commit("z", "y", "x"), "a", me, t0))
        // Fast-forward pull of a colleague's commit on top of our HEAD.
        assertFalse(ActivityBook.isOwnCommit(commit("b", "a", "x", email = "colleague@example.com"), "a", me, t0))
        // Merge commit.
        assertFalse(ActivityBook.isOwnCommit(commit("m", listOf("a", "o"), "Merge branch 'main'"), "a", me, t0))
        // Amend / rebase: same parent as the old HEAD, not the old HEAD itself.
        assertFalse(ActivityBook.isOwnCommit(commit("a2", "p", "x"), "a", me, t0))
        // Own commit made long ago elsewhere and pulled now.
        assertFalse(ActivityBook.isOwnCommit(commit("b", "a", "x", time = t0 - ActivityBook.RECENT_COMMIT_MS - min), "a", me, t0))
        // No user.email / no previous HEAD / HEAD unchanged.
        assertFalse(ActivityBook.isOwnCommit(commit("b", "a", "x"), "a", null, t0))
        assertFalse(ActivityBook.isOwnCommit(commit("b", "a", "x", email = null), "a", me, t0))
        assertFalse(ActivityBook.isOwnCommit(commit("b", "a", "x"), null, me, t0))
        assertFalse(ActivityBook.isOwnCommit(commit("a", "a", "x"), "a", me, t0))
    }

    @Test fun newOwnCommitsWalksBackOldestFirst() {
        val db = mutableMapOf("b" to commit("b", "a", "one"), "c" to commit("c", "b", "two"), "d" to commit("d", "c", "three"))
        val get = { h: String -> db[h] }
        assertEquals(listOf("b", "c", "d"), ActivityBook.newOwnCommits("a", "d", get, me, t0).map { it.hash })
        assertEquals(listOf("b"), ActivityBook.newOwnCommits("a", "b", get, me, t0).map { it.hash })
        // Chain does not reach the previous HEAD (checkout to another branch).
        assertEquals(emptyList<CommitInfo>(), ActivityBook.newOwnCommits("x", "d", get, me, t0))
        // A colleague's commit in between (pull): nothing counts.
        db["c"] = commit("c", "b", "two", email = "other@example.com")
        assertEquals(emptyList<CommitInfo>(), ActivityBook.newOwnCommits("a", "d", get, me, t0))
        // Unchanged HEAD, unknown previous HEAD, no email, failing lookup.
        assertEquals(emptyList<CommitInfo>(), ActivityBook.newOwnCommits("a", "a", get, me, t0))
        assertEquals(emptyList<CommitInfo>(), ActivityBook.newOwnCommits(null, "b", get, me, t0))
        assertEquals(emptyList<CommitInfo>(), ActivityBook.newOwnCommits("a", "b", get, "", t0))
        assertEquals(emptyList<CommitInfo>(), ActivityBook.newOwnCommits("a", "b", { throw IllegalStateException("bad object") }, me, t0))
    }

    @Test fun newOwnCommitsGivesUpAfterMaxChain() {
        val get = { h: String -> commit(h, (h.toInt() - 1).toString(), "c$h") }
        assertEquals(10, ActivityBook.newOwnCommits("0", "10", get, me, t0).size)
        assertEquals(emptyList<CommitInfo>(), ActivityBook.newOwnCommits("0", "11", get, me, t0))
    }

    // ------------------------------------------------------------------ units

    @Test fun commitClosesOpenUnitOfItsRepoAndBranch() {
        var s = work(ActivityBook.emptyState(), main, t0, 20)
        s = ActivityBook.addUsage(s, main, t0 + 10 * min, 4.0)
        s = work(s, ActivityKey("app", "feature"), t0, 5)
        s = ActivityBook.closeWithCommit(s, main, commit("b", "a", "Fix login redirect\n\nLonger body", time = t0 + 21 * min), t0 + 22 * min)
        assertEquals(1, s.units.size)
        val u = s.units[0]
        assertEquals("commit", u.kind)
        assertEquals(20 * min, u.activeMs)
        assertEquals(4.0, u.used, 0.0)
        assertEquals(t0 + 21 * min, u.end)
        assertEquals(t0, u.start)
        assertEquals("other branches stay open", listOf("feature"), s.open.map { it.branch })
        val item = view(s)[0]
        assertEquals("commit", item.kind)
        assertEquals("Fix login redirect", item.title)
        assertEquals(listOf("Fix login redirect"), item.details)
        assertEquals(1, item.commits)
        assertEquals(20L, item.activeMinutes)
        // New work on main starts a fresh unit.
        s = work(s, main, t0 + 30 * min, 3)
        assertEquals(3 * min, s.open.first { it.branch == "main" }.activeMs)
    }

    @Test fun quickSuccessiveCommitsAndDuplicates() {
        var s = work(ActivityBook.emptyState(), main, t0, 10)
        s = ActivityBook.closeWithCommit(s, main, commit("b", "a", "one", time = t0 + 11 * min), t0 + 11 * min)
        s = ActivityBook.closeWithCommit(s, main, commit("c", "b", "two", time = t0 + 11 * min + 5000), t0 + 11 * min)
        s = ActivityBook.closeWithCommit(s, main, commit("c", "b", "two"), t0 + 12 * min)
        assertEquals(listOf("two" to 0L, "one" to 10 * min), s.units.map { it.message to it.activeMs })
    }

    @Test fun unitStartAndTimestamps() {
        val s = work(ActivityBook.emptyState(), main, t0, 1)
        assertEquals("first tick counts back by its length", t0, s.open[0].start)
        assertEquals(t0 + min, s.open[0].end)
        assertEquals("no project, no unit", 0, ActivityBook.addActiveTime(ActivityBook.emptyState(), null, t0, 30_000).open.size)
    }

    @Test fun idleHandling() {
        assertTrue(ActivityBook.countsAsActive(t0, t0 - ActivityBook.IDLE_MS, true))
        assertFalse(ActivityBook.countsAsActive(t0, t0 - ActivityBook.IDLE_MS - 1, true))
        assertFalse(ActivityBook.countsAsActive(t0, t0, false))
        assertTrue(ActivityBook.attributesUsage(t0, t0 - 4 * ActivityBook.IDLE_MS))
        assertFalse(ActivityBook.attributesUsage(t0, t0 - 4 * ActivityBook.IDLE_MS - 1))
    }

    @Test fun headsPerRepositoryRoot() {
        val s = ActivityBook.setHead(ActivityBook.emptyState(), "/w/app", "a")
        assertSame(s, ActivityBook.setHead(s, "/w/app", "a"))
        assertEquals(mapOf("/w/app" to "a", "/w/lib" to "x"), ActivityBook.setHead(s, "/w/lib", "x").heads)
    }

    // ------------------------------------------------------------------ tickets

    @Test fun ticketExtraction() {
        assertEquals(listOf("PROJ-12", "#45", "AB#678"), ActivityBook.extractTickets("PROJ-12: fix, refs #45 and AB#678", re))
        assertEquals(emptyList<String>(), ActivityBook.extractTickets("Fix UTF-8 and SHA-256 handling, see RFC-7231, ISO-8601", re))
        assertEquals(listOf("ABC2-7"), ActivityBook.extractTickets("feature/ABC2-7-login", re))
        assertEquals(emptyList<String>(), ActivityBook.extractTickets("color &#123; and issue#5 and x-1", re))
        assertEquals(listOf("PROJ-1"), ActivityBook.extractTickets("PROJ-1 PROJ-1", re))
        assertEquals(emptyList<String>(), ActivityBook.extractTickets(null, re))
    }

    @Test fun ticketPrecedence() {
        assertEquals("PROJ-2", ActivityBook.ticketFor("PROJ-2 fix", "feature/PROJ-1-login", re))
        assertEquals("PROJ-1", ActivityBook.ticketFor("fix typo", "feature/PROJ-1-login", re))
        assertNull(ActivityBook.ticketFor("fix typo", "main", re))
    }

    @Test fun customTicketPattern() {
        val custom = ActivityBook.compileTicketPattern("""ticket-(\d+)""")
        assertEquals(listOf("9", "10"), ActivityBook.extractTickets("ticket-9 and ticket-10", custom))
        assertEquals(re.pattern, ActivityBook.compileTicketPattern("([").pattern)
        assertEquals(re.pattern, ActivityBook.compileTicketPattern("x*").pattern)
        assertEquals(re.pattern, ActivityBook.compileTicketPattern("  ").pattern)
        assertEquals(re.pattern, ActivityBook.compileTicketPattern(null).pattern)
    }

    @Test fun ticketLinks() {
        assertEquals("https://jira.example.com/browse/PROJ-1", ActivityBook.ticketLink("https://jira.example.com/browse/{id}", "PROJ-1"))
        assertEquals("https://github.com/o/r/issues/45", ActivityBook.ticketLink("https://github.com/o/r/issues/{id}", "#45"))
        assertEquals("https://dev.azure.com/o/p/_workitems/edit/678", ActivityBook.ticketLink("https://dev.azure.com/o/p/_workitems/edit/{id}", "AB#678"))
        assertEquals("https://t.example.com/X-1", ActivityBook.ticketLink("https://t.example.com/", "X-1"))
        assertNull(ActivityBook.ticketLink("", "X-1"))
        assertNull(ActivityBook.ticketLink("javascript:alert({id})", "X-1"))
        assertNull(ActivityBook.ticketLink("https://t/{id}", null))
        assertEquals("https://t/a%20b%2Fc", ActivityBook.ticketLink("https://t/{id}", "a b/c"))
    }

    // ------------------------------------------------------------------ grouping

    @Test fun groupingBySameTicket() {
        var s = ActivityBook.emptyState()
        val feat = ActivityKey("app", "feature/PROJ-1-login")
        s = work(s, feat, t0, 30)
        s = ActivityBook.addUsage(s, feat, t0 + min, 2.0)
        s = ActivityBook.closeWithCommit(s, feat, commit("b", "a", "Login form", time = t0 + 31 * min), t0)
        s = work(s, main, t0 + 40 * min, 10)
        s = ActivityBook.closeWithCommit(s, main, commit("c", "x", "Fix typo", time = t0 + 51 * min), t0)
        s = work(s, main, t0 + 60 * min, 15)
        s = ActivityBook.addUsage(s, main, t0 + 61 * min, 1.25)
        s = ActivityBook.closeWithCommit(s, main, commit("d", "c", "PROJ-1: validation", time = t0 + 76 * min), t0)
        val items = view(s, "https://jira/{id}")
        assertEquals(listOf("ticket" to "PROJ-1", "commit" to "Fix typo"), items.map { it.kind to it.title })
        val t = items[0]
        assertEquals("PROJ-1", t.ticket)
        assertEquals("https://jira/PROJ-1", t.ticketUrl)
        assertEquals(2, t.commits)
        assertEquals(45L, t.activeMinutes)
        assertEquals(3.3, t.used, 0.0)
        assertEquals(t0, t.start)
        assertEquals(t0 + 76 * min, t.end)
        assertEquals("newest first", listOf("PROJ-1: validation", "Login form"), t.details)
        assertEquals("newest unit", "main", t.branch)
        assertNull(items[1].ticket)
        assertNull(items[1].ticketUrl)
    }

    @Test fun groupingDetailsAndGitHubIssuesPerRepository() {
        var s = ActivityBook.emptyState()
        for (i in 0 until 7) s = ActivityBook.closeWithCommit(s, main, commit("h$i", "p", "Step $i #7", time = t0 + i * min), t0)
        s = ActivityBook.closeWithCommit(s, ActivityKey("lib", "main"), commit("l1", "p", "Other repo #7", time = t0 - min), t0)
        val items = view(s)
        assertEquals(2, items.size)
        assertEquals(7, items[0].commits)
        assertEquals(listOf("Step 6 #7", "Step 5 #7", "Step 4 #7", "Step 3 #7", "Step 2 #7"), items[0].details)
        assertEquals("lib", items[1].repo)
    }

    @Test fun groupingJiraAcrossRepositories() {
        var s = ActivityBook.emptyState()
        s = ActivityBook.closeWithCommit(s, main, commit("a1", "p", "PROJ-3 api", time = t0), t0)
        s = ActivityBook.closeWithCommit(s, ActivityKey("web", "main"), commit("b1", "p", "PROJ-3 ui", time = t0 + min), t0)
        assertEquals(1, view(s).size)
    }

    @Test fun groupingOrderAndLimit() {
        var s = ActivityBook.emptyState()
        s = ActivityBook.closeWithCommit(s, main, commit("1", "p", "XY-1 first", time = t0), t0)
        s = ActivityBook.closeWithCommit(s, main, commit("2", "p", "plain", time = t0 + min), t0)
        s = ActivityBook.closeWithCommit(s, main, commit("3", "p", "XY-1 again", time = t0 + 2 * min), t0)
        assertEquals(listOf("XY-1", "plain"), view(s).map { it.title })
        assertEquals(1, ActivityBook.buildItems(s.units, DisplayOptions(re, limit = 1)).size)
    }

    // ------------------------------------------------------------------ manual tasks

    @Test fun manualTaskTakesAllTimeAndUsage() {
        var s = work(ActivityBook.emptyState(), main, t0, 5)
        s = ActivityBook.startManual(s, "  Review release notes ", main, t0 + 10 * min)
        s = work(s, main, t0 + 10 * min, 20)
        s = ActivityBook.addUsage(s, main, t0 + 15 * min, 3.0)
        assertEquals("git unit unchanged while the task runs", 5 * min, s.open[0].activeMs)
        val cur = ActivityBook.currentWork(s, main, opts())!!
        assertTrue(cur.manual)
        assertEquals("Review release notes", cur.title)
        assertEquals(20L, cur.activeMinutes)
        assertEquals(3.0, cur.used, 0.0)
        s = ActivityBook.finishManual(s, t0 + 40 * min)
        assertNull(s.manual)
        val item = view(s)[0]
        assertEquals("manual", item.kind)
        assertEquals("Review release notes", item.title)
        assertEquals(listOf("Review release notes"), item.details)
        assertEquals(20L, item.activeMinutes)
        assertEquals(3.0, item.used, 0.0)
        assertEquals(0, item.commits)
        assertEquals(t0 + 10 * min, item.start)
        assertEquals(t0 + 40 * min, item.end)
        // Afterwards time goes to the git unit again.
        s = work(s, main, t0 + 50 * min, 1)
        assertEquals(6 * min, s.open[0].activeMs)
        assertSame("finishing without a task is a no-op", s, ActivityBook.finishManual(s, t0))
    }

    @Test fun startingAnotherTaskFinishesTheRunningOne() {
        var s = ActivityBook.startManual(ActivityBook.emptyState(), "First", null, t0)
        s = work(s, null, t0, 2)
        assertSame(s, ActivityBook.startManual(s, "   ", null, t0))
        s = ActivityBook.startManual(s, "Second", null, t0 + 5 * min)
        assertEquals("Second", s.manual?.name)
        assertEquals(1, s.units.size)
        assertEquals("First", s.units[0].message)
        assertEquals(2 * min, s.units[0].activeMs)
    }

    @Test fun manualTaskWithTicketGroupsWithCommits() {
        var s = ActivityBook.startManual(ActivityBook.emptyState(), "PROJ-9 spec review", main, t0)
        s = work(s, main, t0, 10)
        assertEquals("https://j/PROJ-9", ActivityBook.currentWork(s, main, opts("https://j/{id}"))!!.ticketUrl)
        s = ActivityBook.finishManual(s, t0 + 10 * min)
        assertEquals(listOf("manual" to "PROJ-9"), view(s).map { it.kind to it.title })
        s = ActivityBook.closeWithCommit(s, main, commit("b", "a", "PROJ-9 implement", time = t0 + 20 * min), t0)
        val items = view(s)
        assertEquals(1, items.size)
        assertEquals("ticket", items[0].kind)
        assertEquals(10L, items[0].activeMinutes)
        assertEquals(listOf("PROJ-9 implement", "PROJ-9 spec review"), items[0].details)
    }

    @Test fun currentWorkFromOpenUnit() {
        var s = work(ActivityBook.emptyState(), ActivityKey("app", "feature/PROJ-4-x"), t0, 4)
        s = work(s, main, t0, 2)
        val feat = ActivityBook.currentWork(s, ActivityKey("app", "feature/PROJ-4-x"), opts())!!
        assertEquals("PROJ-4", feat.title)
        assertFalse(feat.manual)
        assertEquals(4L, feat.activeMinutes)
        val m = ActivityBook.currentWork(s, main, opts())!!
        assertNull("caller shows \"Uncommitted work on main\"", m.title)
        assertEquals("main", m.branch)
        assertNull(ActivityBook.currentWork(s, ActivityKey("app", "other"), opts()))
        assertNull(ActivityBook.currentWork(s, null, opts()))
    }

    // ------------------------------------------------------------------ migration, cap

    @Test fun migrationOfOldItems() {
        val old = json(
            """[
              {"id":"app::main::2026-11-19","repo":"app","branch":"main","day":"2026-11-19","start":${t0 - 86_400_000},"end":${t0 - 86_000_000},"activeMs":${30 * min},"used":2},
              {"id":"app::feature/x","repo":"app","branch":"feature/x","detail":"Add x","start":${t0 - 5000},"end":$t0,"activeMs":${10 * min},"used":1},
              {"bogus":true}
            ]""",
        )
        val s = ActivityBook.migrate(old)
        assertEquals(2, s.version)
        assertEquals(2, s.units.size)
        assertTrue(s.units.all { it.kind == "legacy" })
        val items = view(s)
        assertEquals(
            listOf(Triple("legacy", "feature/x", listOf("Add x")), Triple("legacy", "main · 2026-11-19", emptyList())),
            items.map { Triple(it.kind, it.title, it.details) },
        )
        assertEquals(30L, items[1].activeMinutes)
        assertNull(items[0].ticket)
        // Custom legacy title (the plugin formats the day).
        assertEquals("T:feature/x", ActivityBook.buildItems(s.units, DisplayOptions(re, legacyTitle = { u -> "T:${u.branch}" }))[0].title)
        // Legacy items survive new work and are not grouped.
        assertEquals(3, ActivityBook.closeWithCommit(s, main, commit("b", "a", "new"), t0).units.size)
    }

    @Test fun migrationRoundTripAndGarbage() {
        var s = work(ActivityBook.emptyState(), main, t0, 1)
        s = ActivityBook.startManual(ActivityBook.setHead(s, "/w/app", "a"), "Task", main, t0)
        s = ActivityBook.closeWithCommit(s, main, commit("b", "a", "Done"), t0)
        // Stored as JSON (Gson) by ContingentStore.
        assertEquals(s, ActivityBook.migrate(json(Gson().toJson(s))))
        for (raw in listOf("null", "\"x\"", "42", """{"version":1}""", "{}")) {
            assertEquals(raw, ActivityBook.emptyState(), ActivityBook.migrate(json(raw)))
        }
        assertEquals(ActivityBook.emptyState(), ActivityBook.migrate(null))
    }

    @Test fun capKeepsNewestUnits() {
        var s = ActivityBook.emptyState()
        for (i in 0 until MAX_UNITS + 20) s = ActivityBook.closeWithCommit(s, main, commit("h$i", "p", "c$i", time = t0 + i * 1000L), t0)
        assertEquals(MAX_UNITS, s.units.size)
        assertEquals("c${MAX_UNITS + 19}", s.units[0].message)
        assertFalse(s.units.any { it.message == "c0" })
        // Migration caps too.
        val many = (0 until MAX_UNITS + 5).joinToString(",", "[", "]") { """{"id":"$it","repo":"r","start":$it,"end":$it,"activeMs":0,"used":0}""" }
        assertEquals(MAX_UNITS, ActivityBook.migrate(json(many)).units.size)
    }
}
