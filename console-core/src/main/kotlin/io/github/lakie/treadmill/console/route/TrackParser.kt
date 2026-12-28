package io.github.lakie.treadmill.console.route

/**
 * Точка треку як у файлі. Позиція — або [lat]/[lon], або (TCX з годинника без GPS) [distanceMeters].
 * Висота й час — необов'язкові.
 */
public data class TrackPoint(
    val lat: Double?,
    val lon: Double?,
    val elevationMeters: Double?,
    val timeMillis: Long?,
    /** Дистанція від початку з самого файлу (TCX `DistanceMeters`), якщо є. */
    val distanceMeters: Double? = null,
) {
    val hasPosition: Boolean get() = lat != null && lon != null
}

public enum class TrackFormat(public val extension: String) { GPX("gpx"), TCX("tcx") }

/** Розібраний файл треку: точки й зауваження для людини. */
public data class RawTrack(
    val format: TrackFormat,
    val points: List<TrackPoint>,
    /** `<name>` треку, якщо є. */
    val name: String?,
    /** Файл обірвано посередині: точки до обриву взято. */
    val truncated: Boolean,
    /** Точки з неможливими координатами, висотою чи часом — відкинуто чи очищено. */
    val rejected: Int,
)

public sealed class TrackParseResult {
    public data class Ok(val track: RawTrack) : TrackParseResult()
    public data class Failed(val reason: String) : TrackParseResult()
}

/**
 * Парсер GPX (`trkpt`, за відсутності — `rtept`: lat/lon/ele/time) і TCX (`Trackpoint`: Time,
 * Position, AltitudeMeters, DistanceMeters). Свій код, без GPL-залежностей. FIT (бінарний) — не
 * підтримується, див. docs/dev/virtual-routes.md.
 *
 * Захист: розмір тексту обмежує той, хто читає файл ([MAX_CHARS]); точок не більше [MAX_POINTS];
 * NaN, координати поза діапазоном, висота поза [MIN_ELEVATION]..[MAX_ELEVATION] і непарсований час
 * не валять розбір — точку відкидаємо або чистимо поле.
 */
public object TrackParser {
    /** ~64 МБ тексту — це години запису щосекунди; більше не читаємо. */
    public const val MAX_CHARS: Int = 64 * 1024 * 1024
    public const val MAX_POINTS: Int = 500_000
    public const val MIN_ELEVATION: Double = -500.0
    public const val MAX_ELEVATION: Double = 9_000.0

    public fun formatOf(fileName: String): TrackFormat? = when (fileName.substringAfterLast('.', "").lowercase()) {
        "gpx" -> TrackFormat.GPX
        "tcx" -> TrackFormat.TCX
        else -> null
    }

    public fun parse(text: CharSequence, format: TrackFormat): TrackParseResult {
        if (text.length > MAX_CHARS) return TrackParseResult.Failed("файл треку завеликий (понад ${MAX_CHARS / 1024 / 1024} МБ)")
        return when (format) {
            TrackFormat.GPX -> gpx(text)
            TrackFormat.TCX -> tcx(text)
        }
    }

    private fun gpx(text: CharSequence): TrackParseResult {
        val x = XmlScanner(text)
        val trk = ArrayList<TrackPoint>()
        val rte = ArrayList<TrackPoint>()
        var rejected = 0
        var sawRoot = false
        var name: String? = null
        var inPoint = false
        var pointTag = ""
        var lat: Double? = null
        var lon: Double? = null
        var ele: Double? = null
        var time: Long? = null
        var badField = false
        var field: String? = null
        val buf = StringBuilder()
        var nameDepth = false
        while (true) {
            val e = x.next() ?: break
            when (e) {
                is XmlScanner.Event.Start -> {
                    if (e.name == "gpx") sawRoot = true
                    when {
                        (e.name == "trkpt" || e.name == "rtept") && !inPoint -> {
                            pointTag = e.name
                            lat = coord(e.attrs["lat"], 90.0)
                            lon = coord(e.attrs["lon"], 180.0)
                            ele = null
                            time = null
                            badField = false
                            if (e.selfClosing) {
                                if (lat != null && lon != null) (if (pointTag == "trkpt") trk else rte) += TrackPoint(lat, lon, null, null) else rejected++
                            } else {
                                inPoint = true
                            }
                        }
                        inPoint && (e.name == "ele" || e.name == "time") && !e.selfClosing -> {
                            field = e.name
                            buf.setLength(0)
                        }
                        !inPoint && e.name == "name" && name == null && !e.selfClosing -> {
                            nameDepth = true
                            buf.setLength(0)
                        }
                    }
                }
                is XmlScanner.Event.Text -> if (field != null || nameDepth) buf.append(e.text)
                is XmlScanner.Event.End -> when {
                    field != null && e.name == field -> {
                        val v = buf.toString().trim()
                        if (field == "ele") {
                            ele = elevation(v)
                            if (ele == null && v.isNotEmpty()) badField = true
                        } else {
                            time = IsoTime.parseMillis(v)
                            if (time == null && v.isNotEmpty()) badField = true
                        }
                        field = null
                    }
                    nameDepth && e.name == "name" -> {
                        name = buf.toString().trim().takeIf { it.isNotEmpty() }?.take(MAX_NAME)
                        nameDepth = false
                    }
                    inPoint && e.name == pointTag -> {
                        inPoint = false
                        field = null
                        val la = lat
                        val lo = lon
                        if (la == null || lo == null) {
                            rejected++
                        } else {
                            if (badField) rejected++
                            (if (pointTag == "trkpt") trk else rte) += TrackPoint(la, lo, ele, time)
                        }
                        if (trk.size + rte.size >= MAX_POINTS) break
                    }
                }
            }
        }
        if (!sawRoot) return TrackParseResult.Failed("це не GPX: немає елемента <gpx>")
        val points = if (trk.isNotEmpty()) trk else rte
        if (points.size < 2) return TrackParseResult.Failed(if (x.truncated) "файл GPX обірвано до першої точки" else "у GPX менше двох точок треку")
        return TrackParseResult.Ok(RawTrack(TrackFormat.GPX, points, name, x.truncated, rejected))
    }

    private fun tcx(text: CharSequence): TrackParseResult {
        val x = XmlScanner(text)
        val points = ArrayList<TrackPoint>()
        var rejected = 0
        var sawRoot = false
        var inPoint = false
        var lat: Double? = null
        var lon: Double? = null
        var ele: Double? = null
        var time: Long? = null
        var dist: Double? = null
        var badField = false
        var field: String? = null
        val buf = StringBuilder()
        val fields = setOf("Time", "LatitudeDegrees", "LongitudeDegrees", "AltitudeMeters", "DistanceMeters")
        while (true) {
            val e = x.next() ?: break
            when (e) {
                is XmlScanner.Event.Start -> {
                    if (e.name == "TrainingCenterDatabase") sawRoot = true
                    if (e.name == "Trackpoint" && !e.selfClosing) {
                        inPoint = true
                        lat = null
                        lon = null
                        ele = null
                        time = null
                        dist = null
                        badField = false
                    } else if (inPoint && e.name in fields && !e.selfClosing) {
                        field = e.name
                        buf.setLength(0)
                    }
                }
                is XmlScanner.Event.Text -> if (field != null) buf.append(e.text)
                is XmlScanner.Event.End -> when {
                    field != null && e.name == field -> {
                        val v = buf.toString().trim()
                        when (field) {
                            "Time" -> time = IsoTime.parseMillis(v).also { if (it == null) badField = true }
                            "LatitudeDegrees" -> lat = coord(v, 90.0).also { if (it == null) badField = true }
                            "LongitudeDegrees" -> lon = coord(v, 180.0).also { if (it == null) badField = true }
                            "AltitudeMeters" -> ele = elevation(v).also { if (it == null) badField = true }
                            "DistanceMeters" -> dist = v.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 }.also { if (it == null) badField = true }
                        }
                        field = null
                    }
                    inPoint && e.name == "Trackpoint" -> {
                        inPoint = false
                        field = null
                        val positioned = lat != null && lon != null
                        if (!positioned && dist == null) {
                            rejected++
                        } else {
                            if (badField) rejected++
                            points += TrackPoint(if (positioned) lat else null, if (positioned) lon else null, ele, time, dist)
                        }
                        if (points.size >= MAX_POINTS) break
                    }
                }
            }
        }
        if (!sawRoot) return TrackParseResult.Failed("це не TCX: немає елемента <TrainingCenterDatabase>")
        if (points.size < 2) return TrackParseResult.Failed(if (x.truncated) "файл TCX обірвано до першої точки" else "у TCX менше двох точок треку")
        return TrackParseResult.Ok(RawTrack(TrackFormat.TCX, points, null, x.truncated, rejected))
    }

    private fun coord(v: String?, max: Double): Double? = v?.trim()?.toDoubleOrNull()?.takeIf { it.isFinite() && it >= -max && it <= max }

    private fun elevation(v: String): Double? = v.toDoubleOrNull()?.takeIf { it.isFinite() && it >= MIN_ELEVATION && it <= MAX_ELEVATION }

    private const val MAX_NAME = 120
}

/**
 * ISO 8601 / XML Schema `dateTime` → мс epoch (UTC): `2024-05-01T07:12:33Z`, з частками секунди і
 * зсувом `+03:00` / `+0300`. Без зсуву — UTC (так пишуть годинники й GoPro). `java.time` на API 23
 * немає, тож свій розбір. Неправильний рядок — null.
 */
public object IsoTime {
    private val re = Regex("""^(\d{4})-(\d{2})-(\d{2})[T ](\d{2}):(\d{2}):(\d{2})(?:[.,](\d{1,9}))?(Z|[+-]\d{2}(?::?\d{2})?)?$""")

    public fun parseMillis(s: String): Long? {
        val m = re.matchEntire(s.trim()) ?: return null
        val g = m.groupValues
        val year = g[1].toInt()
        val month = g[2].toInt()
        val day = g[3].toInt()
        val hour = g[4].toInt()
        val minute = g[5].toInt()
        val second = g[6].toInt()
        if (month !in 1..12 || day !in 1..daysIn(year, month) || hour > 23 || minute > 59 || second > 60) return null
        val frac = g[7]
        val millis = if (frac.isEmpty()) 0 else (frac + "00").substring(0, 3).toInt()
        val zone = g[8]
        val offsetMin = when {
            zone.isEmpty() || zone == "Z" -> 0
            else -> {
                val sign = if (zone[0] == '-') -1 else 1
                val digits = zone.substring(1).replace(":", "")
                val h = digits.substring(0, 2).toInt()
                val mm = if (digits.length >= 4) digits.substring(2, 4).toInt() else 0
                if (h > 14 || mm > 59) return null
                sign * (h * 60 + mm)
            }
        }
        val days = daysFromCivil(year, month, day)
        return ((days * 86_400L + hour * 3_600L + minute * 60L + second) - offsetMin * 60L) * 1_000L + millis
    }

    private fun daysIn(y: Int, m: Int): Int = when (m) {
        2 -> if ((y % 4 == 0 && y % 100 != 0) || y % 400 == 0) 29 else 28
        4, 6, 9, 11 -> 30
        else -> 31
    }

    /** Howard Hinnant, days_from_civil: дні від 1970-01-01. */
    private fun daysFromCivil(y0: Int, m: Int, d: Int): Long {
        val y = if (m <= 2) y0 - 1 else y0
        val era = (if (y >= 0) y else y - 399) / 400
        val yoe = y - era * 400
        val doy = (153 * (if (m > 2) m - 3 else m + 9) + 2) / 5 + d - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        return era * 146_097L + doe - 719_468L
    }
}
