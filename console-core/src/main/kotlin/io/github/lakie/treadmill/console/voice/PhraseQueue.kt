package io.github.lakie.treadmill.console.voice

/** Фраза в черзі: подія і до коли вона актуальна. */
public data class Phrase(val event: VoiceEvent, val createdAt: Long, val expiresAt: Long, val seq: Long) {
    val priority: VoicePriority get() = event.priority
}

/**
 * Черга фраз з пріоритетами (безпека й ліміт > зміна сегмента > інфо).
 * - Наступна — найвищого пріоритету, серед рівних — найстаріша.
 * - Застарілі (минув `ttlMs` події) відкидаються, не озвучуються.
 * - Та сама подія ([VoiceEvent.key]) замінює попередню в черзі; Ghost — лише остання.
 * - Перехід сегмента (старт, заминка, кінець) робить застарілими попередження й відлік.
 * - Переповнення ([capacity]) — випадає найнижчий пріоритет, найстаріший.
 */
public class PhraseQueue(private val capacity: Int = 6) {
    private val items = ArrayList<Phrase>()
    private var seq = 0L

    public val size: Int get() = items.size

    public fun offer(e: VoiceEvent, now: Long) {
        drop(now)
        items.removeAll { it.event.key == e.key || (e is VoiceEvent.Ghost && it.event is VoiceEvent.Ghost) }
        if (e.isTransition) items.removeAll { it.event is VoiceEvent.SegmentSoon || it.event is VoiceEvent.Countdown }
        items += Phrase(e, now, now + e.ttlMs, seq++)
        while (items.size > capacity) {
            val worst = items.minWith(compareBy<Phrase> { it.priority }.thenBy { it.seq })
            items.remove(worst)
        }
    }

    /** Наступна фраза для озвучення (і забрати з черги) або null. */
    public fun poll(now: Long): Phrase? {
        drop(now)
        val best = items.maxWithOrNull(compareBy<Phrase> { it.priority }.thenByDescending { it.seq }) ?: return null
        items.remove(best)
        return best
    }

    public fun clear() {
        items.clear()
    }

    private fun drop(now: Long) {
        items.removeAll { it.expiresAt < now }
    }

    public companion object {
        /** Чи перервати фразу, що звучить: лише інформаційну — фразою безпеки. */
        public fun preempts(incoming: VoiceEvent, speaking: VoiceEvent): Boolean =
            incoming.priority == VoicePriority.SAFETY && speaking.priority == VoicePriority.INFO
    }
}
