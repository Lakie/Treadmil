package io.github.lakie.treadmill.console

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class FormatTest {
    @Test
    fun `numbers use a decimal comma and the spec time formats`() {
        assertEquals("6,0", Format.speed(60))
        assertEquals("0,3", Format.speed(3))
        assertEquals("1,87", Format.distanceKm(1874))
        assertEquals("0,05", Format.distanceKm(50))
        assertEquals("18:42", Format.duration(1122))
        assertEquals("1:02:05", Format.duration(3725))
        assertEquals("00:00", Format.duration(0))
        assertEquals("10:00", Format.pace(60))
        assertEquals("—", Format.pace(0))
        assertEquals("—", Format.heartRate(0))
    }

    @Test
    fun `heart zones by percent of max and max heart rate by age`() {
        assertEquals(187, HeartZones.maxHeartRate(30))
        assertEquals(175, HeartZones.maxHeartRate(30, override = 175))
        assertEquals(HeartZones.DEFAULT_MAX_HR, HeartZones.maxHeartRate(null))
        assertNull(HeartZones.zoneOf(0, 190))
        assertEquals(1, HeartZones.zoneOf(100, 190)?.number)
        assertEquals(3, HeartZones.zoneOf(140, 190)?.number)
        assertEquals(5, HeartZones.zoneOf(180, 190)?.number)
    }

    @Test
    fun `launcher tiles parse from config and reject non-https urls`() {
        val tiles = LauncherTile.parse(
            listOf(
                "# коментар",
                "youtube|YouTube|com.android.chrome|https://m.youtube.com|у Chrome · може не працювати",
                "netflix|Netflix|com.netflix.mediaclient",
                "evil|Evil|com.x|intent://boom",
                "all_apps|Усі застосунки",
                "",
            ),
        )
        assertEquals(listOf("youtube", "netflix", "all_apps"), tiles.map { it.id })
        assertEquals("https://m.youtube.com", tiles[0].url)
        assertEquals("у Chrome · може не працювати", tiles[0].note)
        assertNull(tiles[1].url)
        assertEquals(true, tiles[2].isAllApps)
    }

    @Test
    fun `greeting by hour`() {
        assertEquals("Доброго ранку", Greeting.forHour(7))
        assertEquals("Доброї ночі", Greeting.forHour(1))
        assertEquals("Добрий вечір", Greeting.forHour(20))
    }

    @Test
    fun `companion window state`() {
        assertEquals(CompanionUi.DISABLED, CompanionLogic.state(false, true, CompanionLink.CONNECTED, true))
        assertEquals(CompanionUi.NOT_CONNECTED, CompanionLogic.state(true, false, null, false))
        assertEquals(CompanionUi.CONNECTING, CompanionLogic.state(true, true, CompanionLink.CONNECTING, false))
        assertEquals(CompanionUi.NO_SIGNAL, CompanionLogic.state(true, true, CompanionLink.CONNECTED, false))
        assertEquals(CompanionUi.STREAMING, CompanionLogic.state(true, true, CompanionLink.CONNECTED, true))
    }

    @Test
    fun `graph data is downsampled and normalised`() {
        val samples = (0 until 1000).map { Sample(it, if (it < 500) 50 else 100, 3, 0) }
        val g = GraphData.build(samples, maxPoints = 100)
        assertEquals(true, g.speed.size <= 101)
        assertEquals(1f, g.speed.last())
        assertEquals(true, g.incline.all { it in 0f..1f })
    }

    @Test
    fun `samples round-trip through the db codec and junk is skipped`() {
        val s = listOf(Sample(1, 60, 3, 0), Sample(2, 61, 3, 140))
        assertEquals(s, SampleCodec.decode(SampleCodec.encode(s)))
        assertEquals(emptyList(), SampleCodec.decode(""))
        assertEquals(listOf(Sample(1, 2, 3, 4)), SampleCodec.decode("1:2:3:4;x:1;5:5"))
    }
}
