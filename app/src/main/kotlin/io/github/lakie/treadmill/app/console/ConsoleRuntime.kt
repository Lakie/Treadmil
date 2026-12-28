package io.github.lakie.treadmill.app.console

import io.github.lakie.treadmill.app.ui.HumanTap
import io.github.lakie.treadmill.BuildConfig
import io.github.lakie.treadmill.app.hr.HrBindings
import io.github.lakie.treadmill.app.diag.DiagFiles
import io.github.lakie.treadmill.app.diag.DiagNet
import io.github.lakie.treadmill.diag.Diag
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.RemoteException
import android.os.SystemClock
import android.util.Log
import io.github.lakie.treadmill.api.ITreadmill
import io.github.lakie.treadmill.api.ITreadmillListener
import io.github.lakie.treadmill.api.TreadmillApi
import io.github.lakie.treadmill.api.TreadmillEvents
import io.github.lakie.treadmill.app.export.Exports
import io.github.lakie.treadmill.app.garmin.GarminSync
import io.github.lakie.treadmill.api.TreadmillState
import io.github.lakie.treadmill.app.service.TreadmillService
import io.github.lakie.treadmill.console.Belt
import io.github.lakie.treadmill.console.ConsoleController
import io.github.lakie.treadmill.console.ConsoleEvent
import io.github.lakie.treadmill.console.ConsoleEventDetector
import io.github.lakie.treadmill.console.Features
import io.github.lakie.treadmill.console.HistoryPolicy
import io.github.lakie.treadmill.console.HistoryStore
import io.github.lakie.treadmill.console.LinkStatus
import io.github.lakie.treadmill.console.Profile
import io.github.lakie.treadmill.console.PanelLogic
import io.github.lakie.treadmill.console.InterruptedProgramNotice
import io.github.lakie.treadmill.console.Program
import io.github.lakie.treadmill.console.ProgramEngine
import io.github.lakie.treadmill.console.ProgramPhase
import io.github.lakie.treadmill.console.route.RouteInclinePort
import io.github.lakie.treadmill.console.route.RoutePhase
import io.github.lakie.treadmill.app.update.UpdateBlockers
import io.github.lakie.treadmill.console.ProgramPort
import io.github.lakie.treadmill.console.ProgramTrace
import io.github.lakie.treadmill.console.ProfileManager
import io.github.lakie.treadmill.console.RenderGate
import io.github.lakie.treadmill.console.ScreenMachine
import io.github.lakie.treadmill.console.SessionRecorder
import io.github.lakie.treadmill.console.Telemetry
import io.github.lakie.treadmill.console.TreadmillPort
import io.github.lakie.treadmill.console.WorkoutSummary
import io.github.lakie.treadmill.console.library.LibraryRun
import io.github.lakie.treadmill.app.voice.VoiceRuntime
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * Усе, що консоль тримає один раз у головному процесі: одне підключення до `ITreadmill` з роллю
 * UI, машина екранів, запис тренування, профілі, історія. Спільне для [io.github.lakie.treadmill.app.MainActivity]
 * і тонкої панелі ([io.github.lakie.treadmill.app.panel.PanelService]). Усі методи — з головного потоку.
 *
 * **Інваріант (Р1):** STOP іде лише з [stop], що вимагає [HumanTap] (дотик кнопки). Закриття екрана, вихід у HOME,
 * чужий застосунок, падіння цього процесу — нічого не шлють: сервіс лише знімає з нас керування.
 */
class ConsoleRuntime private constructor(private val context: Context) {
    // Діагностичний журнал головного процесу — першим (docs/dev/debug-logs.md).
    private val diag = Diag.install(DiagFiles.dir(context), "main").also {
        it.log("app", "консоль стартувала, версія ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        DiagNet.apply(context)
    }
    private val main = Handler(Looper.getMainLooper())
    private val renderGate = RenderGate()
    private var wasRunning = false
    private val settleRender = Runnable { changed() }
    private val io = Executors.newSingleThreadExecutor()
    private val clientKey = Binder()

    /** Окремий клієнт з роллю PROGRAM: рушій програм — автоматичне джерело, ручне втручання ставить його на паузу. */
    private val programKey = Binder()
    @Volatile
    private var programToken = 0L

    /** Пауза між запитами токена PROGRAM після відмови (під [tokenLock]). */
    private var programBackoffMs = 0L
    private var programRetryAt = 0L
    val prefs: SharedPreferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private val db = ConsoleDb.get(context)
    val profiles = ProfileManager(SqlProfileStore(db, prefs))
    // Змін на URI провайдера не оголошуємо: спостерігач не потребує дозволу (export.md).
    private val sqlHistory = SqlHistoryStore(db)
    val history: HistoryStore = sqlHistory

    /** Експорт у файл, «Поділитися», автоекспорт (етап 5). */
    val exports = Exports(context, history, prefs) { id -> routes.notes(id) }

    /** Пульсометр кожного профілю (docs/dev/heart-rate.md); під'єднується процес :link. */
    val hrBindings = HrBindings(context)

    /** Неофіційне вивантаження в Garmin Connect для прив'язаних профілів (docs/dev/garmin.md). */
    internal val garmin = GarminSync(
        context, db, history,
        profileName = { id -> profiles.profiles().firstOrNull { it.id == id }?.name },
        beltIdle = { telemetry.belt == Belt.IDLE || telemetry.belt == Belt.UNKNOWN },
        onChanged = { main.post { changed() } },
        notes = { id -> routes.notes(id) },
    )

    /** Broadcast-події (Р5): лише переходи, без персональних даних. */
    private val events = ConsoleEventDetector()
    val machine = ScreenMachine()
    // Монотонний час: годинник R804 без RTC стрибає з 2011 року, коли приходить час з мережі (docs/dev/clock.md).
    val recorder = SessionRecorder({ SystemClock.elapsedRealtime() })

    /** Годинник узяв час з мережі — виправити тренування з невідомим часом і дослати їх (docs/dev/clock.md). */
    private val clockWatch = ClockWatch(context) {
        io.execute {
            val fixed = try {
                sqlHistory.fixClock(System.currentTimeMillis(), ClockWatch.monoNow())
            } catch (e: RuntimeException) {
                Log.w(TAG, "час тренувань", e)
                emptyList()
            }
            if (fixed.isEmpty()) return@execute
            Log.i(TAG, "час тренувань виправлено: ${fixed.size}")
            for (f in fixed) {
                exports.afterSaved(f.workoutId)
                // Дистанція під питанням — у Garmin лише вручну, як і для звичайного збереження.
                val questionable = try {
                    history.get(f.workoutId)?.summary?.distanceQuestionable == true
                } catch (_: RuntimeException) {
                    false
                }
                if (!questionable) garmin.afterSaved(f.workoutId, f.profileId)
            }
            main.post { changed() }
        }
    }

    private var service: ITreadmill? = null
    @Volatile
    private var token = 0L
    private val tokenLock = Any()
    private var bound = false

    var telemetry: Telemetry = Telemetry.UNKNOWN
        private set
    var state: TreadmillState? = null
        private set

    /** Останнє збережене тренування (для «✓ Збережено в історії» і лаунчера). */
    var lastSaved: WorkoutSummary? = null
        private set

    /** Останній код відмови сервісу (для діагностики в налаштуваннях). */
    var lastResult: Int = TreadmillApi.RESULT_OK
        private set

    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    /** Події «тренування завершилось» (для тонкої панелі: PAUSE медіа й консоль на передній план). */
    private val finishListeners = CopyOnWriteArrayList<(WorkoutSummary) -> Unit>()

    val controller = ConsoleController(object : TreadmillPort {
        // Дотики UI на керування: що попросили і що відповів сервіс.
        override fun start(targetSpeedTenthsKmh: Int, targetInclinePercent: Int) =
            call { s, t -> s.start(t, targetSpeedTenthsKmh, targetInclinePercent) }.also { diag.log("ui", "Старт spd=$targetSpeedTenthsKmh incl=$targetInclinePercent → $it") }
        override fun setSpeed(speedTenthsKmh: Int) = call { s, t -> s.setSpeed(t, speedTenthsKmh) }.also { diag.log("ui", "швидкість $speedTenthsKmh → $it") }
        override fun setIncline(inclinePercent: Int) = call { s, t -> s.setIncline(t, inclinePercent) }.also { diag.log("ui", "нахил $inclinePercent → $it") }
    })

    /**
     * Рушій програм тренувань (роль PROGRAM). Порт без зупинки: START лише з [startProgram]
     * (дотик людини), далі SET_SPEED/SET_INCLINE на межах сегментів. Падіння цього процесу —
     * сервіс знімає керування програми, полотно їде як було.
     */
    val programs = ProgramEngine(
        object : ProgramPort {
            override fun start(targetSpeedTenthsKmh: Int, targetInclinePercent: Int) = programCall { s, t -> s.start(t, targetSpeedTenthsKmh, targetInclinePercent) }
            override fun setSpeed(speedTenthsKmh: Int) = programCall { s, t -> s.setSpeed(t, speedTenthsKmh) }
            override fun setIncline(inclinePercent: Int) = programCall { s, t -> s.setIncline(t, inclinePercent) }
            override fun release() = releaseProgram()
        },
        { profiles.limits() },
    )

    /**
     * Програма йшла, коли процес востаннє її бачив (prefs), — після рестарту процесу банер
     * «Програму перервано…». Саму програму не відновлюємо.
     */
    /**
     * Програма, яку людина вибрала на «Програми», але ще не запустила. Поки вона є, «Старт»
     * лаунчера й тонкої панелі не шле START, а питає: «Почати «…»» чи «Вільний старт»
     * (`ProgramChoiceDialog`). Знімається стартом програми або вибором «Вільний старт».
     */
    var programChoice: ProgramChoice? = null
        set(value) {
            field = value
            changed()
        }

    /** Показати вибір «програма чи вільний старт» в активності консолі (реєструє сторінка лаунчера). */
    var askProgramChoice: (() -> Unit)? = null

    /** Бібліотека тренувань: особисті швидкості, плани, запис результату, опитування. */
    val workouts = LibraryRuntime(db, main)

    /** Ghost Runner — лише відображення (docs/dev/ghost-runner.md); голос підписується на ghost.ghostEvents. */
    val ghost = GhostRuntime(db, history)

    /**
     * Віртуальні маршрути (docs/dev/virtual-routes.md): той самий токен PROGRAM, але **лише
     * SET_INCLINE** — швидкість веде людина, STOP немає. З програмами взаємовиключні.
     */
    val routes = RouteRuntime(
        db,
        object : RouteInclinePort {
            override fun setIncline(inclinePercent: Int) = programCall { s, t -> s.setIncline(t, inclinePercent) }
            override fun release() = releaseProgram()
        },
        { profiles.limits() },
    ).also { r ->
        // Поки йде маршрут (і ARMED, і заминка), автооновлення не ставиться (docs/dev/auto-update.md).
        UpdateBlockers.sources += { if (r.status.active) "йде віртуальний маршрут «${r.status.title.orEmpty()}»" else null }
    }

    /** Голосовий тренер (docs/dev/voice-coach.md): лише озвучує, доріжці нічого не надсилає. */
    val voice = VoiceRuntime(context, db, main).also {
        ghost.ghostEvents += it.ghostListener
        routes.routeEvents += it.routeListener
    }

    val interrupted = InterruptedProgramNotice(ProgramTrace.decode(prefs.getString(KEY_PROGRAM_TRACE, null)))
    private var savedTrace: String? = null
    private var savedTraceAt = 0L

    init {
        prefs.edit().remove(KEY_PROGRAM_TRACE).apply()
    }

    val features: Features
        get() = Features(
            pauseEnabled = prefs.getBoolean(KEY_PAUSE, false),
            companionEnabled = prefs.getBoolean(KEY_COMPANION, false),
        )

    private val stateListener = object : ITreadmillListener.Stub() {
        override fun onState(s: TreadmillState?) {
            if (s != null) main.post { applyState(s) }
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val s = ITreadmill.Stub.asInterface(binder)
            service = s
            // Binder-виклики підключення — не в головному потоці (процес :link може бути зайнятий).
            val l = profiles.limits()
            val hrA = hrAddress
            io.execute {
                try {
                    s.registerListener(stateListener)
                    ensureToken(s)
                    s.setProfileLimits(l.maxSpeedTenthsKmh ?: TreadmillApi.NO_LIMIT, l.maxInclinePercent ?: TreadmillApi.NO_LIMIT)
                    s.setHeartRateSensor(hrA)
                    val st = s.state
                    main.post {
                        if (service !== s) return@post
                        applyState(st)
                    }
                } catch (e: RemoteException) {
                    Log.w(TAG, "сервіс доріжки", e)
                } catch (e: RuntimeException) {
                    Log.w(TAG, "сервіс доріжки", e) // SecurityException/IllegalStateException з сервісу
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            // Процес :link упав — Android перепідключить сам; на доріжку нічого не шлемо.
            service = null
            token = 0
            synchronized(tokenLock) {
                programToken = 0
                programBackoffMs = 0
                programRetryAt = 0
            }
            programs.onServiceLost()
            routes.engine.onServiceLost()
            persistProgram()
            applyState(null)
        }
    }

    fun start() {
        clockWatch.register()
        if (bound) return
        TreadmillService.start(context)
        bound = context.bindService(Intent(context, TreadmillService::class.java), connection, Context.BIND_AUTO_CREATE)
    }

    fun addListener(l: () -> Unit) {
        listeners += l
    }

    fun removeListener(l: () -> Unit) {
        listeners -= l
    }

    fun addFinishListener(l: (WorkoutSummary) -> Unit) {
        finishListeners += l
    }

    fun removeFinishListener(l: (WorkoutSummary) -> Unit) {
        finishListeners -= l
    }

    /** MAC пульсометра поточного профілю; у журнал не пишеться. */
    private val hrAddress: String? get() = hrBindings.get(profiles.current().id)?.address

    /** Після «Під'єднати» / «Забути» в налаштуваннях пульсометра. */
    fun applyHeartRateSensor() = applyProfileLimits()

    /** Поточний профіль; тренування записується профілю на момент стопу. */
    fun profile(): Profile = profiles.current()

    fun selectProfile(id: Long) {
        profiles.select(id)
        diag.log("profile", "активний профіль id=$id")
        applyProfileLimits()
        changed()
    }

    fun saveProfile(p: Profile): Long = profiles.save(p).also {
        applyProfileLimits()
        changed()
    }

    fun deleteProfile(id: Long) {
        garmin.unlink(id)
        profiles.delete(id)
        applyProfileLimits()
        changed()
    }

    fun setFeature(key: String, value: Boolean) {
        prefs.edit().putBoolean(key, value).apply()
        changed()
    }

    /**
     * STOP — лише з дотику людини: [HumanTap] створюється тільки в обробнику натискання кнопки
     * («Стоп», «Скасувати»). Інших шляхів до `ITreadmill.stop` у консолі немає (інваріант Р1).
     */
    @Suppress("UNUSED_PARAMETER")
    // Журнал — наступним рядком: у рядку STOP-ALLOWED лише один виклик stop (UiStopCallSitesTest).
    fun stop(tap: HumanTap): Int = call { s, t -> s.stop(t) } // STOP-ALLOWED: єдиний шлях до ITreadmill.stop
        .also { diag.log("ui", "Стоп → $it") }

    /** «Продовжити» після ручного втручання — повернути керування програмі/застосунку. */
    fun resumeAutomatic(): Int = call { s, t -> s.resume(t) }

    /**
     * Почати програму — лише з дотику кнопки ([HumanTap]). Далі відлік показує доріжка.
     */
    @Suppress("UNUSED_PARAMETER")
    fun startProgram(tap: HumanTap, program: Program): Int = (if (routes.status.active) ProgramEngine.RESULT_BUSY else programs.begin(program)).also {
        diag.log("ui", "програма «${program.id}» → $it")
        if (it == TreadmillApi.RESULT_OK) programChoice = null
        persistProgram()
        changed()
    }

    /**
     * «Продовжити» від людини: сервіс знімає паузу й утримання (токен UI), тоді рушій програм
     * повторює цілі поточного сегмента. Якщо сервіс відмовив — програма лишається на паузі.
     * Повертає код сервісу або код повтору цілей рушієм.
     */
    @Suppress("UNUSED_PARAMETER")
    fun resumeProgram(tap: HumanTap): Int {
        val code = resumeAutomatic()
        val result = when {
            code != TreadmillApi.RESULT_OK -> code
            programs.status.phase == ProgramPhase.PAUSED -> programs.resume()
            routes.status.phase == RoutePhase.PAUSED -> routes.engine.resume()
            else -> code
        }
        persistProgram()
        changed()
        return result
    }

    /**
     * «Почати маршрут» — лише з дотику людини. Команд доріжці тут немає: маршрут чекає, поки
     * людина сама запустить полотно, далі веде лише нахил (якщо [controlIncline]).
     */
    @Suppress("UNUSED_PARAMETER")
    fun startRoute(tap: HumanTap, route: LoadedRoute, controlIncline: Boolean): Int =
        (if (programs.status.active) ProgramEngine.RESULT_BUSY else routes.begin(route, controlIncline)).also {
            diag.log("ui", "маршрут «${route.files.id}» → $it")
            changed()
        }

    /** «Заминка» після маршруту: нахил плавно до 0 %, полотно їде далі. Лише з дотику. */
    @Suppress("UNUSED_PARAMETER")
    fun cooldownRoute(tap: HumanTap): Int {
        val code = if (routes.status.phase == RoutePhase.PAUSED) resumeAutomatic() else TreadmillApi.RESULT_OK
        val result = if (code == TreadmillApi.RESULT_OK) routes.engine.cooldown() else code
        changed()
        return result
    }

    /** «Завершити маршрут»: нахил лишається, де є, керування відпущено; полотно їде далі. */
    fun cancelRoute() {
        routes.engine.cancel()
        changed()
    }

    /** «Завершити програму»: керування відпущено, полотно їде далі як було (нічого не шлемо). */
    fun cancelProgram() {
        programs.cancel()
        afterProgramAction()
    }

    /**
     * Тренування бібліотеки — лише з дотику людини після підтвердження швидкостей. Запуск
     * запам'ятовується для запису результату (варіант, відмінність від плану, зв'язок із планом).
     */
    fun startWorkout(tap: HumanTap, run: LibraryRun): Int = startProgram(tap, run.ready.program).also {
        if (it == TreadmillApi.RESULT_OK) workouts.runs.begin(run)
        workouts.runs.onStatus(programs.status)
    }

    /** «Відмовитися» / «Зменшити» на попередження про підвищення: команд немає. */
    @Suppress("UNUSED_PARAMETER")
    fun declineIncrease(tap: HumanTap, reduce: Boolean) {
        if (reduce) programs.reduceIncrease() else programs.declineIncrease()
        afterProgramAction()
    }

    /** «Підвищити» (L0, утримане підвищення). Команда — лише з дотику. */
    @Suppress("UNUSED_PARAMETER")
    fun confirmIncrease(tap: HumanTap): Int = programs.confirmIncrease().also { afterProgramAction() }

    /** «Продовжити полегшено»: як «Продовжити», але ручне зниження стає стелею до кінця програми. */
    @Suppress("UNUSED_PARAMETER")
    fun resumeProgramEased(tap: HumanTap): Int {
        val code = resumeAutomatic()
        val result = if (code == TreadmillApi.RESULT_OK && programs.status.phase == ProgramPhase.PAUSED) programs.resumeEased() else code
        afterProgramAction()
        return result
    }

    /** «Легка заминка»: дострокове завершення через заминку програми — лише з дотику. */
    @Suppress("UNUSED_PARAMETER")
    fun cooldownProgram(tap: HumanTap): Int {
        val code = if (programs.status.phase == ProgramPhase.PAUSED) resumeAutomatic() else TreadmillApi.RESULT_OK
        val result = if (code == TreadmillApi.RESULT_OK) programs.toCooldown() else code
        afterProgramAction()
        return result
    }

    private fun afterProgramAction() {
        workouts.runs.onStatus(programs.status)
        persistProgram()
        changed()
    }

    fun setTransportMode(emulator: Boolean): Int = service?.let {
        try {
            it.setTransportMode(if (emulator) TreadmillApi.MODE_EMULATOR else TreadmillApi.MODE_TREADMILL)
        } catch (_: RemoteException) {
            TreadmillApi.RESULT_UNAVAILABLE
        }
    } ?: TreadmillApi.RESULT_UNAVAILABLE

    fun emulatorKey(key: Int): Int = service?.let {
        try {
            it.emulatorKey(key)
        } catch (_: RemoteException) {
            TreadmillApi.RESULT_UNAVAILABLE
        }
    } ?: TreadmillApi.RESULT_UNAVAILABLE

    /** Застосунки з дозволами: пакет → дозволи. */
    fun grantedApps(): List<Pair<String, String>> = try {
        service?.grantedApps().orEmpty().map { it.substringBefore('|') to it.substringAfter('|', "") }
    } catch (_: RemoteException) {
        emptyList()
    }

    fun revokeApp(pkg: String): Int = try {
        service?.revokeApp(pkg) ?: TreadmillApi.RESULT_UNAVAILABLE
    } catch (_: RemoteException) {
        TreadmillApi.RESULT_UNAVAILABLE
    }

    /**
     * Токен UI — один на підключення: фонове підключення і дія кнопки, що прийшла раніше, не
     * просять його двічі (запит і присвоєння під одним замком).
     */
    private fun ensureToken(s: ITreadmill): Long = synchronized(tokenLock) {
        if (token > 0) return token
        val t = s.requestControl(TreadmillApi.ROLE_UI, clientKey)
        token = if (t > 0) t else 0
        if (t <= 0) lastResult = (-t).toInt()
        token
    }

    /**
     * Токен PROGRAM. Після відмови сервісу наступний запит — не раніше ніж через паузу, що
     * подвоюється від 1 с до 30 с (рушій програм кличе порт щосекунди). Успіх скидає паузу.
     */
    private fun ensureProgramToken(s: ITreadmill): Long = synchronized(tokenLock) {
        if (programToken > 0) return programToken
        val now = SystemClock.elapsedRealtime()
        if (now < programRetryAt) return 0
        val t = s.requestControl(TreadmillApi.ROLE_PROGRAM, programKey)
        programToken = if (t > 0) t else 0
        if (programToken > 0) {
            programBackoffMs = 0
        } else {
            programBackoffMs = (programBackoffMs * 2).coerceIn(PROGRAM_BACKOFF_MIN_MS, PROGRAM_BACKOFF_MAX_MS)
            programRetryAt = now + programBackoffMs
        }
        programToken
    }

    private fun programCall(action: (ITreadmill, Long) -> Int): Int = programCallRaw(action).also { diag.log("program", "команда програми → $it") }

    private fun programCallRaw(action: (ITreadmill, Long) -> Int): Int {
        val s = service ?: return TreadmillApi.RESULT_UNAVAILABLE
        return try {
            val t = ensureProgramToken(s)
            if (t <= 0) return TreadmillApi.RESULT_INVALID_TOKEN
            action(s, t).also { r ->
                // Токен застарів (сервіс перезапустився): наступний виклик попросить новий — з паузою.
                if (r == TreadmillApi.RESULT_INVALID_TOKEN) synchronized(tokenLock) { if (programToken == t) programToken = 0 }
            }
        } catch (_: RemoteException) {
            TreadmillApi.RESULT_UNAVAILABLE
        }
    }

    /** Відпустити токен PROGRAM. `releaseControl` нічого не шле на доріжку. */
    private fun releaseProgram() {
        val s = service
        val t = synchronized(tokenLock) { programToken.also { programToken = 0 } }
        if (s == null || t <= 0) return
        try {
            s.releaseControl(t)
        } catch (_: RemoteException) {
            // сервіс зник — керування знято й так
        }
    }

    /**
     * Слід програми в prefs: при зміні сегмента чи фази одразу, у межах сегмента — не частіше
     * ніж раз на [TRACE_EVERY_MS] (не писати на флеш щосекунди).
     */
    private fun persistProgram() {
        val trace = ProgramTrace.of(programs.status)
        val encoded = trace?.encode()
        if (encoded == savedTrace) return
        val old = ProgramTrace.decode(savedTrace)
        val now = android.os.SystemClock.elapsedRealtime()
        if (trace != null && old != null && old.programId == trace.programId && old.segmentIndex == trace.segmentIndex &&
            now - savedTraceAt < TRACE_EVERY_MS
        ) {
            return
        }
        savedTrace = encoded
        savedTraceAt = now
        prefs.edit().apply { if (encoded == null) remove(KEY_PROGRAM_TRACE) else putString(KEY_PROGRAM_TRACE, encoded) }.apply()
    }

    private fun applyProfileLimits() {
        val s = service ?: return
        val l = profiles.limits()
        val hr = hrAddress
        diag.log("profile", "профіль id=${profiles.current().id}: ліміти швидкість ${l.maxSpeedTenthsKmh ?: "—"}, нахил ${l.maxInclinePercent ?: "—"}")
        io.execute {
            try {
                s.setProfileLimits(l.maxSpeedTenthsKmh ?: TreadmillApi.NO_LIMIT, l.maxInclinePercent ?: TreadmillApi.NO_LIMIT)
                // Пульсометр профілю: вибір профілю — автопідключення (null — профіль без пульсометра).
                s.setHeartRateSensor(hr)
            } catch (_: RemoteException) {
                // сервіс перезапуститься — ліміти відправимо при підключенні
            }
        }
    }

    private fun call(action: (ITreadmill, Long) -> Int): Int {
        val s = service ?: return TreadmillApi.RESULT_UNAVAILABLE.also { lastResult = it }
        return try {
            action(s, ensureToken(s)).also { lastResult = it }
        } catch (_: RemoteException) {
            TreadmillApi.RESULT_UNAVAILABLE.also { lastResult = it }
        }
    }

    private fun applyState(s: TreadmillState?) {
        state = s
        val t = s?.let(::toTelemetry) ?: Telemetry.UNKNOWN
        telemetry = t
        controller.onTelemetry(t)
        val programBefore = programs.status
        programs.onTelemetry(t)
        workouts.runs.onStatus(programs.status)
        val programChanged = programs.status != programBefore
        if (programChanged) persistProgram()
        val noticeBefore = interrupted.visible
        interrupted.onTelemetry(t, programs.status)
        val profile = profiles.current()
        val finished = recorder.onTelemetry(t, profile.maxHeartRate)
        val routeBefore = routes.status
        routes.onFrame(t, recorder)
        val routeChanged = routes.status != routeBefore
        val routeRun = if (finished != null) routes.onFinished() else null
        // Маршрут — як програма для привида: суперник «те саме проходження маршруту» за дистанцією.
        ghost.onFrame(recorder, programs.status.program?.id ?: routes.status.routeId)
        val ghostRun = finished?.let(ghost::onFinished)
        val libraryRun = if (finished != null) workouts.runs.complete() else null
        voice.onFrame(t, programs.status, recorder.isActive, profile.id)
        machine.onTelemetry(t, finished)
        // Кінець тренування — нижче, після збереження (з ідентифікатором в історії).
        events.onFrame(t, recorder.isActive).forEach { if (it != ConsoleEvent.WORKOUT_ENDED) broadcast(it, null) }
        if (finished != null) {
            if (HistoryPolicy.shouldSave(profile, finished)) {
                lastSaved = finished
                val pid = profile.id
                io.execute {
                    val id = try {
                        history.save(pid, finished)
                    } catch (e: RuntimeException) {
                        Log.w(TAG, "історія", e)
                        null
                    }
                    broadcast(ConsoleEvent.WORKOUT_ENDED, id)
                    id?.let(exports::afterSaved)
                    // Дистанція явно не відповідає швидкості — у Garmin лише вручну (історія: «дані під питанням»).
                    if (finished.distanceQuestionable) {
                        diag.log("ui", "тренування $id: дистанція під питанням (${finished.distanceMeters} м за ${finished.durationSeconds} с) — у Garmin не надсилаємо")
                    } else {
                        id?.let { garmin.afterSaved(it, pid) }
                    }
                    if (id != null && ghostRun != null) ghost.save(id, ghostRun.first, ghostRun.second)
                    if (id != null && routeRun != null) routes.save(id, routeRun)
                    libraryRun?.let { workouts.afterSaved(pid, id, it) }
                }
            } else {
                broadcast(ConsoleEvent.WORKOUT_ENDED, null)
                libraryRun?.let { r -> io.execute { workouts.afterSaved(profile.id, null, r) } }
            }
            finishListeners.forEach { it(finished) }
        }
        // Однакові кадри спокою не перемальовують екран (R804: ~3 % CPU у спокої).
        if (renderGate.shouldRender(t, machine.screen(), force = finished != null || s == null || programChanged || routeChanged || interrupted.visible != noticeBefore)) changed()
        // «Стоп» → «Старт» на тонкій панелі настає за часом, а не за кадром (кадри спокою однакові
        // й не перемальовуються): примусово перемалювати на межі START_AFTER_IDLE_MS.
        val running = t.belt == Belt.MOVING || t.belt == Belt.COUNTDOWN || t.belt == Belt.BRAKING
        if (wasRunning && !running) {
            main.removeCallbacks(settleRender)
            main.postDelayed(settleRender, PanelLogic.START_AFTER_IDLE_MS + SETTLE_MARGIN_MS)
        }
        wasRunning = running
    }

    /**
     * Подія для сторонніх застосунків з дозволом `RECEIVE_EVENTS` (normal). Лише дія, час і —
     * для кінця тренування — ідентифікатор в історії; жодних значень телеметрії чи профілю.
     */
    private fun broadcast(event: ConsoleEvent, workoutId: Long?) {
        val action = when (event) {
            ConsoleEvent.WORKOUT_STARTED -> TreadmillEvents.ACTION_WORKOUT_STARTED
            ConsoleEvent.WORKOUT_ENDED -> TreadmillEvents.ACTION_WORKOUT_ENDED
            ConsoleEvent.KEY_REMOVED -> TreadmillEvents.ACTION_KEY_REMOVED
            ConsoleEvent.LINK_LOST -> TreadmillEvents.ACTION_LINK_LOST
        }
        val intent = Intent(action).putExtra(TreadmillEvents.EXTRA_TIME_MILLIS, System.currentTimeMillis())
        if (workoutId != null) intent.putExtra(TreadmillEvents.EXTRA_WORKOUT_ID, workoutId)
        context.sendBroadcast(intent, context.packageName + TreadmillEvents.RECEIVE_PERMISSION_SUFFIX)
    }

    private fun changed() {
        listeners.forEach { it() }
    }

    companion object {
        private const val TAG = "Console"
        private const val SETTLE_MARGIN_MS = 100L
        private const val PROGRAM_BACKOFF_MIN_MS = 1_000L
        private const val PROGRAM_BACKOFF_MAX_MS = 30_000L
        const val PREFS = "console"
        const val KEY_PAUSE = "feature.pause"
        const val KEY_PROGRAM_TRACE = "program.trace"
        private const val TRACE_EVERY_MS = 10_000L
        const val KEY_COMPANION = "companion.enabled"
        const val KEY_COMPANION_HOST = "companion.host"
        const val KEY_COMPANION_TOKEN = "companion.token"
        const val KEY_COMPANION_BT = "companion.audio_bt"
        const val DEFAULT_COMPANION_HOST = "192.168.77.2"

        @Volatile
        private var instance: ConsoleRuntime? = null

        @Synchronized
        fun get(context: Context): ConsoleRuntime =
            instance ?: ConsoleRuntime(context.applicationContext).also {
                instance = it
                it.start()
            }

        fun toTelemetry(s: TreadmillState): Telemetry = Telemetry(
            link = when (s.connection) {
                TreadmillApi.CONNECTION_CONNECTED -> LinkStatus.CONNECTED
                TreadmillApi.CONNECTION_STALE -> LinkStatus.STALE
                else -> LinkStatus.LOST
            },
            belt = when (s.motion) {
                TreadmillApi.MOTION_IDLE -> Belt.IDLE
                TreadmillApi.MOTION_COUNTDOWN -> Belt.COUNTDOWN
                TreadmillApi.MOTION_MOVING -> Belt.MOVING
                TreadmillApi.MOTION_BRAKING -> Belt.BRAKING
                else -> Belt.UNKNOWN
            },
            hasStatus = s.hasStatus,
            speedTenthsKmh = s.speedTenthsKmh,
            inclinePercent = s.inclinePercent,
            elapsedSeconds = s.elapsedSeconds,
            distanceMeters = s.distanceMeters,
            heartRateBpm = s.heartRateBpm,
            caloriesKcal = s.caloriesKcal,
            eventCode = s.eventCode,
            automaticSource = s.automaticSource,
            automaticPaused = s.automaticPaused,
            startSequenceActive = s.startPhase != TreadmillApi.START_NONE && s.startPhase != TreadmillApi.START_DONE && s.startPhase != TreadmillApi.START_ABORTED,
            keyRemovedSinceIdle = s.keyRemovedSinceIdle,
            safeForUpdate = s.safeForUpdate,
            distanceEstimated = s.distanceEstimated,
        )
    }
}
