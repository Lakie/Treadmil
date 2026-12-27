package io.github.lakie.treadmill.console

/** Сторінки основного вікна (ліва навігація A2 і лаунчер). */
public enum class Page { HOME, PROFILES, WORKOUT, MEDIA, HISTORY, SETTINGS, ALL_APPS, PROGRAMS }

/** Шар поверх сторінки — керується станом доріжки, а не дотиками (специфікація, розділ 4). */
public enum class Layer { NONE, COUNTDOWN, BRAKING, SUMMARY, KEY_OUT, NO_LINK }

public data class Screen(
    val page: Page,
    val layer: Layer,
    /** Жовтий банер «Немає зв'язку — цифри не оновлюються…» під час тренування, цифри тьмяніють. */
    val staleBanner: Boolean,
    /** Швидкість у момент стопу — для смуги прогресу гальмування. */
    val brakingFromTenthsKmh: Int,
    val summary: WorkoutSummary?,
    /** Сесія, яку збереже «Ключ вийнято»: «Тренування збережено: …». */
    val keyOutSummary: WorkoutSummary?,
    /** Банер «Старт від <застосунок>» зі «Скасувати» під час відліку (Р3a). */
    val externalStartBy: String?,
)

/**
 * Машина екранів консолі (специфікація Юксі, розділ 4). Принцип: **стан доріжки керує екраном**.
 * Відлік, гальмування, підсумок, «Ключ вийнято» і «Немає зв'язку» з'являються з кадрів, хоч би
 * хто натиснув кнопку — екран чи фізична панель.
 *
 * Машина нічого не шле на доріжку: дії людини йдуть через [ConsoleController].
 */
public class ScreenMachine {
    private var page = Page.HOME
    private var summary: WorkoutSummary? = null
    private var summaryShownFrames = 0
    private var keyOut = false
    private var keyOutSummary: WorkoutSummary? = null
    private var lastBelt = Belt.UNKNOWN
    private var lastEvent = 0
    private var keyConfirmed = false
    private var lastKeyRemoved = false
    private var brakingFrom = 0
    private var lastMovingSpeed = 0
    private var inWorkout = false
    private var telemetry = Telemetry.UNKNOWN

    public fun screen(): Screen {
        val t = telemetry
        val layer = when {
            keyOut -> Layer.KEY_OUT
            t.link == LinkStatus.LOST && !inWorkout && summary == null -> Layer.NO_LINK
            t.link != LinkStatus.CONNECTED -> if (summary != null) Layer.SUMMARY else Layer.NONE
            t.belt == Belt.COUNTDOWN -> Layer.COUNTDOWN
            t.belt == Belt.BRAKING -> Layer.BRAKING
            summary != null -> Layer.SUMMARY
            else -> Layer.NONE
        }
        val external = t.automaticSource?.takeIf { t.belt == Belt.COUNTDOWN && it != PROGRAM }
        return Screen(
            page = page,
            layer = layer,
            staleBanner = inWorkout && t.link != LinkStatus.CONNECTED,
            brakingFromTenthsKmh = brakingFrom,
            summary = summary,
            keyOutSummary = keyOutSummary,
            externalStartBy = external,
        )
    }

    /**
     * Новий стан доріжки. [finished] — підсумок від [SessionRecorder], якщо сесія завершилась на
     * цьому кадрі.
     */
    public fun onTelemetry(t: Telemetry, finished: WorkoutSummary? = null) {
        telemetry = t
        if (!t.hasStatus || t.link == LinkStatus.LOST) {
            return
        }
        val belt = t.belt
        // Ключ вийнято — на весь екран поверх усього, з будь-якого стану.
        val keyEdge = (t.eventCode == Telemetry.EVENT_KEY_REMOVED && lastEvent != Telemetry.EVENT_KEY_REMOVED) ||
            (t.keyRemovedSinceIdle && !lastKeyRemoved)
        if (keyEdge) {
            keyOut = true
            keyConfirmed = false
        }
        if (keyOut && (belt == Belt.COUNTDOWN || belt == Belt.MOVING) && !t.keyRemovedSinceIdle) keyOut = false

        if (belt == Belt.MOVING) {
            lastMovingSpeed = t.speedTenthsKmh
            if (!inWorkout) {
                inWorkout = true
                summary = null
                keyOutSummary = null
                if (page == Page.HOME || page == Page.PROFILES || page == Page.HISTORY || page == Page.PROGRAMS) page = Page.WORKOUT
            }
        }
        if (belt == Belt.BRAKING && lastBelt != Belt.BRAKING) brakingFrom = maxOf(lastMovingSpeed, t.speedTenthsKmh)
        if (belt == Belt.COUNTDOWN) {
            summary = null
        }
        if (finished != null) {
            inWorkout = false
            if (keyOut) {
                keyOutSummary = finished.takeIf { it.worthSaving }
            } else {
                summary = finished
                summaryShownFrames = 0
            }
        } else if (belt == Belt.IDLE) {
            inWorkout = false
        }
        // Друге ■ на панелі закриває підсумок (подія 02 після того, як підсумок уже показано).
        if (summary != null) {
            if (t.eventCode == Telemetry.EVENT_STOP && lastEvent != Telemetry.EVENT_STOP && summaryShownFrames > SUMMARY_SETTLE_FRAMES) {
                dismissSummary()
            } else {
                summaryShownFrames++
            }
        }
        lastBelt = belt
        lastEvent = t.eventCode
        lastKeyRemoved = t.keyRemovedSinceIdle
    }

    public fun navigate(target: Page) {
        page = target
    }

    /** «Готово» на підсумку. */
    public fun dismissSummary() {
        summary = null
        page = Page.HOME
    }

    /**
     * Підказка «Вставте ключ безпеки»: ключ виймали після останнього спокою, і людина ще не
     * підтвердила «Ключ на місці» (клавіатура не повідомляє про вставлений ключ до наступного старту).
     */
    public fun keyHint(): Boolean = telemetry.keyRemovedSinceIdle && !keyConfirmed

    /** «Ключ на місці». */
    public fun keyInPlace() {
        keyConfirmed = true
        keyOut = false
        keyOutSummary = null
        page = Page.HOME
    }

    public companion object {
        public const val PROGRAM: String = "program"

        /** ~1 с кадрів після появи підсумку: хвіст подій 02 від самого стопу не закриває його. */
        private const val SUMMARY_SETTLE_FRAMES = 8
    }
}

/**
 * Чи перемальовувати UI на новий стан. Сервіс шле стан на кожен кадр клавіатури (~5 разів на
 * секунду), а в спокої кадри однакові — перемальовування без змін тримало ~3 % CPU (R804).
 * Малюємо, коли змінилась телеметрія чи екран, і не рідше ніж раз на [REFRESH_MS] (діагностика:
 * лічильник байтів порту).
 */
public class RenderGate(private val clock: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private var lastTelemetry: Telemetry? = null
    private var lastScreen: Screen? = null
    private var lastAt = Long.MIN_VALUE / 2

    public fun shouldRender(t: Telemetry, screen: Screen, force: Boolean = false): Boolean {
        val now = clock()
        val due = force || t != lastTelemetry || screen != lastScreen || now - lastAt >= REFRESH_MS
        if (due) {
            lastTelemetry = t
            lastScreen = screen
            lastAt = now
        }
        return due
    }

    public companion object {
        public const val REFRESH_MS: Long = 2_000
    }
}
