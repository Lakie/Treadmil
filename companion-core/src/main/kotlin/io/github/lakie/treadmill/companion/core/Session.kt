package io.github.lakie.treadmill.companion.core

/** State of the link to the companion (PROTOCOL.md §2.5), the same words as the treadmill link. */
public enum class LinkState { CONNECTING, CONNECTED, STALE, LOST }

/** Derives [LinkState] from the time of the last pong (or any server line). */
public class LinkHealth(
    private val staleAfterMs: Long = 1_500,
    private val lostAfterMs: Long = 3_000,
) {
    private var connectedAt: Long? = null
    private var lastSeen: Long? = null

    public fun onConnected(nowMs: Long) {
        connectedAt = nowMs
        lastSeen = null
    }

    public fun onServerLine(nowMs: Long) {
        lastSeen = nowMs
    }

    public fun onDisconnected() {
        connectedAt = null
        lastSeen = null
    }

    public fun state(nowMs: Long): LinkState {
        val since = connectedAt ?: return LinkState.LOST
        val seen = lastSeen ?: return if (nowMs - since > lostAfterMs) LinkState.LOST else LinkState.CONNECTING
        val age = nowMs - seen
        return when {
            age > lostAfterMs -> LinkState.LOST
            age > staleAfterMs -> LinkState.STALE
            else -> LinkState.CONNECTED
        }
    }
}

/** Exponential reconnect delay: 250 ms, 500 ms, 1 s … capped at 5 s; reset after a good session. */
public class ReconnectBackoff(
    private val initialMs: Long = 250,
    private val maxMs: Long = 5_000,
) {
    private var next = initialMs

    public fun nextDelayMs(): Long {
        val d = next
        next = minOf(maxMs, next * 2)
        return d
    }

    public fun reset() {
        next = initialMs
    }
}

/**
 * Audio route on the console side (ADR 0001, R14.3; PROTOCOL.md §3).
 *
 * The console's AudioTrack plays only while the *confirmed* route is CONSOLE. A change to BT is
 * confirmed by the Pi's ack before the console goes silent, so there is never sound on both.
 * After a reconnect the Pi reports CONSOLE; if the user wanted BT, the request is sent again.
 */
public class AudioRouteController(initialDesired: AudioRoute = AudioRoute.CONSOLE) {
    public var desired: AudioRoute = initialDesired
        private set

    /** What the Pi confirmed; null = not connected (no sound from the stream at all). */
    public var confirmed: AudioRoute? = null
        private set

    private var pendingId: Long? = null
    private var pendingRoute: AudioRoute? = null

    /** Last refusal from the Pi (e.g. "no_bt_sink"), cleared by the next successful change. */
    public var lastError: String? = null
        private set

    public val consolePlaybackEnabled: Boolean get() = confirmed == AudioRoute.CONSOLE

    /** User choice. Returns the route to request from the Pi now, or null if nothing to send. */
    public fun setDesired(route: AudioRoute): AudioRoute? {
        desired = route
        return requestIfNeeded()
    }

    /** Call after sending the request built from [setDesired] / [onHello] with this id. */
    public fun onRequestSent(id: Long, route: AudioRoute) {
        pendingId = id
        pendingRoute = route
    }

    public fun onHello(route: AudioRoute): AudioRoute? {
        confirmed = route
        pendingId = null
        pendingRoute = null
        return requestIfNeeded()
    }

    public fun onAck(ack: ServerMessage.Ack): Boolean {
        if (ack.id != pendingId) return false
        val requested = pendingRoute
        pendingId = null
        pendingRoute = null
        if (ack.ok) {
            confirmed = ack.route ?: requested
            lastError = null
        } else {
            ack.route?.let { confirmed = it }
            lastError = ack.error ?: "refused"
            // The Pi refused (no BT sink): fall back to what it has, do not retry in a loop.
            if (requested == desired) desired = confirmed ?: AudioRoute.CONSOLE
        }
        return true
    }

    public fun onState(route: AudioRoute) {
        confirmed = route
        if (pendingId == null && route == AudioRoute.CONSOLE && desired == AudioRoute.COMPANION_BT) {
            // The Pi lost its BT output and went back to console by itself.
            desired = AudioRoute.CONSOLE
        }
    }

    public fun onDisconnected() {
        confirmed = null
        pendingId = null
        pendingRoute = null
    }

    private fun requestIfNeeded(): AudioRoute? {
        val c = confirmed ?: return null
        if (pendingId != null) return if (pendingRoute != desired) desired else null
        return if (c != desired) desired else null
    }
}
