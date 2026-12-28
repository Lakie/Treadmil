package io.github.lakie.treadmill.console.ghost

/** Тренування з історії профілю, що може стати привидом. [programId] — програма чи тренування бібліотеки; null — вільний біг. */
public data class GhostCandidate(
    val workoutId: Long,
    val startedAtMillis: Long,
    val durationSeconds: Int,
    val distanceMeters: Int,
    val programId: String?,
)

/** Вибір суперника (`docs/dev/ghost-runner.md`). За замовчуванням привид вимкнено. */
public object GhostPicker {
    /** Останнє проходження тієї ж програми. */
    public fun lastOf(candidates: List<GhostCandidate>, programId: String): GhostCandidate? =
        candidates.filter { it.programId == programId }.maxByOrNull { it.startedAtMillis }

    /**
     * Найкраще проходження тієї ж програми: найбільша дистанція (сегменти програм — за часом), за
     * рівної — коротший час.
     */
    public fun bestOf(candidates: List<GhostCandidate>, programId: String): GhostCandidate? =
        candidates.filter { it.programId == programId }
            .maxWithOrNull(compareBy<GhostCandidate> { it.distanceMeters }.thenByDescending { it.durationSeconds }.thenBy { it.startedAtMillis })

    /** Пропонувати привида перед стартом програми — лише якщо є попереднє проходження. */
    public fun shouldOffer(candidates: List<GhostCandidate>, programId: String?): Boolean =
        programId != null && candidates.any { it.programId == programId }

    /**
     * Найкращий час на дистанції [meters] серед тренувань з траєкторією: та, що пройшла [meters]
     * найшвидше. Тренування, які не дійшли до [meters], не беруться.
     */
    public fun bestForDistance(tracks: List<Pair<GhostCandidate, GhostTrack>>, meters: Int): Pair<GhostCandidate, GhostTrack>? =
        tracks.mapNotNull { p -> p.second.timeAt(meters.toDouble())?.let { p to it } }.minByOrNull { it.second }?.first

    /** Список для ручного вибору: за датою (нові вгорі), за дистанцією чи за часом. */
    public fun sorted(candidates: List<GhostCandidate>, by: SortBy): List<GhostCandidate> = when (by) {
        SortBy.DATE -> candidates.sortedByDescending { it.startedAtMillis }
        SortBy.DISTANCE -> candidates.sortedByDescending { it.distanceMeters }
        SortBy.DURATION -> candidates.sortedByDescending { it.durationSeconds }
    }

    public enum class SortBy { DATE, DISTANCE, DURATION }
}

/** Розбивка по кілометру: скільки секунд на нього пішло в тебе і в привида. */
public data class KmSplit(val km: Int, val ownSeconds: Int, val ghostSeconds: Int)

/**
 * Підсумок змагання: [deltaSeconds] > 0 — ти пройшов спільну дистанцію швидше на стільки секунд;
 * [deltaMeters] > 0 — за свій час ти пройшов більше, ніж привид за той самий час руху.
 */
public data class GhostComparison(
    val deltaSeconds: Int,
    val deltaMeters: Int,
    /** Спільна дистанція (менша з двох), м — на ній рахується [deltaSeconds]. */
    val commonMeters: Int,
    val splits: List<KmSplit>,
) {
    public companion object {
        /** null — немає з чим порівнювати (немає дистанції). */
        public fun of(own: GhostTrack, ghost: GhostTrack): GhostComparison? {
            val common = minOf(own.distanceMeters, ghost.distanceMeters)
            if (common <= 0) return null
            val ownT = own.timeAt(common.toDouble()) ?: return null
            val ghostT = ghost.timeAt(common.toDouble()) ?: return null
            val deltaM = own.distanceMeters - ghost.distanceAt(own.durationSeconds.toDouble()).toInt()
            val splits = (1..common / 1000).map { km ->
                val d0 = (km - 1) * 1000.0
                val d1 = km * 1000.0
                KmSplit(
                    km,
                    Math.round(own.timeAt(d1)!! - own.timeAt(d0)!!).toInt(),
                    Math.round(ghost.timeAt(d1)!! - ghost.timeAt(d0)!!).toInt(),
                )
            }
            return GhostComparison(Math.round(ghostT - ownT).toInt(), deltaM, common, splits)
        }
    }
}
