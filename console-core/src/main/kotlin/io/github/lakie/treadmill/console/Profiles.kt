package io.github.lakie.treadmill.console

/**
 * Профіль (Р8, специфікація 5.12). PIN — лише поле в схемі, без UI (рішення замовника).
 * Особисті ліміти діють разом із системними: менше значення (`ControlCore` / `TreadmillLink`).
 */
public data class Profile(
    val id: Long,
    val name: String,
    val colorIndex: Int = 0,
    val weightKg: Int? = null,
    val age: Int? = null,
    val maxHeartRateOverride: Int? = null,
    val maxSpeedTenthsKmh: Int? = null,
    val maxInclinePercent: Int? = null,
    val pin: String? = null,
) {
    val isGuest: Boolean get() = id == GUEST_ID
    val maxHeartRate: Int get() = HeartZones.maxHeartRate(age, maxHeartRateOverride)
    val initial: String get() = name.trim().firstOrNull()?.uppercase() ?: "?"

    public companion object {
        public const val GUEST_ID: Long = 0
        public val GUEST: Profile = Profile(GUEST_ID, "Гість")
    }
}

/** Сховище профілів (на планшеті — SQLite, у тестах — пам'ять). */
public interface ProfileStore {
    public fun all(): List<Profile>
    public fun upsert(profile: Profile): Long
    public fun delete(id: Long)
    public var lastSelectedId: Long?
}

public class MemoryProfileStore : ProfileStore {
    private val profiles = LinkedHashMap<Long, Profile>()
    private var nextId = 1L
    override var lastSelectedId: Long? = null

    override fun all(): List<Profile> = profiles.values.toList()

    override fun upsert(profile: Profile): Long {
        val id = if (profile.id > 0) profile.id else nextId++
        profiles[id] = profile.copy(id = id)
        return id
    }

    override fun delete(id: Long) {
        profiles.remove(id)
    }
}

/** Ліміти для сервісу; null — без особистого обмеження. */
public data class ProfileLimits(val maxSpeedTenthsKmh: Int?, val maxInclinePercent: Int?)

/**
 * Вибір профілю: при запуску — **останній вибраний** (рішення замовника); «Гість» — лише якщо
 * профілів немає або його вибрали явно. Тренування записується профілю на момент стопу.
 */
public class ProfileManager(private val store: ProfileStore) {
    /** Кеш: `current()` кличуть на кожен кадр стану — без SQLite щоразу. Скидається змінами. */
    private var cachedAll: List<Profile>? = null
    private var cachedCurrent: Profile? = null

    public fun profiles(): List<Profile> = cachedAll ?: store.all().also { cachedAll = it }

    public fun current(): Profile {
        cachedCurrent?.let { return it }
        val all = profiles()
        val last = store.lastSelectedId
        val p = if (last == Profile.GUEST_ID) Profile.GUEST else all.firstOrNull { it.id == last } ?: all.firstOrNull() ?: Profile.GUEST
        cachedCurrent = p
        return p
    }

    public fun select(id: Long) {
        store.lastSelectedId = id
        invalidate()
    }

    /** Новий або змінений профіль; ім'я обов'язкове. */
    public fun save(profile: Profile): Long {
        require(profile.name.isNotBlank()) { "ім'я профілю порожнє" }
        require(!profile.isGuest || profile.id == Profile.GUEST_ID) { "гостя не зберігаємо" }
        return store.upsert(profile.copy(name = profile.name.trim())).also { invalidate() }
    }

    public fun delete(id: Long) {
        store.delete(id)
        if (store.lastSelectedId == id) store.lastSelectedId = null
        invalidate()
    }

    private fun invalidate() {
        cachedAll = null
        cachedCurrent = null
    }

    public fun limits(profile: Profile = current()): ProfileLimits = ProfileLimits(profile.maxSpeedTenthsKmh, profile.maxInclinePercent)
}

/** Запис історії: підсумок + чий він. */
public data class HistoryEntry(val id: Long, val profileId: Long, val summary: WorkoutSummary)

/** Історія тренувань (SQLite на планшеті). Гість — без історії. */
public interface HistoryStore {
    public fun save(profileId: Long, summary: WorkoutSummary): Long
    public fun list(profileId: Long): List<HistoryEntry>
    public fun get(id: Long): HistoryEntry?
    public fun delete(id: Long)
}

public class MemoryHistoryStore : HistoryStore {
    private val entries = LinkedHashMap<Long, HistoryEntry>()
    private var nextId = 1L

    override fun save(profileId: Long, summary: WorkoutSummary): Long {
        val id = nextId++
        entries[id] = HistoryEntry(id, profileId, summary)
        return id
    }

    override fun list(profileId: Long): List<HistoryEntry> =
        entries.values.filter { it.profileId == profileId }.sortedByDescending { it.summary.startedAtMillis }

    override fun get(id: Long): HistoryEntry? = entries[id]

    override fun delete(id: Long) {
        entries.remove(id)
    }
}

/** Що робити з завершеною сесією: зберегти профілю, обраному на момент стопу (не гостю, не коротку). */
public object HistoryPolicy {
    public fun shouldSave(profile: Profile, summary: WorkoutSummary): Boolean = !profile.isGuest && summary.worthSaving
}
