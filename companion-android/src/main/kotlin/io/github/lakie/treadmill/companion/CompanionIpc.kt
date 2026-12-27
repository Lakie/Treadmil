package io.github.lakie.treadmill.companion

import android.os.Bundle
import io.github.lakie.treadmill.companion.core.AudioRoute
import io.github.lakie.treadmill.companion.core.LinkState

/** Messenger protocol between [CompanionClient] (UI process) and [CompanionService] (`:companion`). */
internal object CompanionIpc {
    const val MSG_REGISTER = 1
    const val MSG_UNREGISTER = 2

    /** data: [configToBundle]. Restarts the session if the configuration changed. */
    const val MSG_CONFIGURE = 3

    /** data: left/top/width/height in screen pixels. */
    const val MSG_SHOW = 4
    const val MSG_HIDE = 5

    /** Stop the session, remove the window, stop the service. */
    const val MSG_STOP = 6

    /** arg1 = AudioRoute.ordinal */
    const val MSG_AUDIO_ROUTE = 7

    /** arg1 = CompanionKey.ordinal */
    const val MSG_KEY = 8

    /** data: url */
    const val MSG_URL = 9

    /** arg1 = 0..100 */
    const val MSG_VOLUME = 10

    /** service -> client, data: [stateToBundle] */
    const val MSG_STATE = 100

    const val K_HOST = "host"
    const val K_CONTROL_PORT = "controlPort"
    const val K_STREAM_PORT = "streamPort"
    const val K_CLIENT = "client"
    const val K_TOKEN = "token"
    const val K_ROUTE = "route"
    const val K_LEFT = "left"
    const val K_TOP = "top"
    const val K_WIDTH = "width"
    const val K_HEIGHT = "height"
    const val K_URL = "url"
    const val K_LINK = "link"
    const val K_VIDEO_W = "videoW"
    const val K_VIDEO_H = "videoH"
    const val K_DESIRED = "desired"
    const val K_ERROR = "error"
    const val K_BT = "bt"
    const val K_OVERLAY_DENIED = "overlayDenied"

    fun configToBundle(c: CompanionConfig): Bundle = Bundle().apply {
        putString(K_HOST, c.host)
        putInt(K_CONTROL_PORT, c.controlPort)
        putInt(K_STREAM_PORT, c.streamPort)
        putString(K_CLIENT, c.clientName)
        putString(K_TOKEN, c.token)
        putInt(K_ROUTE, c.audioRoute.ordinal)
    }

    fun configFromBundle(b: Bundle): CompanionConfig? {
        val host = b.getString(K_HOST) ?: return null
        return CompanionConfig(
            host = host,
            controlPort = b.getInt(K_CONTROL_PORT, 5601).takeIf { it in 1..65535 } ?: return null,
            streamPort = b.getInt(K_STREAM_PORT, 5600).takeIf { it in 1..65535 } ?: return null,
            clientName = b.getString(K_CLIENT) ?: "treadmill-r804",
            token = b.getString(K_TOKEN) ?: "",
            audioRoute = AudioRoute.entries.getOrElse(b.getInt(K_ROUTE, 0)) { AudioRoute.CONSOLE },
        )
    }

    fun stateToBundle(s: CompanionState, overlayDenied: Boolean): Bundle = Bundle().apply {
        putInt(K_LINK, s.link.ordinal)
        putInt(K_VIDEO_W, s.videoWidth)
        putInt(K_VIDEO_H, s.videoHeight)
        putInt(K_ROUTE, s.audioRoute?.ordinal ?: -1)
        putInt(K_DESIRED, s.desiredAudioRoute.ordinal)
        putString(K_ERROR, s.audioError)
        putBoolean(K_BT, s.btAvailable)
        putBoolean(K_OVERLAY_DENIED, overlayDenied)
    }

    fun stateFromBundle(b: Bundle): CompanionState = CompanionState(
        link = LinkState.entries.getOrElse(b.getInt(K_LINK)) { LinkState.LOST },
        videoWidth = b.getInt(K_VIDEO_W),
        videoHeight = b.getInt(K_VIDEO_H),
        audioRoute = AudioRoute.entries.getOrNull(b.getInt(K_ROUTE, -1)),
        desiredAudioRoute = AudioRoute.entries.getOrElse(b.getInt(K_DESIRED)) { AudioRoute.CONSOLE },
        audioError = b.getString(K_ERROR),
        btAvailable = b.getBoolean(K_BT),
    )
}
