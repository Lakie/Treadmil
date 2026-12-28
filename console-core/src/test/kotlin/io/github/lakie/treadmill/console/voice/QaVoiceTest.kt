package io.github.lakie.treadmill.console.voice

import io.github.lakie.treadmill.console.Belt
import io.github.lakie.treadmill.console.LinkStatus
import io.github.lakie.treadmill.console.Profile
import io.github.lakie.treadmill.console.ProfileLimits
import io.github.lakie.treadmill.console.Program
import io.github.lakie.treadmill.console.ProgramEngine
import io.github.lakie.treadmill.console.ProgramPhase
import io.github.lakie.treadmill.console.ProgramPort
import io.github.lakie.treadmill.console.ProgramSegment
import io.github.lakie.treadmill.console.SegmentKind
import io.github.lakie.treadmill.console.SegmentLength
import io.github.lakie.treadmill.console.Telemetry
import io.github.lakie.treadmill.console.library.Jdbc
import io.github.lakie.treadmill.export.HistorySchema
import java.sql.DriverManager
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Disabled

/**
 * QA (Ламайло): Voice Coach. Події на межах сегментів через справжній рушій програм (пауза посеред
 * інтервалу, повторний запуск), черга фраз під випадковим навантаженням проти оракула пріоритетів і
 * свіжості, відмінки числівників для всіх чисел 0–1000, налаштування профілю.
 */
class QaVoiceTest {
    // ------------------------------------------------------------------ Відмінки

    private fun ukForm(n: Int): Int { // 0 — один, 1 — кілька, 2 — багато
        val a = kotlin.math.abs(n)
        if (a % 100 in 11..19) return 2
        return when (a % 10) {
            1 -> 0
            2, 3, 4 -> 1
            else -> 2
        }
    }

    @Test
    fun `Ukrainian plural forms for every number 0 to 1000 and negatives, in every phrase that has a number`() {
        val forms = listOf("метр", "метри", "метрів")
        for (n in -1000..1000) assertEquals(forms[ukForm(n)], VoiceText.plural(n, forms[0], forms[1], forms[2]), "n=$n")
        for (n in listOf(1, 2, 5, 11, 12, 14, 21, 22, 25, 101, 111, 112, 1001)) {
            val km = VoiceText.uk(VoiceEvent.Distance(n))
            assertEquals("$n ${listOf("кілометр", "кілометри", "кілометрів")[ukForm(n)]}.", km)
            assertEquals("$n ${listOf("хвилина", "хвилини", "хвилин")[ukForm(n)]}.", VoiceText.uk(VoiceEvent.Elapsed(n)))
            assertTrue(VoiceText.uk(VoiceEvent.MinutesLeft(n)).endsWith("$n ${listOf("хвилина", "хвилини", "хвилин")[ukForm(n)]}."))
            assertTrue(VoiceText.uk(VoiceEvent.MinutesLeft(n)).startsWith(if (ukForm(n) == 0) "Залишилась" else "Залишилось"))
            val g = VoiceText.uk(VoiceEvent.Ghost(n))
            assertEquals("Попереду на $n ${forms[ukForm(n)]}.", g)
            assertEquals("Відстаєте на $n ${forms[ukForm(n)]}.", VoiceText.uk(VoiceEvent.Ghost(-n)))
        }
        // Швидкість: ціле — за числом, дробове — «кілометра» (родовий однини при дробі).
        assertEquals("1 кілометр на годину", VoiceText.speedUk(10))
        assertEquals("2 кілометри на годину", VoiceText.speedUk(20))
        assertEquals("11 кілометрів на годину", VoiceText.speedUk(110))
        assertEquals("21 кілометр на годину", VoiceText.speedUk(210))
        assertEquals("0,5 кілометра на годину", VoiceText.speedUk(5))
        assertEquals("Через 10 секунд: швидкість 6,5 кілометра на годину, нахил 0 відсотків.", VoiceText.uk(VoiceEvent.SegmentSoon(1, 10, 65, 0, false)))
        assertEquals("Через 5 секунд: швидкість 12 кілометрів на годину, нахил 1 відсоток.", VoiceText.uk(VoiceEvent.SegmentSoon(1, 5, 120, 1, false)))
        assertEquals("Через 6 секунд: швидкість 3 кілометри на годину, нахил 3 відсотки, після підтвердження.", VoiceText.uk(VoiceEvent.SegmentSoon(1, 6, 30, 3, true)))
    }

    private fun allEvents(): List<VoiceEvent> = listOf(
        VoiceEvent.SegmentSoon(1, 10, 65, 2, true), VoiceEvent.SegmentStart(2, SegmentKind.WORK, 2, 6, null, 60, 0),
        VoiceEvent.SegmentStart(0, SegmentKind.WARMUP, null, null, null, 40, 0), VoiceEvent.SegmentStart(0, SegmentKind.RECOVERY, null, null, "легка ходьба", 40, 0),
        VoiceEvent.Countdown(1, 3), VoiceEvent.Countdown(1, 2), VoiceEvent.Countdown(1, 1), VoiceEvent.Halfway, VoiceEvent.MinutesLeft(5),
        VoiceEvent.Cooldown(40, false), VoiceEvent.Cooldown(40, true), VoiceEvent.Finished, VoiceEvent.HoldConfirm(3), VoiceEvent.HeartRateLost,
        VoiceEvent.ProfileLimit, VoiceEvent.Ghost(0), VoiceEvent.Ghost(30, GhostKind.OVERTOOK), VoiceEvent.Ghost(-20, GhostKind.OVERTAKEN),
        VoiceEvent.Ghost(15, GhostKind.GHOST_FINISHED), VoiceEvent.Distance(3), VoiceEvent.Elapsed(10),
    )

    @Test
    fun `every event has a non-empty Ukrainian and English phrase without placeholders, safety events have an alert tone`() {
        for (e in allEvents()) {
            for (t in listOf(VoiceText.uk(e), VoiceText.en(e))) {
                assertTrue(t.isNotBlank() && "null" !in t && "{" !in t && "$" !in t, "$e → «$t»")
                if (e !is VoiceEvent.Countdown) assertTrue(t.trimEnd().last() in ".!", "$e → «$t» закінчується крапкою")
            }
            if (e.priority == VoicePriority.SAFETY) assertEquals(VoiceTone.ALERT, VoiceText.tone(e), "$e")
        }
        // Безпека — лише утримання, втрата пульсу, ліміт; привид і вільний біг — інфо.
        assertEquals(
            setOf("held:3", "hr-lost", "limit"),
            allEvents().filter { it.priority == VoicePriority.SAFETY }.map { it.key }.toSet(),
        )
        assertTrue(allEvents().none { it.category == VoiceCategory.GHOST && it.priority != VoicePriority.INFO })
    }

    /** BUG-38. Англійська для «кожні N хвилин» з N = 1 каже «1 minutes.» (решта фраз однину мають). */
    @Disabled("BUG-38: VoiceText.en(Elapsed(1)) = «1 minutes.» — немає однини, на відміну від Distance і MinutesLeft")
    @Test
    fun `BUG-38 English free-run minute phrase uses the singular for one minute`() {
        assertEquals("1 kilometer.", VoiceText.en(VoiceEvent.Distance(1)))
        assertEquals("1 minute left.", VoiceText.en(VoiceEvent.MinutesLeft(1)))
        assertEquals("1 minute.", VoiceText.en(VoiceEvent.Elapsed(1)))
    }

    // ------------------------------------------------------------------ Черга фраз: оракул

    /**
     * Випадкові offer/poll з випадковим часом. Оракул: poll повертає незасталу фразу найвищого
     * пріоритету, серед рівних — найстаршу; та сама [VoiceEvent.key] у черзі лише одна (остання);
     * Ghost — лише одна; перехід сегмента викидає попередження й відлік; розмір ≤ capacity.
     */
    @Test
    fun `phrase queue against a priority, freshness and dedup oracle under random load`() {
        val pool = allEvents() + listOf(VoiceEvent.SegmentSoon(2, 10, 70, 0, false), VoiceEvent.Countdown(2, 1), VoiceEvent.Distance(4), VoiceEvent.Ghost(-40))
        repeat(300) { seed ->
            val rnd = Random(seed)
            val cap = rnd.nextInt(1, 8)
            val q = PhraseQueue(cap)
            data class P(val e: VoiceEvent, val exp: Long, val seq: Long)
            val model = ArrayList<P>()
            var seq = 0L
            var now = 0L
            repeat(300) {
                now += rnd.nextLong(0, 3_000)
                model.removeAll { it.exp < now }
                if (rnd.nextInt(3) != 0) {
                    val e = pool.random(rnd)
                    q.offer(e, now)
                    model.removeAll { it.e.key == e.key || (e is VoiceEvent.Ghost && it.e is VoiceEvent.Ghost) }
                    if (e.isTransition) model.removeAll { it.e is VoiceEvent.SegmentSoon || it.e is VoiceEvent.Countdown }
                    model += P(e, now + e.ttlMs, seq++)
                    while (model.size > cap) model.remove(model.minWith(compareBy<P> { it.e.priority }.thenBy { it.seq }))
                } else {
                    val want = model.maxWithOrNull(compareBy<P> { it.e.priority }.thenByDescending { it.seq })
                    val got = q.poll(now)
                    assertEquals(want?.e, got?.event, "seed $seed")
                    if (want != null) {
                        model.remove(want)
                        assertTrue(got!!.expiresAt >= now, "застаріла фраза не озвучується")
                    }
                }
                assertEquals(model.size, q.size, "seed $seed")
            }
        }
    }

    @Test
    fun `only a safety phrase interrupts, and only an info phrase`() {
        for (a in allEvents()) for (b in allEvents()) {
            assertEquals(a.priority == VoicePriority.SAFETY && b.priority == VoicePriority.INFO, PhraseQueue.preempts(a, b), "$a перериває $b")
        }
    }

    @Test
    fun `a phrase is alive exactly until its ttl, stale ones are dropped silently`() {
        val q = PhraseQueue()
        q.offer(VoiceEvent.Countdown(0, 3), 1_000) // ttl 900
        assertEquals(VoiceEvent.Countdown(0, 3), q.poll(1_900)?.event)
        q.offer(VoiceEvent.Countdown(0, 2), 1_000)
        assertEquals(null, q.poll(1_901))
        assertEquals(0, q.size)
    }

    // ------------------------------------------------------------------ Рушій програм → події

    private class Port : ProgramPort {
        override fun start(targetSpeedTenthsKmh: Int, targetInclinePercent: Int): Int = 0
        override fun setSpeed(speedTenthsKmh: Int): Int = 0
        override fun setIncline(inclinePercent: Int): Int = 0
        override fun release() {}
    }

    private var now = 1_000_000L
    private val engine = ProgramEngine(Port(), { ProfileLimits(null, null) }, { now })
    private val coach = VoiceCoach { now }
    private val all = VoiceSettings(categories = VoiceCategory.entries.toSet())
    private var t = 0
    private var paused = false

    private fun frame(belt: Belt = Belt.MOVING) = Telemetry(
        LinkStatus.CONNECTED, belt, speedTenthsKmh = 50, elapsedSeconds = t, distanceMeters = t,
        automaticSource = "program", automaticPaused = paused,
    )

    private fun start(p: Program): List<VoiceEvent> {
        t = 0
        engine.onTelemetry(Telemetry(LinkStatus.CONNECTED, Belt.IDLE))
        coach.onFrame(Telemetry(LinkStatus.CONNECTED, Belt.IDLE), engine.status, false, all)
        assertEquals(ProgramEngine.RESULT_OK, engine.begin(p))
        engine.onTelemetry(frame())
        return coach.onFrame(frame(), engine.status, true, all)
    }

    private fun run(seconds: Int, belt: Belt = Belt.MOVING): List<VoiceEvent> {
        val out = ArrayList<VoiceEvent>()
        repeat(seconds) {
            if (belt == Belt.MOVING && !paused) t++
            now += 1_000
            val f = frame(belt)
            engine.onTelemetry(f)
            out += coach.onFrame(f, engine.status, belt != Belt.IDLE, all)
        }
        return out
    }

    private val intervals = Program(
        "qa_int", "QA", "",
        listOf(
            ProgramSegment(SegmentLength.Time(60), 40, 0, SegmentKind.WARMUP),
            ProgramSegment(SegmentLength.Time(30), 80, 0, SegmentKind.WORK),
            ProgramSegment(SegmentLength.Time(30), 40, 0, SegmentKind.RECOVERY),
            ProgramSegment(SegmentLength.Time(30), 80, 0, SegmentKind.WORK),
            ProgramSegment(SegmentLength.Time(60), 40, 0, SegmentKind.COOLDOWN),
        ),
    )

    @Test
    fun `events fall on segment boundaries - warning 10 s before, start on entry, 3-2-1 at the end of work and recovery`() {
        val events = start(intervals) + run(intervals.estimatedSeconds + 20)
        assertEquals(events.size, events.map { it.key }.toSet().size, "без дублікатів: $events")
        val starts = events.filterIsInstance<VoiceEvent.SegmentStart>().map { it.segmentIndex }
        assertEquals(listOf(0, 1, 2, 3), starts)
        assertEquals(1, events.count { it is VoiceEvent.Cooldown })
        assertEquals(1, events.count { it == VoiceEvent.Finished })
        assertEquals(listOf(1, 2, 3, 4), events.filterIsInstance<VoiceEvent.SegmentSoon>().map { it.segmentIndex })
        assertTrue(events.filterIsInstance<VoiceEvent.SegmentSoon>().all { it.secondsLeft in VoiceCoach.SOON_MIN_SECONDS..10 })
        // Відлік: у робочих і відновлювальному, не в розминці; 3, 2, 1 по порядку.
        val cd = events.filterIsInstance<VoiceEvent.Countdown>()
        assertEquals(setOf(1, 2, 3), cd.map { it.segmentIndex }.toSet())
        cd.groupBy { it.segmentIndex }.values.forEach { assertEquals(listOf(3, 2, 1), it.map { c -> c.n }) }
        // Порядок у межах сегмента: попередження → відлік → старт наступного.
        val i = events.indexOfFirst { it is VoiceEvent.SegmentSoon && it.segmentIndex == 2 }
        val j = events.indexOfFirst { it is VoiceEvent.Countdown && it.segmentIndex == 1 }
        val k = events.indexOfFirst { it is VoiceEvent.SegmentStart && it.segmentIndex == 2 }
        assertTrue(i in 0 until j && j < k, "попередження $i, відлік $j, старт $k")
    }

    @Test
    fun `a manual pause in the middle of an interval and Продовжити repeat nothing, a late warning is not started`() {
        val events = ArrayList<VoiceEvent>()
        events += start(intervals)
        events += run(60 + 24) // 6 с до кінця першого інтервалу: попередження вже було
        paused = true
        events += run(30) // пауза: доріжка не рахує час руху
        assertEquals(ProgramPhase.PAUSED, engine.status.phase)
        paused = false
        engine.resume()
        events += run(intervals.estimatedSeconds)
        assertEquals(events.size, events.map { it.key }.toSet().size, "без дублікатів після паузи: $events")
        assertEquals(listOf(0, 1, 2, 3), events.filterIsInstance<VoiceEvent.SegmentStart>().map { it.segmentIndex })
    }

    @Test
    fun `running the same program again after it ended announces everything again`() {
        val first = start(intervals) + run(intervals.estimatedSeconds + 5)
        assertEquals(ProgramPhase.FINISHED, engine.status.phase)
        // Людина зупинила полотно («Стоп» — її дія), потім знову стартує ту саму програму.
        run(5, Belt.IDLE)
        now += ConsoleControllerPause
        val second = start(intervals) + run(intervals.estimatedSeconds + 5)
        assertEquals(first.map { it.key }, second.map { it.key })
    }

    @Test
    fun `settings - quiet allows nothing, each category alone allows exactly its events, empty set round-trips`() {
        for (e in allEvents()) assertFalse(VoiceSettings(quiet = true, categories = VoiceCategory.entries.toSet()).allows(e))
        for (c in VoiceCategory.entries) for (e in allEvents()) assertEquals(e.category == c, VoiceSettings(categories = setOf(c)).allows(e), "$c / $e")
        assertEquals(setOf(VoiceCategory.SEGMENTS, VoiceCategory.FINISH), VoiceCategory.DEFAULTS)

        val db = Jdbc(DriverManager.getConnection("jdbc:sqlite::memory:")).also { it.exec("PRAGMA foreign_keys = ON") }
        HistorySchema.create(db)
        val store = VoiceSettingsStore(db).also { it.ensureTables() }
        db.exec("INSERT INTO profile (name) VALUES ('А')")
        val a = db.query("SELECT id FROM profile") { it.long(0) }.single()
        val none = VoiceSettings(categories = emptySet(), volume = 0, freeEveryMinutes = 60)
        store.save(a, none)
        assertEquals(none, store.get(a), "порожній набір категорій — не «за замовчуванням»")
        // Значення поза межами обрізаються, невідомі категорії відкидаються.
        store.save(a, VoiceSettings(volume = 250, freeEveryMinutes = -3))
        assertEquals(100, store.get(a).volume)
        assertEquals(0, store.get(a).freeEveryMinutes)
        db.exec("UPDATE voice_setting SET value = 'segments, bogus ,ghost' WHERE key = 'categories'")
        assertEquals(setOf(VoiceCategory.SEGMENTS, VoiceCategory.GHOST), store.get(a).categories)
        // Гість — окремо від профілю, у пам'яті.
        store.save(Profile.GUEST_ID, VoiceSettings(quiet = true))
        assertFalse(store.get(a).quiet)
        assertTrue(store.get(Profile.GUEST_ID).quiet)
        db.c.close()
    }

    private companion object {
        /** Пауза між зупинкою й новим стартом програми (рушій не стартує одразу після руху). */
        const val ConsoleControllerPause = 60_000L
    }
}
