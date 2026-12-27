package io.github.lakie.treadmill.console.library

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PlanLogicTest {
    private val a = PlanCatalog.A
    private var nextId = 1L
    private var now = 1_000_000L
    private val log = ArrayList<PlanLogEntry>()

    private fun done(plan: Plan, stage: Int, session: Int, status: SessionStatus = SessionStatus.COMPLETED_AS_PLANNED, feedback: Feedback? = Feedback.OK, track: String = "main") {
        now += 86_400_000
        val w = plan.track(track).stages[stage].sessions[session].workoutId
        log += PlanLogEntry(nextId++, plan.id, track, stage, session, w, status, feedback, now, null)
    }

    private fun rec(plan: Plan = a, track: String = "main") = PlanLogic.recommend(plan, track, log)

    @Test
    fun `a new plan starts at its first session`() {
        assertEquals(PlanRecommendation(0, 0, "start_12", PlanReason.START), rec())
    }

    @Test
    fun `the next session is only suggested after the feedback`() {
        done(a, 0, 0, feedback = null)
        assertEquals(PlanRecommendation(0, 0, "start_12", PlanReason.NEEDS_FEEDBACK), rec())
        log[0] = log[0].copy(feedback = Feedback.EASY)
        assertEquals(PlanRecommendation(0, 1, "start_12", PlanReason.NEXT_IN_STAGE), rec())
    }

    @Test
    fun `two comfortable sessions on the level move to the next stage`() {
        done(a, 0, 0)
        done(a, 0, 1)
        done(a, 0, 2)
        assertEquals(PlanRecommendation(1, 0, "start_15", PlanReason.NEXT_STAGE), rec())
    }

    @Test
    fun `too hard repeats the session and offers an easier stage, never moves on`() {
        done(a, 0, 0)
        done(a, 0, 1)
        done(a, 0, 2)
        done(a, 1, 0)
        done(a, 1, 1, feedback = Feedback.TOO_HARD)
        assertEquals(PlanRecommendation(1, 1, "start_20", PlanReason.TOO_HARD, easierStage = 0), rec())
        done(a, 1, 1)
        done(a, 1, 2)
        // Останні два рівневі заняття етапу: TOO_HARD → OK, OK → OK, OK: вистачає двох останніх.
        assertEquals(PlanReason.NEXT_STAGE, rec().reason)
    }

    @Test
    fun `the stage is repeated until the last two sessions on it were comfortable`() {
        done(a, 0, 0)
        done(a, 0, 1, feedback = Feedback.TOO_HARD)
        done(a, 0, 1)
        done(a, 0, 2, status = SessionStatus.COMPLETED_ADAPTED)
        assertEquals(PlanRecommendation(0, 2, "start_15", PlanReason.REPEAT_STAGE), rec(), "адаптоване не рахується як комфортне")
        done(a, 0, 2)
        assertEquals(PlanRecommendation(0, 2, "start_15", PlanReason.REPEAT_STAGE), rec())
        done(a, 0, 2)
        assertEquals(PlanReason.NEXT_STAGE, rec().reason)
    }

    @Test
    fun `unwell and an early end never move on and carry no penalty`() {
        done(a, 1, 0)
        done(a, 1, 1, status = SessionStatus.ENDED_EARLY, feedback = null)
        assertEquals(PlanRecommendation(1, 1, "start_20", PlanReason.ENDED_EARLY, easierStage = 0), rec())
        done(a, 1, 1, status = SessionStatus.ENDED_EARLY, feedback = Feedback.UNWELL)
        assertEquals(PlanReason.UNWELL, rec().reason)
        assertEquals(1, rec().stageIndex)
    }

    @Test
    fun `skipped sessions are not made up and do not count towards the transition`() {
        done(a, 0, 0)
        done(a, 0, 1, status = SessionStatus.SKIPPED, feedback = null)
        assertEquals(PlanRecommendation(0, 2, "start_15", PlanReason.NEXT_IN_STAGE), rec())
        done(a, 0, 2)
        assertEquals(PlanReason.NEXT_STAGE, rec().reason, "два рівневі комфортні: s0 і s2")
    }

    @Test
    fun `easy sessions of plan C do not count and optional stages are only offered`() {
        val c = PlanCatalog.C
        done(c, 4, 0) // C2
        done(c, 4, 1) // легке
        done(c, 4, 2)
        val r = rec(c)
        assertEquals("C3", c.tracks[0].stages[r.stageIndex].code)
        assertEquals("C2a", c.tracks[0].stages[r.optionalStage!!].code)
        log.clear()
        done(c, 4, 0, feedback = Feedback.TOO_HARD)
        done(c, 4, 1, feedback = Feedback.EASY)
        done(c, 4, 2)
        assertEquals(PlanReason.REPEAT_STAGE, rec(c).reason, "легке заняття не перекриває «Занадто важко» на рівні")
        assertEquals(2, rec(c).sessionIndex)
    }

    @Test
    fun `the end of plan C offers the optional 12-3-30 but never picks it`() {
        val c = PlanCatalog.C
        val c12 = c.tracks[0].stages.indexOfFirst { it.code == "C12" }
        done(c, c12, 0)
        done(c, c12, 1)
        done(c, c12, 2)
        val r = rec(c)
        assertEquals(PlanReason.PLAN_DONE, r.reason)
        assertEquals(c12, r.stageIndex)
        assertEquals("C13", c.tracks[0].stages[r.optionalStage!!].code)
    }

    @Test
    fun `a human may repeat or roll back to any session`() {
        done(a, 2, 0)
        assertEquals(PlanRecommendation(0, 1, "start_12", PlanReason.CHOSEN), PlanLogic.choose(a, "main", 0, 1))
        val p = PlanLogic.progress(a, "main", log, PlanLogic.choose(a, "main", 0, 1))
        assertEquals(0 to 1, p.stageIndex to p.sessionIndex)
        assertEquals(SessionStatus.COMPLETED_AS_PLANNED, p.status)
    }

    @Test
    fun `after a long break the last comfortable level is offered`() {
        done(a, 0, 0)
        done(a, 0, 1)
        done(a, 0, 2)
        done(a, 1, 0, feedback = Feedback.TOO_HARD)
        assertNull(PlanLogic.afterBreak(a, "main", log, now + 86_400_000))
        val r = PlanLogic.afterBreak(a, "main", log, now + PlanLogic.BREAK_MS + 1)!!
        assertEquals(PlanRecommendation(0, 2, "start_15", PlanReason.AFTER_BREAK), r)
    }

    @Test
    fun `plan E needs each stage twice and the walking track uses walking workouts`() {
        val e = PlanCatalog.E
        done(e, 0, 0)
        done(e, 0, 1)
        done(e, 0, 2)
        assertEquals(PlanRecommendation(0, 0, "intervals_prep_1", PlanReason.REPEAT_STAGE), rec(e), "одне інтервальне за прохід — ще раз")
        done(e, 0, 0)
        done(e, 0, 1)
        done(e, 0, 2)
        assertEquals(PlanReason.NEXT_STAGE, rec(e).reason)
        assertEquals("intervals_prep_1_walk", PlanLogic.recommend(e, "walk", emptyList()).workoutId)
    }
}
