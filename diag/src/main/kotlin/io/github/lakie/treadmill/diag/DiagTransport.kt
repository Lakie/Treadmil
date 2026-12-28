package io.github.lakie.treadmill.diag

import io.github.lakie.treadmill.link.Transport
import io.github.lakie.treadmill.protocol.CommandCode
import io.github.lakie.treadmill.protocol.CommandFrame
import io.github.lakie.treadmill.protocol.KeypadStatus
import io.github.lakie.treadmill.protocol.KeypadStatusParser

/**
 * Декоратор транспорту лінку: записує в журнал кадри, нічого не змінюючи в обміні.
 *
 * - TX: кожна команда, крім NONE, — повністю; NONE — лише коли змінилися швидкість, нахил чи тип
 *   кадру (час і дистанція, що ростуть щосекунди, не рахуються). Пульс не пишемо.
 * - RX: кадр клавіатури — коли змінилися швидкість, нахил, подія чи службові байти b1/b9 (без
 *   часу, дистанції, калорій і пульсу).
 *
 * Байти йдуть далі як є; журнал — [Diag.log] (неблокувальний), тож цикл 200 мс не гальмує.
 * Будь-яка помилка розбору ковтається: журнал не може зламати лінк.
 */
public class DiagTransport(
    private val inner: Transport,
    private val sink: (tag: String, message: String) -> Unit = Diag::log,
    private val nanoTime: () -> Long = System::nanoTime,
) : Transport {
    private val parser = KeypadStatusParser()
    private var lastTx: CommandFrame? = null
    private var lastRxKey: String? = null

    override fun read(buffer: ByteArray, timeoutMs: Int): Int {
        val n = inner.read(buffer, timeoutMs)
        if (n > 0) safe { parser.feed(buffer, 0, n, nanoTime(), ::onStatus) }
        return n
    }

    override val readTimestampNanos: Long? get() = inner.readTimestampNanos

    override fun write(frame: ByteArray) {
        inner.write(frame)
        safe { onTx(frame) }
    }

    override fun close() {
        sink("port", "транспорт закрито")
        inner.close()
    }

    private fun onTx(bytes: ByteArray) {
        val f = CommandFrame.decode(bytes)
        if (f == null) {
            sink("tx", "некоректний кадр ${bytes.size} Б")
            return
        }
        val prev = lastTx
        lastTx = f
        val none = f.commandCode == CommandCode.NONE.code
        if (none && prev != null && prev.commandCode == f.commandCode && prev.speedTenthsKmh == f.speedTenthsKmh &&
            prev.inclinePercent == f.inclinePercent && prev.type == f.type
        ) {
            return
        }
        val cmd = f.command?.name ?: "CMD_${f.commandCode}"
        val extra = if (none) "" else " t=${f.minutes}:${f.seconds} dist=${f.distanceField}"
        sink("tx", "$cmd spd=${f.speedTenthsKmh} incl=${f.inclinePercent} type=%02X$extra".format(f.type))
    }

    private fun onStatus(s: KeypadStatus) {
        // d>0 у ключі: видно кожну появу й зникнення дистанції пульта (сплески 1161), без рядка на кожен метр.
        val key = "${s.speedTenthsKmh}/${s.inclinePercent}/${s.eventCode}/${s.reservedB1}/${s.reservedB9}/${s.distanceMeters > 0}"
        if (key == lastRxKey) return
        lastRxKey = key
        sink("rx", "${s.event.name}(${s.eventCode}) spd=${s.speedTenthsKmh} incl=${s.inclinePercent} b1=${s.reservedB1} b9=${s.reservedB9} t=${s.elapsedSeconds}s d=${s.distanceMeters}m kcal=${s.caloriesKcal}")
    }

    private inline fun safe(block: () -> Unit) {
        try {
            block()
        } catch (_: RuntimeException) {
            // розбір для журналу — не причина ламати лінк
        }
    }
}
