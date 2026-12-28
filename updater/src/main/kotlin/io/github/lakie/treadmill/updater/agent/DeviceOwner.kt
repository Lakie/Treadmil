package io.github.lakie.treadmill.updater.agent

import android.app.PendingIntent
import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import io.github.lakie.treadmill.updater.InstallResult
import io.github.lakie.treadmill.updater.Installer
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Адміністратор пристрою без політик — лише щоб агент міг стати device owner
 * (`dpm set-device-owner io.github.lakie.treadmill.updater/.agent.AdminReceiver`,
 * `docs/dev/auto-update.md`).
 */
class AdminReceiver : DeviceAdminReceiver()

/** Стан і зняття режиму власника пристрою. */
object DeviceOwner {
    private fun dpm(context: Context) = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager

    fun isOwner(context: Context): Boolean = try {
        dpm(context).isDeviceOwnerApp(context.packageName)
    } catch (_: RuntimeException) {
        false
    }

    /** Зняти режим власника (кнопка з підтвердженням у налаштуваннях консолі). Лише сам власник може. */
    @Suppress("DEPRECATION") // clearDeviceOwnerApp застарів з API 26; minSdk = targetSdk = 23.
    fun clear(context: Context): Boolean {
        if (!isOwner(context)) return false
        dpm(context).clearDeviceOwnerApp(context.packageName)
        return !isOwner(context)
    }
}

/**
 * Встановлення агента: тихе через `PackageInstaller.Session` — лише коли агент власник пристрою
 * і [silent] дозволено (автооновлення або кнопка людини); інакше — системний діалог (спосіб c),
 * як раніше. Перевірки маніфесту, sha256 і підпису робить [io.github.lakie.treadmill.updater.UpdateEngine]
 * до виклику — тут без послаблень і без змін.
 *
 * Знизити версію (відкат) PackageInstaller на Android 6 не вміє — [canDowngrade] = false.
 */
class AgentInstaller(private val context: Context, private val silent: Boolean, private val log: (String) -> Unit) : Installer {
    private val dialog = SystemInstaller(context)

    override fun silentAvailable(): Boolean = silent && DeviceOwner.isOwner(context)

    override fun canDowngrade(): Boolean = false

    override fun install(apk: File, allowDowngrade: Boolean): InstallResult {
        if (!silentAvailable()) return dialog.install(apk, allowDowngrade)
        if (allowDowngrade) return InstallResult(false, "PackageInstaller на Android 6 не знижує версію — потрібен adb")
        val pkg = AndroidApkInspector(context).inspect(apk)?.packageName
        val result = SessionInstall.run(context, apk)
        if (result.success && pkg == BuildConfig.APP_PACKAGE) {
            // Нова консоль — на передній план; здоров'я рахує наявний механізм (сигнал «здорова»).
            context.packageManager.getLaunchIntentForPackage(pkg)?.let {
                try {
                    context.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (e: RuntimeException) {
                    log("консоль не запустилась після встановлення: ${e.message}")
                }
            }
        }
        return result
    }

    override fun installInteractively(apk: File): Boolean = dialog.installInteractively(apk)
}

/** Один `PackageInstaller.Session`: запис APK, commit з `IntentSender`, очікування статусу. */
object SessionInstall {
    private const val ACTION_RESULT = "io.github.lakie.treadmill.updater.INSTALL_RESULT"
    private const val EXTRA_SESSION = "session"
    private const val WAIT_MINUTES = 5L

    private class Waiter {
        val latch = CountDownLatch(1)

        @Volatile
        var result: InstallResult? = null
    }

    private val waiters = ConcurrentHashMap<Int, Waiter>()

    fun run(context: Context, apk: File): InstallResult {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        val id = try {
            installer.createSession(params)
        } catch (e: IOException) {
            return InstallResult(false, "сесія PackageInstaller не створилась: ${e.message}")
        }
        val waiter = Waiter()
        waiters[id] = waiter
        try {
            installer.openSession(id).use { session ->
                apk.inputStream().use { input ->
                    session.openWrite("base.apk", 0, apk.length()).use { out ->
                        input.copyTo(out)
                        session.fsync(out)
                    }
                }
                val intent = Intent(context, InstallResultReceiver::class.java).setAction(ACTION_RESULT).putExtra(EXTRA_SESSION, id)
                val pending = PendingIntent.getBroadcast(context, id, intent, PendingIntent.FLAG_UPDATE_CURRENT)
                // Самооновлення агента завершить цей процес десь тут; результат прийде вже новому.
                session.commit(pending.intentSender)
            }
        } catch (e: IOException) {
            waiters.remove(id)
            runCatching { installer.abandonSession(id) }
            return InstallResult(false, "запис APK у сесію: ${e.message}")
        } catch (e: SecurityException) {
            waiters.remove(id)
            runCatching { installer.abandonSession(id) }
            return InstallResult(false, "PackageInstaller відмовив: ${e.message}")
        }
        if (!waiter.latch.await(WAIT_MINUTES, TimeUnit.MINUTES)) {
            waiters.remove(id)
            return InstallResult(false, "немає статусу встановлення за $WAIT_MINUTES хв")
        }
        return waiter.result ?: InstallResult(false, "статус невідомий")
    }

    /** Статус від системи ([InstallResultReceiver]). */
    fun onResult(context: Context, intent: Intent) {
        val id = intent.getIntExtra(EXTRA_SESSION, -1)
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
        val result = when (status) {
            PackageInstaller.STATUS_SUCCESS -> InstallResult(true, "Success")
            // Власнику пристрою підтвердження не потрібне; якщо система все ж просить — не показуємо
            // (автооновлення без людини), а вважаємо невдачею.
            PackageInstaller.STATUS_PENDING_USER_ACTION -> InstallResult(false, "система просить підтвердження — агент не власник пристрою?")
            else -> InstallResult(false, "статус $status: $message")
        }
        val waiter = waiters.remove(id)
        if (waiter == null) {
            // Процес агента перезапускався (самооновлення) — лише журнал.
            Agent.log(context).append("PackageInstaller (сесія $id): ${if (result.success) "встановлено" else result.output}")
            return
        }
        waiter.result = result
        waiter.latch.countDown()
    }
}

/** Статус сесії `PackageInstaller` (не експортується; PendingIntent — від нашого ж застосунку). */
class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        SessionInstall.onResult(context, intent)
    }
}
