package io.github.m313.contingentwatcher.core

import com.google.gson.JsonElement
import com.google.gson.JsonObject

/*
 * Pure bookkeeping for "what did I work on and how long did it take".
 *
 * Model: per repo+branch there is an *open* unit that collects active editor
 * time and allowance usage. A unit ends with the user's own commit (on any
 * branch, including main/master) or, for manually started tasks, when the
 * task is finished. Finished units are stored; for display, units with the
 * same ticket id are grouped into one item.
 */

data class ActivityKey(
    /** Repository folder name (or project name without git). */
    val repo: String,
    /** Branch name, null without git. */
    val branch: String? = null,
)

/** A finished piece of work. */
data class WorkUnit(
    val id: String,
    /** commit | manual | legacy */
    val kind: String,
    val repo: String,
    val branch: String? = null,
    /** Commit message (truncated), manual task name, or the old last-commit detail. */
    val message: String? = null,
    /** Commit hash ('commit' units). */
    val hash: String? = null,
    /** Local date (YYYY-MM-DD) of old per-day items ('legacy' units). */
    val day: String? = null,
    val start: Long,
    val end: Long,
    val activeMs: Long,
    val used: Double,
    val commits: Int,
)

/** Work not yet committed (one per repo+branch). */
data class OpenUnit(
    val repo: String,
    val branch: String? = null,
    val start: Long,
    /** Last activity. */
    val end: Long,
    val activeMs: Long,
    val used: Double,
)

/** A manually started task: while it runs, all time and usage go to it. */
data class ManualTask(
    val name: String,
    val repo: String? = null,
    val branch: String? = null,
    val start: Long,
    val end: Long,
    val activeMs: Long,
    val used: Double,
)

data class ActivityState(
    val version: Int = 2,
    /** Finished units, newest first. */
    val units: List<WorkUnit> = emptyList(),
    val open: List<OpenUnit> = emptyList(),
    val manual: ManualTask? = null,
    /** Last seen HEAD commit per repository root, to detect new commits across restarts. */
    val heads: Map<String, String> = emptyMap(),
)

data class CommitInfo(
    val hash: String,
    val message: String,
    val parents: List<String>,
    val authorEmail: String? = null,
    /** Epoch ms (commit date, else author date). */
    val time: Long? = null,
)

/** A finished item for the dashboard (see the `activity.items` contract). */
data class ActivityItemView(
    val id: String,
    val title: String,
    val ticket: String?,
    val ticketUrl: String?,
    val details: List<String>,
    /** ticket | commit | manual | legacy */
    val kind: String,
    val repo: String,
    val branch: String?,
    val start: Long,
    val end: Long,
    val activeMinutes: Long,
    val used: Double,
    val commits: Int,
)

/** The unit currently worked on (see the `activity.current` contract). */
data class CurrentView(
    /** null → the caller shows "Uncommitted work on <branch>". */
    val title: String?,
    val ticket: String?,
    val ticketUrl: String?,
    val manual: Boolean,
    val repo: String?,
    val branch: String?,
    val startedAt: Long,
    val activeMinutes: Long,
    val used: Double,
)

class DisplayOptions(
    val ticketPattern: Regex,
    val ticketUrl: String? = null,
    /** Title of a legacy item (default: branch or repo, plus the day for per-day items). */
    val legacyTitle: ((WorkUnit) -> String)? = null,
    /** Max number of items. */
    val limit: Int = 50,
)

object ActivityBook {
    const val MAX_UNITS = 300
    const val MAX_OPEN = 30
    /** Max length of a stored commit message. */
    private const val MAX_MESSAGE = 300
    /** No editor activity for this long counts as a pause. */
    const val IDLE_MS = 5 * 60 * 1000L
    /** Usage is only attributed if there was editor activity this recently. */
    const val USAGE_WINDOW_MS = 4 * IDLE_MS
    /** A commit older than this when we first see it was not just made here (e.g. pulled). */
    const val RECENT_COMMIT_MS = 60 * 60 * 1000L
    /** How many commits to walk back when HEAD moved by more than one commit. */
    const val MAX_CHAIN = 10

    /**
     * Default ticket pattern: Azure Boards (AB#123), Jira-style keys (PROJ-123,
     * not UTF-8/SHA-256/ISO-8601/RFC-…/CVE-…/HTTP-…) and GitHub issues (#123).
     */
    const val DEFAULT_TICKET_PATTERN =
        """\bAB#\d+\b|\b(?!(?:UTF|SHA|ISO|RFC|CVE|HTTP)-)[A-Z][A-Z0-9]+-\d+\b|(?<![\w#&])#\d+\b"""

    fun emptyState(): ActivityState = ActivityState()

    fun localDate(t: Long): String = Time.localIsoDate(t)

    // ------------------------------------------------------------------ idle handling

    /** A tick counts as active time: IDE focused and editor activity within IDLE_MS. */
    fun countsAsActive(now: Long, lastSignal: Long, focused: Boolean): Boolean = focused && now - lastSignal <= IDLE_MS

    /** Newly used allowance is attributed only if the user was working recently. */
    fun attributesUsage(now: Long, lastSignal: Long): Boolean = now - lastSignal <= USAGE_WINDOW_MS

    // ------------------------------------------------------------------ tickets

    /** Compiles the ticket pattern; falls back to the default if it is empty, invalid or matches the empty string. */
    fun compileTicketPattern(pattern: String?): Regex {
        if (!pattern.isNullOrBlank()) {
            try {
                val re = Regex(pattern)
                if (!re.containsMatchIn("")) return re
            } catch (_: Exception) {
                // fall through
            }
        }
        return Regex(DEFAULT_TICKET_PATTERN)
    }

    /** Ticket ids in a text, in order of appearance, without duplicates. Uses capture group 1 if the pattern has one. */
    fun extractTickets(text: String?, re: Regex): List<String> {
        if (text.isNullOrEmpty()) return emptyList()
        val out = ArrayList<String>()
        for (m in re.findAll(text)) {
            val g1 = if (m.groups.size > 1) m.groups[1]?.value else null
            val id = (g1 ?: m.value).trim()
            if (id.isNotEmpty() && id !in out) out.add(id)
        }
        return out
    }

    /** The ticket of a piece of work: ids in the message come first, then the branch name. */
    fun ticketFor(message: String?, branch: String?, re: Regex): String? =
        extractTickets(message, re).firstOrNull() ?: extractTickets(branch, re).firstOrNull()

    private val HTTP = Regex("^https?://", RegexOption.IGNORE_CASE)
    private val HASH_PREFIX = Regex("^[A-Za-z]*#")

    /**
     * Link for a ticket from a template with an {id} placeholder (appended if
     * missing). For #123 and AB#123 only the number is inserted. Only http(s).
     */
    fun ticketLink(template: String?, ticket: String?): String? {
        val t = template?.trim()
        if (t.isNullOrEmpty() || ticket.isNullOrEmpty() || !HTTP.containsMatchIn(t)) return null
        val id = encodeUriComponent(ticket.replaceFirst(HASH_PREFIX, ""))
        return if (t.contains("{id}")) t.replace("{id}", id) else t + id
    }

    /** Like JavaScript's encodeURIComponent. */
    fun encodeUriComponent(s: String): String {
        val hex = "0123456789ABCDEF"
        val sb = StringBuilder()
        for (b in s.toByteArray(Charsets.UTF_8)) {
            val c = b.toInt() and 0xff
            val ch = c.toChar()
            if (c < 0x80 && (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch in "-_.!~*'()")) {
                sb.append(ch)
            } else {
                sb.append('%').append(hex[c shr 4]).append(hex[c and 0xf])
            }
        }
        return sb.toString()
    }

    fun subject(message: String?): String = (message ?: "").split('\n')[0].trim().take(120)

    // ------------------------------------------------------------------ recording

    private fun sameKey(repo: String?, branch: String?, key: ActivityKey) = repo == key.repo && (branch ?: "") == (key.branch ?: "")

    /** Changes the open unit of key, creating it (starting at `start`) if needed. */
    private fun withOpen(s: ActivityState, key: ActivityKey, start: Long, change: (OpenUnit) -> OpenUnit): ActivityState {
        val existing = s.open.firstOrNull { sameKey(it.repo, it.branch, key) }
        if (existing != null) return s.copy(open = s.open.map { if (it === existing) change(it) else it })
        val o = change(OpenUnit(key.repo, key.branch, start, start, 0, 0.0))
        return s.copy(open = (listOf(o) + s.open).sortedByDescending { it.end }.take(MAX_OPEN))
    }

    /** Adds active time: to the running manual task, else to the open unit of key. */
    fun addActiveTime(state: ActivityState, key: ActivityKey?, now: Long, deltaMs: Long): ActivityState {
        val delta = maxOf(0L, deltaMs)
        state.manual?.let { m -> return state.copy(manual = m.copy(activeMs = m.activeMs + delta, end = now)) }
        if (key == null) return state
        return withOpen(state, key, now - delta) { it.copy(activeMs = it.activeMs + delta, end = now) }
    }

    /** Attributes allowance usage (only if positive): to the manual task, else to the open unit of key. */
    fun addUsage(state: ActivityState, key: ActivityKey?, now: Long, used: Double): ActivityState {
        if (!(used > 0)) return state
        state.manual?.let { m -> return state.copy(manual = m.copy(used = m.used + used, end = now)) }
        if (key == null) return state
        return withOpen(state, key, now) { it.copy(used = it.used + used, end = now) }
    }

    private fun pushUnit(s: ActivityState, u: WorkUnit): ActivityState =
        s.copy(units = (listOf(u) + s.units).sortedByDescending { it.end }.take(MAX_UNITS))

    /**
     * Closes the open unit of key with a commit (title = commit subject). Without
     * an open unit, a unit without time is recorded (the commit still counts).
     * Ignored if the commit was already recorded.
     */
    fun closeWithCommit(state: ActivityState, key: ActivityKey, commit: CommitInfo, now: Long): ActivityState {
        if (state.units.any { it.hash == commit.hash }) return state
        val o = state.open.firstOrNull { sameKey(it.repo, it.branch, key) }
        val s = state.copy(open = state.open.filter { it !== o })
        val end = commit.time ?: now
        return pushUnit(
            s,
            WorkUnit(
                id = "commit:${commit.hash}",
                kind = "commit",
                repo = key.repo,
                branch = key.branch,
                message = commit.message.trim().take(MAX_MESSAGE),
                hash = commit.hash,
                start = minOf(o?.start ?: end, end),
                end = end,
                activeMs = o?.activeMs ?: 0,
                used = o?.used ?: 0.0,
                commits = 1,
            ),
        )
    }

    /** Starts a manual task (finishing a running one first). */
    fun startManual(state: ActivityState, name: String, key: ActivityKey?, now: Long): ActivityState {
        val n = name.trim().take(200)
        if (n.isEmpty()) return state
        val s = finishManual(state, now)
        return s.copy(manual = ManualTask(n, key?.repo, key?.branch, now, now, 0, 0.0))
    }

    /** Finishes the running manual task, recording it as a 'manual' unit. */
    fun finishManual(state: ActivityState, now: Long): ActivityState {
        val m = state.manual ?: return state
        return pushUnit(
            state.copy(manual = null),
            WorkUnit(
                id = "manual:${m.start}",
                kind = "manual",
                repo = m.repo ?: "",
                branch = m.branch,
                message = m.name,
                start = m.start,
                end = maxOf(now, m.start),
                activeMs = m.activeMs,
                used = m.used,
                commits = 0,
            ),
        )
    }

    /** Remembers the HEAD commit of a repository root. */
    fun setHead(state: ActivityState, root: String, hash: String): ActivityState =
        if (state.heads[root] == hash) state else state.copy(heads = state.heads + (root to hash))

    // ------------------------------------------------------------------ commit detection

    private fun sameEmail(a: String?, b: String?) =
        !a.isNullOrBlank() && !b.isNullOrBlank() && a.trim().lowercase() == b.trim().lowercase()

    /**
     * True if `c` is a commit the user just made on top of `prevHead`: a
     * single-parent commit whose parent is the previous HEAD, authored with the
     * repository's user.email and not older than RECENT_COMMIT_MS. Checkouts,
     * pulls of others' commits, rebases, amends and merges don't qualify.
     */
    fun isOwnCommit(c: CommitInfo, prevHead: String?, userEmail: String?, now: Long): Boolean =
        !prevHead.isNullOrEmpty() &&
            c.hash != prevHead &&
            c.parents.size == 1 &&
            c.parents[0] == prevHead &&
            sameEmail(c.authorEmail, userEmail) &&
            (c.time == null || now - c.time <= RECENT_COMMIT_MS)

    /**
     * The commits the user made since `prevHead`, oldest first. Walks back from
     * the new HEAD (up to MAX_CHAIN commits) while each commit is an own,
     * recent, single-parent commit; returns [] unless that chain reaches
     * `prevHead` (so a checkout/pull/rebase never counts).
     */
    fun newOwnCommits(prevHead: String?, head: String, getCommit: (String) -> CommitInfo?, userEmail: String?, now: Long): List<CommitInfo> {
        if (prevHead.isNullOrEmpty() || head == prevHead || userEmail.isNullOrBlank()) return emptyList()
        val chain = ArrayList<CommitInfo>()
        var hash = head
        for (i in 0 until MAX_CHAIN) {
            val c = try {
                getCommit(hash)
            } catch (_: Exception) {
                return emptyList()
            }
            if (c == null || !isOwnCommit(c, c.parents.firstOrNull(), userEmail, now)) return emptyList()
            chain.add(c)
            if (c.parents[0] == prevHead) return chain.reversed()
            hash = c.parents[0]
        }
        return emptyList()
    }

    // ------------------------------------------------------------------ migration

    private fun JsonObject.str(k: String): String? = get(k)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

    private fun JsonObject.num(k: String): Double? = get(k)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asDouble

    /** Like JavaScript's `Math.max(0, Number(x) || 0)`. */
    private fun JsonObject.nonNeg(k: String): Double {
        val v = get(k)?.takeIf { it.isJsonPrimitive }?.asJsonPrimitive ?: return 0.0
        val d = when {
            v.isNumber -> v.asDouble
            v.isString -> v.asString.trim().toDoubleOrNull() ?: 0.0
            v.isBoolean -> if (v.asBoolean) 1.0 else 0.0
            else -> 0.0
        }
        return if (d.isNaN()) 0.0 else maxOf(0.0, d)
    }

    private fun unitOf(o: JsonObject): WorkUnit? {
        val id = o.str("id") ?: return null
        val kind = o.str("kind")?.takeIf { it == "commit" || it == "manual" || it == "legacy" } ?: return null
        val start = o.num("start")?.toLong() ?: return null
        val end = o.num("end")?.toLong() ?: return null
        return WorkUnit(
            id = id,
            kind = kind,
            repo = o.str("repo") ?: "",
            branch = o.str("branch"),
            message = o.str("message"),
            hash = o.str("hash"),
            day = o.str("day"),
            start = start,
            end = end,
            activeMs = o.nonNeg("activeMs").toLong(),
            used = o.nonNeg("used"),
            commits = o.nonNeg("commits").toInt(),
        )
    }

    private fun openOf(o: JsonObject): OpenUnit? {
        val repo = o.str("repo") ?: return null
        val start = o.num("start")?.toLong() ?: return null
        return OpenUnit(repo, o.str("branch"), start, o.num("end")?.toLong() ?: start, o.nonNeg("activeMs").toLong(), o.nonNeg("used"))
    }

    private fun manualOf(o: JsonObject): ManualTask? {
        val name = o.str("name") ?: return null
        val start = o.num("start")?.toLong() ?: return null
        return ManualTask(name, o.str("repo"), o.str("branch"), start, o.num("end")?.toLong() ?: start, o.nonNeg("activeMs").toLong(), o.nonNeg("used"))
    }

    /** Reads stored data: the current format, or the old per-branch/per-day items (→ 'legacy'). */
    fun migrate(raw: JsonElement?): ActivityState {
        if (raw == null || raw.isJsonNull) return emptyState()
        if (raw.isJsonArray) {
            val units = raw.asJsonArray.mapNotNull { e ->
                val i = if (e.isJsonObject) e.asJsonObject else return@mapNotNull null
                val start = i.num("start")?.toLong() ?: return@mapNotNull null
                val end = i.num("end")?.toLong() ?: return@mapNotNull null
                val rawId = i.get("id")?.takeIf { it.isJsonPrimitive }?.asString
                val id = rawId ?: "${i.str("repo")}::${i.str("branch") ?: ""}::$start"
                WorkUnit(
                    id = "legacy:$id",
                    kind = "legacy",
                    repo = i.get("repo")?.takeIf { it.isJsonPrimitive }?.asString ?: "",
                    branch = i.str("branch"),
                    message = i.str("detail"),
                    day = i.str("day"),
                    start = start,
                    end = end,
                    activeMs = i.nonNeg("activeMs").toLong(),
                    used = i.nonNeg("used"),
                    commits = 0,
                )
            }
            return emptyState().copy(units = units.sortedByDescending { it.end }.take(MAX_UNITS))
        }
        if (raw.isJsonObject) {
            val r = raw.asJsonObject
            if (r.num("version") == 2.0) {
                fun objects(k: String): List<JsonObject> =
                    r.get(k)?.takeIf { it.isJsonArray }?.asJsonArray?.mapNotNull { if (it.isJsonObject) it.asJsonObject else null } ?: emptyList()
                val heads = r.get("heads")?.takeIf { it.isJsonObject }?.asJsonObject?.entrySet()
                    ?.mapNotNull { (k, v) -> if (v.isJsonPrimitive && v.asJsonPrimitive.isString) k to v.asString else null }
                    ?.toMap() ?: emptyMap()
                return ActivityState(
                    version = 2,
                    units = objects("units").mapNotNull { unitOf(it) }.take(MAX_UNITS),
                    open = objects("open").mapNotNull { openOf(it) }.take(MAX_OPEN),
                    manual = r.get("manual")?.takeIf { it.isJsonObject }?.asJsonObject?.let { manualOf(it) },
                    heads = heads,
                )
            }
        }
        return emptyState()
    }

    // ------------------------------------------------------------------ display

    private fun minutes(ms: Long): Long = Math.round(ms / 60_000.0)

    private fun round1(n: Double): Double = Math.round(n * 10) / 10.0

    private class Group(val ticket: String, val units: MutableList<WorkUnit>)

    /**
     * Finished work for the dashboard, newest first: units with the same ticket
     * form one 'ticket' item (summed, details = newest subjects, max 5); units
     * without a ticket stay individual ('commit' / 'manual'); old items stay 'legacy'.
     * GitHub-style #123 tickets are grouped per repository.
     */
    fun buildItems(units: List<WorkUnit>, o: DisplayOptions): List<ActivityItemView> {
        val groups = HashMap<String, Group>()
        // Items in order of their newest unit; a String is a ticket group key.
        val order = ArrayList<Any>()
        fun label(u: WorkUnit) = if (u.kind == "manual") (u.message ?: "") else subject(u.message)
        for (u in units.sortedByDescending { it.end }) {
            if (u.kind == "legacy") {
                val title = o.legacyTitle?.invoke(u) ?: if (u.day != null) "${u.branch ?: u.repo} · ${u.day}" else (u.branch ?: u.repo)
                order.add(view(u.id, "legacy", title, listOfNotNull(u.message?.takeIf { it.isNotEmpty() }), listOf(u), o, null))
                continue
            }
            val ticket = ticketFor(u.message, u.branch, o.ticketPattern)
            if (ticket == null) {
                val s = label(u)
                order.add(view(u.id, u.kind, s, if (s.isNotEmpty()) listOf(s) else emptyList(), listOf(u), o, null))
                continue
            }
            val gk = (if (ticket.startsWith("#")) "${u.repo}$ticket" else ticket).uppercase()
            val g = groups[gk]
            if (g != null) {
                g.units.add(u)
            } else {
                groups[gk] = Group(ticket, mutableListOf(u))
                order.add(gk)
            }
        }
        return order.take(o.limit).map { entry ->
            if (entry is ActivityItemView) return@map entry
            val key = entry as String
            val g = groups.getValue(key)
            val details = ArrayList<String>()
            for (u in g.units) {
                val s = label(u)
                if (s.isNotEmpty() && s !in details && details.size < 5) details.add(s)
            }
            val kind = if (g.units.all { it.kind == "manual" }) "manual" else "ticket"
            view("ticket:$key", kind, g.ticket, details, g.units, o, g.ticket)
        }
    }

    /** One display item from units (newest first); sums time, usage and commits. */
    private fun view(id: String, kind: String, title: String, details: List<String>, us: List<WorkUnit>, o: DisplayOptions, ticket: String?) =
        ActivityItemView(
            id = id,
            title = title,
            ticket = ticket,
            ticketUrl = ticketLink(o.ticketUrl, ticket),
            details = details,
            kind = kind,
            repo = us[0].repo,
            branch = us[0].branch,
            start = us.minOf { it.start },
            end = us.maxOf { it.end },
            activeMinutes = minutes(us.sumOf { it.activeMs }),
            used = round1(us.sumOf { it.used }),
            commits = us.sumOf { it.commits },
        )

    /** The unit currently worked on: the manual task, else the open unit of key. */
    fun currentWork(state: ActivityState, key: ActivityKey?, o: DisplayOptions): CurrentView? {
        val m = state.manual
        if (m != null) {
            val ticket = ticketFor(m.name, null, o.ticketPattern)
            return CurrentView(m.name, ticket, ticketLink(o.ticketUrl, ticket), true, m.repo, m.branch, m.start, minutes(m.activeMs), round1(m.used))
        }
        if (key == null) return null
        val open = state.open.firstOrNull { sameKey(it.repo, it.branch, key) } ?: return null
        val ticket = ticketFor(null, open.branch, o.ticketPattern)
        return CurrentView(ticket, ticket, ticketLink(o.ticketUrl, ticket), false, open.repo, open.branch, open.start, minutes(open.activeMs), round1(open.used))
    }
}
