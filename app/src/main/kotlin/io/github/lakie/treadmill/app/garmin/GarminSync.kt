package io.github.lakie.treadmill.app.garmin

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import io.github.lakie.treadmill.app.console.AndroidSqlDb
import io.github.lakie.treadmill.app.console.ConsoleDb
import io.github.lakie.treadmill.app.export.toExportSession
import io.github.lakie.treadmill.console.HistoryStore
import io.github.lakie.treadmill.export.ExportFormat
import io.github.lakie.treadmill.garmin.GarminApi
import io.github.lakie.treadmill.garmin.GarminException
import io.github.lakie.treadmill.garmin.GarminOutboxStore
import io.github.lakie.treadmill.garmin.GarminText
import io.github.lakie.treadmill.garmin.GarminTokens
import io.github.lakie.treadmill.garmin.GarminUploader
import io.github.lakie.treadmill.garmin.OutboxItem
import io.github.lakie.treadmill.garmin.OutboxRunner
import io.github.lakie.treadmill.garmin.OutboxProblem
import io.github.lakie.treadmill.garmin.UploadResult
import io.github.lakie.treadmill.updater.BundledTrust
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient

/**
 * Неофіційне вивантаження в Garmin Connect (docs/dev/garmin.md). Прив'язка акаунта до профілю —
 * це і є згода: кожне збережене тренування профілю стає в чергу `garmin_outbox` і йде у Garmin,
 * коли є мережа й полотно стоїть. «Надіслати в Garmin» в історії — ручний повтор.
 *
 * Уся мережа — у власному фоновому потоці; будь-який збій Garmin стає станом черги, а не
 * падінням консолі. Жодного доступу до команд доріжки: лише читання історії й стану полотна.
 * У лог — лише класи помилок і коди HTTP, без токенів і email.
 *
 * Постійні проблеми ([OutboxProblem]) — звичайне сповіщення в шторці (без звуку й спливання поверх
 * тонкої панелі; одне на профіль і причину, оновлюється те саме) і банер у лаунчері.
 */
internal class GarminSync(
    private val context: Context,
    private val db: ConsoleDb,
    private val history: HistoryStore,
    private val profileName: (Long) -> String?,
    /** Полотно стоїть (або доріжка не на зв'язку) — можна вантажити. */
    private val beltIdle: () -> Boolean,
    /** Змінились статуси (з будь-якого потоку): перемалювати UI. */
    private val onChanged: () -> Unit,
    /** Нотатка TCX (віртуальний маршрут); у фоновому потоці. */
    private val notes: (Long) -> String? = { null },
) {
    private val vault = TokenVault(context)

    /** Перемикач «Надсилати автоматично» для кожного профілю (не секрет; за замовчуванням увімкнено). */
    private val settings = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val thread = HandlerThread("garmin").apply { start() }
    private val bg = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())
    private val tick = Runnable { tick() }

    private val http: OkHttpClient by lazy {
        val trust = BundledTrust.composite(BundledTrust.systemTrustManager())
        OkHttpClient.Builder()
            .sslSocketFactory(BundledTrust.sslContext(trust).socketFactory, trust)
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .followSslRedirects(false)
            .build()
    }
    private val api: GarminApi by lazy { GarminApi(http) }
    private val uploader: GarminUploader by lazy { GarminUploader(api, { refresh -> api.consumer(vault, refresh) }, adopt = { api.adoptConsumer(it, vault) }) }

    /** Відкриті постійні проблеми: профіль → причини (для банера; оновлюється у фоні). */
    @Volatile
    var problems: Map<Long, Set<OutboxProblem>> = emptyMap()
        private set

    /** Профілі з токенами; читаємо одразу (маленькі prefs), щоб статус не блимав «не під'єднано». */
    @Volatile
    private var linked: Set<Long> = vault.linkedProfiles()

    /** Росте з кожною зміною черги — UI перечитує статуси лише тоді. */
    @Volatile
    var version: Int = 0
        private set

    /** Показані сповіщення (лише фоновий потік). */
    private val posted = HashSet<Pair<Long, OutboxProblem>>()

    init {
        // Перший прохід — коли консоль уже піднялась (beltIdle читає стан, якого ще може не бути).
        bg.postDelayed(tick, START_DELAY_MS)
        @Suppress("DEPRECATION") // CONNECTIVITY_ACTION — на API 23 динамічний приймач працює.
        val filter = IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION)
        context.applicationContext.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                if (networkUp()) kick()
            }
        }, filter)
    }

    private fun store(): GarminOutboxStore = GarminOutboxStore(AndroidSqlDb(db.writableDatabase))

    fun isLinked(profileId: Long): Boolean = profileId in linked

    /** Стан для сторінки профілю: замаскований акаунт і строки токенів; null — не під'єднано. */
    fun status(profileId: Long): GarminTokens? = if (isLinked(profileId)) vault.load(profileId) else null

    /** Стан тренування в черзі (для історії); null — не ставилось. З головного потоку — короткий запит. */
    fun itemFor(workoutId: Long): OutboxItem? = try {
        store().get(workoutId)
    } catch (e: RuntimeException) {
        Log.w(TAG, "черга: ${e.javaClass.simpleName}")
        null
    }

    /** Після збереження тренування (фоновий потік консолі): прив'язаний профіль — у чергу. */
    fun afterSaved(workoutId: Long, profileId: Long) {
        if (!isLinked(profileId)) return
        bg.post {
            // Час тренування невідомий (годинник без RTC, docs/dev/clock.md) — у чергу, коли час виправлять.
            val timeKnown = try {
                history.get(workoutId)?.summary?.timeKnown
            } catch (e: RuntimeException) {
                null
            }
            if (timeKnown == false) {
                Log.i(TAG, "тренування $workoutId: час невідомий, Garmin чекає на час з мережі")
                return@post
            }
            // Автонадсилання на паузі — у чергу зі станом «на паузі»: OutboxRunner його не шле.
            guarded("черга") { store().enqueue(workoutId, profileId, System.currentTimeMillis(), paused = !isAutoSend(profileId)) }
            changed()
            tick()
        }
    }

    /** Перемикач «Надсилати автоматично» профілю. */
    fun isAutoSend(profileId: Long): Boolean = settings.getBoolean(autoKey(profileId), true)

    /** Скільки тренувань профілю чекає на паузі; [done] — у головному потоці. */
    fun pausedCount(profileId: Long, done: (Int) -> Unit) {
        bg.post {
            var n = 0
            guarded("черга") { n = store().pausedCount(profileId) }
            main.post { done(n) }
        }
    }

    /**
     * Перемикач «Надсилати автоматично» (дотик людини). Вимкнено — нові тренування стають у чергу
     * на паузі. Увімкнено: [sendQueued] true — тренування з паузи в роботу («Так»), false —
     * прибрати їх із черги («Лише нові»; ручне «Надіслати в Garmin» лишається).
     */
    fun setAutoSend(profileId: Long, enabled: Boolean, sendQueued: Boolean = false) {
        settings.edit().putBoolean(autoKey(profileId), enabled).apply()
        bg.post {
            guarded("черга") {
                val s = store()
                when {
                    !enabled -> s.pauseProfile(profileId)
                    sendQueued -> s.resumePaused(profileId, System.currentTimeMillis())
                    else -> s.dropPaused(profileId)
                }
            }
            changed()
            refreshProblems()
            tick()
        }
    }

    private fun autoKey(profileId: Long) = "auto.$profileId"

    /** «Надіслати в Garmin» (дотик людини). @return false — профіль не під'єднано. */
    fun resend(workoutId: Long, profileId: Long): Boolean {
        if (!isLinked(profileId)) return false
        bg.post {
            guarded("повтор") { store().resend(workoutId, profileId, System.currentTimeMillis()) }
            changed()
            refreshProblems()
            tick()
        }
        return true
    }

    /**
     * Квиток SSO з WebView → токени, збережені зашифровано. [done] — у головному потоці:
     * null — успіх, інакше текст для людини.
     */
    fun link(profileId: Long, ticket: String, done: (String?) -> Unit) {
        bg.post {
            val error: String? = try {
                val raw = exchange(ticket)
                val account = api.account(raw)
                val label = GarminText.maskAccount(account?.name)
                val previous = vault.load(profileId)
                val prevId = previous?.accountId
                val newId = account?.id
                // id не прочитано — збережений не стираємо: він знадобиться наступному входу.
                val tokens = GarminTokens(raw.oauth1Token, raw.oauth1Secret, raw.mfaToken, raw.accessToken, raw.accessExpiresAt, raw.linkedAt, label, newId ?: prevId)
                if (!vault.save(profileId, tokens)) {
                    "Не вдалося зберегти ключі: сховище ключів Android недоступне"
                } else {
                    linked = vault.linkedProfiles()
                    guarded("черга") {
                        // Старі недоставлені тренування — лише в підтверджено той самий акаунт:
                        // інший id — прибираємо; id невідомий (хоч один) — чекають «Надіслати всі
                        // невдалі» або наступного входу, коли id прочитається.
                        when {
                            previous == null -> Unit
                            newId != null && prevId != null && newId != prevId -> store().unlinked(profileId)
                            newId != null && prevId != null -> store().relinked(profileId, System.currentTimeMillis())
                            else -> store().hold(profileId)
                        }
                        // Автонадсилання на паузі — повернуте в роботу теж чекає на паузі.
                        if (!isAutoSend(profileId)) store().pauseProfile(profileId)
                    }
                    null
                }
            } catch (e: GarminException) {
                Log.w(TAG, "під'єднання: ${e.javaClass.simpleName} ${e.message}")
                when (e) {
                    is GarminException.Network -> "Немає зв'язку з Garmin. Перевірте мережу й спробуйте ще раз."
                    is GarminException.Format -> "Garmin відповів незрозуміло — можливо, змінив свій сервіс."
                    else -> "Garmin не прийняв вхід (${e.message}). Спробуйте ще раз."
                }
            } catch (e: RuntimeException) {
                Log.w(TAG, "під'єднання: ${e.javaClass.simpleName}")
                "Не вдалося під'єднати Garmin"
            }
            changed()
            refreshProblems()
            main.post { done(error) }
            if (error == null) tick()
        }
    }

    /** Квиток → токени; Garmin відхилив consumer (401/403) — ще раз зі свіжим файлом consumer. */
    private fun exchange(ticket: String): GarminTokens {
        val c = api.consumer(vault)
        return try {
            api.exchangeTicket(ticket, c).also { api.adoptConsumer(c, vault) }
        } catch (e: GarminException.Http) {
            if (e.code != 401 && e.code != 403) throw e
            val fresh = try {
                api.consumer(vault, refresh = true)
            } catch (_: GarminException) {
                throw e
            }
            if (fresh.key == c.key && fresh.secret == c.secret) throw e
            api.exchangeTicket(ticket, fresh).also { api.adoptConsumer(fresh, vault) }
        }
    }

    /** «Надіслати всі невдалі» (дотик людини). @return скільки тренувань повернуто в роботу. */
    fun retryFailed(profileId: Long, done: (Int) -> Unit) {
        if (!isLinked(profileId)) return done(0)
        bg.post {
            var n = 0
            guarded("повтор") { n = store().retryFailed(profileId, System.currentTimeMillis()) }
            changed()
            refreshProblems()
            main.post { done(n) }
            tick()
        }
    }

    /** «Від'єднати» або видалення профілю: токени стерто, недоставлене прибрано, сповіщення знято. */
    fun unlink(profileId: Long) {
        vault.delete(profileId)
        // Нове під'єднання — знову з автонадсиланням (за замовчуванням).
        settings.edit().remove(autoKey(profileId)).apply()
        linked = linked - profileId
        bg.post {
            guarded("від'єднання") { store().unlinked(profileId) }
            changed()
            refreshProblems()
        }
    }

    private fun kick() {
        bg.removeCallbacks(tick)
        bg.post(tick)
    }

    /** Один прохід черги (фоновий потік). Далі — таймер до найближчої спроби. */
    private fun tick() {
        bg.removeCallbacks(tick)
        var delay = IDLE_RECHECK_MS
        guarded("черга") {
            val store = store()
            val now = System.currentTimeMillis()
            store.markStuck(now)
            if (networkUp() && beltIdle()) {
                process(store)
            } else if (store.due(now, 1).isNotEmpty()) {
                // Мережі немає — чекаємо CONNECTIVITY_ACTION; полотно рухається — перевіримо згодом.
                delay = BUSY_RECHECK_MS
            }
            store.nextAttemptAt()?.let { next -> delay = minOf(delay, (next - System.currentTimeMillis()).coerceAtLeast(MIN_DELAY_MS)) }
        }
        refreshProblems()
        bg.postDelayed(tick, delay)
    }

    private fun process(store: GarminOutboxStore) {
        // Прохід зупиняється на тимчасовому збої й на неочікуваній відповіді (OutboxRunner).
        OutboxRunner(store, ::upload, canContinue = beltIdle) { item, result ->
            Log.i(TAG, "тренування ${item.workoutId}: ${result.javaClass.simpleName}")
            changed()
        }.run()
    }

    private fun upload(item: OutboxItem): UploadResult {
        val tokens = vault.load(item.profileId) ?: return UploadResult.NeedsRelink
        val entry = history.get(item.workoutId) ?: return UploadResult.Rejected("тренування видалено")
        if (entry.profileId != item.profileId) return UploadResult.Rejected("інший профіль")
        // Без часу з мережі TCX був би з 2011 роком: чекати (docs/dev/clock.md).
        if (!entry.summary.timeKnown) return UploadResult.Transient("час тренування невідомий")
        val session = entry.toExportSession(notes(item.workoutId))
        val name = ExportFormat.fileName(session, TimeZone.getDefault().getOffset(session.startedAtMillis), ExportFormat.TCX)
        val content = ExportFormat.TCX.render(session).toByteArray(Charsets.UTF_8)
        return uploader.upload(tokens, name, content) { fresh -> vault.save(item.profileId, fresh) }
    }

    private fun refreshProblems() {
        val p = try {
            // Автонадсилання на паузі — без сповіщень і банера (стан видно в історії).
            store().problems().filterKeys { it in linked && isAutoSend(it) }
        } catch (e: RuntimeException) {
            Log.w(TAG, "черга: ${e.javaClass.simpleName}")
            return
        }
        val changed = p != problems
        problems = p
        notifyProblems(p)
        if (changed) changed()
    }

    private fun changed() {
        version++
        onChanged()
    }

    /**
     * Сповіщення: тег — профіль, id — причина; повторне `notify` з тим самим тегом/id оновлює те
     * саме сповіщення без звуку ([Notification.Builder.setOnlyAlertOnce]). PRIORITY_DEFAULT без
     * звуку й вібрації — на Android 6 це не heads-up, тож поверх тонкої панелі нічого не спливає.
     */
    @Suppress("DEPRECATION") // Notification.Builder(Context) — API 23 без каналів.
    private fun notifyProblems(p: Map<Long, Set<OutboxProblem>>) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val known = (p.keys + linked + posted.map { it.first }).toSet()
        for (pid in known) for (reason in OutboxProblem.entries) {
            val key = pid to reason
            val active = p[pid]?.contains(reason) == true
            if (!active) {
                // Скасовуємо й без запису в posted: після рестарту процесу сповіщення лишаються в шторці.
                posted.remove(key)
                nm.cancel(tag(pid), NOTIFICATION_BASE + reason.ordinal)
                continue
            }
            if (key in posted) continue
            val name = profileName(pid) ?: "профіль"
            val title = "Garmin: не вдалося надіслати тренування ($name)"
            val open = PendingIntent.getActivity(
                context, (pid * 16 + reason.ordinal).toInt(),
                GarminActivity.intent(context, pid).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val n = Notification.Builder(context)
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setContentTitle(title)
                .setContentText(reason.text)
                .setStyle(Notification.BigTextStyle().bigText("$title — ${reason.text}"))
                .setContentIntent(open)
                .setAutoCancel(false)
                .setOnlyAlertOnce(true)
                .setDefaults(0)
                .setPriority(Notification.PRIORITY_DEFAULT)
                .setCategory(Notification.CATEGORY_ERROR)
                .build()
            nm.notify(tag(pid), NOTIFICATION_BASE + reason.ordinal, n)
            posted += key
        }
    }

    private fun tag(profileId: Long) = "garmin.$profileId"

    @Suppress("DEPRECATION") // activeNetworkInfo — єдиний спосіб на API 23 без колбеків.
    private fun networkUp(): Boolean = try {
        (context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).activeNetworkInfo?.isConnected == true
    } catch (_: SecurityException) {
        true
    }

    private inline fun guarded(what: String, block: () -> Unit) {
        try {
            block()
        } catch (e: RuntimeException) {
            Log.w(TAG, "$what: ${e.javaClass.simpleName}")
        }
    }

    companion object {
        private const val TAG = "Garmin"
        private const val PREFS = "garmin_sync"
        private const val NOTIFICATION_BASE = 7100
        private const val START_DELAY_MS = 15_000L
        private const val MIN_DELAY_MS = 30_000L
        private const val BUSY_RECHECK_MS = 60_000L
        private const val IDLE_RECHECK_MS = 30 * 60_000L

        /** Текст банера в лаунчері: перша відкрита проблема; null — усе гаразд. */
        fun bannerText(problems: Map<Long, Set<OutboxProblem>>, name: (Long) -> String?): Pair<Long, String>? {
            val (pid, reasons) = problems.entries.firstOrNull { it.value.isNotEmpty() } ?: return null
            val reason = reasons.minByOrNull { it.ordinal } ?: return null
            return pid to "Garmin: не вдалося надіслати тренування (${name(pid) ?: "профіль"}) — ${reason.text}  ›"
        }
    }
}
