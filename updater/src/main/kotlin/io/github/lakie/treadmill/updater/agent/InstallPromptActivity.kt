package io.github.lakie.treadmill.updater.agent

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.graphics.Color
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.TextView
import io.github.lakie.treadmill.updater.TreadmillGate
import java.io.File

/**
 * Спосіб c (Р7.5): системний діалог встановлення через `startActivityForResult`.
 *
 * Безпосередньо перед показом — гейт зі свіжого стану сервісу: SAFE_IDLE або NO_FRAMES (порт
 * мовчить — доріжки немає), як у `UpdatePolicy` з підтвердженням людини. Лінк при цьому
 * **не закривається** (`prepareForUpdate` не кличемо): консоль бачить полотно, поки висить діалог.
 * Результат (встановлено / скасовано / помилка) іде в журнал агента і в [UpdateEngine].
 */
class InstallPromptActivity : Activity() {
    private var prompted = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prompted = savedInstanceState?.getBoolean(KEY_PROMPTED) ?: false
        if (prompted) return
        showProgress()
        val apk = intent.getStringExtra(EXTRA_APK)?.let(::File)?.takeIf { it.isFile }
        if (apk == null) {
            done(false, "немає файлу")
            return
        }
        Thread {
            val gate = Agent.gate(this)
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                if (!allows(gate)) {
                    done(false, "доріжка $gate перед показом діалогу")
                } else {
                    prompted = true
                    @Suppress("DEPRECATION") // ACTION_INSTALL_PACKAGE застарів з API 29; minSdk = 23.
                    val i = Intent(Intent.ACTION_INSTALL_PACKAGE)
                        .setDataAndType(Uri.fromFile(apk), "application/vnd.android.package-archive")
                        .putExtra(Intent.EXTRA_RETURN_RESULT, true)
                        .putExtra(Intent.EXTRA_INSTALLER_PACKAGE_NAME, packageName)
                    try {
                        startActivityForResult(i, REQUEST_INSTALL)
                        Agent.installProgress = null
                        watchWhileDialog()
                    } catch (e: RuntimeException) {
                        done(false, "діалог не відкрився: ${e.message}")
                    }
                }
            }
        }.start()
    }

    /**
     * Поки висить системний діалог — раз на [WATCH_MS] свіжий гейт. Полотно рушило — діалог
     * закриваємо (`finishActivity`), встановлення скасовано, очікування «здоровий» знято.
     * Залишковий ризик — вікно між останнім опитуванням і натисканням (known-debt).
     */
    private fun watchWhileDialog() {
        val activity = this
        Thread {
            while (!resolved && !isFinishing) {
                try {
                    Thread.sleep(WATCH_MS)
                } catch (_: InterruptedException) {
                    return@Thread
                }
                if (resolved) return@Thread
                val gate = try {
                    Agent.gate(activity)
                } catch (_: RuntimeException) {
                    null
                }
                if (!allows(gate)) {
                    runOnUiThread {
                        if (resolved) return@runOnUiThread
                        finishActivity(REQUEST_INSTALL)
                        done(false, "встановлення скасовано: полотно рушило (доріжка $gate)")
                    }
                    return@Thread
                }
            }
        }.start()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_PROMPTED, prompted)
    }

    @Deprecated("Activity.onActivityResult")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode != REQUEST_INSTALL) return
        when (resultCode) {
            RESULT_OK -> done(true, "встановлено")
            RESULT_CANCELED -> done(false, "скасовано людиною")
            else -> done(false, "помилка встановлення, код ${data?.getIntExtra(EXTRA_INSTALL_RESULT, 0)}")
        }
    }

    @Volatile private var resolved = false

    /** Поки йде гейт перед діалогом (кілька секунд) — людина бачить, що відбувається. */
    private fun showProgress() {
        val pad = (32 * resources.displayMetrics.density).toInt()
        val text = TextView(this).apply {
            text = Agent.PROGRESS_PREPARING
            textSize = 24f
            setTextColor(Color.WHITE)
            setPadding(pad, pad, pad, pad)
            setBackgroundColor(0xE0141A22.toInt())
        }
        setContentView(FrameLayout(this).apply {
            addView(text, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        })
    }

    private fun done(installed: Boolean, detail: String) {
        if (resolved) return
        resolved = true
        Agent.installProgress = null
        Agent.engine(this).onInteractiveResult(installed, detail)
        finish()
    }

    companion object {
        const val EXTRA_APK = "apk"

        /** Чи можна показати діалог встановлення за цим станом доріжки. */
        fun allows(gate: TreadmillGate?): Boolean = gate == TreadmillGate.SAFE_IDLE || gate == TreadmillGate.NO_FRAMES
        private const val KEY_PROMPTED = "prompted"
        private const val REQUEST_INSTALL = 1
        private const val WATCH_MS = 1_000L

        /** `Intent.EXTRA_INSTALL_RESULT` (прихований до API 24 як константа не всюди доступний). */
        private const val EXTRA_INSTALL_RESULT = "android.intent.extra.INSTALL_RESULT"
    }
}
