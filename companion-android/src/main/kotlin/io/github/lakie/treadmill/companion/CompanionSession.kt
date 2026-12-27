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
 * Lifecycle: [start], [stop], start again as needed. All [Listener] callbacks arrive on the main
 * thread. Public methods are thread-safe and never wait for the network; [stop] returns at once
 * (only the decoder's hold on the surface is released synchronously, a few milliseconds), the
 * network threads finish in the background. Each [start] gets its own threads, decoders and
 * demultiplexer, so an old connection that is still winding down never shares state with a new one.
 *
 * In the product the session runs in its own process (`:companion`, see [CompanionService]), so a
 * crash in a decoder cannot take down the UI or the treadmill link (ADR 0001, R1).
 */
public class CompanionSession(private val config: CompanionConfig) {
    public interface Listener {
        public fun onState(state: CompanionState) {}

        public fun onStats(stats: CompanionStats) {}
    }

    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<Listener>()
    private val lock = Any()
    private val routes = AudioRouteController(config.audioRoute)
    private val throttle = TouchThrottle()
    private val nextId = AtomicLong(1)

    private var runner: Runner? = null
    private var surface: Surface? = null

    @Volatile
    private var lastState: CompanionState? = null

    public val state: CompanionState get() = lastState ?: buildState(LinkState.LOST, null)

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
            if (runner != null) return
            runner = Runner().also {
                it.video.setSurface(surface)
                it.start()
            }
        }
    }

    public fun stop() {
        val r = synchronized(lock) {
            val r = runner ?: return
            runner = null
            r
        }
        r.stop()
        publishState(null, force = true)
    }

    /** Surface of the [CompanionView]'s SurfaceView; null when it is destroyed. */
    public fun setSurface(s: Surface?) {
        val r = synchronized(lock) {
            surface = s
            runner
        }
        r?.video?.setSurface(s)
        if (s != null) r?.requestResync() // a new decoder needs an IDR
    }

    /** User choice of the audio output (setting "Звук компаньйона"). */
    public fun setAudioRoute(route: AudioRoute) {
        val toSend = synchronized(lock) { routes.setDesired(route) }
        if (toSend != null) current()?.sendRoute(toSend)
        publishState(current(), force = true)
    }

    /** Volume of the Pi's own output (only meaningful in [AudioRoute.COMPANION_BT]). */
    public fun setCompanionVolume(level: Int) {
        current()?.enqueue(ControlCodec.audioVolume(nextId.getAndIncrement(), level))
    }

    /** Opens an http(s) URL in the companion's browser. */
    public fun openUrl(url: String) {
        current()?.enqueue(ControlCodec.url(nextId.getAndIncrement(), url))
    }

    public fun sendKey(key: CompanionKey) {
        current()?.enqueue(ControlCodec.key(nextId.getAndIncrement(), key))
    }

    /** Full set of fingers on the picture (normalised); empty = all lifted. See [CompanionView]. */
    public fun sendTouch(pointers: List<TouchPointer>) {
        val frame = synchronized(throttle) { throttle.offer(pointers, SystemClock.uptimeMillis()) }
        if (frame != null) current()?.enqueue(ControlCodec.touch(frame))
    }

    // ---- internals ---------------------------------------------------------------------------

    private fun current(): Runner? = synchronized(lock) { runner }

    private fun isCurrent(r: Runner): Boolean = synchronized(lock) { runner === r }

    private fun buildState(link: LinkState, r: Runner?): CompanionState = synchronized(lock) {
        CompanionState(
            link = link,
            videoWidth = r?.videoWidth ?: 0,
            videoHeight = r?.videoHeight ?: 0,
            audioRoute = if (r != null) routes.confirmed else null,
            desiredAudioRoute = routes.desired,
            audioError = routes.lastError,
            btAvailable = r?.btAvailable ?: false,
        )
    }

    private fun publishState(r: Runner?, force: Boolean) {
        val link = r?.linkState() ?: LinkState.LOST
        val s = buildState(link, r)
        if (!force && s == lastState) return
        lastState = s
        main.post { listeners.forEach { it.onState(s) } }
    }

    /** One start()..stop() lifetime: its own threads, sockets, demultiplexer and decoders. */
    private inner class Runner {
        private val sync = AvSync()
        val video = VideoDecoder(sync)
        private val audio = AudioPlayer(sync, config.maxAudioBufferMs * 1000L)
        private val health = LinkHealth()
        private val backoff = ReconnectBackoff()
        private val outbox = LinkedBlockingQueue<String>()
        private val pingsSent = ConcurrentHashMap<Long, Long>()
        private val streamBytes = RateMeter()
        private var supervisor: Thread? = null

        @Volatile
        private var running = true

        @Volatile
        private var controlSocket: Socket? = null

        @Volatile
        private var streamSocket: Socket? = null

        @Volatile
        var videoWidth = 0

        @Volatile
        var videoHeight = 0

        @Volatile
        var btAvailable = false

        @Volatile
        private var rttMs = -1L

        @Volatile
        private var resyncRequested = false

        /** Touched only by this runner's stream thread (one stream thread at a time). */
        private val dispatcher: StreamDispatcher = StreamDispatcher(object : StreamSink {
            override fun onVideoConfig(config: H264Config) {
                video.configure(config)
                if (config.width != videoWidth || config.height != videoHeight) {
                    videoWidth = config.width
                    videoHeight = config.height
                    publish(force = true)
                }
            }

            override fun onVideo(au: ByteArray, ptsUs: Long, keyFrame: Boolean) {
                if (!video.queue(au, ptsUs, keyFrame)) dispatcher.requestVideoResync()
            }

            override fun onAudioConfig(format: AudioFormat) = audio.configure(format)

            override fun onAudio(frame: AudioFrame) = audio.queue(frame)
        })

        fun start() {
            supervisor = Thread(::supervise, "companion-session").also { it.start() }
        }

        fun stop() {
            running = false
            video.setSurface(null) // the surface may be destroyed right after this returns
            closeSockets()
            supervisor?.interrupt()
            // supervise() releases the decoders in its finally block, off the UI thread.
        }

        fun requestResync() {
            resyncRequested = true
        }

        fun linkState(): LinkState =
            if (controlSocket == null) LinkState.LOST else synchronized(health) { health.state(SystemClock.uptimeMillis()) }

        fun enqueue(line: String) {
            if (controlSocket != null) outbox.offer(line)
        }

        fun sendRoute(route: AudioRoute) {
            val id = nextId.getAndIncrement()
            synchronized(lock) { routes.onRequestSent(id, route) }
            enqueue(ControlCodec.audioRoute(id, route))
        }

        private fun publish(force: Boolean) {
            if (isCurrent(this)) publishState(this, force)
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
            try {
                while (running) {
                    try {
                        runConnection()
                    } catch (e: IOException) {
                        Log.i(TAG, "companion link: ${e.message}")
                    } catch (_: InterruptedException) {
                        // stop()
                    } catch (e: RuntimeException) {
                        // A bug or garbage we did not foresee: log, reconnect after a pause.
                        Log.e(TAG, "companion link failed", e)
                    } finally {
                        closeSockets()
                        controlSocket = null
                        streamSocket = null
                        outbox.clear()
                        synchronized(health) { health.onDisconnected() }
                        audio.enabled = false
                        if (isCurrent(this)) {
                            synchronized(lock) { routes.onDisconnected() }
                            synchronized(throttle) { throttle.reset() }
                        }
                        publish(force = true)
                    }
                    if (!running) break
                    try {
                        Thread.sleep(backoff.nextDelayMs())
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            } finally {
                video.release()
                audio.release()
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
            if (!running) throw IOException("stopped")
            synchronized(health) { health.onConnected(SystemClock.uptimeMillis()) }
            publish(force = true)
            val writer = Thread({ writeLoop(ctrl.getOutputStream()) }, "companion-control-tx").also { it.start() }
            var streamThread: Thread? = null
            try {
                outbox.offer(ControlCodec.hello(config.clientName, config.token))
                val reader = LineReader(ctrl.getInputStream(), ControlCodec.MAX_LINE_BYTES)
                val hello = awaitHello(reader)
                backoff.reset()
                synchronized(health) { health.onServerLine(SystemClock.uptimeMillis()) }
                val routeToSend = synchronized(lock) {
                    routes.onHello(hello.route).also { audio.enabled = routes.consolePlaybackEnabled }
                }
                btAvailable = hello.btAvailable
                if (routeToSend != null) sendRoute(routeToSend)
                publish(force = true)

                val streamPort = if (hello.streamPort in 1..65535) hello.streamPort else config.streamPort
                var streamError: Throwable? = null
                streamThread = Thread({
                    try {
                        readStream(streamPort)
                    } catch (e: IOException) {
                        streamError = e
                    } catch (e: RuntimeException) {
                        Log.e(TAG, "stream thread failed", e)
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
                        publish(force = false)
                        nextReport = now + REPORT_PERIOD_MS
                    }
                    if (!streamThread.isAlive) throw IOException("stream ended: ${streamError?.message}")
                    if (synchronized(health) { health.state(now) } == LinkState.LOST) throw IOException("no answer from companion")
                    val line = reader.readLine() ?: continue
                    handle(line)
                }
            } finally {
                closeSockets()
                writer.interrupt()
                // The stream thread ends on its closed socket; wait so that the next connection's
                // stream thread never runs over the dispatcher at the same time.
                streamThread?.join(STREAM_JOIN_MS)
                writer.join(1_000)
                if (streamThread?.isAlive == true) running = false // stuck: give up this runner
            }
        }

        private fun awaitHello(reader: LineReader): ServerMessage.Hello {
            val deadline = SystemClock.uptimeMillis() + HELLO_TIMEOUT_MS
            while (running && SystemClock.uptimeMillis() < deadline) {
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
            synchronized(health) { health.onServerLine(now) }
            when (val msg = parse(line)) {
                is ServerMessage.Pong -> pingsSent.remove(msg.id)?.let { rttMs = now - it }
                is ServerMessage.Ack -> {
                    val routeChanged = synchronized(lock) {
                        routes.onAck(msg).also { audio.enabled = routes.consolePlaybackEnabled }
                    }
                    if (routeChanged) publish(force = true)
                }
                is ServerMessage.State -> {
                    btAvailable = msg.btAvailable
                    synchronized(lock) {
                        routes.onState(msg.route)
                        audio.enabled = routes.consolePlaybackEnabled
                    }
                    publish(force = true)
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
            if (!running) return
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

        private fun publishStats(now: Long) {
            if (!isCurrent(this)) return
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
    }

    private companion object {
        const val TAG = "CompanionSession"
        const val CONTROL_POLL_MS = 50
        const val STREAM_TIMEOUT_MS = 3_000
        const val STREAM_JOIN_MS = 3_000L
        const val HELLO_TIMEOUT_MS = 3_000L
        const val PING_PERIOD_MS = 500L
        const val REPORT_PERIOD_MS = 1_000L
        const val STREAM_CHUNK = 64 * 1024
    }
}
