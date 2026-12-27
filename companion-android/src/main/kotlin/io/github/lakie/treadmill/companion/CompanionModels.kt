package io.github.lakie.treadmill.companion

import io.github.lakie.treadmill.companion.core.AudioRoute
import io.github.lakie.treadmill.companion.core.LinkState

/** Where the companion is and how the console behaves (companion/PROTOCOL.md). */
public data class CompanionConfig(
    /** IP of the Pi: 192.168.77.2 on the direct link, the Wi-Fi address for spike C4. */
    val host: String,
    val controlPort: Int = 5601,
    /** Used only if the Pi's hello does not name the stream port. */
    val streamPort: Int = 5600,
    val clientName: String = "treadmill-r804",
    /** Pairing token: COMPANION_TOKEN from the Pi's /etc/companion/companion.conf. */
    val token: String = "",
    /** Audio route requested after every (re)connect (user setting of the app). */
    val audioRoute: AudioRoute = AudioRoute.CONSOLE,
    val connectTimeoutMs: Int = 2_000,
    /** Decoded audio queued in the AudioTrack beyond this is dropped to keep latency low. */
    val maxAudioBufferMs: Int = 150,
)

/** Snapshot for the UI, delivered on the main thread. */
public data class CompanionState(
    val link: LinkState,
    /** Size of the streamed picture, 0 until the first keyframe. */
    val videoWidth: Int,
    val videoHeight: Int,
    /** Route the Pi confirmed; null while not connected. */
    val audioRoute: AudioRoute?,
    /** Route the user asked for. */
    val desiredAudioRoute: AudioRoute,
    /** Last refusal from the Pi, e.g. "no_bt_sink". */
    val audioError: String?,
    /** The Pi has a Bluetooth output right now. */
    val btAvailable: Boolean,
)

/** Diagnostics (spike C4 measurements, debug overlay). */
public data class CompanionStats(
    val renderedFps: Double,
    val streamKbps: Double,
    val droppedVideoUnits: Long,
    val discontinuities: Long,
    /** Control channel round trip (ping -> pong), -1 if unknown. */
    val rttMs: Long,
    /** Audio waiting in the AudioTrack, ms. */
    val audioBufferedMs: Long,
)
