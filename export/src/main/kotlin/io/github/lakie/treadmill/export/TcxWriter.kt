package io.github.lakie.treadmill.export

/**
 * Garmin Training Center XML (TCX v2): одна активність `Running`, одне коло, трек без GPS.
 *
 * Порядок елементів — за схемою `TrainingCenterDatabasev2.xsd` (послідовності `xsd:sequence`):
 * - `Lap`: TotalTimeSeconds, DistanceMeters, MaximumSpeed, Calories, AverageHeartRateBpm,
 *   MaximumHeartRateBpm, Intensity, TriggerMethod, Track, Extensions;
 * - `Trackpoint`: Time, AltitudeMeters, DistanceMeters, HeartRateBpm, Extensions.
 *
 * Швидкість — у розширенні `ActivityExtension/v2` (`TPX/Speed`, `LX/AvgSpeed`, м/с): у базовій
 * схемі поля швидкості в точці немає. Нахилу в TCX немає зовсім; якщо [Options.virtualAltitude],
 * `AltitudeMeters` — накопичений підйом від нахилу (від 0 м), щоб сервіси показали набір висоти.
 * Пульс 0 («немає») не пишеться: у схемі `HeartRateBpm/Value` ≥ 1.
 *
 * Без персональних даних: ані ім'я профілю, ані вага, ані пристрій не пишуться.
 * [ExportSession.notes] — у `Activity/Notes` після кола (за схемою), обрізано до [MAX_NOTES].
 */
public object TcxWriter {
    public const val NS_TCX: String = "http://www.garmin.com/xmlschemas/TrainingCenterDatabase/v2"
    public const val NS_EXT: String = "http://www.garmin.com/xmlschemas/ActivityExtension/v2"
    private const val NS_XSI = "http://www.w3.org/2001/XMLSchema-instance"
    private const val SCHEMA_LOCATION = "$NS_TCX http://www.garmin.com/xmlschemas/TrainingCenterDatabasev2.xsd"

    /** У схемі `Calories` — unsignedShort, `Value` пульсу — unsignedByte. */
    private const val MAX_CALORIES = 65_535
    private const val MAX_HR = 255

    /** Довжина нотатки, після якої текст обрізається (сервіси показують кілька рядків). */
    public const val MAX_NOTES: Int = 1_000

    public data class Options(val virtualAltitude: Boolean = true)

    public fun write(session: ExportSession, options: Options = Options()): String = buildString { write(session, this, options) }

    public fun write(session: ExportSession, out: Appendable, options: Options = Options()) {
        val start = ExportText.isoUtc(session.startedAtMillis)
        val points = session.samplesWithDistance()
        out.append("""<?xml version="1.0" encoding="UTF-8"?>""").append('\n')
        out.append("""<TrainingCenterDatabase xmlns="$NS_TCX" xmlns:ns3="$NS_EXT" xmlns:xsi="$NS_XSI" xsi:schemaLocation="$SCHEMA_LOCATION">""").append('\n')
        out.append("  <Activities>\n")
        out.append("""    <Activity Sport="Running">""").append('\n')
        out.append("      <Id>").append(start).append("</Id>\n")
        out.append("""      <Lap StartTime="""").append(start).append("\">\n")
        out.append("        <TotalTimeSeconds>").append(session.durationSeconds.toString()).append("</TotalTimeSeconds>\n")
        out.append("        <DistanceMeters>").append(ExportText.fixed(session.distanceMeters.toDouble(), 1)).append("</DistanceMeters>\n")
        if (points.isNotEmpty()) {
            out.append("        <MaximumSpeed>").append(ExportText.fixed(session.maxSpeedMetersPerSecond(), 3)).append("</MaximumSpeed>\n")
        }
        out.append("        <Calories>").append(session.caloriesKcal.coerceAtMost(MAX_CALORIES).toString()).append("</Calories>\n")
        heartRate(out, "        ", "AverageHeartRateBpm", session.avgHeartRateBpm)
        heartRate(out, "        ", "MaximumHeartRateBpm", session.maxHeartRateBpm)
        out.append("        <Intensity>Active</Intensity>\n")
        out.append("        <TriggerMethod>Manual</TriggerMethod>\n")
        // У схемі Track — Trackpoint+ (хоча б одна точка), тож без семплів треку немає.
        if (points.isNotEmpty()) {
            out.append("        <Track>\n")
            var altitude = 0.0
            var prev: ExportSample? = null
            for (p in points) {
                val s = p.sample
                prev?.let { a ->
                    val dt = s.elapsedSeconds - a.elapsedSeconds
                    altitude += a.speedTenthsKmh / ExportSession.TENTHS_KMH_PER_MPS * dt * a.inclinePercent / 100.0
                }
                prev = s
                out.append("          <Trackpoint>\n")
                out.append("            <Time>").append(ExportText.isoUtc(session.startedAtMillis + s.elapsedSeconds * 1000L)).append("</Time>\n")
                if (options.virtualAltitude) out.append("            <AltitudeMeters>").append(ExportText.fixed(altitude, 1)).append("</AltitudeMeters>\n")
                out.append("            <DistanceMeters>").append(ExportText.fixed(p.distanceMeters, 1)).append("</DistanceMeters>\n")
                heartRate(out, "            ", "HeartRateBpm", s.heartRateBpm)
                out.append("            <Extensions><ns3:TPX><ns3:Speed>")
                    .append(ExportText.fixed(s.speedTenthsKmh / ExportSession.TENTHS_KMH_PER_MPS, 3))
                    .append("</ns3:Speed></ns3:TPX></Extensions>\n")
                out.append("          </Trackpoint>\n")
            }
            out.append("        </Track>\n")
        }
        val avgSpeed = if (session.durationSeconds > 0) session.distanceMeters.toDouble() / session.durationSeconds else 0.0
        out.append("        <Extensions><ns3:LX><ns3:AvgSpeed>").append(ExportText.fixed(avgSpeed, 3)).append("</ns3:AvgSpeed></ns3:LX></Extensions>\n")
        out.append("      </Lap>\n")
        session.notes?.let(::cleanNotes)?.let { out.append("      <Notes>").append(xmlText(it)).append("</Notes>\n") }
        out.append("    </Activity>\n")
        out.append("  </Activities>\n")
        out.append("</TrainingCenterDatabase>\n")
    }

    /** Без керівних символів, яких XML 1.0 не допускає; порожня — без елемента. */
    private fun cleanNotes(s: String): String? {
        val t = s.filter { it == '\n' || it == '\t' || (it >= ' ' && it != '\uFFFE' && it != '\uFFFF') }.trim()
        if (t.isEmpty()) return null
        if (t.length <= MAX_NOTES) return t
        val cut = if (Character.isHighSurrogate(t[MAX_NOTES - 1])) MAX_NOTES - 1 else MAX_NOTES
        return t.substring(0, cut)
    }

    private fun xmlText(s: String): String = buildString(s.length) {
        for (c in s) when (c) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            else -> append(c)
        }
    }

    private fun heartRate(out: Appendable, indent: String, tag: String, bpm: Int?) {
        if (bpm == null || bpm <= 0) return
        out.append(indent).append('<').append(tag).append("><Value>").append(bpm.coerceAtMost(MAX_HR).toString()).append("</Value></").append(tag).append(">\n")
    }
}
