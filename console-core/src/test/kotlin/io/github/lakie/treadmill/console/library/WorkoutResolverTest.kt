package io.github.lakie.treadmill.console.library

import io.github.lakie.treadmill.console.ProfileLimits
import io.github.lakie.treadmill.console.SegmentKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class WorkoutResolverTest {
    private val noLimits = ProfileLimits(null, null)
    private val walking = PersonalSpeeds(mapOf(SpeedRef.E to 25, SpeedRef.W to 35, SpeedRef.B to 50))

    private fun ready(id: String, speeds: PersonalSpeeds = walking, limits: ProfileLimits = noLimits, hw: HardwareBounds = HardwareBounds.DEFAULT, choice: SpeedRef? = null) =
        assertIs<Resolution.Ready>(WorkoutResolver.resolve(WorkoutCatalog.get(id), speeds, limits, choice, hw = hw))

    @Test
    fun `personal speeds become program targets and the program keeps the declared duration`() {
        val r = ready("walk_intervals_1")
        assertEquals(Variant.ORIGINAL, r.variant)
        assertEquals(listOf(25) + List(4) { listOf(50, 35) }.flatten() + 25, r.program.segments.map { it.speedTenthsKmh })
        assertEquals(1320, r.program.estimatedSeconds)
        assertEquals("lib.walk_intervals_1", r.program.id)
        assertEquals(WorkoutResolver.WARN_SECONDS, r.program.warnBeforeIncreaseSeconds)
        assertFalse(r.program.confirmIncreases)
    }

    @Test
    fun `L0 workouts start at E on 0 percent and raise the load only with confirmation`() {
        for (x in WorkoutCatalog.ALL.filter { it.level == Level.L0 }) {
            val r = ready(x.id)
            assertTrue(r.program.confirmIncreases, x.id)
            assertEquals(25 to 0, r.program.segments.first().let { it.speedTenthsKmh to it.inclinePercent }, x.id)
        }
    }

    @Test
    fun `a missing J, M, H or T asks for that speed before the start`() {
        val r = WorkoutResolver.resolve(WorkoutCatalog.get("run_intro_1"), walking, noLimits)
        assertEquals(Resolution.NeedsSpeeds(WorkoutCatalog.get("run_intro_1"), listOf(SpeedRef.J)), r)
        val withJ = walking.with(SpeedRef.J, 70)
        assertEquals(70, ready("run_intro_1", withJ).program.segments[1].speedTenthsKmh)
    }

    @Test
    fun `aerobic_base asks for the work speed choice before the start`() {
        assertEquals(35, ready("aerobic_base").program.segments[1].speedTenthsKmh, "за замовчуванням — W")
        val r = WorkoutResolver.resolve(WorkoutCatalog.get("aerobic_base"), walking, noLimits, SpeedRef.J)
        assertEquals(listOf(SpeedRef.J), assertIs<Resolution.NeedsSpeeds>(r).missing)
        val j = ready("aerobic_base", walking.with(SpeedRef.J, 75), choice = SpeedRef.J)
        assertEquals(75, j.program.segments[1].speedTenthsKmh)
        assertEquals(25, j.program.segments.last().speedTenthsKmh, "заминка лишається E")
    }

    @Test
    fun `FIX is shown exactly and commanded rounded to 0_1 kmh`() {
        val r = ready("protocol_12330")
        val work = r.program.segments.single { it.kind == SegmentKind.WORK }
        assertEquals(48, work.speedTenthsKmh)
        assertEquals(12, work.inclinePercent)
        assertEquals(Variant.ORIGINAL, r.variant, "округлення до кроку доріжки — не адаптація")
        val fix = WorkoutCatalog.get("protocol_12330").segments.single { it.type == SegmentKind.WORK }.speed as SpeedTarget.Fixed
        assertEquals("4,828 км/год (3 mph), команда 4,8", WorkoutResolver.fixedLabel(fix))
    }

    @Test
    fun `a profile limit adapts the workout, a treadmill limit makes the original unavailable`() {
        val profile = ready("protocol_12330", limits = ProfileLimits(45, 10))
        assertEquals(Variant.ADAPTED, profile.variant)
        assertFalse(profile.originalUnavailable)
        val work = profile.program.segments.single { it.kind == SegmentKind.WORK }
        assertEquals(45 to 10, work.speedTenthsKmh to work.inclinePercent)
        assertEquals(2, profile.adaptations.size)

        val hw = ready("protocol_12330", hw = HardwareBounds(10, 220, 10))
        assertEquals(Variant.ADAPTED, hw.variant)
        assertTrue(hw.originalUnavailable)
        assertEquals(10, hw.program.maxInclinePercent)

        val slow = ready("walk_intervals_1", limits = ProfileLimits(40, null))
        assertEquals(40, slow.program.maxSpeedTenthsKmh)
        assertEquals(Variant.ADAPTED, slow.variant)
    }

    @Test
    fun `every workout fits the treadmill and the profile limits`() {
        val all = PersonalSpeeds(SpeedRef.entries.associateWith { 60 + it.ordinal * 15 })
        for (x in WorkoutCatalog.ALL) {
            val r = ready(x.id, all, ProfileLimits(80, 6))
            assertTrue(r.program.segments.all { it.speedTenthsKmh in 10..80 && it.inclinePercent in 0..6 }, x.id)
        }
    }

    @Test
    fun `a short interval the treadmill cannot ramp into in time is flagged`() {
        val fast = walking.with(SpeedRef.H, 120)
        val r = ready("hiit_30_60", fast)
        assertTrue(r.rampWarnings.isNotEmpty())
        assertTrue(ready("walk_30").rampWarnings.isEmpty())
    }

    @Test
    fun `personal speeds are clamped to the treadmill and the profile`() {
        val range = SpeedRange.of(ProfileLimits(60, null))
        assertEquals(SpeedRange(10, 60), range)
        assertEquals(60, range.clamp(90))
        assertEquals(10, range.clamp(3))
        assertEquals(SpeedRange(10, 220), SpeedRange.of(ProfileLimits(null, null)))
        assertEquals(25, PersonalSpeeds().orExample(SpeedRef.E))
        assertEquals(null, PersonalSpeeds().orExample(SpeedRef.J), "J задається лише при виборі тренування")
    }
}
