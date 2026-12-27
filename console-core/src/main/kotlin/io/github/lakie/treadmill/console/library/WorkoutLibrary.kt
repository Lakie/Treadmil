package io.github.lakie.treadmill.console.library

import io.github.lakie.treadmill.console.Profile
import io.github.lakie.treadmill.console.ProgramPhase
import io.github.lakie.treadmill.console.ProgramStatus

/** Запуск тренування бібліотеки: що саме запустили і з якого місця плану. */
public data class LibraryRun(val ready: Resolution.Ready, val plan: PlanRef?)

/**
 * Стежить за програмою бібліотеки від старту до кінця тренування (запис історії) і складає
 * [RunRecord]: варіант (оригінал/адаптовано), стан (за планом, з адаптацією, достроково) і
 * відмінність від плану. Нічого не шле — лише читає [ProgramStatus].
 */
public class WorkoutRunTracker {
    private var run: LibraryRun? = null
    private var seen = false
    private var finished = false
    private var adapted = false
    private var endedEarly = false
    private var maxSegment = 0

    /** Програму бібліотеки запущено (START прийнято). Попередній незавершений запуск забувається. */
    public fun begin(r: LibraryRun) {
        run = r
        seen = false
        finished = false
        adapted = false
        endedEarly = false
        maxSegment = 0
    }

    public val current: LibraryRun? get() = run

    /** Кожен кадр і кожна дія людини з програмою. */
    public fun onStatus(s: ProgramStatus) {
        val r = run ?: return
        if (s.program?.id != r.ready.program.id || s.phase == ProgramPhase.IDLE) return
        seen = true
        if (s.phase == ProgramPhase.FINISHED) finished = true
        adapted = adapted || s.adapted
        endedEarly = endedEarly || s.endedEarly
        maxSegment = maxOf(maxSegment, s.segmentIndex)
    }

    /** Тренування завершилось (полотно зупинилось, підсумок готовий): запис або null, якщо програми не було. */
    public fun complete(): RunRecord? {
        val r = run ?: return null
        run = null
        if (!seen) return null
        val w = r.ready.workout
        val total = r.ready.program.segments.size
        val notes = ArrayList<String>()
        r.ready.adaptations.mapTo(notes) { "сегмент ${it.segmentIndex + 1}: ${it.text}" }
        if (adapted) notes += "навантаження знижено під час заняття (відмова від підвищення, «полегшено» чи без підтвердження)"
        val early = endedEarly || !finished
        if (endedEarly) notes += "достроково перейшли до заминки"
        if (!finished) notes += "програму завершено достроково: сегмент ${maxSegment + 1} із $total"
        val variant = if (r.ready.variant == Variant.ADAPTED || adapted) Variant.ADAPTED else Variant.ORIGINAL
        val status = when {
            early -> SessionStatus.ENDED_EARLY
            variant == Variant.ADAPTED -> SessionStatus.COMPLETED_ADAPTED
            else -> SessionStatus.COMPLETED_AS_PLANNED
        }
        return RunRecord(w.id, w.version, variant, status, notes.joinToString("; "), r.plan, w.totalSeconds)
    }
}

/**
 * Бібліотека тренувань для профілю: налаштування, прогрес планів, запис результату й опитування.
 * Гість не має історії — і налаштувань та планів теж (значення за замовчуванням, нічого не пишемо).
 * План лише **пропонує** наступне заняття; запуск — завжди дотиком людини на картці тренування.
 */
public class WorkoutLibrary(private val store: WorkoutLibraryStore, private val clock: () -> Long = System::currentTimeMillis) {
    public fun settings(profileId: Long): LibrarySettings = if (profileId == Profile.GUEST_ID) LibrarySettings() else store.settings(profileId)

    public fun setSpeed(profileId: Long, ref: SpeedRef, tenths: Int, range: SpeedRange) {
        if (profileId != Profile.GUEST_ID) store.setSpeed(profileId, ref, range.clamp(tenths))
    }

    public fun setLevel(profileId: Long, level: Level?) {
        if (profileId != Profile.GUEST_ID) store.setLevel(profileId, level)
    }

    public fun setHrZone(profileId: Long, zone: IntRange?) {
        if (profileId != Profile.GUEST_ID) store.setHrZone(profileId, zone)
    }

    /** Прогрес у плані; ще не розпочатий — перше заняття основної гілки. */
    public fun progress(profileId: Long, plan: Plan): PlanProgress {
        val p = (if (profileId == Profile.GUEST_ID) null else store.progress(profileId, plan.id)) ?: return PlanProgress.notStarted(plan)
        // Вказівник з БД — у межах поточної версії плану (гілку чи етап могли прибрати).
        val track = plan.tracks.firstOrNull { it.id == p.trackId } ?: return PlanProgress.notStarted(plan)
        val stage = p.stageIndex.coerceIn(0, track.stages.lastIndex)
        val session = p.sessionIndex.coerceIn(0, track.stages[stage].sessions.lastIndex)
        return p.copy(stageIndex = stage, sessionIndex = session)
    }

    public fun startedPlans(profileId: Long): List<PlanProgress> = if (profileId == Profile.GUEST_ID) emptyList() else store.allProgress(profileId)

    public fun log(profileId: Long, plan: Plan): List<PlanLogEntry> = if (profileId == Profile.GUEST_ID) emptyList() else store.log(profileId, plan.id)

    /** Пропозиція після перерви (або null): показується поруч із вказівником, не замінює його мовчки. */
    public fun afterBreak(profileId: Long, plan: Plan): PlanRecommendation? {
        val p = progress(profileId, plan)
        return PlanLogic.afterBreak(plan, p.trackId, log(profileId, plan), clock())
    }

    /** Людина обрала заняття (повтор, відкат, опційний етап) чи гілку плану. */
    public fun choose(profileId: Long, plan: Plan, trackId: String, stageIndex: Int, sessionIndex: Int): PlanProgress {
        val chosen = PlanLogic.choose(plan, trackId, stageIndex, sessionIndex)
        val p = PlanLogic.progress(plan, trackId, log(profileId, plan), chosen)
        if (profileId != Profile.GUEST_ID) store.saveProgress(profileId, p, clock())
        return p
    }

    /** «Пропустити» запропоноване заняття: без надолужування і без переходу на наступний етап. */
    public fun skip(profileId: Long, plan: Plan): PlanProgress {
        val p = progress(profileId, plan)
        return addEntry(profileId, plan, p.ref(), plan.track(p.trackId).stages[p.stageIndex].sessions[p.sessionIndex].workoutId, SessionStatus.SKIPPED, null).second
    }

    /** Почати план з нуля (прогрес і журнал цього плану видаляються). */
    public fun reset(profileId: Long, plan: Plan) {
        if (profileId != Profile.GUEST_ID) store.deleteProgress(profileId, plan.id)
    }

    /**
     * Тренування бібліотеки завершилось. [historyId] — запис в історії (null — не збережено).
     * @return id запису журналу плану (для опитування) або null, якщо заняття не з плану.
     */
    public fun recordOutcome(profileId: Long, historyId: Long?, record: RunRecord): Long? {
        if (profileId == Profile.GUEST_ID) return null
        if (historyId != null) store.saveResult(historyId, record)
        val ref = record.plan ?: return null
        val plan = PlanCatalog.byId(ref.planId) ?: return null
        return addEntry(profileId, plan, ref, record.workoutId, record.status, null, historyId).first
    }

    /** Відповідь опитування: у записі історії й журналі плану; прогрес плану перераховується. */
    public fun answer(profileId: Long, historyId: Long?, logId: Long?, planId: String?, feedback: Feedback): PlanProgress? {
        if (profileId == Profile.GUEST_ID) return null
        if (historyId != null) store.setResultFeedback(historyId, feedback)
        val plan = planId?.let(PlanCatalog::byId) ?: return null
        if (logId == null) return null
        store.setLogFeedback(profileId, logId, feedback)
        val current = progress(profileId, plan)
        val p = PlanLogic.progress(plan, current.trackId, store.log(profileId, plan.id))
        store.saveProgress(profileId, p, clock())
        return p
    }

    public fun result(historyId: Long): RunRecord? = store.result(historyId)

    private fun addEntry(profileId: Long, plan: Plan, ref: PlanRef, workoutId: String, status: SessionStatus, feedback: Feedback?, historyId: Long? = null): Pair<Long?, PlanProgress> {
        if (profileId == Profile.GUEST_ID) return null to PlanProgress.notStarted(plan)
        val id = store.addLog(profileId, PlanLogEntry(0, plan.id, ref.trackId, ref.stageIndex, ref.sessionIndex, workoutId, status, feedback, clock(), historyId))
        val p = PlanLogic.progress(plan, ref.trackId, store.log(profileId, plan.id))
        store.saveProgress(profileId, p, clock())
        return id to p
    }
}
