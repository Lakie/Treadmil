package io.github.lakie.treadmill.app.console

import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.util.Log
import io.github.lakie.treadmill.app.usb.UsbVolumes
import io.github.lakie.treadmill.console.ProfileLimits
import io.github.lakie.treadmill.console.ProgramEngine
import io.github.lakie.treadmill.console.SessionRecorder
import io.github.lakie.treadmill.console.Telemetry
import io.github.lakie.treadmill.console.route.RouteBuild
import io.github.lakie.treadmill.console.route.RouteEngine
import io.github.lakie.treadmill.console.route.RouteEvent
import io.github.lakie.treadmill.console.route.RouteEventDetector
import io.github.lakie.treadmill.console.route.RouteFiles
import io.github.lakie.treadmill.console.route.RouteHistoryStore
import io.github.lakie.treadmill.console.route.RouteInclinePort
import io.github.lakie.treadmill.console.route.RouteLibrary
import io.github.lakie.treadmill.console.route.RouteProfile
import io.github.lakie.treadmill.console.route.RouteRecord
import io.github.lakie.treadmill.console.route.RouteRunTracker
import io.github.lakie.treadmill.console.route.RouteSidecar
import io.github.lakie.treadmill.console.route.RouteStatus
import io.github.lakie.treadmill.console.route.TrackParseResult
import io.github.lakie.treadmill.console.route.TrackParser
import io.github.lakie.treadmill.export.SqlDb
import io.github.lakie.treadmill.export.SqlRow
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/** Маршрут, готовий до запуску: файли, профіль висот, сайдкар. */
data class LoadedRoute(val files: RouteFiles, val profile: RouteProfile, val sidecar: RouteSidecar) {
    val title: String get() = sidecar.title ?: files.baseName
    val videoOffsetMs: Long get() = (sidecar.videoOffsetSec * 1000).toLong()
}

/** Рядок списку «Маршрути»: або завантажений маршрут, або причина, чому файл не підходить. */
data class RouteEntry(val files: RouteFiles, val route: LoadedRoute?, val problem: String?)

/**
 * Віртуальні маршрути в `:app` (docs/dev/virtual-routes.md): пошук `Routes/` на носіях, розбір
 * треків у фоні, рушій нахилу (роль PROGRAM, лише SET_INCLINE), запис в історію, події для голосу.
 *
 * **Жодних команд швидкості й жодного STOP**: порт рушія має лише `setIncline` і `release`.
 */
class RouteRuntime internal constructor(db: ConsoleDb, port: RouteInclinePort, limits: () -> ProfileLimits) {
    val engine = RouteEngine(port, limits)
    private val limits = limits
    private val tracker = RouteRunTracker()
    private val store = RouteHistoryStore(RouteSqlDb(db))
    private val detector = RouteEventDetector()
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    /** Підписка голосового тренера (події «підйом попереду», «кінець маршруту»). */
    val routeEvents = CopyOnWriteArrayList<(RouteEvent) -> Unit>()

    val status: RouteStatus get() = engine.status

    /** Маршрут, який зараз іде або щойно закінчився (для екрана: профіль і відео). */
    var current: LoadedRoute? = null
        private set

    /** Останній перелік; null — ще не шукали. */
    @Volatile
    var entries: List<RouteEntry>? = null
        private set

    /** Розібрані треки за шляхом і часом зміни: повторне сканування не розбирає їх знову. */
    private val cache = HashMap<String, Pair<Long, RouteEntry>>()

    /** Шукати маршрути у фоні; [done] — у головному потоці. */
    fun scan(done: (List<RouteEntry>) -> Unit) {
        io.execute {
            val list = try {
                scanBlocking()
            } catch (e: RuntimeException) {
                Log.w(TAG, "пошук маршрутів", e)
                emptyList()
            }
            entries = list
            main.post { done(list) }
        }
    }

    private fun scanBlocking(): List<RouteEntry> {
        val roots = LinkedHashSet<String>()
        UsbVolumes.readable.forEach { roots += it.path }
        @Suppress("DEPRECATION")
        Environment.getExternalStorageDirectory()?.path?.let { roots += it }
        val files = roots.flatMap { root ->
            val dir = File(root, RouteLibrary.FOLDER)
            (dir.listFiles() ?: emptyArray()).filter { it.isFile }.map { it.path }
        }
        return RouteLibrary.pair(files).map { f ->
            val modified = File(f.track).lastModified()
            synchronized(cache) { cache[f.track]?.takeIf { it.first == modified && it.second.files == f }?.second }
                ?: load(f).also { e -> synchronized(cache) { cache[f.track] = modified to e } }
        }
    }

    private fun load(f: RouteFiles): RouteEntry {
        val trackFile = File(f.track)
        if (trackFile.length() > MAX_TRACK_BYTES) return RouteEntry(f, null, "Файл треку завеликий (понад 16 МБ)")
        val text = try {
            trackFile.readText(Charsets.UTF_8)
        } catch (e: java.io.IOException) {
            return RouteEntry(f, null, "Не вдалося прочитати трек")
        }
        val raw = when (val r = TrackParser.parse(text, f.format)) {
            is TrackParseResult.Ok -> r.track
            is TrackParseResult.Failed -> return RouteEntry(f, null, r.reason)
        }
        val profile = when (val b = RouteProfile.build(raw)) {
            is RouteBuild.Ok -> b.profile
            is RouteBuild.Failed -> return RouteEntry(f, null, b.reason)
        }
        val sidecar = f.sidecar?.let { path ->
            try {
                File(path).takeIf { it.length() <= RouteSidecar.MAX_CHARS }?.readText(Charsets.UTF_8)?.let(RouteSidecar::parse)
            } catch (e: java.io.IOException) {
                null
            }
        } ?: RouteSidecar(title = raw.name?.takeIf { it.isNotBlank() }?.take(RouteSidecar.MAX_TITLE))
        return RouteEntry(f, LoadedRoute(f, profile, sidecar), null)
    }

    /** Почати маршрут (дотик людини перевірено в [ConsoleRuntime.startRoute]). Команд доріжці тут немає. */
    fun begin(r: LoadedRoute, controlIncline: Boolean): Int {
        val code = engine.begin(r.files.id, r.title, r.profile, controlIncline)
        if (code == ProgramEngine.RESULT_OK) {
            current = r
            tracker.begin(r.files.id, r.title, r.profile, 0.0)
            tracker.onStatus(engine.status)
        }
        return code
    }

    /** Кожен кадр — після [SessionRecorder.onTelemetry]: дистанція сесії веде маршрут. */
    fun onFrame(t: Telemetry, recorder: SessionRecorder) {
        engine.onTelemetry(t, recorder.distanceMeters)
        val s = engine.status
        tracker.onStatus(s)
        val events = detector.onStatus(s, limits().maxInclinePercent)
        for (e in events) routeEvents.forEach { l -> runCatching { l(e) } }
    }

    /** Кінець сесії: запис для історії (null — маршруту в цій сесії не було). */
    fun onFinished(): ((Long) -> RouteRecord)? = tracker.complete()

    /** У фоновому потоці, після збереження тренування. */
    fun save(workoutId: Long, build: (Long) -> RouteRecord) {
        try {
            store.save(build(workoutId))
        } catch (e: RuntimeException) {
            Log.w(TAG, "запис маршруту", e)
        }
    }

    /** Для історії й TCX: чи це був маршрут. */
    fun record(workoutId: Long): RouteRecord? = runCatching { store.get(workoutId) }.getOrNull()

    /** Нотатка TCX (`Activity/Notes`): «Віртуальний маршрут …, без GPS». */
    fun notes(workoutId: Long): String? = record(workoutId)?.notes()

    fun forProfile(profileId: Long): Map<Long, RouteRecord> = runCatching { store.forProfile(profileId) }.getOrDefault(emptyMap())

    /** Маршрут закрито на екрані — забути файли (рушій уже в IDLE). */
    fun forget() {
        if (!engine.status.active) current = null
    }

    private companion object {
        const val TAG = "Routes"

        /** Трек читається в пам'ять цілком: 16 МБ ≈ кілька діб запису з кроком 1 с, більше не треба. */
        const val MAX_TRACK_BYTES = 16L * 1024 * 1024
    }
}

/** [SqlDb] поверх [ConsoleDb]: база відкривається на першому зверненні (не в головному потоці). */
private class RouteSqlDb(private val helper: ConsoleDb) : SqlDb {
    private fun db() = AndroidSqlDb(helper.writableDatabase)

    override fun exec(sql: String, args: List<Any?>) = db().exec(sql, args)

    override fun execBatch(sql: String, rows: List<List<Any?>>) = db().execBatch(sql, rows)

    override fun <T> inTransaction(block: () -> T): T = db().inTransaction(block)

    override fun <T> query(sql: String, args: List<String>, row: (SqlRow) -> T): List<T> = db().query(sql, args, row)
}
