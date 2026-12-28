package io.github.lakie.treadmill.updater.agent

import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import io.github.lakie.treadmill.updater.InstallWindow

/**
 * Налаштування автооновлення для консолі (`docs/dev/auto-update.md`): лише `call()` і лише від
 * застосунку з нашим сертифікатом (перевірка за uid: signature-дозвіл, оголошений агентом, на
 * Android 6 не видається застосунку, встановленому раніше за агента).
 *
 * Методи: [METHOD_STATUS], [METHOD_SET] (extras [KEY_ENABLED], [KEY_WINDOW_START], [KEY_WINDOW_END]),
 * [METHOD_CLEAR_OWNER]. Відповідь — стан ([AutoUpdate.status]).
 */
class StatusProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context ?: return null
        if (ctx.packageManager.checkSignatures(Binder.getCallingUid(), Process.myUid()) != PackageManager.SIGNATURE_MATCH) {
            throw SecurityException("лише застосунки з сертифікатом консолі")
        }
        // Далі — від імені агента: DevicePolicyManager перевіряє uid викликача.
        val token = Binder.clearCallingIdentity()
        try {
            val auto = AutoUpdate(ctx)
            val log = Agent.log(ctx)
            when (method) {
                METHOD_STATUS -> Unit
                METHOD_SET -> extras?.let { e ->
                    if (e.containsKey(KEY_ENABLED)) {
                        auto.enabled = e.getBoolean(KEY_ENABLED)
                        log.append("автооновлення: ${if (auto.enabled) "увімкнено" else "вимкнено"} (з консолі)")
                    }
                    if (e.containsKey(KEY_WINDOW_START) && e.containsKey(KEY_WINDOW_END)) {
                        try {
                            auto.window = InstallWindow(e.getInt(KEY_WINDOW_START), e.getInt(KEY_WINDOW_END))
                            log.append("автооновлення: вікно ${auto.window.label()} (з консолі)")
                        } catch (_: IllegalArgumentException) {
                            // неправильне вікно — лишаємо попереднє
                        }
                    }
                    Agent.schedule(ctx)
                }
                METHOD_CLEAR_OWNER -> {
                    val ok = DeviceOwner.clear(ctx)
                    log.append(if (ok) "режим власника пристрою знято (з консолі)" else "режим власника пристрою не знято")
                }
                else -> return null
            }
            return auto.status()
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    companion object {
        const val METHOD_STATUS = "status"
        const val METHOD_SET = "set"
        const val METHOD_CLEAR_OWNER = "clearOwner"
        const val KEY_OWNER = "owner"
        const val KEY_ENABLED = "enabled"
        const val KEY_WINDOW_START = "windowStart"
        const val KEY_WINDOW_END = "windowEnd"
        const val KEY_LAST = "last"
        const val KEY_POSTPONE = "postpone"
    }
}
