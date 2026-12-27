package io.github.lakie.treadmill.app.service

import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.drawable.GradientDrawable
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
 * Повний екран (етап 3); показується лише коли полотно стоїть. Живе в процесі сервісу (`:link`), не
 * експортується; кнопки ігнорують дотики крізь чужі вікна поверх (захист від tapjacking).
 */
class ConsentActivity : Activity() {
    private lateinit var message: TextView
    private val buttons = ArrayList<Button>()
    private var current: ConsentRequest? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setFinishOnTouchOutside(false)
        val d = resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()
        // Повний екран (етап 3): темний фон, картка по центру, великі цілі (≥ 64 dp).
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(0xFF0B0F14.toInt())
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(48), px(40), px(48), px(40))
            background = GradientDrawable().apply {
                setColor(0xFF141A22.toInt())
                setCornerRadius(px(28).toFloat())
            }
        }
        card.addView(TextView(this).apply {
            setText(R.string.consent_title)
            textSize = 40f
            setTextColor(0xFFF2F5F8.toInt())
        })
        message = TextView(this).apply {
            textSize = 30f
            setTextColor(0xFFB4BFCC.toInt())
            setPadding(0, px(24), 0, px(16))
        }
        card.addView(message)
        card.addView(TextView(this).apply {
            setText(R.string.consent_note)
            textSize = 24f
            setTextColor(0xFF8593A5.toInt())
            setPadding(0, 0, 0, px(32))
        })
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        row.addView(button(R.string.consent_deny, 0xFF263142.toInt(), 0xFFF2F5F8.toInt()) { decide(false) })
        row.addView(button(R.string.consent_allow, 0xFF1FB46A.toInt(), 0xFF04150C.toInt()) { decide(true) })
        card.addView(row)
        root.addView(card, LinearLayout.LayoutParams(px(1100), WRAP_CONTENT))
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        active = this
        showNext()
    }

    override fun onPause() {
        if (active === this) active = null
        super.onPause()
    }

    @Deprecated("Activity.onBackPressed застарів з API 33, але minSdk = 23")
    override fun onBackPressed() = decide(false)

    override fun onDestroy() {
        message.removeCallbacks(arm)
        super.onDestroy()
    }

    private fun button(text: Int, bg: Int, fg: Int, onClick: () -> Unit) = Button(this).apply {
        setText(text)
        textSize = 28f
        setTextColor(fg)
        setAllCaps(false)
        background = GradientDrawable().apply {
            setColor(bg)
            setCornerRadius(12 * resources.displayMetrics.density)
        }
        filterTouchesWhenObscured = true
        val d = resources.displayMetrics.density
        minHeight = (88 * d).toInt()
        setPadding((32 * d).toInt(), 0, (32 * d).toInt(), 0)
        layoutParams = LinearLayout.LayoutParams(WRAP_CONTENT, (88 * d).toInt()).apply { leftMargin = (24 * d).toInt() }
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
        val what = when (request.capability) {
            Capability.START -> R.string.consent_start
            Capability.CONTROL -> R.string.consent_control
            Capability.HISTORY -> R.string.consent_history
        }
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

    companion object {
        private const val ARM_DELAY_MS = 1_000L

        /** Діалог на екрані (головний потік). */
        private var active: ConsentActivity? = null

        /** Запити змінились (наприклад, полотно рушило — BUG-17): перечитати; немає показаних — закритись. Головний потік. */
        fun refresh() {
            active?.showNext()
        }
    }
}
