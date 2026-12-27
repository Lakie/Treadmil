package io.github.lakie.treadmill.usbmedia

import kotlin.random.Random

/**
 * Черга музики. [order] — індекси [tracks] у порядку програвання; перемішування переставляє
 * порядок, але поточний трек лишається поточним (музика не перескакує). Кінець черги — кінець
 * (без повтору): [next] повертає null.
 */
public class PlayQueue(tracks: List<MediaNode>, start: Int = 0, private val random: Random = Random.Default) {
    private val items = tracks.toMutableList()
    private var order: MutableList<Int> = items.indices.toMutableList()
    private var pos = if (items.isEmpty()) -1 else start.coerceIn(0, items.size - 1)

    public var shuffled: Boolean = false
        private set

    public val tracks: List<MediaNode> get() = items.toList()
    public val size: Int get() = items.size
    public val current: MediaNode? get() = if (pos in order.indices) items[order[pos]] else null

    /** Позиція поточного треку в порядку програвання (0-based), -1 — порожньо. */
    public val position: Int get() = pos

    /** Треки в порядку програвання (для показу черги). */
    public fun upcoming(): List<MediaNode> = order.map { items[it] }

    public fun hasNext(): Boolean = pos + 1 < order.size

    public fun next(): MediaNode? {
        if (!hasNext()) return null
        pos++
        return current
    }

    /** «⏮»: попередній трек (на першому — лишається перший). */
    public fun previous(): MediaNode? {
        if (pos > 0) pos--
        return current
    }

    public fun jumpTo(playPosition: Int): MediaNode? {
        if (playPosition !in order.indices) return current
        pos = playPosition
        return current
    }

    public fun setShuffle(on: Boolean) {
        if (on == shuffled || items.isEmpty()) {
            shuffled = on
            return
        }
        val cur = order[pos]
        order = if (on) {
            // Поточний — першим, решта — у випадковому порядку.
            (listOf(cur) + items.indices.filter { it != cur }.shuffled(random)).toMutableList()
        } else {
            items.indices.toMutableList()
        }
        pos = order.indexOf(cur)
        shuffled = on
    }

    /**
     * Прибрати треки, яких більше немає (носій вийняли). @return true, якщо зник поточний —
     * тоді плеєр зупиняється; черга лишається з тим, що є (або порожня).
     */
    public fun removeIf(gone: (MediaNode) -> Boolean): Boolean {
        val cur = current
        val currentGone = cur != null && gone(cur)
        val keep = items.indices.filter { !gone(items[it]) }
        if (keep.size == items.size) return false
        val remap = HashMap<Int, Int>()
        keep.forEachIndexed { newIdx, oldIdx -> remap[oldIdx] = newIdx }
        val newOrder = order.mapNotNull { remap[it] }.toMutableList()
        val newItems = keep.map { items[it] }
        // Нова позиція — перший трек, що лишився після колишнього поточного.
        var newPos = -1
        for (p in pos until order.size) {
            val m = remap[order[p]]
            if (m != null) {
                newPos = newOrder.indexOf(m)
                break
            }
        }
        items.clear()
        items.addAll(newItems)
        order = newOrder
        pos = if (items.isEmpty()) -1 else if (newPos >= 0) newPos else order.size - 1
        return currentGone
    }
}
