package io.github.lakie.treadmill.control

import io.github.lakie.treadmill.link.LinkConfig
import io.github.lakie.treadmill.link.LinkRunner
import io.github.lakie.treadmill.link.MonotonicClock
import io.github.lakie.treadmill.link.Motion
import io.github.lakie.treadmill.link.Transport
import io.github.lakie.treadmill.link.TreadmillLink
import java.io.Closeable
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Життєвий цикл лінку в сервісі (ADR 0001, Р4) без Android: відкрити транспорт, запустити
 * [LinkRunner], при помилці — закрити й перевідкрити через [reopenDelayMs] (watchdog), перемкнути
 * «доріжка / емулятор», підготуватися до оновлення.
 *
 * **Жодних команд руху від хоста:** закриття, перевідкриття, перемикання й оновлення лише
 * припиняють кадри. Новий лінк стартує з порожньою чергою; програма і сторонні — на паузі в сенсі
 * Р4: їхні токени живі, але лінк не знає «хто керував», тож автоматичне джерело має знову
 * почати з `start`/`setSpeed`, які пройдуть арбітр.
 */
public class LinkHost(
    private val core: ControlCore,
    private val openTransport: (TransportMode) -> Transport,
    initialMode: TransportMode,
    private val config: LinkConfig = LinkConfig(),
    private val clock: MonotonicClock = MonotonicClock.SYSTEM,
    private val reopenDelayMs: Long = DEFAULT_REOPEN_DELAY_MS,
    /** Якщо після `prepareForUpdate` процес не зупинили (встановлення не вдалося) — відкрити лінк знову. */
    private val recoverAfterUpdateMs: Long = DEFAULT_RECOVER_AFTER_UPDATE_MS,
    /** Стан змінився (кадр, команда, помилка). Викликається з потоку лінку або хоста — лише сигнал. */
    private val onChanged: () -> Unit = {},
    private val log: (String) -> Unit = {},
) : Closeable {
    private val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "treadmill-host").apply { isDaemon = true }
    }
    private val lock = Any()

    @Volatile
    public var mode: TransportMode = initialMode
        private set

    private var link: TreadmillLink? = null
    private var runner: LinkRunner? = null
    private var transport: CountingTransport? = null
    private var rawTransport: Transport? = null
    private var lastError: String? = null
    private var updating = false
    private var recoverTask: ScheduledFuture<*>? = null
    private var closed = false
    private var generation = 0

    public fun start() {
        executor.execute(::open)
    }

    /** Поточний стан для клієнтів. */
    public fun state(): StateView {
        val now = clock.nanoTime()
        synchronized(lock) {
            val t = transport
            val port = if (t != null && runner != null) {
                PortInfo(mode, open = true, error = if (t.readError) lastError else null, openForMs = t.openForMs(now), bytesSinceOpen = t.bytesSinceOpen)
            } else {
                PortInfo.closed(mode, lastError)
            }
            return StateView.of(link?.snapshot(now), port)
        }
    }

    /** Емулятор, якщо зараз режим «без доріжки» — для кнопок клавіатури емулятора в debug-UI. */
    public fun emulator(): EmulatorTransport? = synchronized(lock) { rawTransport as? EmulatorTransport }

    /**
     * Перемкнути «доріжка / емулятор». STOP не шлеться. Дозволено:
     * - коли полотно стоїть за кадрами (IDLE);
     * - з емулятора на доріжку — завжди (порт лише відкривається, команд немає);
     * - зі справжнього порту без кадрів (UNKNOWN) — лише за правилом тихого порту ([StateView.silentPort])
     *   або коли порт так і не відкрився (лінії ми не тримали). Інакше людина лишилася б з полотном,
     *   якого сервіс не бачить.
     */
    public fun switchMode(newMode: TransportMode): Int {
        val s = state()
        val allowed = s.motion == Motion.IDLE ||
            s.port.mode == TransportMode.EMULATOR ||
            (s.motion == Motion.UNKNOWN && (s.silentPort || (!s.port.open && s.port.error != null)))
        if (!allowed) return ResultCode.NOT_IDLE
        synchronized(lock) {
            if (closed) return ResultCode.CLOSED
            if (newMode == mode) return ResultCode.OK
            mode = newMode
            lastError = null
        }
        // Старий лінк відʼєднано від ядра ще до повернення OK: start одразу після перемикання не
        // потрапить у старий транспорт (BUG-14). Сам лінк і порт закриває потік хоста.
        core.attach(null)
        log("транспорт: $newMode")
        executor.execute {
            teardown()
            open()
        }
        return ResultCode.OK
    }

    /** Р7.6: перевірка спокою — у [ControlCore.prepareForUpdate]; далі кадри припиняються, порт закривається. */
    public fun prepareForUpdate(caller: Caller): Int {
        val silent = state().silentPort
        val code = core.prepareForUpdate(caller, clock.nanoTime(), silent)
        if (code != ResultCode.OK) return code
        synchronized(lock) { updating = true }
        log("оновлення: лінк закрито без STOP")
        executor.execute(::teardown)
        // Повторний prepareForUpdate переставляє таймер відновлення, а не додає ще один.
        synchronized(lock) {
            recoverTask?.cancel(false)
            recoverTask = executor.schedule({
                synchronized(lock) {
                    updating = false
                    recoverTask = null
                }
                log("оновлення не відбулося — відкриваю лінк знову")
                open()
            }, recoverAfterUpdateMs, TimeUnit.MILLISECONDS)
        }
        return ResultCode.OK
    }

    /** Зупинити все. Нічого не пише в порт (зокрема STOP). */
    override fun close() {
        synchronized(lock) { closed = true }
        executor.execute(::teardown)
        executor.shutdown()
        executor.awaitTermination(SHUTDOWN_WAIT_MS, TimeUnit.MILLISECONDS)
    }

    // ---------------------------------------------------------------- Потік хоста

    private fun open() {
        val m = synchronized(lock) {
            if (closed || updating || runner != null) return
            mode
        }
        val raw = try {
            openTransport(m)
        } catch (e: Exception) {
            synchronized(lock) { lastError = e.message ?: e.javaClass.simpleName }
            log("транспорт $m не відкрився: ${e.message}")
            onChanged()
            scheduleReopen()
            return
        }
        val counting = CountingTransport(raw, clock)
        val l = core.newLink(config)
        l.addListener { onChanged() }
        val gen: Int
        synchronized(lock) {
            if (closed || updating || m != mode) {
                raw.close()
                return
            }
            gen = ++generation
            link = l
            transport = counting
            rawTransport = raw
            lastError = null
        }
        val r = LinkRunner(l, counting, config, clock) { e -> executor.execute { onRunnerError(gen, e) } }
        synchronized(lock) { runner = r }
        core.attach(l)
        r.start()
        log("лінк відкрито ($m)")
        onChanged()
    }

    private fun onRunnerError(gen: Int, e: Throwable) {
        synchronized(lock) {
            if (gen != generation || runner == null) return
            lastError = e.message ?: e.javaClass.simpleName
        }
        log("лінк зупинився: ${e.message}; перевідкриваю без команд")
        teardown()
        scheduleReopen()
    }

    private fun scheduleReopen() {
        if (executor.isShutdown) return
        executor.schedule(::open, reopenDelayMs, TimeUnit.MILLISECONDS)
    }

    /** Закриває лінк і транспорт. **Нічого не пише** — `TreadmillLink.close` і `LinkRunner.close` STOP не шлють. */
    private fun teardown() {
        core.attach(null)
        val (l, r) = synchronized(lock) {
            val pair = link to runner
            link = null
            runner = null
            transport = null
            rawTransport = null
            pair
        }
        l?.close()
        r?.close()
        onChanged()
    }

    public companion object {
        public const val DEFAULT_REOPEN_DELAY_MS: Long = 2_000
        public const val DEFAULT_RECOVER_AFTER_UPDATE_MS: Long = 120_000
        private const val SHUTDOWN_WAIT_MS = 3_000L
    }
}
