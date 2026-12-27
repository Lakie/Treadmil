package io.github.lakie.treadmill.companion

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import io.github.lakie.treadmill.companion.core.AudioFormat
import io.github.lakie.treadmill.companion.core.AudioFrame
import io.github.lakie.treadmill.companion.core.AudioRoute
import io.github.lakie.treadmill.companion.core.AudioRouteController
import io.github.lakie.treadmill.companion.core.AvSync
import io.github.lakie.treadmill.companion.core.CompanionKey
import io.github.lakie.treadmill.companion.core.ControlCodec
import io.github.lakie.treadmill.companion.core.H264Config
import io.github.lakie.treadmill.companion.core.LinkHealth
import io.github.lakie.treadmill.companion.core.LinkState
import io.github.lakie.treadmill.companion.core.RateMeter
import io.github.lakie.treadmill.companion.core.ReconnectBackoff
import io.github.lakie.treadmill.companion.core.ServerMessage
import io.github.lakie.treadmill.companion.core.StreamDispatcher
import io.github.lakie.treadmill.companion.core.StreamSink
import io.github.lakie.treadmill.companion.core.TouchPointer
import io.github.lakie.treadmill.companion.core.TouchThrottle
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Connection to one companion: control channel + stream, decoders, automatic reconnect.
 *
 * Lifecycle: [start] once, [stop] when the central window no longer shows the companion.
 * All [Listener] callbacks arrive on the main thread. Every public method is thread-safe and
 * never blocks on the network (sends go through a queue).
 *
 * The treadmill link is not touched: losing the companion never stops the belt (ADR 0001, R1).
 */
public class CompanionSession(private val config: CompanionConfig) {
    public interface Listener {
        public fun onState(state: CompanionState) {}

        public fun onStats(stats: CompanionStats) {}
    }

    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<Listener>()
    private val sync = AvSync()
    private val video = VideoDecoder(sync)
    private val audio = AudioPlayer(sync, config.maxAudioBufferMs * 1000L)
    private val lock = Any()
    private val routes = AudioRouteController(config.audioRoute)
    private val health = LinkHealth()
    private val backoff = ReconnectBackoff()
    private val throttle = TouchThrottle()
    private val outbox = LinkedBlockingQueue<String>()
    private val nextId = AtomicLong(1)
    private val pingsSent = ConcurrentHashMap<Long, Long>()
    private val streamBytes = RateMeter()

    @Volatile
    private var running = false
    private var supervisor: Thread? = null

    @Volatile
    private var controlSocket: Socket? = null

    @Volatile
    private var streamSocket: Socket? = null

    @Volatile
    private var lastState: CompanionState? = null

    @Volatile
    private var videoWidth = 0

    @Volatile
    private var videoHeight = 0

    @Volatile
    private var btAvailable = false

    @Volatile
    private var rttMs = -1L

    private val dispatcher: StreamDispatcher = StreamDispatcher(object : StreamSink {
        override fun onVideoConfig(config: H264Config) {
            video.configure(config)
            if (config.width != videoWidth || config.height != videoHeight) {
                videoWidth = config.width
                videoHeight = config.height
                publishState(force = true)
            }
        }

        override fun onVideo(au: ByteArray, ptsUs: Long, keyFrame: Boolean) {
            // Called on the stream thread, which owns the dispatcher.
            if (!video.queue(au, ptsUs, keyFrame)) dispatcher.requestVideoResync()
        }

        override fun onAudioConfig(format: AudioFormat) = audio.configure(format)

        override fun onAudio(frame: AudioFrame) = audio.queue(frame)
    })

    @Volatile
    private var resyncRequested = false

    /** From any thread; the stream thread applies it before the next chunk. */
    private fun requestResync() {
        resyncRequested = true
    }

    public val state: CompanionState get() = lastState ?: buildState(LinkState.LOST)

    public fun addListener(l: Listener) {
        listeners += l
        val s = state
        main.post { l.onState(s) }
    }

    public fun removeListener(l: Listener) {
        listeners -= l
    }

    public fun start() {
        synchronized(lock) {
            if (running) return
            running = true
            supervisor = Thread(::supervise, "companion-session").also { it.start() }
        }
    }

    /** Disconnects and releases the decoders. The session can be started again. */
    public fun stop() {
        val t: Thread?
        synchronized(lock) {
            if (!running) return
            running = false
            t = supervisor
            supervisor = null
        }
        closeSockets()
        t?.interrupt()
        t?.join(2_000)
        video.release()
        audio.release()
    }

    /** Surface of the [CompanionView]'s SurfaceView; null when it is destroyed. */
    public fun setSurface(surface: Surface?) {
        video.setSurface(surface)
        if (surface != null) requestResync() // new decoder needs an IDR
    }

    /** User choice of the audio output (setting "Звук компаньйона"). */
    public fun setAudioRoute(route: AudioRoute) {
        val toSend = synchronized(lock) { routes.setDesired(route) }
        if (toSend != null) sendRoute(toSend)
        publishState(force = true)
    }

    /** Volume of the Pi's own output (only meaningful in [AudioRoute.COMPANION_BT]). */
    public fun setCompanionVolume(level: Int) {
        enqueue(ControlCodec.audioVolume(nextId.getAndIncrement(), level))
    }

    /** Opens an http(s) URL in the companion's browser. */
    public fun openUrl(url: String) {
        enqueue(ControlCodec.url(nextId.getAndIncrement(), url))
    }

    public fun sendKey(key: CompanionKey) {
        enqueue(ControlCodec.key(nextId.getAndIncrement(), key))
    }

    /** Full set of fingers on the picture (normalised); empty = all lifted. See [CompanionView]. */
    public fun sendTouch(pointers: List<TouchPointer>) {
        val frame = synchronized(throttle) { throttle.offer(pointers, SystemClock.uptimeMillis()) }
        if (frame != null) enqueue(ControlCodec.touch(frame))
    }

    // ---- internals ---------------------------------------------------------------------------

    private fun enqueue(line: String) {
        if (controlSocket != null) outbox.offer(line)
    }

    private fun sendRoute(route: AudioRoute) {
        val id = nextId.getAndIncrement()
        synchronized(lock) { routes.onRequestSent(id, route) }
        enqueue(ControlCodec.audioRoute(id, route))
    }

    private fun closeSockets() {
        listOf(controlSocket, streamSocket).forEach {
            try {
                it?.close()
            } catch (_: IOException) {
            }
        }
    }

    private fun supervise() {
        while (running) {
            try {
                runConnection()
            } catch (e: IOException) {
                Log.i(TAG, "companion link: ${e.message}")
            } catch (_: InterruptedException) {
                // stop()
            } finally {
                closeSockets()
                controlSocket = null
                streamSocket = null
                outbox.clear()
                synchronized(lock) {
                    routes.onDisconnected()
                    health.onDisconnected()
                }
                audio.enabled = false
                synchronized(throttle) { throttle.reset() }
                publishState(force = true)
            }
            if (!running) break
            try {
                Thread.sleep(backoff.nextDelayMs())
            } catch (_: InterruptedException) {
                break
            }
        }
    }

    private fun connect(port: Int, soTimeoutMs: Int): Socket = Socket().apply {
        tcpNoDelay = true
        soTimeout = soTimeoutMs
        connect(InetSocketAddress(config.host, port), config.connectTimeoutMs)
    }

    private fun runConnection() {
        val ctrl = connect(config.controlPort, CONTROL_POLL_MS)
        controlSocket = ctrl
        synchronized(lock) { health.onConnected(SystemClock.uptimeMillis()) }
        publishState(force = true)
        val writer = Thread({ writeLoop(ctrl.getOutputStream()) }, "companion-control-tx").also { it.start() }
        var streamThread: Thread? = null
        try {
            outbox.offer(ControlCodec.hello(config.clientName))
            val reader = LineReader(ctrl.getInputStream(), ControlCodec.MAX_LINE_BYTES)
            val hello = awaitHello(reader)
            backoff.reset()
            val routeToSend = synchronized(lock) {
                health.onServerLine(SystemClock.uptimeMillis())
                routes.onHello(hello.route).also { audio.enabled = routes.consolePlaybackEnabled }
            }
            btAvailable = hello.btAvailable
            if (routeToSend != null) sendRoute(routeToSend)
            publishState(force = true)

            val streamPort = if (hello.streamPort > 0) hello.streamPort else config.streamPort
            var streamError: IOException? = null
            streamThread = Thread({
                try {
                    readStream(streamPort)
                } catch (e: IOException) {
                    streamError = e
                }
            }, "companion-stream").also { it.start() }

            var nextPing = 0L
            var nextReport = 0L
            while (running) {
                val now = SystemClock.uptimeMillis()
                if (now >= nextPing) {
                    val id = nextId.getAndIncrement()
                    pingsSent[id] = now
                    outbox.offer(ControlCodec.ping(id))
                    nextPing = now + PING_PERIOD_MS
                }
                if (now >= nextReport) {
                    publishStats(now)
                    publishState(force = false)
                    nextReport = now + REPORT_PERIOD_MS
                }
                if (!streamThread.isAlive) throw streamError ?: IOException("stream ended")
                if (synchronized(lock) { health.state(now) } == LinkState.LOST) throw IOException("no answer from companion")
                val line = reader.readLine() ?: continue
                handle(line)
            }
        } finally {
            closeSockets()
            writer.interrupt()
            streamThread?.interrupt()
            streamThread?.join(1_000)
            writer.join(1_000)
        }
    }

    private fun awaitHello(reader: LineReader): ServerMessage.Hello {
        val deadline = SystemClock.uptimeMillis() + HELLO_TIMEOUT_MS
        while (SystemClock.uptimeMillis() < deadline) {
            val line = reader.readLine() ?: continue
            when (val msg = parse(line)) {
                is ServerMessage.Hello -> {
                    if (msg.version != ControlCodec.VERSION) throw IOException("companion protocol v${msg.version}")
                    return msg
                }
                is ServerMessage.Error -> throw IOException("companion refused: ${msg.code}")
                else -> {}
            }
        }
        throw IOException("no hello from companion")
    }

    private fun parse(line: String): ServerMessage? = try {
        ControlCodec.parseServer(line)
    } catch (e: ControlCodec.BadMessage) {
        Log.w(TAG, "bad line from companion: ${e.message}")
        null
    }

    private fun handle(line: String) {
        val now = SystemClock.uptimeMillis()
        synchronized(lock) { health.onServerLine(now) }
        when (val msg = parse(line)) {
            is ServerMessage.Pong -> pingsSent.remove(msg.id)?.let { rttMs = now - it }
            is ServerMessage.Ack -> {
                val routeChanged = synchronized(lock) {
                    routes.onAck(msg).also { audio.enabled = routes.consolePlaybackEnabled }
                }
                if (routeChanged) publishState(force = true)
            }
            is ServerMessage.State -> {
                btAvailable = msg.btAvailable
                synchronized(lock) {
                    routes.onState(msg.route)
                    audio.enabled = routes.consolePlaybackEnabled
                }
                publishState(force = true)
            }
            is ServerMessage.Error -> Log.w(TAG, "companion error: ${msg.code} ${msg.detail ?: ""}")
            else -> {}
        }
        if (pingsSent.size > 64) pingsSent.clear()
    }

    private fun writeLoop(out: OutputStream) {
        try {
            while (running) {
                val wait = synchronized(throttle) { throttle.delayUntilDueMs(SystemClock.uptimeMillis()) }
                val line = outbox.poll(if (wait < 0) 100 else wait, TimeUnit.MILLISECONDS)
                val due = synchronized(throttle) { throttle.poll(SystemClock.uptimeMillis()) }
                if (line != null) out.write(line.toByteArray(Charsets.UTF_8))
                if (due != null) out.write(ControlCodec.touch(due).toByteArray(Charsets.UTF_8))
                if (line != null || due != null) out.flush()
            }
        } catch (_: InterruptedException) {
        } catch (e: IOException) {
            Log.i(TAG, "control write: ${e.message}")
            closeSockets() // the reader notices and reconnects
        }
    }

    private fun readStream(port: Int) {
        val s = connect(port, STREAM_TIMEOUT_MS)
        streamSocket = s
        dispatcher.reset()
        val input = s.getInputStream()
        val buf = ByteArray(STREAM_CHUNK)
        while (running) {
            val n = input.read(buf)
            if (n < 0) throw IOException("stream closed by companion")
            synchronized(streamBytes) { streamBytes.add(SystemClock.uptimeMillis(), n.toLong()) }
            if (resyncRequested) {
                resyncRequested = false
                dispatcher.requestVideoResync()
            }
            dispatcher.feed(buf, 0, n)
        }
    }

    private fun buildState(link: LinkState): CompanionState = synchronized(lock) {
        CompanionState(
            link = link,
            videoWidth = videoWidth,
            videoHeight = videoHeight,
            audioRoute = routes.confirmed,
            desiredAudioRoute = routes.desired,
            audioError = routes.lastError,
            btAvailable = btAvailable,
        )
    }

    private fun publishState(force: Boolean) {
        val link = if (controlSocket == null) LinkState.LOST else synchronized(lock) { health.state(SystemClock.uptimeMillis()) }
        val s = buildState(link)
        if (!force && s == lastState) return
        lastState = s
        main.post { listeners.forEach { it.onState(s) } }
    }

    private fun publishStats(now: Long) {
        val stats = CompanionStats(
            renderedFps = video.renderedFps(System.nanoTime() / 1_000_000),
            streamKbps = synchronized(streamBytes) { streamBytes.perSecond(now) } * 8 / 1000,
            droppedVideoUnits = dispatcher.droppedVideoUnits,
            discontinuities = dispatcher.discontinuities,
            rttMs = rttMs,
            audioBufferedMs = audio.bufferedMs,
        )
        main.post { listeners.forEach { it.onStats(stats) } }
    }

    private companion object {
        const val TAG = "CompanionSession"
        const val CONTROL_POLL_MS = 50
        const val STREAM_TIMEOUT_MS = 3_000
        const val HELLO_TIMEOUT_MS = 3_000L
        const val PING_PERIOD_MS = 500L
        const val REPORT_PERIOD_MS = 1_000L
        const val STREAM_CHUNK = 64 * 1024
    }
}
