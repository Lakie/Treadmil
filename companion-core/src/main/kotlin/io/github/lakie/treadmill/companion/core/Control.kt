package io.github.lakie.treadmill.companion.core

/** Control protocol v1 (companion/PROTOCOL.md §2): encoding of client lines, parsing of server lines. */
public enum class AudioRoute(public val wire: String) {
    /** Sound in the stream, played by the console (default; Pi falls back to it on link loss). */
    CONSOLE("console"),

    /** Sound from the companion's own Bluetooth output; the console stays silent. */
    COMPANION_BT("companion_bt"),
    ;

    public companion object {
        public fun fromWire(s: String?): AudioRoute? = entries.firstOrNull { it.wire == s }
    }
}

public enum class CompanionKey(public val wire: String) { BACK("back"), FORWARD("forward"), RELOAD("reload"), HOME("home") }

/** One finger: [id] is the Android pointer id, [x]/[y] are normalised to 0..[ControlCodec.NORM_MAX]. */
public data class TouchPointer(val id: Int, val x: Int, val y: Int)

public sealed class ServerMessage {
    public data class Hello(
        val version: Int,
        val server: String,
        val screenWidth: Int,
        val screenHeight: Int,
        val streamPort: Int,
        val audioCodec: String,
        val route: AudioRoute,
        val btAvailable: Boolean,
    ) : ServerMessage()

    public data class Pong(val id: Long) : ServerMessage()

    public data class Ack(val id: Long, val ok: Boolean, val error: String?, val route: AudioRoute?) : ServerMessage()

    public data class State(val route: AudioRoute, val btAvailable: Boolean) : ServerMessage()

    public data class Error(val code: String, val detail: String?, val id: Long?) : ServerMessage()

    /** A message type this client does not know (allowed within version 1). */
    public data class Unknown(val type: String) : ServerMessage()
}

public object ControlCodec {
    public const val VERSION: Int = 1
    public const val NORM_MAX: Int = 65535
    public const val MAX_LINE_BYTES: Int = 4096
    public const val MAX_POINTERS: Int = 10

    public class BadMessage(message: String) : Exception(message)

    private fun line(map: Map<String, Any?>): String = Json.write(map) + "\n"

    /** [token] = pairing token from the Pi's /etc/companion/companion.conf (COMPANION_TOKEN). */
    public fun hello(client: String, token: String = ""): String =
        line(mapOf("t" to "hello", "v" to VERSION, "client" to client, "token" to token))

    public fun ping(id: Long): String = line(mapOf("t" to "ping", "id" to id))

    /** Full set of pointers currently down; empty list = all fingers lifted. Extra pointers are cut. */
    public fun touch(pointers: List<TouchPointer>): String {
        val p = pointers.take(MAX_POINTERS).map {
            listOf(it.id.coerceIn(0, 255), it.x.coerceIn(0, NORM_MAX), it.y.coerceIn(0, NORM_MAX))
        }
        return line(mapOf("t" to "touch", "p" to p))
    }

    public fun audioRoute(id: Long, route: AudioRoute): String = line(mapOf("t" to "audio.route", "id" to id, "route" to route.wire))

    public fun audioVolume(id: Long, level: Int): String =
        line(mapOf("t" to "audio.volume", "id" to id, "level" to level.coerceIn(0, 100)))

    public fun url(id: Long, url: String): String {
        require(url.startsWith("http://") || url.startsWith("https://")) { "only http(s) URLs" }
        return line(mapOf("t" to "url", "id" to id, "url" to url))
    }

    public fun key(id: Long, key: CompanionKey): String = line(mapOf("t" to "key", "id" to id, "key" to key.wire))

    public fun parseServer(line: String): ServerMessage {
        val obj = try {
            Json.parse(line)
        } catch (e: Json.ParseException) {
            throw BadMessage("bad JSON: ${e.message}")
        } as? Map<*, *> ?: throw BadMessage("not an object")
        val type = obj["t"] as? String ?: throw BadMessage("no type")
        return when (type) {
            "hello" -> {
                val screen = obj["screen"] as? Map<*, *> ?: emptyMap<String, Any>()
                val stream = obj["stream"] as? Map<*, *> ?: emptyMap<String, Any>()
                val audio = obj["audio"] as? Map<*, *> ?: emptyMap<String, Any>()
                ServerMessage.Hello(
                    version = long(obj, "v")?.coerceIn(0L, Int.MAX_VALUE.toLong())?.toInt() ?: throw BadMessage("hello without v"),
                    server = obj["server"] as? String ?: "",
                    screenWidth = long(screen, "w")?.coerceIn(0L, 16384L)?.toInt() ?: 0,
                    screenHeight = long(screen, "h")?.coerceIn(0L, 16384L)?.toInt() ?: 0,
                    // 0 = not given (the console uses its configured port); anything else must be a port.
                    streamPort = (long(stream, "port") ?: 0L).also {
                        if (it !in 0L..65535L) throw BadMessage("bad stream port $it")
                    }.toInt(),
                    audioCodec = stream["audio"] as? String ?: "",
                    route = AudioRoute.fromWire(audio["route"] as? String) ?: AudioRoute.CONSOLE,
                    btAvailable = audio["bt"] == true,
                )
            }
            "pong" -> ServerMessage.Pong(long(obj, "id") ?: throw BadMessage("pong without id"))
            "ack" -> ServerMessage.Ack(
                id = long(obj, "id") ?: throw BadMessage("ack without id"),
                ok = obj["ok"] == true,
                error = obj["error"] as? String,
                route = AudioRoute.fromWire(obj["route"] as? String),
            )
            "state" -> {
                val audio = obj["audio"] as? Map<*, *> ?: throw BadMessage("state without audio")
                ServerMessage.State(
                    AudioRoute.fromWire(audio["route"] as? String) ?: throw BadMessage("bad route"),
                    audio["bt"] == true,
                )
            }
            "error" -> ServerMessage.Error(obj["code"] as? String ?: "unknown", obj["detail"] as? String, long(obj, "id"))
            else -> ServerMessage.Unknown(type)
        }
    }

    private fun long(m: Map<*, *>, key: String): Long? = when (val v = m[key]) {
        is Long -> v
        is Double -> if (v == Math.rint(v)) v.toLong() else null
        else -> null
    }
}
