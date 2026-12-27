package io.github.lakie.treadmill.companion

import android.app.Service
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import io.github.lakie.treadmill.companion.core.AudioRoute
import io.github.lakie.treadmill.companion.core.CompanionKey
import io.github.lakie.treadmill.companion.core.LinkState

/**
 * Hosts the companion receiver in its own process (`android:process=":companion"`): the
 * [CompanionSession] and a [CompanionView] in an overlay window placed exactly over the shell's
 * central area. The shell talks to it through [CompanionClient]. If this process dies (decoder
 * bug, OOM), the shell and the treadmill link keep running; the binding brings the service back
 * and [CompanionClient] re-sends the configuration and the window position.
 */
public class CompanionService : Service() {
    private val handler = Handler(Looper.getMainLooper()) { msg ->
        handle(msg)
        true
    }
    private val messenger = Messenger(handler)
    private val clients = ArrayList<Messenger>()
    private var session: CompanionSession? = null
    private var config: CompanionConfig? = null
    private var view: CompanionView? = null
    private var overlayDenied = false

    private val listener = object : CompanionSession.Listener {
        override fun onState(state: CompanionState) = broadcast(state)
    }

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onDestroy() {
        stopSession()
        removeWindow()
        super.onDestroy()
    }

    private fun handle(msg: Message) {
        when (msg.what) {
            CompanionIpc.MSG_REGISTER -> msg.replyTo?.let {
                if (it !in clients) clients += it
                send(it, session?.state)
            }
            CompanionIpc.MSG_UNREGISTER -> clients.remove(msg.replyTo)
            CompanionIpc.MSG_CONFIGURE -> configure(CompanionIpc.configFromBundle(msg.data ?: Bundle()))
            CompanionIpc.MSG_SHOW -> msg.data?.let {
                show(
                    it.getInt(CompanionIpc.K_LEFT),
                    it.getInt(CompanionIpc.K_TOP),
                    it.getInt(CompanionIpc.K_WIDTH),
                    it.getInt(CompanionIpc.K_HEIGHT),
                )
            }
            CompanionIpc.MSG_HIDE -> removeWindow()
            CompanionIpc.MSG_STOP -> {
                stopSession()
                removeWindow()
                stopSelf()
            }
            CompanionIpc.MSG_AUDIO_ROUTE -> AudioRoute.entries.getOrNull(msg.arg1)?.let { session?.setAudioRoute(it) }
            CompanionIpc.MSG_KEY -> CompanionKey.entries.getOrNull(msg.arg1)?.let { session?.sendKey(it) }
            CompanionIpc.MSG_URL -> msg.data?.getString(CompanionIpc.K_URL)?.let { url ->
                if (url.startsWith("http://") || url.startsWith("https://")) session?.openUrl(url)
            }
            CompanionIpc.MSG_VOLUME -> session?.setCompanionVolume(msg.arg1)
        }
    }

    private fun configure(c: CompanionConfig?) {
        if (c == null || c == config) return
        stopSession()
        config = c
        val s = CompanionSession(c)
        s.addListener(listener)
        view?.attach(s)
        s.start()
        session = s
    }

    private fun stopSession() {
        val s = session ?: return
        view?.detach()
        s.removeListener(listener)
        s.stop()
        session = null
        config = null
    }

    private fun show(left: Int, top: Int, width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        if (!Settings.canDrawOverlays(this)) {
            overlayDenied = true
            Log.e(TAG, "no SYSTEM_ALERT_WINDOW: grant it with appops or in Settings")
            broadcast(session?.state)
            return
        }
        overlayDenied = false
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val lp = WindowManager.LayoutParams(
            width,
            height,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.OPAQUE,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = left
            y = top
        }
        val v = view
        if (v == null) {
            val created = CompanionView(this)
            session?.let { created.attach(it) }
            wm.addView(created, lp)
            view = created
        } else {
            wm.updateViewLayout(v, lp)
        }
    }

    private fun removeWindow() {
        val v = view ?: return
        v.detach()
        (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(v)
        view = null
    }

    private fun broadcast(state: CompanionState?) {
        val dead = ArrayList<Messenger>()
        for (c in clients) if (!send(c, state)) dead += c
        clients.removeAll(dead)
    }

    private fun send(to: Messenger, state: CompanionState?): Boolean {
        if (state == null && !overlayDenied) return true
        val s = state ?: CompanionState(LinkState.LOST, 0, 0, null, AudioRoute.CONSOLE, null, false)
        return try {
            to.send(Message.obtain(null, CompanionIpc.MSG_STATE).apply { data = CompanionIpc.stateToBundle(s, overlayDenied) })
            true
        } catch (_: RemoteException) {
            false
        }
    }

    private companion object {
        const val TAG = "CompanionService"

        @Suppress("DEPRECATION")
        fun overlayType(): Int =
            if (Build.VERSION.SDK_INT >= 26) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                WindowManager.LayoutParams.TYPE_PHONE
            }
    }
}
