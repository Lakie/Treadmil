package io.github.lakie.treadmill.app.service

import android.app.Activity
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import io.github.lakie.treadmill.R
import io.github.lakie.treadmill.control.Capability
import io.github.lakie.treadmill.control.ConsentRequest

/**
 * Згода людини на консолі (ADR 0001, Р3a): «<застосунок> хоче керувати / запускати доріжку».
 * Мінімальна заглушка етапу 2; повний екран — етап 3. Живе в процесі сервісу (`:link`), не
 * експортується; кнопки ігнорують дотики крізь чужі вікна поверх (захист від tapjacking).
 */
class ConsentActivity : Activity() {
    private lateinit var message: TextView
    private val buttons = ArrayList<Button>()
    private var current: ConsentRequest? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setFinishOnTouchOutside(false)
        val pad = (24 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        message = TextView(this).apply { textSize = 24f }
        root.addView(message)
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        buttons.addView(button(R.string.consent_deny) { decide(false) })
        buttons.addView(button(R.string.consent_allow) { decide(true) })
        root.addView(buttons)
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        showNext()
    }

    @Deprecated("Activity.onBackPressed застарів з API 33, але minSdk = 23")
    override fun onBackPressed() = decide(false)

    override fun onDestroy() {
        message.removeCallbacks(arm)
        super.onDestroy()
    }

    private fun button(text: Int, onClick: () -> Unit) = Button(this).apply {
        setText(text)
        textSize = 20f
        filterTouchesWhenObscured = true
        layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT)
        setOnClickListener { onClick() }
    }.also { buttons += it }

    private fun showNext() {
        val request = ServiceRuntime.instance?.core?.pendingConsents()?.firstOrNull()
        if (request == null) {
            finish()
            return
        }
        if (current?.id != request.id) armButtons()
        current = request
        val label = try {
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(request.packageName, 0)).toString()
        } catch (_: PackageManager.NameNotFoundException) {
            request.packageName
        }
        val what = if (request.capability == Capability.START) R.string.consent_start else R.string.consent_control
        message.text = getString(what, label, request.packageName)
    }

    /**
     * Кнопки оживають лише через [ARM_DELAY_MS] після показу запиту: дотик, що вже летів у
     * момент появи вікна (людина тиснула щось інше), не стане випадковою згодою.
     */
    private fun armButtons() {
        buttons.forEach { it.isEnabled = false }
        message.removeCallbacks(arm)
        message.postDelayed(arm, ARM_DELAY_MS)
    }

    private val arm = Runnable { buttons.forEach { it.isEnabled = true } }

    private fun decide(allow: Boolean) {
        current?.let { ServiceRuntime.instance?.core?.resolveConsent(it.id, allow) }
        current = null
        showNext()
    }

    private companion object {
        const val ARM_DELAY_MS = 1_000L
    }
}
