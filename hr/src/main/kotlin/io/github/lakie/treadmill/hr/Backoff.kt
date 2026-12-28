package io.github.lakie.treadmill.hr

/**
 * Затримка перепідключення: [initialMs], далі вдвічі довше до [maxMs]. [jitter] (0..1) — частка
 * випадкового зменшення, щоб не стукати в той самий момент; у тестах 0.
 */
public class Backoff(
    private val initialMs: Long = 1_000,
    private val maxMs: Long = 60_000,
    private val jitter: Double = 0.2,
    private val random: () -> Double = Math::random,
) {
    private var attempt = 0

    public val attempts: Int get() = attempt

    public fun next(): Long {
        val base = (initialMs shl attempt.coerceAtMost(20)).coerceAtMost(maxMs)
        attempt++
        val cut = (base * jitter * random().coerceIn(0.0, 1.0)).toLong()
        return (base - cut).coerceAtLeast(initialMs / 2)
    }

    public fun reset() {
        attempt = 0
    }
}
