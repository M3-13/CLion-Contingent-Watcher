package io.github.m313.contingentwatcher.services

import com.intellij.ide.BrowserUtil
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationActivationListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.wm.IdeFrame
import com.intellij.util.concurrency.AppExecutorUtil
import io.github.m313.contingentwatcher.btw.CopilotApi
import io.github.m313.contingentwatcher.core.ActivityBook
import io.github.m313.contingentwatcher.core.Appearance
import io.github.m313.contingentwatcher.core.Cycles
import io.github.m313.contingentwatcher.core.DisplayOptions
import io.github.m313.contingentwatcher.core.Forecast
import io.github.m313.contingentwatcher.core.ForecastCalc
import io.github.m313.contingentwatcher.core.MetricsCalc
import io.github.m313.contingentwatcher.core.QuotaSnapshot
import io.github.m313.contingentwatcher.core.RefreshTiming
import io.github.m313.contingentwatcher.core.Surplus
import io.github.m313.contingentwatcher.core.Time
import io.github.m313.contingentwatcher.core.Tips
import io.github.m313.contingentwatcher.core.WorkDays
import io.github.m313.contingentwatcher.l10n.L10n
import io.github.m313.contingentwatcher.ui.DashboardStrings
import io.github.m313.contingentwatcher.ui.SignInFlow
import io.github.m313.contingentwatcher.ui.Ui
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

sealed class ViewState {
    object Loading : ViewState()
    data class SignedOut(val provider: String) : ViewState()
    data class NoCopilot(val provider: String, val status: Int?) : ViewState()
    data class Error(val message: String, val stale: Pair<QuotaSnapshot, Forecast>?) : ViewState()
    data class Ok(val snap: QuotaSnapshot, val forecast: Forecast) : ViewState()
}

/**
 * The controller: refreshes the quota, keeps the current view state, builds the
 * dashboard model and handles dashboard commands and settings.
 */
@Service(Service.Level.APP)
class ContingentService : Disposable {
    @Volatile
    var view: ViewState = ViewState.Loading
        private set

    @Volatile
    var provider: String? = null
        private set

    private val started = AtomicBoolean(false)
    private val inFlight = AtomicBoolean(false)

    /** Start of the last refresh attempt (epoch ms), for the interval check. */
    @Volatile
    private var lastAttempt = 0L

    /** A user-triggered refresh is running (spinner in the status bar and the dashboard). */
    @Volatile
    var refreshing: Boolean = false
        private set
    private var timer: ScheduledFuture<*>? = null
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    private val settings get() = ContingentSettings.instance
    private val store get() = ContingentStore.instance
    private val log get() = ContingentLog.instance

    init {
        store.last?.let { view = ViewState.Ok(it, forecast(it)) }
        val bus = ApplicationManager.getApplication().messageBus.connect(this)
        bus.subscribe(SettingsListener.TOPIC, SettingsListener { onSettingsChanged() })
        bus.subscribe(
            ApplicationActivationListener.TOPIC,
            object : ApplicationActivationListener {
                override fun applicationActivated(ideFrame: IdeFrame) = onFocus()
            },
        )
        BillingService.instance.addListener { render() }
        ActivityTracker.instance.addListener { render() }
    }

    /** Called when re-rendering is needed (status bar widgets, dashboards). Runs on the EDT. */
    fun addListener(parent: Disposable, l: () -> Unit) {
        listeners.add(l)
        com.intellij.openapi.util.Disposer.register(parent) { listeners.remove(l) }
    }

    fun render() {
        ApplicationManager.getApplication().invokeLater({ listeners.forEach { runCatching { it() } } }, ModalityState.any())
    }

    fun forecast(snap: QuotaSnapshot): Forecast = ForecastCalc.compute(snap, store.history, settings.forecastOptions)

    fun start() {
        if (!started.compareAndSet(false, true)) return
        refresh()
        schedule()
    }

    private fun schedule() {
        timer?.cancel(false)
        // Check every minute whether the interval is due. Unlike a plain interval
        // timer this stays correct after sleep/standby and while the IDE is in
        // the background or another window has focus.
        timer = AppExecutorUtil.getAppScheduledExecutorService().scheduleWithFixedDelay(
            { if (refreshDue(System.currentTimeMillis())) refresh() },
            1,
            1,
            TimeUnit.MINUTES,
        )
    }

    /** True if the refresh interval has elapsed since the last attempt. */
    fun refreshDue(now: Long): Boolean = RefreshTiming.isDue(lastAttempt, now, settings.refreshIntervalMinutes)

    private var lastInterval = -1
    private var lastUnit = ""
    private var lastAuth = ""

    private fun onSettingsChanged() {
        val s = settings.state
        if (lastInterval != settings.refreshIntervalMinutes && started.get()) schedule()
        lastInterval = settings.refreshIntervalMinutes
        ActivityTracker.instance.setEnabled(s.activityEnabled)
        val authKey = listOf(s.authProvider, s.apiUrl, s.enterpriseUri, s.tokenSource).joinToString("|")
        val needsFetch = (lastUnit.isNotEmpty() && lastUnit != s.unit) || (lastAuth.isNotEmpty() && lastAuth != authKey)
        lastUnit = s.unit
        lastAuth = authKey
        if (needsFetch) {
            CopilotApi.reset()
            refresh()
        }
        val v = view
        if (v is ViewState.Ok) view = v.copy(forecast = forecast(v.snap))
        render()
    }

    private fun onFocus() {
        val last = store.last
        // Refresh on focus if data is older than 2 minutes.
        if (started.get() && (last == null || System.currentTimeMillis() - last.fetchedAt > 120_000)) refresh()
    }

    /** Refreshes in the background (one at a time). `done` runs on the EDT afterwards. */
    fun refresh(done: (() -> Unit)? = null) {
        if (!inFlight.compareAndSet(false, true)) {
            done?.let { ApplicationManager.getApplication().invokeLater(it) }
            return
        }
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                doRefresh()
            } catch (e: Throwable) {
                log.error("refresh failed: ${e.message}")
            } finally {
                inFlight.set(false)
                done?.let { ApplicationManager.getApplication().invokeLater(it) }
            }
        }
    }

    /** User-triggered refresh: shows a spinner until done (at least briefly, so it's noticeable). EDT. */
    fun manualRefresh(done: (() -> Unit)? = null) {
        refreshing = true
        render()
        val started = System.currentTimeMillis()
        refresh {
            val rest = MIN_SPINNER_MS - (System.currentTimeMillis() - started)
            val finish = Runnable {
                refreshing = false
                render()
                done?.invoke()
            }
            if (rest > 0) {
                AppExecutorUtil.getAppScheduledExecutorService().schedule(
                    Runnable { ApplicationManager.getApplication().invokeLater(finish, ModalityState.any()) },
                    rest,
                    TimeUnit.MILLISECONDS,
                )
            } else {
                finish.run()
            }
        }
    }

    private fun doRefresh() {
        lastAttempt = System.currentTimeMillis()
        val res = QuotaService.fetch()
        provider = res.target.provider
        when (res) {
            is FetchResult.Ok -> {
                val prev = store.last
                store.record(res.snapshot)
                if (prev != null && prev.resetDate == res.snapshot.resetDate && res.snapshot.used > prev.used) {
                    ActivityTracker.instance.recordUsage(res.snapshot.used - prev.used)
                }
                ApplicationManager.getApplication().executeOnPooledThread { BillingService.instance.refresh() }
                val f = forecast(res.snapshot)
                view = ViewState.Ok(res.snapshot, f)
                render()
                ApplicationManager.getApplication().invokeLater { Notifier.maybeNotify(res.snapshot, f) }
                return
            }
            is FetchResult.Error -> {
                val last = store.last
                view = ViewState.Error(res.message, last?.let { it to forecast(it) })
            }
            is FetchResult.SignedOut -> view = ViewState.SignedOut(res.target.provider)
            is FetchResult.NoCopilot -> view = ViewState.NoCopilot(res.target.provider, res.status)
        }
        render()
    }

    /** Guided sign-in (account type, enterprise address, token source), then refresh. EDT. */
    fun signIn(project: Project?) {
        if (!SignInFlow.run(project)) return
        CopilotApi.reset()
        refresh {
            val v = view
            if (v is ViewState.SignedOut || v is ViewState.NoCopilot || (v is ViewState.Error && v.stale == null)) {
                val choice = Messages.showDialog(
                    project,
                    L10n.t("Sign-in did not work. The log shows which address was tried and what GitHub answered."),
                    L10n.t("Copilot Contingent"),
                    arrayOf(L10n.t("Show log"), L10n.t("Try again"), Messages.getCancelButton()),
                    0,
                    Messages.getWarningIcon(),
                )
                when (choice) {
                    0 -> Ui.showLog(project)
                    1 -> signIn(project)
                }
            }
        }
    }

    // ------------------------------------------------------------------ dashboard model

    /** Builds the dashboard model (see dashboard.js) from the current state. Call on the EDT. */
    fun model(project: Project?): Map<String, Any?> {
        val v = view
        val data: Pair<QuotaSnapshot, Forecast>? = when (v) {
            is ViewState.Ok -> v.snap to v.forecast
            is ViewState.Error -> v.stale
            else -> null
        }
        val s = settings.state
        val state = when {
            data != null -> "ok"
            v is ViewState.Loading -> "loading"
            v is ViewState.SignedOut -> "signedOut"
            v is ViewState.NoCopilot -> "noCopilot"
            else -> "error"
        }
        val copilot = CopilotOptions.state(project)
        val lang = copilot.language
        val model = linkedMapOf<String, Any?>(
            "state" to state,
            "stale" to (v is ViewState.Error && v.stale != null),
            "refreshing" to refreshing,
            "errorMessage" to (v as? ViewState.Error)?.message,
            "provider" to provider,
            "locale" to L10n.language,
            "strings" to DashboardStrings.all(),
            "appearance" to mapOf("accentColor" to Appearance.resolveColor(settings.accent)),
            "models" to modelsSection(data?.first),
            "review" to reviewSection(data?.first),
            "activity" to activitySection(),
            "tips" to (
                data?.let { (snap, f) ->
                    Tips.relevant(
                        Tips.situationsFor(Tips.SituationInput(f.status, f.cycleElapsed, Surplus.expected(snap, f) != null)),
                        LocalDate.now().dayOfMonth.toDouble(),
                    ).map { mapOf("id" to it.id, "text" to L10n.t(it.text), "relevant" to true) }
                } ?: emptyList<Any>()
                ),
            "settings" to linkedMapOf(
                "display" to settings.display,
                "workDays" to settings.workDays,
                "ticketUrl" to settings.ticketUrl,
                "reserve" to settings.reserve.toInt(),
                "thresholds" to settings.thresholds.map { it.toInt() },
                "warningsEnabled" to s.warningsEnabled,
                "paceWarning" to s.paceWarning,
                "tipsEnabled" to s.tipsEnabled,
                "authProvider" to s.authProvider,
                "snoozedUntil" to store.snoozedUntil,
                "copilotCompletions" to copilot.completions,
                "copilotNextEdit" to copilot.nextEdit,
                "copilotLanguage" to lang?.let { mapOf("id" to it.first, "label" to it.first, "enabled" to it.second) },
                "copilotSnoozeAvailable" to copilot.snoozeAvailable,
                "refreshIntervalMinutes" to settings.refreshIntervalMinutes,
                "apiUrl" to s.apiUrl,
                "btwIncludeChat" to s.btwIncludeChat,
                "unit" to (s.unit.takeIf { it == "credits" || it == "requests" } ?: "auto"),
                "accent" to settings.accent,
                "statusBarIcon" to settings.iconStyle.id,
                "statusBarColor" to settings.statusBarColor,
                "surplusHint" to s.surplusHint,
                "activityTracking" to s.activityEnabled,
                "billingTokenSet" to BillingService.instance.tokenSet,
            ),
        )
        if (data != null) {
            val (snap, f) = data
            val m = MetricsCalc.compute(snap, store.history, settings.forecastOptions)
            model["quota"] = linkedMapOf(
                "unitLabel" to Format.unitLabel(snap),
                "entitlement" to snap.entitlement,
                "used" to snap.used,
                "remaining" to snap.remaining,
                "usedPercent" to f.usedPercent,
                "unlimited" to snap.unlimited,
                "overagePermitted" to snap.overagePermitted,
                "overageCount" to snap.overageCount,
                "resetDate" to snap.resetDate,
                "plan" to snap.plan,
                "fetchedAt" to snap.fetchedAt,
            )
            model["forecast"] = linkedMapOf(
                "status" to f.status.id,
                "statusLabel" to Format.statusLabel(f),
                "cycleElapsed" to f.cycleElapsed,
                "paceRatio" to (if (f.paceRatio.isFinite()) f.paceRatio else 99.0),
                "daysLeft" to f.daysLeft,
                "dailyBudget" to f.dailyBudget,
                "burnRate" to f.burnRate,
                "projectedUsed" to f.projectedUsed,
                "exhaustionDate" to f.exhaustionDate?.let { Time.iso(it) },
            )
            model["metrics"] = linkedMapOf(
                "today" to m.today,
                "last7Days" to m.last7Days,
                "cycleAverage" to m.cycleAverage,
                "buffer" to m.buffer,
                "bufferDays" to m.bufferDays,
                "streakDays" to m.streakDays,
                "daily" to m.daily.map {
                    mapOf("date" to it.date, "used" to it.used, "offDay" to it.offDay, "estimated" to it.estimated, "exhausted" to it.exhausted)
                },
                "planPerDay" to m.planPerDay,
                "demand" to m.demand?.let { mapOf("estimate" to it.estimate, "overBy" to it.overBy, "exhaustedOn" to it.exhaustedOn) },
            )
            val unused = if (s.surplusHint) Surplus.expected(snap, f) else null
            if (unused != null) model["surplus"] = mapOf("expectedUnused" to unused, "message" to Format.surplusMessage(snap, unused))
        }
        return model
    }

    private fun modelsSection(snap: QuotaSnapshot?): Map<String, Any?> {
        val b = BillingService.instance.state
        // Company seats are billed to the organization; the personal report then has no per-model data.
        if (snap?.plan != null && Regex("business|enterprise", RegexOption.IGNORE_CASE).containsMatchIn(snap.plan) && b !is ModelUsageState.Ok) {
            return mapOf(
                "state" to "error",
                "errorMessage" to L10n.t("Your Copilot seat is billed to your organization, so GitHub most likely shows per-model usage only to its admins."),
                "items" to emptyList<Any>(),
            )
        }
        return when (b) {
            is ModelUsageState.Ok -> mapOf(
                "state" to "ok",
                "items" to b.items.map { mapOf("model" to it.model, "quantity" to it.quantity, "credits" to it.credits, "share" to it.share) },
                "periodLabel" to Format.monthLabel(b.period.toInstant().toEpochMilli()),
                "showCredits" to (b.items.isNotEmpty() && b.items.all { it.credits != null }),
            )
            is ModelUsageState.Error -> mapOf("state" to "error", "errorMessage" to b.message, "items" to emptyList<Any>())
            ModelUsageState.Loading -> mapOf("state" to "loading", "items" to emptyList<Any>())
            ModelUsageState.NotConfigured -> mapOf("state" to "notConfigured", "items" to emptyList<Any>())
        }
    }

    private fun reviewSection(current: QuotaSnapshot?): Map<String, Any?> {
        // A cycle is labelled by the month it covered (the month before its reset).
        fun label(resetDate: String): String {
            val r = Time.parse(resetDate) ?: return resetDate
            val d = Time.utc(r)
            // The date is built in UTC, so format it in UTC too (in local time west
            // of UTC, 1 Nov 00:00Z would still be October).
            return Format.monthLabel(Time.utcDate(d.year, d.monthValue - 1, maxOf(1, d.dayOfMonth)), ZoneOffset.UTC)
        }
        fun cycleMap(c: io.github.m313.contingentwatcher.core.CycleSummary, isCurrent: Boolean) = linkedMapOf(
            "label" to label(c.resetDate),
            "used" to c.used,
            "entitlement" to c.entitlement,
            "avgPerActiveDay" to c.avgPerActiveDay,
            "activeDays" to c.activeDays,
            "peakDay" to c.peakDay?.let { mapOf("date" to it.date, "used" to it.used) },
            "demand" to c.demand,
            "current" to isCurrent,
        )
        val cycles = ArrayList<Map<String, Any?>>()
        if (current != null) {
            cycles.add(cycleMap(Cycles.summarize(current, store.history, settings.forecastOptions, System.currentTimeMillis()), true))
        }
        for (c in store.cycles) {
            if (current == null || c.resetDate.take(10) != current.resetDate.take(10)) cycles.add(cycleMap(c, false))
        }
        return mapOf("cycles" to cycles.take(6))
    }

    /**
     * What was worked on (see dashboard.js): `current` is the unit in progress,
     * `items` the finished work, newest first, grouped by ticket.
     */
    private fun activitySection(): Map<String, Any?> {
        val (state, key) = ActivityTracker.instance.snapshot()
        val opts = DisplayOptions(
            ticketPattern = ActivityBook.compileTicketPattern(settings.state.ticketPattern),
            ticketUrl = settings.ticketUrl,
            // Old per-branch/per-day items keep their old title.
            legacyTitle = { u -> if (u.day != null) "${u.branch ?: u.repo} · ${Format.fmtDate(u.start)}" else (u.branch ?: u.repo) },
        )
        val cur = ActivityBook.currentWork(state, key, opts)
        return mapOf(
            "enabled" to settings.state.activityEnabled,
            "current" to cur?.let { c ->
                linkedMapOf(
                    "title" to (c.title ?: L10n.t("Uncommitted work on {0}", c.branch ?: c.repo ?: "")),
                    "ticket" to c.ticket,
                    "ticketUrl" to c.ticketUrl,
                    "manual" to c.manual,
                    "repo" to c.repo,
                    "branch" to c.branch,
                    "startedAt" to c.startedAt,
                    "activeMinutes" to c.activeMinutes,
                    "used" to c.used,
                )
            },
            "items" to ActivityBook.buildItems(state.units, opts).map { i ->
                linkedMapOf(
                    "id" to i.id,
                    "title" to i.title,
                    "ticket" to i.ticket,
                    "ticketUrl" to i.ticketUrl,
                    "details" to i.details,
                    "kind" to i.kind,
                    "repo" to i.repo,
                    "branch" to i.branch,
                    "start" to i.start,
                    "end" to i.end,
                    "activeMinutes" to i.activeMinutes,
                    "used" to i.used,
                    "commits" to i.commits,
                )
            },
        )
    }

    /** Asks for a task name (or ticket id) and starts it; a running task is finished first. EDT. */
    fun startTask(project: Project?) {
        val running = ActivityTracker.instance.manualTask
        val name = Messages.showInputDialog(
            project,
            if (running != null) {
                L10n.t("\"{0}\" is still running and will be finished first.", running.name)
            } else {
                L10n.t("Until you finish it, all active time and allowance usage count for this task.")
            } + "\n" + L10n.t("Task name or ticket id, e.g. PROJ-123"),
            L10n.t("Start task"),
            null,
            "",
            object : com.intellij.openapi.ui.InputValidatorEx {
                override fun checkInput(inputString: String?) = !inputString.isNullOrBlank()
                override fun canClose(inputString: String?) = checkInput(inputString)
                override fun getErrorText(inputString: String?) = if (inputString.isNullOrBlank()) L10n.t("Please enter a name.") else null
            },
        )
        if (!name.isNullOrBlank()) {
            ApplicationManager.getApplication().executeOnPooledThread { ActivityTracker.instance.startTask(name) }
        }
    }

    /** Finishes the running manual task. */
    fun finishTask() {
        if (ActivityTracker.instance.finishTask() == null) Notifier.info(L10n.t("No task is running."))
    }

    private fun githubUrl(url: String): String {
        // Point enterprise users to their own host.
        val host = Auth.enterpriseHost()
        return if (provider == "github-enterprise" && host != null) url.replace("https://github.com", "https://$host") else url
    }

    // ------------------------------------------------------------------ commands and settings

    /** Handles a dashboard command (EDT). */
    fun onCommand(command: String, project: Project?) {
        when (command) {
            "refresh" -> manualRefresh()
            "signIn" -> signIn(project)
            "showLog" -> Ui.showLog(project)
            "openSettings" -> Ui.openSettings(project)
            "openBilling" -> BrowserUtil.browse(githubUrl(BILLING_URL))
            "manageCopilot" -> BrowserUtil.browse(githubUrl(COPILOT_SETTINGS_URL))
            "openChat" -> if (!CopilotOptions.openChat(project)) Notifier.info(L10n.t("GitHub Copilot Chat was not found in this IDE."))
            "snooze" -> {
                store.snooze(24)
                render()
            }
            "unsnooze" -> {
                store.unsnooze()
                render()
            }
            "configureBillingToken" -> BillingService.instance.configure(project)
            "clearBillingToken" -> BillingService.instance.clear()
            "clearActivity" -> {
                val ok = Messages.showYesNoDialog(
                    project,
                    L10n.t("Clear the recorded activity history?"),
                    L10n.t("Copilot Contingent"),
                    L10n.t("Clear"),
                    Messages.getCancelButton(),
                    Messages.getWarningIcon(),
                )
                if (ok == Messages.YES) ActivityTracker.instance.clear()
            }
            "startTask" -> startTask(project)
            "finishTask" -> finishTask()
            "snoozeCompletions" -> CopilotOptions.snooze(project)
            "btw" -> Ui.openBtw(project, focusInput = true)
            "openWalkthrough" -> Ui.showGettingStarted(project)
        }
    }

    /** Applies a setting changed in the dashboard (EDT). */
    fun onSetting(key: String, value: Any?, project: Project?) {
        when (key) {
            "copilotCompletions" -> {
                CopilotOptions.setCompletions(value == true, project)
                render()
                return
            }
            "copilotNextEdit" -> {
                CopilotOptions.setNextEdit(value == true, project)
                render()
                return
            }
            "copilotLanguage" -> {
                CopilotOptions.setLanguage(value == true, project)
                render()
                return
            }
            "copilotEagerness", "alignment" -> return
        }
        settings.update { s ->
            when (key) {
                "display" -> (value as? String)?.takeIf { it in listOf("remaining", "used", "percent", "dailyBudget") }?.let { s.display = it }
                // At least one work day; stored as ids (mon, tue, …).
                "workDays" -> WorkDays.idsOf(value)?.let { s.workDays = it.toMutableList() }
                // Links only to http(s) pages; anything else clears the template.
                "ticketUrl" -> s.ticketUrl = (value as? String)?.trim()?.takeIf { HTTP_URL.matches(it) } ?: ""
                "reserve" -> s.reserve = maxOf(0, (value as? Number)?.toInt() ?: value.toString().toDoubleOrNull()?.toInt() ?: 0)
                "thresholds" -> (value as? List<*>)?.let { list ->
                    s.thresholds = list.mapNotNull { (it as? Number)?.toDouble() ?: it?.toString()?.toDoubleOrNull() }
                        .filter { it > 0 && it <= 100 }.map { Math.round(it).toInt() }.toSortedSet().toMutableList()
                }
                "warningsEnabled" -> s.warningsEnabled = value == true
                "paceWarning" -> s.paceWarning = value == true
                "tipsEnabled" -> s.tipsEnabled = value == true
                "authProvider" -> s.authProvider = (value as? String)?.takeIf { it in listOf("auto", "github", "github-enterprise") } ?: "auto"
                "accent" -> s.accentColor = (value as? String)?.takeIf { Appearance.isValidColorSetting(it) } ?: "auto"
                "statusBarIcon" -> s.statusBarIcon = io.github.m313.contingentwatcher.core.IconStyle.of(value as? String).id
                "statusBarColor" -> s.statusBarColor = (value as? String)?.takeIf { Appearance.isValidColorSetting(it) } ?: "auto"
                "surplusHint" -> s.surplusHint = value == true
                "activityTracking" -> s.activityEnabled = value == true
                "refreshIntervalMinutes" -> s.refreshIntervalMinutes = ((value as? Number)?.toInt() ?: value.toString().toDoubleOrNull()?.toInt() ?: 10).coerceIn(2, 120)
                "apiUrl" -> s.apiUrl = (value as? String)?.trim() ?: ""
                "unit" -> s.unit = (value as? String)?.takeIf { it == "credits" || it == "requests" } ?: "auto"
                "btwIncludeChat" -> s.btwIncludeChat = value == true
            }
        }
    }

    override fun dispose() {
        timer?.cancel(false)
    }

    companion object {
        /** A manual refresh shows its spinner at least this long. */
        private const val MIN_SPINNER_MS = 600L
        private val HTTP_URL = Regex("^https?://\\S+$", RegexOption.IGNORE_CASE)

        private const val BILLING_URL = "https://github.com/settings/billing"
        private const val COPILOT_SETTINGS_URL = "https://github.com/settings/copilot"

        val instance: ContingentService
            get() = ApplicationManager.getApplication().getService(ContingentService::class.java)
    }
}
