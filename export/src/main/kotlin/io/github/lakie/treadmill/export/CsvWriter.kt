package io.github.lakie.treadmill.export

/**
 * CSV за RFC 4180: роздільник — кома, рядки — CRLF, десятковий роздільник — крапка (незалежно від
 * локалі), час — UTC (ISO 8601) і секунди від старту. Одна строка на семпл (1 Гц).
 * Порожній `heart_rate_bpm` — пульсу не було. Дистанція — як у [ExportSession.samplesWithDistance].
 */
public object CsvWriter {
    public val HEADER: List<String> = listOf("elapsed_s", "time_utc", "speed_kmh", "incline_percent", "heart_rate_bpm", "distance_m")
    private const val EOL = "\r\n"

    public fun write(session: ExportSession): String = buildString { write(session, this) }

    public fun write(session: ExportSession, out: Appendable) {
        out.append(HEADER.joinToString(",")).append(EOL)
        for (p in session.samplesWithDistance()) {
            val s = p.sample
            out.append(s.elapsedSeconds.toString()).append(',')
                .append(ExportText.isoUtc(session.startedAtMillis + s.elapsedSeconds * 1000L)).append(',')
                .append(ExportText.fixed(s.speedTenthsKmh / 10.0, 1)).append(',')
                .append(s.inclinePercent.toString()).append(',')
                .append(if (s.heartRateBpm > 0) s.heartRateBpm.toString() else "").append(',')
                .append(ExportText.fixed(p.distanceMeters, 1)).append(EOL)
        }
    }
}

/** Формати файлу. GPX не робимо: без координат він малокорисний. FIT — див. docs/dev/export.md. */
public enum class ExportFormat(public val extension: String, public val mimeType: String) {
    TCX("tcx", "application/vnd.garmin.tcx+xml"),
    CSV("csv", "text/csv"),
    ;

    public fun render(session: ExportSession): String = when (this) {
        TCX -> TcxWriter.write(session)
        CSV -> CsvWriter.write(session)
    }

    public companion object {
        /** Ім'я файлу з місцевим часом старту: `treadmill-2026-12-27_0730.tcx`. Лише ASCII. */
        public fun fileName(session: ExportSession, utcOffsetMillis: Int, format: ExportFormat): String =
            "treadmill-" + ExportText.localStamp(session.startedAtMillis, utcOffsetMillis) + "." + format.extension

        /** Ім'я безпечне для каталогу експорту: лише `[A-Za-z0-9._-]`, без `..` і шляху. */
        public fun isSafeFileName(name: String): Boolean =
            name.length in 1..128 && name.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '.' || it == '_' || it == '-' } &&
                !name.startsWith(".") && ".." !in name
    }
}
