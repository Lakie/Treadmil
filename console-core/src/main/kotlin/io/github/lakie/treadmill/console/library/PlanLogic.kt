package io.github.lakie.treadmill.console.library

/** Стан заняття (розділ 8). `stopped_early` у коді — [ENDED_EARLY]. */
public enum class SessionStatus(public val code: String, public val uk: String) {
    NOT_STARTED("not_started", "не розпочато"),
    COMPLETED_AS_PLANNED("completed_as_planned", "виконано за планом"),
    COMPLETED_ADAPTED("completed_adapted", "виконано з адаптацією"),
    ENDED_EARLY("stopped_early", "завершено достроково"),
    SKIPPED("skipped", "пропущено"),
    ;

    public companion object {
        public fun parse(code: String?): SessionStatus = entries.firstOrNull { it.code == code } ?: NOT_STARTED
    }
}

/** Відповідь опитування після заняття (розділ 6.1). */
public enum class Feedback(public val code: String, public val uk: String) {
    EASY("easy", "Легко"),
    OK("ok", "Посильно"),
    TOO_HARD("too_hard", "Занадто важко"),
    UNWELL("unwell", "Зупинився через погане самопочуття"),
    ;

    public companion object {
        public fun parse(code: String?): Feedback? = entries.firstOrNull { it.code == code }
    }
}

/** Де в плані: план, гілка, етап, заняття. */
public data class PlanRef(val planId: String, val trackId: String, val stageIndex: Int, val sessionIndex: Int)

/** Запис журналу плану: одне виконане (чи пропущене) заняття. */
public data class PlanLogEntry(
    val id: Long,
    val planId: String,
    val trackId: String,
    val stageIndex: Int,
    val sessionIndex: Int,
    val workoutId: String,
    val status: SessionStatus,
    val feedback: Feedback?,
    val completedAt: Long,
    /** Запис в історії тренувань (`workout.id`), якщо тренування збережено. */
    val historyId: Long?,
)

/** Чому запропоновано саме це заняття. */
public enum class PlanReason(public val uk: String) {
    START("перше заняття плану"),
    NEXT_IN_STAGE("наступне заняття етапу"),
    NEXT_STAGE("два останні заняття етапу були комфортними — можна перейти далі"),
    REPEAT_STAGE("для переходу потрібні два комфортні заняття поспіль на цьому рівні — повторіть"),
    NEEDS_FEEDBACK("оцініть останнє заняття — наступне пропонується лише після відповіді"),
    TOO_HARD("було занадто важко — повторіть або оберіть легший етап"),
    UNWELL("ви зупинились через самопочуття — без переходу далі; якщо симптоми тривожні, зверніться до лікаря"),
    ENDED_EARLY("заняття перервано — без штрафу, але й без переходу далі"),
    PLAN_DONE("план пройдено — можна повторювати етапи або обрати інший план"),
    CHOSEN("ви обрали це заняття"),
    AFTER_BREAK("після перерви — останній комфортний рівень (або нижчий)"),
}

/**
 * Пропозиція наступного заняття. **Лише пропозиція**: план нічого не запускає сам, старт — дотиком
 * людини на картці тренування.
 *
 * @property easierStage легший етап, який варто запропонувати поруч (після «Занадто важко»).
 * @property optionalStage опційний етап, який людина може обрати замість (C2a, C13, E6…).
 */
public data class PlanRecommendation(
    val stageIndex: Int,
    val sessionIndex: Int,
    val workoutId: String,
    val reason: PlanReason,
    val easierStage: Int? = null,
    val optionalStage: Int? = null,
)

/** Прогрес профілю в плані (розділ 8): вказівник на наступне заняття і стан останнього. */
public data class PlanProgress(
    val planId: String,
    val version: Int,
    val trackId: String,
    val stageIndex: Int,
    val sessionIndex: Int,
    val status: SessionStatus,
    val lastCompletedAt: Long?,
    val feedback: Feedback?,
    val recommendedNextSession: String?,
    val reason: PlanReason,
) {
    public fun ref(): PlanRef = PlanRef(planId, trackId, stageIndex, sessionIndex)

    public companion object {
        public fun notStarted(plan: Plan, trackId: String = plan.tracks.first().id): PlanProgress {
            val t = plan.track(trackId)
            return PlanProgress(plan.id, plan.version, t.id, 0, 0, SessionStatus.NOT_STARTED, null, null, t.stages[0].sessions[0].workoutId, PlanReason.START)
        }
    }
}

/**
 * Правила плану (розділ 6.1) — обережна продуктова евристика, не клінічні правила:
 * - наступне заняття пропонується лише після завершення попереднього **і** відповіді, що було посильно;
 * - перехід на наступний етап — коли два останні рівневі заняття етапу були комфортними
 *   ([comfortable]); легкі заняття етапу ([PlanSession.easy]) і пропущені не рахуються;
 * - «Занадто важко», погане самопочуття, дострокове завершення — повтор того самого заняття,
 *   без штрафу й без переходу далі; поруч — легший етап;
 * - повтор і відкат дозволені завжди ([choose]); після перерви — останній комфортний рівень ([afterBreak]);
 * - опційні етапи не пропонуються самі.
 */
public object PlanLogic {
    /** Перерва, після якої пропонуємо останній комфортний рівень. Лише пропозиція — людина вирішує. */
    public const val BREAK_MS: Long = 14L * 24 * 3_600_000

    /** Комфортне заняття: виконане за планом і з відповіддю «Легко» чи «Посильно». */
    public fun comfortable(e: PlanLogEntry): Boolean =
        e.status == SessionStatus.COMPLETED_AS_PLANNED && (e.feedback == Feedback.EASY || e.feedback == Feedback.OK)

    /** Рекомендація за журналом цього плану й гілки (у хронологічному порядку). */
    public fun recommend(plan: Plan, trackId: String, log: List<PlanLogEntry>): PlanRecommendation {
        val track = plan.track(trackId)
        val entries = log.filter { it.planId == plan.id && it.trackId == track.id && it.stageIndex in track.stages.indices }
        val last = entries.lastOrNull() ?: return at(track, 0, 0, PlanReason.START)
        val stage = track.stages[last.stageIndex]
        val session = last.sessionIndex.coerceIn(0, stage.sessions.lastIndex)
        val easier = previousStage(track, last.stageIndex)
        return when {
            last.feedback == Feedback.UNWELL -> at(track, last.stageIndex, session, PlanReason.UNWELL, easier = easier)
            last.feedback == Feedback.TOO_HARD -> at(track, last.stageIndex, session, PlanReason.TOO_HARD, easier = easier)
            last.status == SessionStatus.ENDED_EARLY -> at(track, last.stageIndex, session, PlanReason.ENDED_EARLY, easier = easier)
            last.status != SessionStatus.SKIPPED && last.feedback == null -> at(track, last.stageIndex, session, PlanReason.NEEDS_FEEDBACK)
            session < stage.sessions.lastIndex -> at(track, last.stageIndex, session + 1, PlanReason.NEXT_IN_STAGE)
            !twoComfortable(entries, last.stageIndex) -> at(track, last.stageIndex, keySession(stage), PlanReason.REPEAT_STAGE)
            else -> {
                val next = (last.stageIndex + 1..track.stages.lastIndex).firstOrNull { !track.stages[it].optional }
                val optional = (last.stageIndex + 1..track.stages.lastIndex).firstOrNull { track.stages[it].optional && (next == null || it < next) }
                if (next == null) {
                    at(track, last.stageIndex, keySession(stage), PlanReason.PLAN_DONE, optional = optional)
                } else {
                    at(track, next, 0, PlanReason.NEXT_STAGE, optional = optional)
                }
            }
        }
    }

    /** Два останні рівневі (не легкі, не пропущені) заняття етапу — комфортні. */
    public fun twoComfortable(log: List<PlanLogEntry>, stageIndex: Int): Boolean {
        val counted = log.filter { it.stageIndex == stageIndex && it.status != SessionStatus.SKIPPED && !isEasy(it) }
        return counted.size >= 2 && counted.takeLast(2).all(::comfortable)
    }

    private fun isEasy(e: PlanLogEntry): Boolean {
        val track = PlanCatalog.byId(e.planId)?.track(e.trackId) ?: return false
        return track.stages.getOrNull(e.stageIndex)?.sessions?.getOrNull(e.sessionIndex)?.easy ?: false
    }

    /**
     * Після суттєвої перерви — пропозиція останнього комфортного заняття (або першого етапу, якщо
     * комфортних не було). Не визначає готовність лише за днями: це один з варіантів для людини.
     */
    public fun afterBreak(plan: Plan, trackId: String, log: List<PlanLogEntry>, now: Long): PlanRecommendation? {
        val track = plan.track(trackId)
        val entries = log.filter { it.planId == plan.id && it.trackId == track.id && it.stageIndex in track.stages.indices }
        val last = entries.lastOrNull { it.status != SessionStatus.SKIPPED } ?: return null
        if (now - last.completedAt < BREAK_MS) return null
        val good = entries.lastOrNull(::comfortable) ?: return at(track, 0, 0, PlanReason.AFTER_BREAK)
        return at(track, good.stageIndex, good.sessionIndex.coerceIn(0, track.stages[good.stageIndex].sessions.lastIndex), PlanReason.AFTER_BREAK)
    }

    /** Вибір людини: будь-яке заняття будь-якого етапу (повтор, відкат, опційний етап). */
    public fun choose(plan: Plan, trackId: String, stageIndex: Int, sessionIndex: Int): PlanRecommendation {
        val track = plan.track(trackId)
        require(stageIndex in track.stages.indices) { "етап $stageIndex" }
        require(sessionIndex in track.stages[stageIndex].sessions.indices) { "заняття $sessionIndex" }
        return at(track, stageIndex, sessionIndex, PlanReason.CHOSEN)
    }

    /** Прогрес після нового запису журналу (чи вибору людини). */
    public fun progress(plan: Plan, trackId: String, log: List<PlanLogEntry>, chosen: PlanRecommendation? = null): PlanProgress {
        val track = plan.track(trackId)
        val r = chosen ?: recommend(plan, track.id, log)
        val last = log.lastOrNull { it.planId == plan.id && it.trackId == track.id }
        return PlanProgress(
            planId = plan.id,
            version = plan.version,
            trackId = track.id,
            stageIndex = r.stageIndex,
            sessionIndex = r.sessionIndex,
            status = last?.status ?: SessionStatus.NOT_STARTED,
            lastCompletedAt = log.lastOrNull { it.planId == plan.id && it.trackId == track.id && it.status != SessionStatus.SKIPPED }?.completedAt,
            feedback = last?.feedback,
            recommendedNextSession = r.workoutId,
            reason = r.reason,
        )
    }

    /** Ключове заняття етапу — останнє рівневе. */
    private fun keySession(stage: PlanStage): Int = stage.sessions.indexOfLast { !it.easy }.coerceAtLeast(0)

    private fun previousStage(track: PlanTrack, stageIndex: Int): Int? = (stageIndex - 1 downTo 0).firstOrNull { !track.stages[it].optional }

    private fun at(track: PlanTrack, stage: Int, session: Int, reason: PlanReason, easier: Int? = null, optional: Int? = null) =
        PlanRecommendation(stage, session, track.stages[stage].sessions[session].workoutId, reason, easier, optional)
}
