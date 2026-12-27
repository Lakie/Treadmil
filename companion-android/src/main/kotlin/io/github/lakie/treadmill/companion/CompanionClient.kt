package io.github.lakie.treadmill.companion

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import io.github.lakie.treadmill.companion.core.AudioRoute
import io.github.lakie.treadmill.companion.core.CompanionKey

/**
 * Shell-side handle of the companion receiver that runs in the `:companion` process
 * ([CompanionService]). Use it from the UI thread. Loads no decoders into the caller's process.
 *
 * ```
 * val client = CompanionClient(context) { state, overlayDenied -> ... }
 * client.connect(CompanionConfig(host = "192.168.77.2", token = "..."))
 * client.show(left, top, width, height)   // screen pixels of the central area
 * client.hide(); client.disconnect()
 * ```
 * If the `:companion` process crashes, Android restarts the bound service and this client
 * re-sends the configuration and the window position by itself.
 */
public class CompanionClient(
    private val context: Context,
    private val onState: (state: CompanionState, overlayDenied: Boolean) -> Unit,
) {
    private val incoming = Messenger(Handler(Looper.getMainLooper()) { msg ->
        if (msg.what == CompanionIpc.MSG_STATE) {
            msg.data?.let { onState(CompanionIpc.stateFromBundle(it), it.getBoolean(CompanionIpc.K_OVERLAY_DENIED)) }
        }
        true
    })
    private var service: Messenger? = null
    private var bound = false
    private var config: CompanionConfig? = null
    private var bounds: IntArray? = null
    private var route: AudioRoute? = null

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = Messenger(binder)
            send(CompanionIpc.MSG_REGISTER)
            config?.let { send(CompanionIpc.MSG_CONFIGURE, data = CompanionIpc.configToBundle(it)) }
            route?.let { send(CompanionIpc.MSG_AUDIO_ROUTE, arg1 = it.ordinal) }
            bounds?.let { sendShow(it) }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null // process died; Android rebinds and onServiceConnected re-sends the state
        }
    }

    public fun connect(c: CompanionConfig) {
        config = c
        if (!bound) {
            bound = context.bindService(Intent(context, CompanionService::class.java), connection, Context.BIND_AUTO_CREATE)
        } else {
            send(CompanionIpc.MSG_CONFIGURE, data = CompanionIpc.configToBundle(c))
        }
    }

    /** Places the picture over the central area: screen coordinates in pixels. */
    public fun show(left: Int, top: Int, width: Int, height: Int) {
        val b = intArrayOf(left, top, width, height)
        bounds = b
        sendShow(b)
    }

    public fun hide() {
        bounds = null
        send(CompanionIpc.MSG_HIDE)
    }

    public fun setAudioRoute(r: AudioRoute) {
        route = r
        send(CompanionIpc.MSG_AUDIO_ROUTE, arg1 = r.ordinal)
    }

    public fun sendKey(key: CompanionKey) {
        send(CompanionIpc.MSG_KEY, arg1 = key.ordinal)
    }

    public fun openUrl(url: String) {
        send(CompanionIpc.MSG_URL, data = Bundle().apply { putString(CompanionIpc.K_URL, url) })
    }

    public fun setCompanionVolume(level: Int) {
        send(CompanionIpc.MSG_VOLUME, arg1 = level.coerceIn(0, 100))
    }

    /** Stops the receiver (frees the decoders and the network) and unbinds. */
    public fun disconnect() {
        send(CompanionIpc.MSG_STOP)
        send(CompanionIpc.MSG_UNREGISTER)
        if (bound) context.unbindService(connection)
        bound = false
        service = null
        config = null
        bounds = null
    }

    private fun sendShow(b: IntArray) {
        send(
            CompanionIpc.MSG_SHOW,
            data = Bundle().apply {
                putInt(CompanionIpc.K_LEFT, b[0])
                putInt(CompanionIpc.K_TOP, b[1])
                putInt(CompanionIpc.K_WIDTH, b[2])
                putInt(CompanionIpc.K_HEIGHT, b[3])
            },
        )
    }

    private fun send(what: Int, arg1: Int = 0, data: Bundle? = null) {
        val s = service ?: return
        val m = Message.obtain(null, what, arg1, 0)
        m.replyTo = incoming
        if (data != null) m.data = data
        try {
            s.send(m)
        } catch (_: RemoteException) {
            service = null
        }
    }
}
