package io.github.lakie.treadmill.protocol

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * QA (Ламайло), етап 1: властивісні тести парсера кадрів клавіатури на «злому» потоці з
 * реальною часовою розкладкою (байт кожні 5 мс, кадр кожні 120 мс, пауза ~45 мс).
 *
 * Головна властивість — **жодного хибного кадру**: усе, що віддав парсер, — це кадр, який
 * клавіатура справді надіслала неушкодженим. Друга — **відновлення**: після останнього збою
 * парсер віддає всі наступні цілі кадри, крім щонайбільше двох на пересинхронізацію.
 */
class QaParserAbuseTest {
    private val knownEvents = intArrayOf(0, 0, 0, 0, 1, 2, 5, 0x63, 3, 6, 10, 17, 35)

    /** Валідний за інваріантами кадр з частими `A5` у полях даних. */
    private fun randomFrame(r: Random): ByteArray {
        val f = ByteArray(Protocol.STATUS_FRAME_LENGTH)
        fun maybeA5(other: Int) = if (r.nextInt(4) == 0) 0xA5 else other
        f[0] = Protocol.HEADER.toByte()
        f[2] = (if (r.nextInt(20) == 0) 1 else 0).toByte()
        f[3] = maybeA5(r.nextInt(0, 256)).toByte()
        f[4] = r.nextInt(0, 16).toByte()
        f[5] = knownEvents[r.nextInt(knownEvents.size)].toByte()
        f[6] = r.nextInt(0, 3).toByte()
        f[7] = maybeA5(r.nextInt(0, 256)).toByte()
        f[8] = maybeA5(if (r.nextBoolean()) 0 else r.nextInt(60, 200)).toByte()
        f[10] = (if (r.nextBoolean()) 7 else 0).toByte()
        f[11] = r.nextInt(0, 100).toByte()
        f[12] = r.nextInt(0, 60).toByte()
        f[13] = maybeA5(r.nextInt(0, 256)).toByte()
        f[14] = r.nextInt(0, 100).toByte()
        f[15] = Protocol.xor(f, 0, 15).toByte()
        check(KeypadStatus.isValidFrame(f))
        return f
    }

    private class Timed(val atNanos: Long, val value: Byte)

    private companion object {
        val SAFE_DAMAGE = listOf(Damage.BIT_FLIP, Damage.DROP_BYTE, Damage.TRUNCATE, Damage.GARBAGE_BEFORE)
    }

    private enum class Damage { NONE, BIT_FLIP, DROP_BYTE, TRUNCATE, GARBAGE_BEFORE, DUPLICATE_BYTE }

    /** [sent] — усі кадри, які клавіатура надіслала (до пошкодження на лінії); [clean] — ті, що дійшли цілими. */
    private class Line(val bytes: List<Timed>, val clean: List<ByteArray>, val sent: List<ByteArray>, val lastDamagedIndex: Int)

    private fun buildLine(r: Random, frames: Int, damageRate: Double, kinds: List<Damage> = SAFE_DAMAGE): Line {
        val out = ArrayList<Timed>()
        val clean = ArrayList<ByteArray>()
        val sent = ArrayList<ByteArray>()
        var t = 1_000_000_000L
        var lastDamaged = -1
        repeat(frames) { index ->
            val f = randomFrame(r)
            sent += f
            val damage = if (r.nextDouble() < damageRate) kinds[r.nextInt(kinds.size)] else Damage.NONE
            val bytes = f.toMutableList()
            when (damage) {
                Damage.NONE -> clean += f
                Damage.BIT_FLIP -> { // помилка UART: один біт в одному байті
                    val i = r.nextInt(bytes.size)
                    bytes[i] = (bytes[i].toInt() xor (1 shl r.nextInt(8))).toByte()
                }
                Damage.DROP_BYTE -> bytes.removeAt(r.nextInt(bytes.size))
                Damage.TRUNCATE -> repeat(r.nextInt(1, bytes.size)) { bytes.removeAt(bytes.size - 1) }
                Damage.DUPLICATE_BYTE -> { val i = r.nextInt(bytes.size); bytes.add(i, bytes[i]) }
                Damage.GARBAGE_BEFORE -> { // шум на лінії в паузі перед кадром, з A5 у ньому
                    var g = t
                    repeat(r.nextInt(1, 40)) {
                        out += Timed(g, (if (r.nextInt(5) == 0) 0xA5 else r.nextInt(256)).toByte())
                        g += 5_000_000
                    }
                    t = g + 30_000_000
                    clean += f // сам кадр цілий
                }
            }
            if (damage != Damage.NONE) lastDamaged = index
            bytes.forEachIndexed { i, b -> out += Timed(t + i * 5_000_000L, b) }
            t += 120_000_000L
        }
        return Line(out, clean, sent, lastDamaged)
    }

    private fun feed(line: Line, r: Random): List<KeypadStatus> {
        val parser = KeypadStatusParser()
        val got = ArrayList<KeypadStatus>()
        var i = 0
        while (i < line.bytes.size) {
            // Потік читання бере 1..4 байти (затримка читача < 20 мс), мітка — момент останнього байта.
            // Затримку читача > 20 мс окремо перевіряє `reader stall`.
            val n = minOf(line.bytes.size - i, r.nextInt(1, 5))
            val chunk = ByteArray(n) { line.bytes[i + it].value }
            // Шматок не може перетнути паузу > 20 мс: читач прокинувся б раніше.
            var take = 1
            while (take < n && line.bytes[i + take].atNanos - line.bytes[i + take - 1].atNanos < 20_000_000) take++
            parser.feed(chunk, 0, take, line.bytes[i + take - 1].atNanos) { got += it }
            i += take
        }
        return got
    }

    /**
     * Збої, від яких XOR + пауза між кадрами захищають повністю: один зіпсований біт (XOR завжди
     * ловить), пропущений або обрізаний байт (пауза після кадру скидає неповний кандидат), шум у паузі.
     */
    @Test
    fun `damaged stream - zero false frames and full recovery after the last damage`() {
        var totalClean = 0
        var totalGot = 0
        repeat(2_000) { seed ->
            val r = Random(seed)
            val line = buildLine(r, frames = 120, damageRate = 0.3)
            val got = feed(line, r)
            // Хибний кадр — той, якого клавіатура не надсилала. Пошкоджений кадр парсер може законно
            // відновити (наприклад, зайвий A5 перед заголовком), тому порівнюємо з усіма надісланими.
            val sentSet = line.sent.map { KeypadStatus.parse(it) }.toSet()
            got.forEach { assertTrue(it in sentSet, "seed $seed: хибний кадр ${it.rawBytes().toHexString()}") }
            // Кадри після останнього збою: не більше 2 втрачено на пересинхронізацію.
            val afterDamage = 120 - line.lastDamagedIndex - 1
            val expectedTail = line.clean.takeLast(afterDamage).map { KeypadStatus.parse(it) }
            var matched = 0
            while (matched < minOf(got.size, expectedTail.size) &&
                got[got.size - 1 - matched] == expectedTail[expectedTail.size - 1 - matched]
            ) matched++
            assertTrue(matched >= afterDamage - 2, "seed $seed: після збою $afterDamage цілих кадрів, отримано поспіль $matched")
            totalClean += line.clean.size
            totalGot += got.size
        }
        // Пропускна здатність при 30 % пошкоджених кадрів: цілих кадрів втрачаємо не більше третини.
        assertTrue(totalGot >= totalClean * 2 / 3, "отримано $totalGot з $totalClean цілих кадрів")
    }

    /**
     * Обмеження протоколу (не баг парсера): зайвий байт **усередині** кадру (глітч UART дає зайвий
     * старт-біт) зсуває решту кадру, і перші 16 байтів проходять XOR-8 з імовірністю ~1/256, а далі —
     * інваріанти. Синхронізований парсер віддає такий кадр одразу. Знайдено на seed 677:
     * `A5 00 00 4A 00 63 00 A4 00 00 00 06 3B 3B 4D 63` (продубльовано b12, дистанція 7799 → 5977 м).
     * Тест фіксує частку, щоб регресія (наприклад, послаблення інваріантів) була помітна, а `:link`
     * мав це на увазі: одиночний кадр може бути хибним (див. звіт QA, рекомендація для `:link`).
     */
    @Test
    fun `duplicated byte inside a frame - rare false frames, rate stays below 1 percent of damaged frames`() {
        var damaged = 0
        var falseFrames = 0
        repeat(2_000) { seed ->
            val r = Random(50_000 + seed)
            val line = buildLine(r, frames = 60, damageRate = 0.3, kinds = listOf(Damage.DUPLICATE_BYTE))
            val got = feed(line, r)
            val sentSet = line.sent.map { KeypadStatus.parse(it) }.toSet()
            damaged += line.sent.size - line.clean.size
            falseFrames += got.count { it !in sentSet }
        }
        assertTrue(damaged > 30_000, "передумова: $damaged пошкоджених кадрів")
        assertTrue(falseFrames * 100 < damaged, "хибних кадрів $falseFrames на $damaged пошкоджених")
        println("QA: дубльований байт — хибних кадрів $falseFrames на $damaged пошкоджених")
    }

    @Test
    fun `clean stream with A5 everywhere and random chunking - every frame delivered after the first two`() {
        repeat(100) { seed ->
            val r = Random(10_000 + seed)
            val line = buildLine(r, frames = 60, damageRate = 0.0)
            val got = feed(line, r)
            assertTrue(got.size >= 58, "seed $seed: ${got.size} з 60")
            assertEquals(line.clean.takeLast(got.size).map { KeypadStatus.parse(it) }, got, "seed $seed: порядок або зміст")
        }
    }

    @Test
    fun `unknown b5 - never locks before sync, delivered as UNKNOWN after sync, mute again after a mid-frame gap`() {
        val unknown = randomFrame(Random(1)).also { it[5] = 0x40; it[15] = Protocol.xor(it, 0, 15).toByte() }
        val known = randomFrame(Random(2)).also { it[5] = 0; it[15] = Protocol.xor(it, 0, 15).toByte() }
        val parser = KeypadStatusParser()
        val got = ArrayList<KeypadStatus>()
        var t = 0L
        fun send(f: ByteArray, upTo: Int = f.size) {
            for (i in 0 until upTo) parser.feed(f, i, 1, t + i * 5_000_000L) { got += it }
            t += 120_000_000L
        }
        repeat(10) { send(unknown) }
        assertEquals(0, got.size, "до синхронізації невідомий b5 не приймається")
        repeat(2) { send(known) }
        assertEquals(2, got.size)
        repeat(5) { send(unknown) }
        assertEquals(7, got.size)
        assertEquals(KeypadEvent.UNKNOWN, got.last().event)
        assertEquals(0x40, got.last().eventCode)
        send(unknown, upTo = 9) // обірваний кадр → пауза → синхронізацію втрачено
        repeat(10) { send(unknown) }
        assertEquals(7, got.size, "після втрати синхронізації невідомий b5 знову не приймається")
        repeat(2) { send(known) }
        assertEquals(9, got.size)
    }

    @Test
    fun `a pause in the middle of a frame drops it, the next frames resync`() {
        val f = randomFrame(Random(3))
        val parser = KeypadStatusParser()
        val got = ArrayList<KeypadStatus>()
        var t = 0L
        repeat(3) {
            for (i in f.indices) parser.feed(f, i, 1, t + i * 5_000_000L) { got += it }
            t += 120_000_000L
        }
        assertEquals(3, got.size)
        // Кадр з паузою 30 мс посередині (затримка на лінії): обидві половини — не кадр.
        for (i in 0 until 8) parser.feed(f, i, 1, t + i * 5_000_000L) { got += it }
        for (i in 8 until 16) parser.feed(f, i, 1, t + 70_000_000L + i * 5_000_000L) { got += it }
        t += 240_000_000L
        assertEquals(3, got.size)
        repeat(3) {
            for (i in f.indices) parser.feed(f, i, 1, t + i * 5_000_000L) { got += it }
            t += 120_000_000L
        }
        assertEquals(6, got.size)
        assertTrue(parser.stats.bytesDiscarded > 0)
    }

    @Test
    fun `reader stall longer than the frame gap costs a few frames but never a false one`() {
        val r = Random(7)
        val line = buildLine(r, frames = 200, damageRate = 0.0)
        val parser = KeypadStatusParser()
        val got = ArrayList<KeypadStatus>()
        var i = 0
        var stalls = 0
        while (i < line.bytes.size) {
            // Кожні ~10 кадрів потік читання «засинає» на 30–60 мс (GC, завантажений CPU) і читає пачкою.
            val stall = r.nextInt(160) == 0
            var take = 1
            if (stall) {
                stalls++
                val until = line.bytes[i].atNanos + r.nextLong(30_000_000, 60_000_000)
                while (i + take < line.bytes.size && line.bytes[i + take].atNanos <= until) take++
            }
            val chunk = ByteArray(take) { line.bytes[i + it].value }
            parser.feed(chunk, 0, take, line.bytes[i + take - 1].atNanos) { got += it }
            i += take
        }
        val clean = line.clean.map { KeypadStatus.parse(it) }.toSet()
        got.forEach { assertTrue(it in clean, "хибний кадр $it") }
        assertTrue(stalls > 5, "передумова: $stalls зависань")
        assertTrue(got.size >= 200 - 2 - stalls * 3, "втрачено забагато: ${got.size} з 200 при $stalls зависаннях")
    }

    @Test
    fun `random garbage alone never yields a frame`() {
        repeat(50) { seed ->
            val r = Random(20_000 + seed)
            val parser = KeypadStatusParser()
            var t = 0L
            var count = 0
            repeat(20_000) {
                val b = byteArrayOf((if (r.nextInt(3) == 0) 0xA5 else r.nextInt(256)).toByte())
                parser.feed(b, 0, 1, t) { count++ }
                t += if (r.nextInt(16) == 0) 45_000_000L else 5_000_000L
            }
            // Випадковий кадр проходить XOR (1/256), інваріанти (~1/256·1/256·…) і має збігтися двічі
            // поспіль у тій самій фазі — очікування ≪ 1 на 20 000 байтів.
            assertEquals(0, count, "seed $seed: з шуму зібрано кадр")
        }
    }
}
