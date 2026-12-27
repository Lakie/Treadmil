package io.github.lakie.treadmill.companion.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class ControlTest {
    @Test
    fun `client lines`() {
        assertEquals("{\"t\":\"hello\",\"v\":1,\"client\":\"r804\",\"token\":\"ab\"}\n", ControlCodec.hello("r804", "ab"))
        assertEquals("{\"t\":\"ping\",\"id\":5}\n", ControlCodec.ping(5))
        assertEquals(
            "{\"t\":\"touch\",\"p\":[[0,0,65535],[3,100,200]]}\n",
            ControlCodec.touch(listOf(TouchPointer(0, -5, 70000), TouchPointer(3, 100, 200))),
        )
        assertEquals("{\"t\":\"touch\",\"p\":[]}\n", ControlCodec.touch(emptyList()))
        assertEquals("{\"t\":\"audio.route\",\"id\":1,\"route\":\"companion_bt\"}\n", ControlCodec.audioRoute(1, AudioRoute.COMPANION_BT))
        assertEquals("{\"t\":\"audio.volume\",\"id\":2,\"level\":100}\n", ControlCodec.audioVolume(2, 150))
        assertEquals("{\"t\":\"key\",\"id\":3,\"key\":\"back\"}\n", ControlCodec.key(3, CompanionKey.BACK))
        assertEquals("{\"t\":\"url\",\"id\":4,\"url\":\"https://x/?a=\\\"b\\\"\"}\n", ControlCodec.url(4, "https://x/?a=\"b\""))
        assertFailsWith<IllegalArgumentException> { ControlCodec.url(5, "file:///etc/passwd") }
    }

    @Test
    fun `touch is limited to 10 pointers`() {
        val line = ControlCodec.touch((0 until 12).map { TouchPointer(it, 0, 0) })
        @Suppress("UNCHECKED_CAST")
        val p = (Json.parse(line.trim()) as Map<String, Any?>)["p"] as List<Any?>
        assertEquals(10, p.size)
    }

    @Test
    fun `server hello as the Pi sends it`() {
        val line = "{\"t\":\"hello\",\"v\":1,\"server\":\"treadmill-companion/1\",\"screen\":{\"w\":1280,\"h\":720}," +
            "\"stream\":{\"port\":5600,\"container\":\"mpegts\",\"video\":\"h264\",\"audio\":\"opus\"},\"audio\":{\"route\":\"console\",\"bt\":false}}"
        assertEquals(
            ServerMessage.Hello(1, "treadmill-companion/1", 1280, 720, 5600, "opus", AudioRoute.CONSOLE, false),
            ControlCodec.parseServer(line),
        )
    }

    @Test
    fun `server messages`() {
        assertEquals(ServerMessage.Pong(9), ControlCodec.parseServer("{\"t\":\"pong\",\"id\":9}"))
        assertEquals(
            ServerMessage.Ack(1, false, "no_bt_sink", AudioRoute.CONSOLE),
            ControlCodec.parseServer("{\"t\":\"ack\",\"id\":1,\"ok\":false,\"error\":\"no_bt_sink\",\"route\":\"console\"}"),
        )
        assertEquals(ServerMessage.Ack(2, true, null, null), ControlCodec.parseServer("{\"t\":\"ack\",\"id\":2,\"ok\":true}"))
        assertEquals(
            ServerMessage.State(AudioRoute.COMPANION_BT, true),
            ControlCodec.parseServer("{\"t\":\"state\",\"audio\":{\"route\":\"companion_bt\",\"bt\":true}}"),
        )
        assertEquals(
            ServerMessage.Error("unknown_type", "x", 3),
            ControlCodec.parseServer("{\"t\":\"error\",\"code\":\"unknown_type\",\"detail\":\"x\",\"id\":3}"),
        )
        assertEquals(ServerMessage.Unknown("future"), ControlCodec.parseServer("{\"t\":\"future\",\"x\":[1,{}]}"))
    }

    @Test
    fun `hello with an impossible stream port is rejected`() {
        for (port in listOf("-1", "65536", "99999999999")) {
            assertFailsWith<ControlCodec.BadMessage>(port) {
                ControlCodec.parseServer("{\"t\":\"hello\",\"v\":1,\"stream\":{\"port\":$port}}")
            }
        }
        assertEquals(0, (ControlCodec.parseServer("{\"t\":\"hello\",\"v\":1}") as ServerMessage.Hello).streamPort)
    }

    @Test
    fun `bad server lines`() {
        for (line in listOf("", "nope", "[1]", "{\"x\":1}", "{\"t\":\"pong\"}", "{\"t\":\"state\",\"audio\":{\"route\":\"hdmi\"}}")) {
            assertFailsWith<ControlCodec.BadMessage>(line) { ControlCodec.parseServer(line) }
        }
    }

    @Test
    fun `json round trip and escapes`() {
        val v = mapOf("a" to listOf(1L, -2L, 3.5, true, null), "s" to "é\"\\\n\u0001", "o" to emptyMap<String, Any>())
        assertEquals(v, Json.parse(Json.write(v)))
        assertEquals("{\"s\":\"\\u0001\"}", Json.write(mapOf("s" to "\u0001")))
        assertEquals("\u00e9", Json.parse("\"\\u00e9\""))
        assertEquals(1.0e3, Json.parse("1e3"))
        assertIs<Long>(Json.parse("12345678901"))
        for (bad in listOf("{", "[1,]", "{\"a\" 1}", "tru", "\"abc", "1 2", "{\"a\":01x}", "-")) {
            assertFailsWith<Json.ParseException>(bad) { Json.parse(bad) }
        }
        assertFailsWith<Json.ParseException> { Json.parse("[".repeat(100) + "]".repeat(100)) }
    }
}
