package io.github.lakie.treadmill.companion.demo

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import io.github.lakie.treadmill.companion.CompanionClient
import io.github.lakie.treadmill.companion.CompanionConfig
import io.github.lakie.treadmill.companion.CompanionSession
import io.github.lakie.treadmill.companion.CompanionState
import io.github.lakie.treadmill.companion.CompanionStats
import io.github.lakie.treadmill.companion.CompanionView
import io.github.lakie.treadmill.companion.core.AudioRoute
import io.github.lakie.treadmill.companion.core.CompanionKey

/**
 * Spike C4 harness: connect to the Pi by IP, show the stream full screen or in a 1520×868 box
 * (the console's central window), toggle the audio route, show fps / bitrate / RTT.
 */
class MainActivity : Activity(), CompanionSession.Listener {
    private lateinit var host: EditText
    private lateinit var token: EditText
    private lateinit var separate: CheckBox
    private var client: CompanionClient? = null
    private lateinit var connect: Button
    private lateinit var route: Button
    private lateinit var stateText: TextView
    private lateinit var statsText: TextView
    private lateinit var view: CompanionView
    private lateinit var holder: FrameLayout
    private var session: CompanionSession? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val prefs = getPreferences(MODE_PRIVATE)

        host = EditText(this).apply {
            hint = getString(R.string.host_hint)
            setText(prefs.getString(KEY_HOST, "192.168.77.2"))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine()
            minEms = 8
        }
        token = EditText(this).apply {
            hint = getString(R.string.token_hint)
            setText(prefs.getString(KEY_TOKEN, ""))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            setSingleLine()
            minEms = 6
        }
        separate = CheckBox(this).apply {
            setText(R.string.separate_process)
            setTextColor(Color.WHITE)
        }
        connect = Button(this).apply { setOnClickListener { toggleConnection() } }
        route = Button(this).apply { setOnClickListener { toggleRoute() } }
        val back = Button(this).apply {
            setText(R.string.back)
            setOnClickListener { session?.sendKey(CompanionKey.BACK) ?: client?.sendKey(CompanionKey.BACK) }
        }
        val home = Button(this).apply {
            setText(R.string.home)
            setOnClickListener { session?.sendKey(CompanionKey.HOME) ?: client?.sendKey(CompanionKey.HOME) }
        }
        val centre = CheckBox(this).apply {
            setText(R.string.center_window)
            setTextColor(Color.WHITE)
            setOnCheckedChangeListener { _, checked -> layoutVideo(checked) }
        }
        stateText = TextView(this).apply { setTextColor(Color.WHITE) }
        statsText = TextView(this).apply { setTextColor(Color.LTGRAY) }

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setGravity(Gravity.CENTER_VERTICAL)
            listOf(host, token, separate, connect, route, back, home, centre).forEach { addView(it) }
        }
        val info = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(stateText)
            addView(statsText)
        }
        view = CompanionView(this)
        holder = FrameLayout(this).apply {
            setBackgroundColor(Color.DKGRAY)
            addView(view)
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            addView(bar)
            addView(info)
            addView(holder, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        setContentView(root)
        layoutVideo(false)
        updateButtons()
    }

    private fun layoutVideo(centreWindow: Boolean) {
        view.layoutParams = if (centreWindow) {
            FrameLayout.LayoutParams(CENTRE_W, CENTRE_H, Gravity.CENTER)
        } else {
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        }
    }

    private fun config(): CompanionConfig? {
        val ip = host.text.toString().trim()
        if (ip.isEmpty()) return null
        val tok = token.text.toString().trim()
        getPreferences(MODE_PRIVATE).edit().putString(KEY_HOST, ip).putString(KEY_TOKEN, tok).apply()
        return CompanionConfig(host = ip, token = tok, clientName = "treadmill-companion-demo")
    }

    /** Product path: receiver in the :companion process, overlay window over our video area. */
    private fun toggleSeparateProcess() {
        val c = client
        if (c != null) {
            c.disconnect()
            client = null
        } else {
            val cfg = config() ?: return
            val created = CompanionClient(this) { state, overlayDenied ->
                onState(state)
                if (overlayDenied) statsText.setText(R.string.overlay_denied)
            }
            created.connect(cfg)
            val loc = IntArray(2)
            view.getLocationOnScreen(loc)
            created.show(loc[0], loc[1], view.width, view.height)
            client = created
        }
        updateButtons()
    }

    private fun toggleConnection() {
        if (client != null || (session == null && separate.isChecked)) {
            toggleSeparateProcess()
            return
        }
        val current = session
        if (current != null) {
            view.detach()
            current.removeListener(this)
            current.stop()
            session = null
        } else {
            val s = CompanionSession(config() ?: return)
            s.addListener(this)
            view.attach(s)
            s.start()
            session = s
        }
        updateButtons()
    }

    private var clientRoute = AudioRoute.CONSOLE

    private fun toggleRoute() {
        client?.let {
            clientRoute = if (clientRoute == AudioRoute.CONSOLE) AudioRoute.COMPANION_BT else AudioRoute.CONSOLE
            it.setAudioRoute(clientRoute)
            return
        }
        val s = session ?: return
        val next = if (s.state.desiredAudioRoute == AudioRoute.CONSOLE) AudioRoute.COMPANION_BT else AudioRoute.CONSOLE
        s.setAudioRoute(next)
    }

    private fun updateButtons() {
        val active = session != null || client != null
        connect.setText(if (!active) R.string.connect else R.string.disconnect)
        separate.isEnabled = !active
        val desired = if (client != null) clientRoute else session?.state?.desiredAudioRoute ?: AudioRoute.CONSOLE
        route.setText(if (desired == AudioRoute.CONSOLE) R.string.route_console else R.string.route_bt)
        route.visibility = if (!active) View.INVISIBLE else View.VISIBLE
    }

    override fun onState(state: CompanionState) {
        val err = state.audioError?.let { " ($it)" } ?: ""
        stateText.text = getString(
            R.string.state_line,
            state.link.name,
            state.videoWidth,
            state.videoHeight,
            state.audioRoute?.wire ?: "-",
            err,
        )
        updateButtons()
    }

    override fun onStats(stats: CompanionStats) {
        statsText.text = getString(
            R.string.stats_line,
            stats.renderedFps,
            stats.streamKbps,
            stats.rttMs,
            stats.audioBufferedMs,
            stats.droppedVideoUnits,
            stats.discontinuities,
        )
    }

    override fun onDestroy() {
        session?.let {
            view.detach()
            it.removeListener(this)
            it.stop()
        }
        session = null
        client?.disconnect()
        client = null
        super.onDestroy()
    }

    private companion object {
        const val KEY_HOST = "host"
        const val KEY_TOKEN = "token"
        const val CENTRE_W = 1520
        const val CENTRE_H = 868
    }
}
