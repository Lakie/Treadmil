package io.github.lakie.treadmill.console.voice

import io.github.lakie.treadmill.console.Belt
import io.github.lakie.treadmill.console.LinkStatus
import io.github.lakie.treadmill.console.Profile
import io.github.lakie.treadmill.console.ProfileLimits
import io.github.lakie.treadmill.console.Program
import io.github.lakie.treadmill.console.ProgramEngine
import io.github.lakie.treadmill.console.ProgramPhase
import io.github.lakie.treadmill.console.ProgramPort
import io.github.lakie.treadmill.console.ProgramStatus
import io.github.lakie.treadmill.console.SegmentKind
import io.github.lakie.treadmill.console.Telemetry
import io.github.lakie.treadmill.console.ghost.GhostEvent
import io.github.lakie.treadmill.console.route.RouteEvent
import io.github.lakie.treadmill.console.library.Jdbc
import io.github.lakie.treadmill.console.library.PersonalSpeeds
import io.github.lakie.treadmill.console.library.Resolution
import io.github.lakie.treadmill.console.library.SpeedRef
import io.github.lakie.treadmill.console.library.WorkoutCatalog
import io.github.lakie.treadmill.console.library.WorkoutResolver
import io.github.lakie.treadmill.export.HistorySchema
import java.io.File
import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Голосовий тренер: які події коли, без дублікатів, черга й пріоритети, тексти, налаштування. */
class VoiceCoachTest {
    private class Port : ProgramPort {
        val speeds = ArrayList<Int>()
        override fun start(targetSpeedTenthsKmh: Int, targetInclinePercent: Int): Int = 0
        override fun setSpeed(speedTenthsKmh: Int): Int = 0.also { speeds += speedTenthsKmh }
        override fun setIncline(inclinePercent: Int): Int = 0
        override fun release() {}
    }

    private var now = 1_000_000L
    private val port = Port()
    private val engine = ProgramEngine(port, { ProfileLimits(null, null) }, { now })
    private val coach = VoiceCoach { now }
    private val all = VoiceSettings(categories = VoiceCategory.entries.toSet())
    private val speeds = PersonalSpeeds(mapOf(SpeedRef.E to 25, SpeedRef.W to 35, SpeedRef.B to 50))
    private var t = 0
    private var hr = 0

    private fun program(id: String): Program =
        assertIs<Resolution.Ready>(WorkoutResolver.resolve(WorkoutCatalog.get(id), speeds, ProfileLimits(null, null))).program

    private fun frame(elapsed: Int, belt: Belt = Belt.MOVING) = Telemetry(
        LinkStatus.CONNECTED, belt, speedTenthsKmh = port.speeds.lastOrNull() ?: 25, elapsedSeconds = elapsed,
        distanceMeters = elapsed, heartRateBpm = hr, automaticSource = "program",
    )

    private fun start(p: Program) {
        engine.onTelemetry(Telemetry(LinkStatus.CONNECTED, Belt.IDLE))
        assertEquals(ProgramEngine.RESULT_OK, engine.begin(p))
        engine.onTelemetry(frame(0))
    }

    /** Кадри щосекунди; кожен кадр — двічі (дублікати кадрів не дають нових подій). */
    private fun run(seconds: Int, settings: VoiceSettings = all): List<VoiceEvent> {
        val out = ArrayList<VoiceEvent>()
        repeat(seconds) {
            t++
            now += 1_000
            val f = frame(t)
            engine.onTelemetry(f)
            out += coach.onFrame(f, engine.status, true, settings)
            out += coach.onFrame(f, engine.status, true, settings)
        }
        return out
    }

    @Test
    fun `an interval workout announces each change once, in order, with the 10 s warning`() {
        val p = program("walk_intervals_1") // WU 300, [B60, W120]×4, CD 300
        start(p)
        val events = coach.onFrame(frame(0), engine.status, true, all) + run(p.estimatedSeconds + 60)
        assertEquals(events.size, events.map { it.key }.toSet().size, "без дублікатів: $events")

        val starts = events.filterIsInstance<VoiceEvent.SegmentStart>()
        assertEquals(SegmentKind.WARMUP, starts.first().kind)
        val work = starts.filter { it.kind == SegmentKind.WORK }
        assertEquals(listOf(1, 2, 3, 4), work.map { it.number })
        assertTrue(work.all { it.total == 4 && it.label == "енергійна ходьба" && it.speedTenthsKmh == 50 })
        assertEquals(VoiceText.uk(work[2]), "Інтервал 3 з 4, енергійна ходьба.")

        val soon = events.filterIsInstance<VoiceEvent.SegmentSoon>()
        assertEquals(p.segments.size - 1, soon.size, "попередження перед кожною межею")
        assertTrue(soon.all { it.secondsLeft == 10 })
        assertEquals(50, soon.first().speedTenthsKmh)
        // Попередження — раніше за старт свого сегмента.
        for (s in soon) assertTrue(events.indexOf(s) < events.indexOfFirst { it is VoiceEvent.SegmentStart && it.segmentIndex == s.segmentIndex || it is VoiceEvent.Cooldown })

        val countdown = events.filterIsInstance<VoiceEvent.Countdown>()
        assertEquals(8 * 3, countdown.size, "3-2-1 у кожному робочому й відновлювальному сегменті")
        assertEquals(listOf(3, 2, 1), countdown.take(3).map { it.n })
        assertTrue(countdown.none { it.segmentIndex == 0 }, "розминка без відліку")

        assertEquals(1, events.count { it is VoiceEvent.Cooldown })
        assertEquals(1, events.count { it === VoiceEvent.Finished })
        assertEquals(1, events.count { it === VoiceEvent.Halfway })
        assertEquals(listOf(10, 5, 1), events.filterIsInstance<VoiceEvent.MinutesLeft>().map { it.minutes })
        assertEquals(ProgramPhase.FINISHED, engine.status.phase)
    }

    @Test
    fun `a single-part workout has no interval numbers and no countdown`() {
        val p = program("walk_30")
        start(p)
        val events = run(p.estimatedSeconds + 10)
        val main = events.filterIsInstance<VoiceEvent.SegmentStart>().single { it.kind == SegmentKind.WORK }
        assertNull(main.number)
        assertEquals("Комфортна ходьба.", VoiceText.uk(main))
        assertTrue(events.none { it is VoiceEvent.Countdown })
    }

    @Test
    fun `L0 warns that the increase needs confirmation and the hold is a safety event`() {
        start(program("start_15"))
        val events = run(320)
        val soon = events.filterIsInstance<VoiceEvent.SegmentSoon>().first()
        assertTrue(soon.needsConfirm)
        assertTrue(VoiceText.uk(soon).endsWith("після підтвердження."))
        val held = events.filterIsInstance<VoiceEvent.HoldConfirm>().single()
        assertEquals(VoicePriority.SAFETY, held.priority)
    }

    @Test
    fun `heart rate loss on an HR-target segment is announced once per loss`() {
        val p = Program(
            "hr", "Пульс", "", listOf(
                io.github.lakie.treadmill.console.ProgramSegment(io.github.lakie.treadmill.console.SegmentLength.Time(30), 40, 0, SegmentKind.WARMUP),
                io.github.lakie.treadmill.console.ProgramSegment(io.github.lakie.treadmill.console.SegmentLength.Time(120), 60, 0, SegmentKind.WORK, targetHrBpm = 100..140),
                io.github.lakie.treadmill.console.ProgramSegment(io.github.lakie.treadmill.console.SegmentLength.Time(30), 40, 0, SegmentKind.COOLDOWN),
            ),
        )
        hr = 120
        start(p)
        val first = run(40)
        assertTrue(first.none { it === VoiceEvent.HeartRateLost })
        hr = 0
        val lost = run(20)
        assertEquals(1, lost.count { it === VoiceEvent.HeartRateLost })
        hr = 120
        run(5)
        hr = 0
        assertEquals(1, run(20).count { it === VoiceEvent.HeartRateLost }, "нова втрата — знову")
    }

    @Test
    fun `free workout announces every kilometer and every N minutes, nothing without a session`() {
        val s = all.copy(freeEveryMinutes = 5)
        val out = ArrayList<VoiceEvent>()
        for (sec in 0..1260) {
            val f = Telemetry(LinkStatus.CONNECTED, Belt.MOVING, speedTenthsKmh = 60, elapsedSeconds = sec, distanceMeters = sec * 5 / 3)
            out += coach.onFrame(f, ProgramStatus.NONE, true, s)
        }
        assertEquals(listOf(1, 2), out.filterIsInstance<VoiceEvent.Distance>().map { it.km })
        assertEquals(listOf(5, 10, 15, 20), out.filterIsInstance<VoiceEvent.Elapsed>().map { it.minutes })
        val idle = Telemetry(LinkStatus.CONNECTED, Belt.MOVING, elapsedSeconds = 5000, distanceMeters = 9000)
        assertTrue(coach.onFrame(idle, ProgramStatus.NONE, false, s).isEmpty())
    }

    @Test
    fun `ghost runner speaks on the first gap, on a lead change and otherwise at most once a minute`() {
        assertEquals(50, coach.onGhost(48)?.gapMeters)
        now += 5_000
        assertNull(coach.onGhost(30), "не частіше 20 с")
        now += 20_000
        assertNull(coach.onGhost(30), "та сама сторона — лише раз на хвилину")
        assertEquals(-20, coach.onGhost(-19)?.gapMeters, "зміна лідера — одразу (після 20 с)")
        now += 25_000
        assertNull(coach.onGhost(-3), "у межах 5 м — лідер не змінився")
        now += 60_000
        assertEquals(-40, coach.onGhost(-41)?.gapMeters)
        assertEquals("Відстаєте на 40 метрів.", VoiceText.uk(VoiceEvent.Ghost(-40)))
        assertEquals("Попереду на 50 метрів.", VoiceText.uk(VoiceEvent.Ghost(50)))
        assertEquals("Поруч із суперником.", VoiceText.uk(VoiceEvent.Ghost(0)))
    }

    @Test
    fun `ghost race events - passing and finishing always, gap marks at most every 20 s`() {
        assertEquals(GhostKind.OVERTOOK, coach.onGhostEvent(GhostEvent.Overtook(6))?.kind)
        now += 1_000
        assertNull(coach.onGhostEvent(GhostEvent.Gap(50)), "позначка одразу після обгону — пізніше")
        assertEquals(GhostKind.OVERTAKEN, coach.onGhostEvent(GhostEvent.GhostOvertook(-6))?.kind, "обгін — завжди")
        now += 21_000
        assertEquals(-50, coach.onGhostEvent(GhostEvent.Gap(-50))?.gapMeters)
        assertEquals("Суперник фінішував. Відстаєте на 30 метрів.", VoiceText.uk(assertNotNull(coach.onGhostEvent(GhostEvent.GhostFinished(-31)))))
    }

    @Test
    fun `route events - climb ahead as a segment change, route end as the finish, English plurals`() {
        val climb = coach.onRouteEvent(RouteEvent.ClimbAhead(250, 6, 4))
        assertEquals(VoicePriority.SEGMENT, climb.priority)
        assertTrue(VoiceSettings().allows(climb), "за замовчуванням — як зміна сегмента")
        assertEquals("Попереду підйом 6 відсотків через 250 метрів, ліміт профілю 4 відсотки.", VoiceText.uk(climb))
        assertEquals("Climb of 6 percent in 250 meters, profile limit 4 percent.", VoiceText.en(climb))
        val end = coach.onRouteEvent(RouteEvent.Finished)
        assertTrue(VoiceSettings().allows(end))
        assertTrue(VoiceText.uk(end).contains("«Стоп»"))
        assertEquals("1 minute.", VoiceText.en(VoiceEvent.Elapsed(1)))
        assertEquals("In 1 second: speed 1 kilometer per hour, incline 0 percent.", VoiceText.en(VoiceEvent.SegmentSoon(1, 1, 10, 0, false)))
        assertEquals("1 meter ahead.", VoiceText.en(VoiceEvent.Ghost(1)))
    }

    @Test
    fun `the queue speaks safety first, then segment changes, then info, and drops stale phrases`() {
        val q = PhraseQueue()
        q.offer(VoiceEvent.Distance(3), 0)
        q.offer(VoiceEvent.SegmentSoon(2, 10, 60, 3, false), 0)
        q.offer(VoiceEvent.ProfileLimit, 0)
        assertEquals(VoiceEvent.ProfileLimit, q.poll(10)?.event)
        assertIs<VoiceEvent.SegmentSoon>(q.poll(10)?.event)
        assertIs<VoiceEvent.Distance>(q.poll(10)?.event)
        assertNull(q.poll(10))

        q.offer(VoiceEvent.Countdown(1, 3), 0)
        assertNull(q.poll(1_000), "відлік через секунду — застарів")
        q.offer(VoiceEvent.SegmentSoon(2, 10, 60, 3, false), 0)
        q.offer(VoiceEvent.SegmentStart(2, SegmentKind.WORK, 1, 4, null, 60, 3), 100)
        assertIs<VoiceEvent.SegmentStart>(q.poll(200)?.event)
        assertNull(q.poll(200), "старт сегмента робить попередження застарілим")

        q.offer(VoiceEvent.Ghost(20), 0)
        q.offer(VoiceEvent.Ghost(30), 0)
        assertEquals(1, q.size, "привид — лише остання різниця")
        q.clear()
        repeat(10) { q.offer(VoiceEvent.Distance(it), 0) }
        q.offer(VoiceEvent.HeartRateLost, 0)
        assertEquals(6, q.size)
        assertEquals(VoiceEvent.HeartRateLost, q.poll(0)?.event, "переповнення витісняє інфо, не безпеку")
        assertEquals(VoiceEvent.Distance(5), q.poll(0)?.event, "серед рівних — найстаріша з тих, що лишились")
        assertTrue(PhraseQueue.preempts(VoiceEvent.ProfileLimit, VoiceEvent.Ghost(10)))
        assertFalse(PhraseQueue.preempts(VoiceEvent.ProfileLimit, VoiceEvent.Finished))
    }

    @Test
    fun `texts use Ukrainian number forms and the spec example reads naturally`() {
        assertEquals("Через 10 секунд: швидкість 6 кілометрів на годину, нахил 3 відсотки.", VoiceText.uk(VoiceEvent.SegmentSoon(1, 10, 60, 3, false)))
        assertEquals("Через 10 секунд: швидкість 6,5 кілометра на годину, нахил 1 відсоток.", VoiceText.uk(VoiceEvent.SegmentSoon(1, 10, 65, 1, false)))
        assertEquals("Залишилась 1 хвилина.", VoiceText.uk(VoiceEvent.MinutesLeft(1)))
        assertEquals("Залишилось 5 хвилин.", VoiceText.uk(VoiceEvent.MinutesLeft(5)))
        assertEquals("21 кілометр.", VoiceText.uk(VoiceEvent.Distance(21)))
        assertEquals("12 кілометрів.", VoiceText.uk(VoiceEvent.Distance(12)))
        assertEquals("In 10 seconds: speed 6 kilometers per hour, incline 3 percent.", VoiceText.en(VoiceEvent.SegmentSoon(1, 10, 60, 3, false)))
        assertEquals(VoiceTone.ALERT, VoiceText.tone(VoiceEvent.ProfileLimit))
        assertNull(VoiceText.tone(VoiceEvent.Distance(1)))
        assertTrue(VoiceText.uk(VoiceEvent.Finished).contains("«Стоп»"), "голос не обіцяє зупинки — зупиняє людина")
    }

    @Test
    fun `defaults speak only segment changes and the finish, quiet mode speaks nothing`() {
        val d = VoiceSettings()
        assertEquals(setOf(VoiceCategory.SEGMENTS, VoiceCategory.FINISH), d.categories)
        assertTrue(d.allows(VoiceEvent.SegmentStart(1, SegmentKind.WORK, null, null, null, 50, 0)))
        assertTrue(d.allows(VoiceEvent.Finished))
        assertFalse(d.allows(VoiceEvent.Halfway))
        assertFalse(d.allows(VoiceEvent.Ghost(10)))
        assertFalse(d.copy(quiet = true).allows(VoiceEvent.Finished))
    }

    @Test
    fun `settings are per profile, guests stay in memory, a deleted profile takes its settings`() {
        val db = Jdbc(DriverManager.getConnection("jdbc:sqlite::memory:")).also { it.exec("PRAGMA foreign_keys = ON") }
        HistorySchema.create(db)
        val version = db.query("SELECT user_version FROM pragma_user_version") { it.long(0) }.single()
        val store = VoiceSettingsStore(db).also { it.ensureTables(); it.ensureTables() }
        db.exec("INSERT INTO profile (name) VALUES ('А')")
        db.exec("INSERT INTO profile (name) VALUES ('Б')")
        val (a, b) = db.query("SELECT id FROM profile ORDER BY id") { it.long(0) }
        val custom = VoiceSettings(quiet = true, categories = setOf(VoiceCategory.GHOST, VoiceCategory.HOLDS), volume = 40, language = VoiceLanguage.EN, freeEveryMinutes = 10)
        store.save(a, custom)
        assertEquals(custom, store.get(a))
        assertEquals(VoiceSettings(), store.get(b))
        store.save(Profile.GUEST_ID, custom.copy(volume = 10))
        assertEquals(10, store.get(Profile.GUEST_ID).volume)
        assertEquals(version, db.query("SELECT user_version FROM pragma_user_version") { it.long(0) }.single(), "user_version не змінюється")
        db.exec("DELETE FROM profile WHERE id = ?", listOf(a))
        assertEquals(0L, db.query("SELECT COUNT(*) FROM voice_setting") { it.long(0) }.single())
        db.c.close()
    }

    @Test
    fun `the voice package never talks to the treadmill`() {
        val dir = File("src/main/kotlin/io/github/lakie/treadmill/console/voice")
        val files = dir.listFiles().orEmpty().filter { it.extension == "kt" }
        assertTrue(files.isNotEmpty())
        for (f in files) {
            val code = f.readLines().filterNot { it.trim().startsWith("*") || it.trim().startsWith("/") }.joinToString("\n")
            for (bad in listOf("ProgramPort", "TreadmillPort", "ITreadmill", "setSpeed", "setIncline", "stop(", "ProgramEngine")) {
                assertFalse(code.contains(bad), "${f.name}: $bad")
            }
        }
        assertNotNull(files.firstOrNull { it.name == "VoiceCoach.kt" })
    }
}
