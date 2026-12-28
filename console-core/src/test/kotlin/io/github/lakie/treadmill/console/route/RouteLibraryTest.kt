package io.github.lakie.treadmill.console.route

import io.github.lakie.treadmill.console.route.RouteFixtures.hill
import io.github.lakie.treadmill.console.route.RouteFixtures.profile
import io.github.lakie.treadmill.console.route.RouteFixtures.track
import io.github.lakie.treadmill.export.HistorySchema
import io.github.lakie.treadmill.export.SqlDb
import io.github.lakie.treadmill.export.SqlRow
import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RouteLibraryTest {
    // ------------------------------------------------------------ Пари файлів

    @Test
    fun `video and track are paired by name, case-insensitive, sidecar and cover optional`() {
        val r = RouteLibrary.pair(
            listOf(
                "/mnt/usb/Routes/Говерла.MP4", "/mnt/usb/Routes/говерла.gpx", "/mnt/usb/Routes/Говерла.json", "/mnt/usb/Routes/Говерла.jpg",
                "/mnt/usb/Routes/Park.tcx", "/mnt/usb/Routes/Park.gpx", "/mnt/usb/Routes/Park.mkv",
                "/mnt/usb/Routes/OnlyVideo.mp4",
                "/mnt/usb/Routes/._Говерла.gpx", "/mnt/usb/Routes/notes.txt", "/mnt/usb/Routes/noext",
                "/mnt/usb/Routes/Lviv.gpx",
            ),
        )
        assertEquals(listOf("Lviv", "Park", "Говерла"), r.map { it.baseName })
        val h = r.first { it.baseName == "Говерла" }
        assertEquals("/mnt/usb/Routes/говерла.gpx", h.track)
        assertEquals("/mnt/usb/Routes/Говерла.MP4", h.video)
        assertEquals("/mnt/usb/Routes/Говерла.json", h.sidecar)
        assertEquals("/mnt/usb/Routes/Говерла.jpg", h.cover)
        assertEquals("route:Говерла", h.id)
        val p = r.first { it.baseName == "Park" }
        assertEquals(TrackFormat.GPX, p.format, "GPX надійніший за TCX")
        assertEquals("/mnt/usb/Routes/Park.mkv", p.video)
        assertNull(r.first { it.baseName == "Lviv" }.video, "трек без відео — маршрут лише з нахилом")
    }

    @Test
    fun `sidecar json - fields, garbage, wrong types, huge offsets`() {
        assertEquals(
            RouteSidecar("Карпати", "Підйом на\nГоверлу", 12.5),
            RouteSidecar.parse("""{"title":"Карпати","description":"Підйом на\nГоверлу","videoOffsetSec":12.5,"extra":{"a":[1,2,{"b":null}]},"ok":true}"""),
        )
        assertEquals(-30.0, RouteSidecar.parse("""{"videoOffsetSec": -3e1}""")!!.videoOffsetSec)
        assertEquals(RouteSidecar(), RouteSidecar.parse("""{"title": 5, "videoOffsetSec": "12"}"""))
        assertEquals(0.0, RouteSidecar.parse("""{"videoOffsetSec": 1e12}""")!!.videoOffsetSec)
        assertEquals("\u0418", RouteSidecar.parse("""{"title":"\u0418"}""")!!.title)
        for (bad in listOf("", "[]", "{", """{"a":}""", """{"a":1,}""", "null", """{"a":"x"} trailing""", """{"t":"\uZZZZ"}""")) {
            assertNull(RouteSidecar.parse(bad), bad)
        }
        assertNull(RouteSidecar.parse("[".repeat(100) + "]".repeat(100)))
        assertNull(RouteSidecar.parse("{\"title\":\"" + "x".repeat(RouteSidecar.MAX_CHARS) + "\"}"))
        assertEquals(120, RouteSidecar.parse("{\"title\":\"" + "й".repeat(500) + "\"}")!!.title!!.length)
    }

    // ------------------------------------------------------------ Події для голосу

    @Test
    fun `climb ahead is announced once, the end once`() {
        val p = profile(track(2_000.0, elevation = hill(6.0)))
        val d = RouteEventDetector()
        val seen = ArrayList<RouteEvent>()
        var x = 0.0
        while (x < 2_000) {
            seen += d.onStatus(status(p, x, RoutePhase.RUNNING), limitPercent = 4)
            x += 2.5
        }
        seen += d.onStatus(status(p, 2_000.0, RoutePhase.FINISHED), 4)
        seen += d.onStatus(status(p, 2_000.0, RoutePhase.FINISHED), 4)
        val climbs = seen.filterIsInstance<RouteEvent.ClimbAhead>()
        assertEquals(1, climbs.size, "$seen")
        assertEquals(6, climbs[0].peakIncline)
        assertEquals(4, climbs[0].clippedTo)
        assertTrue(climbs[0].inMeters in 200..250)
        assertTrue(climbs[0].uk.startsWith("Попереду підйом 6 % через"))
        assertEquals(1, seen.count { it == RouteEvent.Finished })
    }

    private fun status(p: RouteProfile, at: Double, phase: RoutePhase, id: String = "route:x") = RouteStatus(
        phase, id, "x", at, p.totalMeters, 0, 0, false, null, null, true,
        if (phase == RoutePhase.RUNNING) p.climbAhead(at) else null, 0.0,
    )

    // ------------------------------------------------------------ Історія

    @Test
    fun `run tracker builds the record - covered distance, ascent of the route, clipped share`() {
        val p = profile(track(2_000.0, elevation = hill(5.0)))
        val t = RouteRunTracker()
        assertNull(t.complete())
        t.begin("route:h", "Пагорб", p, startAtMeters = 0.0)
        t.onStatus(status(p, 1_000.0, RoutePhase.RUNNING, "route:h").copy(clippedMeters = 250.0))
        t.onStatus(RouteStatus.NONE)
        val r = assertNotNull(t.complete())(42)
        assertEquals(RouteRecord(42, "route:h", "Пагорб", 1_000, 2_000, 20, 25, true), r)
        assertFalse(r.finished)
        assertEquals("маршрут «Пагорб»", r.label)
        assertTrue(r.notes().contains("Віртуальний маршрут «Пагорб» на доріжці (без GPS): 1,0 км з 2,0 км"), r.notes())
        assertTrue(r.notes().contains("обрізано лімітом профілю на 25 %"))
        assertNull(t.complete(), "запис віддається один раз")

        t.begin("route:h", "Пагорб", p, startAtMeters = 1_500.0)
        t.onStatus(status(p, 2_000.0, RoutePhase.FINISHED, "route:h"))
        val tail = assertNotNull(t.complete())(43)
        assertTrue(tail.finished)
        assertEquals(0, tail.ascentMeters)
        assertFalse(tail.notes().contains(" з "))
    }

    @Test
    fun `history store - save, read, cascade delete, idempotent table`() {
        val c = DriverManager.getConnection("jdbc:sqlite::memory:")
        val db = object : SqlDb {
            override fun exec(sql: String, args: List<Any?>) {
                c.prepareStatement(sql).use { st ->
                    args.forEachIndexed { i, a -> st.setObject(i + 1, a) }
                    st.execute()
                }
            }

            override fun execBatch(sql: String, rows: List<List<Any?>>) = rows.forEach { exec(sql, it) }
            override fun <T> inTransaction(block: () -> T): T = block()
            override fun <T> query(sql: String, args: List<String>, row: (SqlRow) -> T): List<T> = c.prepareStatement(sql).use { st ->
                args.forEachIndexed { i, a -> st.setString(i + 1, a) }
                st.executeQuery().use { rs ->
                    val r = object : SqlRow {
                        override fun isNull(column: Int) = rs.getObject(column + 1) == null
                        override fun long(column: Int) = rs.getLong(column + 1)
                        override fun string(column: Int): String? = rs.getString(column + 1)
                    }
                    buildList { while (rs.next()) add(row(r)) }
                }
            }
        }
        try {
            db.exec("PRAGMA foreign_keys = ON")
            HistorySchema.create(db)
            val store = RouteHistoryStore(db)
            store.ensureTable()
            store.ensureTable()
            db.exec("INSERT INTO profile (name) VALUES ('Аня')")
            db.exec("INSERT INTO workout (profile_id, started_at, duration_s, distance_m, calories, avg_speed_tenths, elevation_m, zones, samples) VALUES (1, 1, 600, 1000, 50, 60, 0, '0,0,0,0,0', '')")
            val id = db.query("SELECT max(id) FROM workout") { it.long(0) }.single()
            val rec = RouteRecord(id, "route:h", "Пагорб", 1_000, 2_000, 20, 25, true)
            store.save(rec)
            assertEquals(rec, store.get(id))
            assertEquals(mapOf(id to rec), store.forProfile(1))
            assertEquals(emptyMap(), store.forProfile(2))
            db.exec("DELETE FROM workout WHERE id = ?", listOf(id))
            assertNull(store.get(id))
        } finally {
            c.close()
        }
    }

    @Test
    fun `failed builds explain themselves`() {
        assertIs<RouteBuild.Failed>(RouteProfile.build(track(10.0)))
    }
}
