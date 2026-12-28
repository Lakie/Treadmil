package io.github.lakie.treadmill.app.garmin

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebViewDatabase
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.Toast
import io.github.lakie.treadmill.app.console.ConsoleRuntime
import io.github.lakie.treadmill.app.ui.MATCH
import io.github.lakie.treadmill.app.ui.Palette
import io.github.lakie.treadmill.app.ui.WRAP
import io.github.lakie.treadmill.app.ui.button
import io.github.lakie.treadmill.app.ui.dp
import io.github.lakie.treadmill.app.ui.flp
import io.github.lakie.treadmill.app.ui.horizontal
import io.github.lakie.treadmill.app.ui.label
import io.github.lakie.treadmill.app.ui.lp
import io.github.lakie.treadmill.app.ui.rounded
import io.github.lakie.treadmill.app.ui.space
import io.github.lakie.treadmill.app.ui.vertical
import io.github.lakie.treadmill.garmin.GarminConfig
import java.text.DateFormat
import java.util.Date

/**
 * Налаштування › Профілі › <профіль> › Garmin Connect: попередження про неофіційний спосіб,
 * статус (замаскований акаунт, строки токенів), «Під'єднати» / «Від'єднати».
 *
 * Вхід — сторінка Garmin у WebView: email, пароль, код MFA і перевірки Cloudflare людина
 * проходить на сторінці Garmin, наш код пароля не бачить. Після входу SSO перенаправляє на
 * `sso.garmin.com/sso/embed?ticket=ST-…` — ловимо квиток, стираємо cookies і дані WebView і
 * міняємо квиток на токени ([GarminSync.link]). Чому WebView, а не власна форма, — docs/dev/garmin.md.
 */
class GarminActivity : Activity() {
    private val config = GarminConfig()
    private lateinit var rt: ConsoleRuntime
    private var profileId = 0L
    private lateinit var root: FrameLayout
    private lateinit var content: LinearLayout
    private var web: WebView? = null
    private var busy = false
    private var pages = 0
    private val stuck = Runnable { showStuck() }
    private val hint by lazy { label("", 22, Palette.WARN, bold = true) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        rt = ConsoleRuntime.get(this)
        profileId = intent.getLongExtra(EXTRA_PROFILE, 0)
        val profile = rt.profiles.profiles().firstOrNull { it.id == profileId }
        if (profile == null || profile.isGuest) {
            finish()
            return
        }
        root = FrameLayout(this).apply { setBackgroundColor(Palette.BG) }
        content = vertical().apply { setPadding(dp(48), dp(32), dp(48), dp(32)) }
        root.addView(ScrollView(this).apply { addView(content) }, flp(MATCH, MATCH))
        setContentView(root)
        render()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val id = intent.getLongExtra(EXTRA_PROFILE, 0)
        if (id != profileId && web == null && !busy) {
            profileId = id
            render()
        }
    }

    private fun render() {
        val profile = rt.profiles.profiles().firstOrNull { it.id == profileId } ?: return finish()
        content.removeAllViews()
        val top = horizontal()
        top.addView(button("‹ Назад", 24, Palette.SURFACE_2) { finish() }, lp(WRAP, dp(72)))
        top.space(dp(24))
        top.addView(label("Garmin Connect · ${profile.name}", 36, Palette.TEXT, bold = true))
        content.addView(top, lp(MATCH, WRAP).apply { bottomMargin = dp(24) })

        warning(
            "Неофіційний спосіб. Garmin не дає публічного API для таких застосунків, тож консоль " +
                "входить так само, як мобільний застосунок Garmin Connect. Garmin може будь-коли це " +
                "зламати — тоді з'явиться сповіщення, а тренування лишаться в історії.",
        )

        val sync = rt.garmin
        val tokens = sync.status(profileId)
        if (tokens == null) {
            text("Не під'єднано.")
            text(
                "Після під'єднання кожне тренування профілю «${profile.name}» автоматично " +
                    "надсилається у Garmin Connect, коли є мережа і полотно стоїть.",
            )
            text(
                "Пароль консоль не бачить і не зберігає: ви вводите його на сторінці Garmin. Лишаються " +
                    "тільки ключі доступу, зашифровані на планшеті.",
                Palette.TEXT_3, 22,
            )
            noPinWarning()
            action("Під'єднати", Palette.PRIMARY, Palette.ON_PRIMARY) { startLogin() }
        } else {
            val df = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
            text("Під'єднано: ${tokens.accountLabel}")
            val auto = sync.isAutoSend(profileId)
            content.addView(Switch(this).apply {
                text = "Надсилати автоматично"
                textSize = 26f
                setTextColor(Palette.TEXT)
                isChecked = auto
                setOnCheckedChangeListener { _, on -> onAutoSendChanged(on) }
            }, lp(MATCH, dp(72)).apply { bottomMargin = dp(8) })
            text(
                if (auto) {
                    "Тренування профілю надсилаються автоматично. Повторити вручну — в історії, «Надіслати в Garmin»."
                } else {
                    "На паузі: нові тренування чекають у черзі й самі не надсилаються, сповіщень про збої немає. " +
                        "Надіслати окреме тренування — в історії, «Надіслати в Garmin»."
                },
                Palette.TEXT_3, 22,
            )
            text("Ключ доступу дійсний до ${df.format(Date(tokens.accessExpiresAt))} (оновлюється сам).", Palette.TEXT_2, 22)
            text(
                "Довгий ключ — орієнтовно до ${DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(tokens.oauth1ExpiresAtEstimate))}; " +
                    "потім консоль попросить під'єднати знову.",
                Palette.TEXT_2, 22,
            )
            sync.problems[profileId]?.takeIf { it.isNotEmpty() }?.let { p ->
                text("Проблема: " + p.joinToString("; ") { it.text }, Palette.WARN, 24)
            }
            noPinWarning()
            val row = horizontal()
            row.addView(button("Надіслати всі невдалі", 24) { retryFailed() }, lp(WRAP, dp(72)))
            row.space(dp(16))
            row.addView(button("Під'єднати знову", 24) { startLogin() }, lp(WRAP, dp(72)))
            row.space(dp(16))
            row.addView(button("Від'єднати", 24, Palette.DANGER_BG, Palette.DANGER) { confirmUnlink() }, lp(WRAP, dp(72)))
            content.addView(row, lp(MATCH, WRAP).apply { topMargin = dp(16) })
        }
    }

    /**
     * Перемикач «Надсилати автоматично». Увімкнення з тренуваннями на паузі — питаємо, що з ними:
     * «Так» — надіслати, «Лише нові» — прибрати з черги, «Скасувати» — лишити паузу.
     */
    private fun onAutoSendChanged(on: Boolean) {
        val sync = rt.garmin
        if (!on) {
            sync.setAutoSend(profileId, false)
            render()
            return
        }
        sync.pausedCount(profileId) { n ->
            if (isFinishing) return@pausedCount
            if (n == 0) {
                sync.setAutoSend(profileId, true)
                render()
                return@pausedCount
            }
            AlertDialog.Builder(this)
                .setMessage("Надіслати $n ${workouts(n)} з черги?")
                .setPositiveButton("Так") { _, _ ->
                    sync.setAutoSend(profileId, true, sendQueued = true)
                    render()
                }
                .setNeutralButton("Лише нові") { _, _ ->
                    sync.setAutoSend(profileId, true, sendQueued = false)
                    render()
                }
                .setNegativeButton("Скасувати") { _, _ -> render() }
                .setOnCancelListener { render() }
                .show()
        }
    }

    private fun workouts(n: Int): String = when {
        n % 100 in 11..14 -> "тренувань"
        n % 10 in 1..4 -> "тренування"
        else -> "тренувань"
    }

    private fun noPinWarning() {
        text(
            "Профілі без PIN: будь-хто біля консолі може надіслати тренування від імені цього профілю " +
                "(лише надіслати, не читати ваші дані в Garmin), а також перепід'єднати профіль до " +
                "іншого акаунта. Тренування, що ще не надіслані, в інший акаунт не перекидаються.",
            Palette.WARN, 22,
        )
    }

    private fun retryFailed() {
        rt.garmin.retryFailed(profileId) { n ->
            if (isFinishing) return@retryFailed
            Toast.makeText(this, if (n == 0) "Невдалих тренувань немає" else "Знову в черзі: $n", Toast.LENGTH_LONG).show()
            render()
        }
    }

    private fun warning(t: String) {
        content.addView(label(t, 24, Palette.ON_WARN, bold = true).apply {
            background = rounded(Palette.WARN, dp(12))
            setPadding(dp(24), dp(16), dp(24), dp(16))
        }, lp(MATCH, WRAP).apply { bottomMargin = dp(24) })
    }

    private fun text(t: String, color: Int = Palette.TEXT, size: Int = 26) {
        content.addView(label(t, size, color), lp(MATCH, WRAP).apply { bottomMargin = dp(16) })
    }

    private fun action(t: String, bg: Int, fg: Int, onClick: () -> Unit) {
        content.addView(button(t, 28, bg, fg) { onClick() }, lp(dp(360), dp(80)).apply { topMargin = dp(8) })
    }

    private fun confirmUnlink() {
        AlertDialog.Builder(this)
            .setMessage("Від'єднати Garmin від цього профілю? Ключі доступу буде стерто з планшета; тренування, що ще не надіслані, у Garmin не підуть.")
            .setPositiveButton("Від'єднати") { _, _ ->
                rt.garmin.unlink(profileId)
                render()
            }
            .setNegativeButton("Залишити", null)
            .show()
    }

    @SuppressLint("SetJavaScriptEnabled") // Сторінка входу Garmin без JS не працює; містка JS↔Kotlin немає.
    @Suppress("DEPRECATION") // saveFormData: на API 23 ще діє.
    private fun startLogin() {
        if (web != null || busy) return
        clearWebData()
        val w = WebView(this)
        w.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            saveFormData = false
            setSupportMultipleWindows(false)
            cacheMode = WebSettings.LOAD_NO_CACHE
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            // Віджет SSO Garmin зверстаний під маленький iframe: на 1920×1080 поля ~190×27 px (прогін 1102).
            // Масштаб сторінки (не лише тексту): useWideViewPort вимкнено, тож вузька сторінка
            // збільшується разом з полями й кнопками. Щипок і «A−/A+» — без кнопок зуму на екрані.
            useWideViewPort = false
            loadWithOverviewMode = false
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
        }
        // Відсотки — у фізичних пікселях (Chromium ділить на густину), тож множимо на неї.
        w.setInitialScale((LOGIN_SCALE_PERCENT * resources.displayMetrics.density).toInt())
        // Сеттер, а не властивість: getWebViewClient() — лише з API 26.
        w.setWebViewClient(object : WebViewClient() {
            // На API 23 викликається лише цей (рядковий) варіант.
            @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
            override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean {
                if (catchTicket(url)) return true
                // Лише сторінки Garmin через HTTPS: усе інше не відкриваємо.
                return !allowed(url)
            }

            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                if (catchTicket(url)) return
                // Перша сторінка — форма; кожен наступний перехід (надсилання форми, MFA) запускає
                // відлік: квитка немає за LOGIN_STUCK_MS — Garmin, мабуть, не пустив вхід.
                pages++
                hint.text = ""
                root.removeCallbacks(stuck)
                if (pages > 1) root.postDelayed(stuck, LOGIN_STUCK_MS)
            }

            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
                // 403/429 на саму сторінку після надсилання — типова відмова Cloudflare.
                val code = errorResponse.statusCode
                if (request.isForMainFrame && pages > 1 && (code == 403 || code == 429)) showStuck()
            }

            override fun onPageFinished(view: WebView, url: String) {
                if (catchTicket(url) || !allowed(url) || Uri.parse(url).host != config.ssoHost) return
                // Лише на sso.garmin.com. Запасний шлях: стара сторінка SSO кладе адресу з квитком у HTML/JS, а не перенаправляє.
                view.evaluateJavascript(TICKET_JS) { v ->
                    val t = v?.trim('"').orEmpty()
                    if (t.isNotEmpty()) catchTicket("${config.service}?ticket=$t")
                }
            }
        })
        web = w
        pages = 0
        val frame = vertical()
        val bar = horizontal().apply { setPadding(dp(16), dp(8), dp(16), dp(8)) }
        bar.addView(button("Скасувати", 24, Palette.SURFACE_2) { closeLogin() }, lp(WRAP, dp(64)))
        bar.space(dp(16))
        bar.addView(label("Вхід у Garmin Connect (сторінка Garmin)", 24, Palette.TEXT_2))
        bar.space(dp(16))
        bar.addView(button("A−", 24, Palette.SURFACE_2) { w.zoomBy(ZOOM_STEP_OUT) }, lp(dp(72), dp(64)))
        bar.space(dp(8))
        bar.addView(button("A+", 24, Palette.SURFACE_2) { w.zoomBy(ZOOM_STEP_IN) }, lp(dp(72), dp(64)))
        bar.space(dp(16))
        hint.text = ""
        (hint.parent as? ViewGroup)?.removeView(hint)
        bar.addView(hint, lp(0, WRAP, 1f))
        frame.addView(bar, lp(MATCH, WRAP))
        frame.addView(w, lp(MATCH, 0, 1f))
        frame.setBackgroundColor(Palette.BG)
        frame.tag = LOGIN_TAG
        root.addView(frame, flp(MATCH, MATCH))
        w.loadUrl(config.signInUrl())
    }

    /** Лише SSO і Connect через HTTPS ([GarminConfig.loginHostAllowed]); Cloudflare — у підресурсах, не переходах. */
    private fun allowed(url: String): Boolean = config.loginHostAllowed(url)

    private fun catchTicket(url: String): Boolean {
        val ticket = config.ticketFrom(url) ?: return false
        if (busy) return true
        busy = true
        closeLogin()
        val progress = label("Під'єднуємо Garmin…", 32, Palette.TEXT, bold = true).apply {
            gravity = Gravity.CENTER
            setBackgroundColor(Palette.BG)
        }
        root.addView(progress, flp(MATCH, MATCH))
        rt.garmin.link(profileId, ticket) { error ->
            busy = false
            root.removeView(progress)
            if (isFinishing) return@link
            render()
            if (error != null) {
                AlertDialog.Builder(this).setMessage(error).setPositiveButton("Зрозуміло", null).show()
            }
        }
        return true
    }

    private fun showStuck() {
        if (web == null || busy) return
        hint.text = "Garmin не пустив вхід — спробуйте оновити Android System WebView"
    }

    private fun closeLogin() {
        val w = web ?: return
        root.removeCallbacks(stuck)
        web = null
        w.stopLoading()
        val frame: View? = root.findViewWithTag(LOGIN_TAG)
        frame?.let(root::removeView)
        w.destroy()
        clearWebData()
    }

    /** Після входу (і перед ним) у WebView не лишається ні сесії Garmin, ні введених даних. */
    @Suppress("DEPRECATION")
    private fun clearWebData() {
        CookieManager.getInstance().removeAllCookies(null)
        CookieManager.getInstance().flush()
        WebStorage.getInstance().deleteAllData()
        WebViewDatabase.getInstance(this).clearFormData()
        WebViewDatabase.getInstance(this).clearHttpAuthUsernamePassword()
    }

    override fun onBackPressed() {
        if (web != null) closeLogin() else super.onBackPressed()
    }

    override fun onDestroy() {
        closeLogin()
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_PROFILE = "profile_id"
        private const val LOGIN_TAG = "garmin-login"
        private const val LOGIN_SCALE_PERCENT = 200
        private const val ZOOM_STEP_IN = 1.25f
        private const val ZOOM_STEP_OUT = 0.8f
        private const val LOGIN_STUCK_MS = 60_000L
        private const val TICKET_JS =
            "(function(){var m=document.documentElement.innerHTML.match(/embed\\?ticket=(ST-[A-Za-z0-9._-]+)/);return m?m[1]:'';})()"

        fun intent(context: Context, profileId: Long): Intent =
            Intent(context, GarminActivity::class.java).putExtra(EXTRA_PROFILE, profileId)
    }
}
