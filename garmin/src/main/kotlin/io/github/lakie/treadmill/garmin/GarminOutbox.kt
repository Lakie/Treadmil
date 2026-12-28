package io.github.lakie.treadmill.garmin

import io.github.lakie.treadmill.export.SqlDb

/** Стан тренування в черзі Garmin. */
public enum class OutboxState {
    /** Чекає (або повторюється з паузою). */
    PENDING,

    /** Надіслано (або Garmin відповів «вже є»). */
    SENT,

    /** Чекає нового входу в Garmin для цього профілю. */
    NEEDS_RELINK,

    /** Garmin відхилив файл; лише ручне «Надіслати в Garmin». */
    REJECTED,

    /**
     * Автонадсилання профілю на паузі: чекає, [OutboxRunner] не відправляє, сповіщень немає.
     * Ручне «Надіслати в Garmin» працює. Стара збірка після відкату OTA такий рядок теж не шле
     * (бере лише `PENDING`).
     */
    PAUSED,
}

/** Постійна проблема — про неї сповіщаємо людину (тимчасові збої — ні). */
public enum class OutboxProblem(public val text: String) {
    RELINK("потрібно під'єднати Garmin знову"),
    REPEATED_FAILURES("кілька спроб поспіль не вдались"),
    STUCK("тренування не надіслано за добу"),
    UNEXPECTED("Garmin відповідає незрозуміло — можливо, змінив свій сервіс"),
    REJECTED("Garmin відхилив файл"),
}

public data class OutboxItem(
    val workoutId: Long,
    val profileId: Long,
    val state: OutboxState,
    /** Невдачі поспіль. */
    val failures: Int,
    val nextAttemptAt: Long,
    val queuedAt: Long,
    val sentAt: Long?,
    val remoteId: String?,
    /** Коротка причина останньої невдачі — без токенів і email. */
    val error: String?,
    val problem: OutboxProblem?,
) {
    public fun due(now: Long): Boolean = state == OutboxState.PENDING && nextAttemptAt <= now
}

/**
 * Політика черги: пауза між спробами подвоюється від 1 хв до 6 год; постійна проблема —
 * новий вхід, [MAX_FAILURES] невдач поспіль, понад добу в черзі, незрозумілий формат, відмова.
 */
public object OutboxPolicy {
    public const val MAX_FAILURES: Int = 6
    public const val STUCK_AFTER_MS: Long = 24 * 3_600_000L
    private const val BACKOFF_MIN_MS = 60_000L
    private const val BACKOFF_MAX_MS = 6 * 3_600_000L

    public fun backoff(failures: Int): Long {
        var d = BACKOFF_MIN_MS
        repeat((failures - 1).coerceIn(0, 20)) { d = (d * 2).coerceAtMost(BACKOFF_MAX_MS) }
        return d
    }

    public fun apply(item: OutboxItem, result: UploadResult, now: Long): OutboxItem = when (result) {
        is UploadResult.Uploaded -> item.copy(state = OutboxState.SENT, failures = 0, sentAt = now, remoteId = result.uploadId, error = null, problem = null)
        UploadResult.Duplicate -> item.copy(state = OutboxState.SENT, failures = 0, sentAt = now, error = null, problem = null)
        UploadResult.NeedsRelink -> item.copy(state = OutboxState.NEEDS_RELINK, error = "потрібен вхід", problem = OutboxProblem.RELINK)
        is UploadResult.Rejected -> item.copy(state = OutboxState.REJECTED, failures = item.failures + 1, error = result.reason, problem = OutboxProblem.REJECTED)
        is UploadResult.Transient -> retry(item, result.reason, now, null)
        is UploadResult.Unexpected -> retry(item, result.reason, now, OutboxProblem.UNEXPECTED)
    }

    private fun retry(item: OutboxItem, reason: String, now: Long, problem: OutboxProblem?): OutboxItem {
        val failures = item.failures + 1
        // Відкрита проблема (зокрема UNEXPECTED) не знімається тимчасовою помилкою — лише успіхом
        // або діями «під'єднати знову» / «надіслати ще раз».
        val p = problem ?: when {
            failures >= MAX_FAILURES -> OutboxProblem.REPEATED_FAILURES
            now - item.queuedAt >= STUCK_AFTER_MS -> OutboxProblem.STUCK
            else -> item.problem
        }
        return item.copy(state = OutboxState.PENDING, failures = failures, nextAttemptAt = now + backoff(failures), error = reason.take(200), problem = p)
    }
}

/**
 * Черга в БД консолі (`garmin_outbox`): одне тренування — один рядок (тренування належить одному
 * профілю), тож повторне додавання нічого не дублює. Переживає рестарт. Таблиця додаткова, як
 * `workout_sample`: `user_version` не змінюється, створюється в `onOpen`.
 */
public class GarminOutboxStore(private val db: SqlDb) {
    public fun ensureTable() {
        db.exec(CREATE)
    }

    /**
     * @param paused автонадсилання профілю вимкнено — у чергу зі станом [OutboxState.PAUSED].
     * @return true, якщо додано (тренування ще не було в черзі).
     */
    public fun enqueue(workoutId: Long, profileId: Long, now: Long, paused: Boolean = false): Boolean {
        val before = get(workoutId)
        if (before != null) return false
        val state = if (paused) OutboxState.PAUSED else OutboxState.PENDING
        db.exec(
            "INSERT OR IGNORE INTO garmin_outbox (workout_id, profile_id, state, failures, next_attempt_at, queued_at) VALUES (?, ?, ?, 0, ?, ?)",
            listOf(workoutId, profileId, state.name, now, now),
        )
        return true
    }

    /** Скільки тренувань профілю чекає на паузі (для «Надіслати N тренувань з черги?»). */
    public fun pausedCount(profileId: Long): Int =
        db.query("SELECT count(*) FROM garmin_outbox WHERE profile_id = ? AND state = ?", listOf(profileId.toString(), OutboxState.PAUSED.name)) { r -> r.long(0).toInt() }
            .firstOrNull() ?: 0

    /**
     * Автонадсилання вимкнено: те, що чекало відправки ([OutboxState.PENDING]), — на паузу, без
     * відкритих проблем (сповіщень немає). Відхилене й те, що чекає входу, не чіпаємо. @return скільки.
     */
    public fun pauseProfile(profileId: Long): Int {
        val n = select("WHERE profile_id = ? AND state = ?", listOf(profileId.toString(), OutboxState.PENDING.name)).size
        db.exec(
            "UPDATE garmin_outbox SET state = ?, problem = NULL WHERE profile_id = ? AND state = ?",
            listOf(OutboxState.PAUSED.name, profileId, OutboxState.PENDING.name),
        )
        return n
    }

    /** Автонадсилання ввімкнено, «Так»: тренування з паузи — у роботу зараз. @return скільки. */
    public fun resumePaused(profileId: Long, now: Long): Int {
        val n = pausedCount(profileId)
        db.exec(
            "UPDATE garmin_outbox SET state = ?, failures = 0, next_attempt_at = ?, queued_at = ?, error = NULL, problem = NULL WHERE profile_id = ? AND state = ?",
            listOf(OutboxState.PENDING.name, now, now, profileId, OutboxState.PAUSED.name),
        )
        return n
    }

    /**
     * Автонадсилання ввімкнено, «Лише нові»: тренування з паузи прибираємо з черги (в історії —
     * «не надсилалось», ручне «Надіслати в Garmin» лишається). @return скільки.
     */
    public fun dropPaused(profileId: Long): Int {
        val n = pausedCount(profileId)
        db.exec("DELETE FROM garmin_outbox WHERE profile_id = ? AND state = ?", listOf(profileId, OutboxState.PAUSED.name))
        return n
    }

    public fun get(workoutId: Long): OutboxItem? = select("WHERE workout_id = ?", listOf(workoutId.toString())).firstOrNull()

    public fun due(now: Long, limit: Int = 20): List<OutboxItem> =
        select("WHERE state = ? AND next_attempt_at <= ? ORDER BY next_attempt_at LIMIT $limit", listOf(OutboxState.PENDING.name, now.toString()))

    /** Найближча запланована спроба (для таймера) або null. */
    public fun nextAttemptAt(): Long? =
        db.query("SELECT min(next_attempt_at) FROM garmin_outbox WHERE state = ?", listOf(OutboxState.PENDING.name)) { r -> if (r.isNull(0)) null else r.long(0) }.firstOrNull()

    /** Відкриті постійні проблеми: профіль → проблеми. */
    public fun problems(): Map<Long, Set<OutboxProblem>> =
        select("WHERE problem IS NOT NULL AND state NOT IN (?, ?)", listOf(OutboxState.SENT.name, OutboxState.PAUSED.name))
            .groupBy { it.profileId }.mapValues { (_, v) -> v.mapNotNull { it.problem }.toSet() }

    public fun update(item: OutboxItem) {
        db.exec(
            "UPDATE garmin_outbox SET state = ?, failures = ?, next_attempt_at = ?, sent_at = ?, remote_id = ?, error = ?, problem = ? WHERE workout_id = ?",
            listOf(item.state.name, item.failures, item.nextAttemptAt, item.sentAt, item.remoteId, item.error, item.problem?.name, item.workoutId),
        )
    }

    /**
     * Тренування, що чекає понад добу (наприклад, без мережі чи спроб), — постійна проблема
     * [OutboxProblem.STUCK], навіть якщо жодної невдалої спроби не було.
     */
    public fun markStuck(now: Long) {
        db.exec(
            "UPDATE garmin_outbox SET problem = ? WHERE state = ? AND problem IS NULL AND queued_at <= ?",
            listOf(OutboxProblem.STUCK.name, OutboxState.PENDING.name, now - OutboxPolicy.STUCK_AFTER_MS),
        )
    }

    /** «Надіслати в Garmin» вручну: знову в чергу зараз (і для надісланого — Garmin відповість «вже є»). */
    public fun resend(workoutId: Long, profileId: Long, now: Long) {
        if (!enqueue(workoutId, profileId, now)) {
            db.exec(
                "UPDATE garmin_outbox SET state = ?, failures = 0, next_attempt_at = ?, queued_at = ?, error = NULL, problem = NULL WHERE workout_id = ?",
                listOf(OutboxState.PENDING.name, now, now, workoutId),
            )
        }
    }

    /**
     * Після нового входу в **той самий** акаунт: тренування, що чекали входу, і ті, що чекають
     * повтору, — у роботу зараз. Відхилені Garmin ([OutboxState.REJECTED]) не чіпаємо: той самий файл
     * він відхилить знову; для них — [retryFailed] з дотику людини.
     */
    public fun relinked(profileId: Long, now: Long) {
        db.exec(
            "UPDATE garmin_outbox SET state = ?, failures = 0, next_attempt_at = ?, queued_at = ?, error = NULL, problem = NULL WHERE profile_id = ? AND state IN (?, ?)",
            listOf(OutboxState.PENDING.name, now, now, profileId, OutboxState.NEEDS_RELINK.name, OutboxState.PENDING.name),
        )
    }

    /**
     * Вхід, де акаунт не вдалося підтвердити (id невідомий): старі недоставлені тренування не
     * перекидаємо — вони чекають ([OutboxState.NEEDS_RELINK] без проблеми) на «Надіслати всі
     * невдалі» або на наступний вхід, коли id прочитається.
     */
    public fun hold(profileId: Long) {
        db.exec(
            "UPDATE garmin_outbox SET state = ?, problem = NULL, error = ? WHERE profile_id = ? AND state IN (?, ?)",
            listOf(OutboxState.NEEDS_RELINK.name, HELD_ERROR, profileId, OutboxState.NEEDS_RELINK.name, OutboxState.PENDING.name),
        )
    }

    /** Найбільша кількість невдач поспіль серед тренувань профілю в черзі — «серія» профілю. */
    public fun maxPendingFailures(profileId: Long): Int =
        db.query("SELECT max(failures) FROM garmin_outbox WHERE profile_id = ? AND state = ?", listOf(profileId.toString(), OutboxState.PENDING.name)) { r ->
            if (r.isNull(0)) 0 else r.long(0).toInt()
        }.firstOrNull() ?: 0

    /** Пауза для всього профілю: жодне його тренування не піде раніше за [until]. */
    public fun deferProfile(profileId: Long, until: Long) {
        db.exec(
            "UPDATE garmin_outbox SET next_attempt_at = ? WHERE profile_id = ? AND state = ? AND next_attempt_at < ?",
            listOf(until, profileId, OutboxState.PENDING.name, until),
        )
    }

    /** «Надіслати всі невдалі» (дотик людини): усе недоставлене профілю — у роботу зараз. Те, що на паузі, не чіпаємо: воно не невдале. */
    public fun retryFailed(profileId: Long, now: Long): Int {
        val n = select("WHERE profile_id = ? AND state NOT IN (?, ?)", listOf(profileId.toString(), OutboxState.SENT.name, OutboxState.PAUSED.name)).size
        db.exec(
            "UPDATE garmin_outbox SET state = ?, failures = 0, next_attempt_at = ?, queued_at = ?, error = NULL, problem = NULL WHERE profile_id = ? AND state NOT IN (?, ?)",
            listOf(OutboxState.PENDING.name, now, now, profileId, OutboxState.SENT.name, OutboxState.PAUSED.name),
        )
        return n
    }

    /**
     * «Від'єднати» або вхід в **інший** акаунт: недоставлене прибираємо (старі тренування не
     * перекидаються в чужий акаунт), позначки «надіслано» лишаються.
     */
    public fun unlinked(profileId: Long) {
        db.exec("DELETE FROM garmin_outbox WHERE profile_id = ? AND state <> ?", listOf(profileId, OutboxState.SENT.name))
    }

    private fun select(where: String, args: List<String>): List<OutboxItem> = db.query(
        "SELECT workout_id, profile_id, state, failures, next_attempt_at, queued_at, sent_at, remote_id, error, problem FROM garmin_outbox $where", args,
    ) { r ->
        OutboxItem(
            workoutId = r.long(0),
            profileId = r.long(1),
            state = runCatching { OutboxState.valueOf(r.string(2) ?: "") }.getOrDefault(OutboxState.PENDING),
            failures = r.long(3).toInt(),
            nextAttemptAt = r.long(4),
            queuedAt = r.long(5),
            sentAt = if (r.isNull(6)) null else r.long(6),
            remoteId = r.string(7),
            error = r.string(8),
            problem = r.string(9)?.let { p -> OutboxProblem.entries.firstOrNull { it.name == p } },
        )
    }

    public companion object {
        /** Причина для тренувань, відкладених через непідтверджений акаунт ([hold]). */
        public const val HELD_ERROR: String = "акаунт не підтверджено"

        private val CREATE = """CREATE TABLE IF NOT EXISTS garmin_outbox (
            workout_id INTEGER PRIMARY KEY REFERENCES workout(id) ON DELETE CASCADE,
            profile_id INTEGER NOT NULL,
            state TEXT NOT NULL,
            failures INTEGER NOT NULL DEFAULT 0,
            next_attempt_at INTEGER NOT NULL,
            queued_at INTEGER NOT NULL,
            sent_at INTEGER,
            remote_id TEXT,
            error TEXT,
            problem TEXT
        )"""
    }
}

/**
 * Один прохід черги: тренування по черзі, доки [canContinue]. Профіль, що потребує входу, далі
 * в цьому проході не смикаємо. Прохід зупиняється на тимчасовому збої і на неочікуваній відповіді:
 * якщо Garmin щось змінив чи блокує, решта тренувань не отримує ту саму відповідь одне за одним.
 */
public class OutboxRunner(
    private val store: GarminOutboxStore,
    private val upload: (OutboxItem) -> UploadResult,
    private val clock: () -> Long = System::currentTimeMillis,
    private val canContinue: () -> Boolean = { true },
    private val onItem: (OutboxItem, UploadResult) -> Unit = { _, _ -> },
) {
    public fun run(limit: Int = 20) {
        val needsRelink = HashSet<Long>()
        for (item in store.due(clock(), limit)) {
            if (!canContinue()) return
            val result = if (item.profileId in needsRelink) UploadResult.NeedsRelink else guard { upload(item) }
            if (result is UploadResult.NeedsRelink) needsRelink += item.profileId
            if (result is UploadResult.Transient || result is UploadResult.Unexpected) {
                // Пауза на весь профіль, а не на одне тренування: інакше черга з 20 тренувань
                // смикала б Garmin раз на прохід. Серія — найбільша з невдач профілю, тож пауза
                // росте 1 хв → 6 год, хоч би яке тренування спробували наступним.
                val streak = maxOf(item.failures, store.maxPendingFailures(item.profileId))
                val updated = OutboxPolicy.apply(item.copy(failures = streak), result, clock())
                store.update(updated)
                store.deferProfile(item.profileId, updated.nextAttemptAt)
                onItem(item, result)
                return
            }
            store.update(OutboxPolicy.apply(item, result, clock()))
            onItem(item, result)
        }
    }

    private fun guard(block: () -> UploadResult): UploadResult = try {
        block()
    } catch (e: RuntimeException) {
        UploadResult.Unexpected(e.javaClass.simpleName)
    }
}
