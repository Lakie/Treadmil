package io.github.lakie.treadmill.app.service

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import io.github.lakie.treadmill.api.TreadmillApi
import io.github.lakie.treadmill.control.Caller
import io.github.lakie.treadmill.control.HistoryAccess

/**
 * «Чи може застосунок читати історію» — для `HistoryProvider` головного процесу. Живе в `:link`,
 * де сховище дозволів (prefs процесу сервісу), і відповідає синхронно через
 * `ContentResolver.call` — без прив'язки до сервісу й без кешу в іншому процесі: відкликання діє
 * з наступного запиту. Не експортується; додатково перевіряємо, що викликає наш uid.
 *
 * Лінк не піднімаємо: досить сховища дозволів і наших сертифікатів ([HistoryAccess]).
 */
class HistoryAccessProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (Binder.getCallingUid() != Process.myUid()) throw SecurityException("лише консоль")
        if (method != METHOD_HISTORY) return null
        val ctx = context ?: return result(false)
        return result(arg != null && extras != null && allowed(ctx, extras.getInt(EXTRA_UID, -1), arg))
    }

    private fun allowed(ctx: Context, uid: Int, pkg: String): Boolean {
        if (uid < 0) return false
        val pm = ctx.packageManager
        // Пакет справді належить uid, від якого прийшов запит до провайдера.
        if (pm.getPackagesForUid(uid)?.contains(pkg) != true) return false
        val admin = pm.checkPermission(ctx.packageName + TreadmillApi.ADMIN_PERMISSION_SUFFIX, pkg) == PackageManager.PERMISSION_GRANTED
        val caller = Caller(uid, pkg, Signing.certsOf(ctx, pkg), hasSignaturePermission = admin)
        return HistoryAccess.allowed(caller, Signing.certsOf(ctx, ctx.packageName), PrefsGrantStore(ServiceRuntime.prefs(ctx)))
    }

    private fun result(allowed: Boolean) = Bundle().apply { putBoolean(KEY_ALLOWED, allowed) }

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, selectionArgs: Array<String>?, sortOrder: String?): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?): Int = 0

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<String>?): Int = 0

    companion object {
        const val METHOD_HISTORY = "history_access"
        const val EXTRA_UID = "uid"
        const val KEY_ALLOWED = "allowed"

        fun uri(context: Context): Uri = Uri.parse("content://${context.packageName}.historyaccess")

        /**
         * З головного процесу: чи дозволено пакету [pkg] з [uid] читати історію. Будь-яка помилка
         * (процес `:link` недоступний) — відмова.
         */
        fun check(context: Context, uid: Int, pkg: String): Boolean {
            val identity = Binder.clearCallingIdentity()
            return try {
                context.contentResolver.call(uri(context), METHOD_HISTORY, pkg, Bundle().apply { putInt(EXTRA_UID, uid) })
                    ?.getBoolean(KEY_ALLOWED, false) == true
            } catch (_: RuntimeException) {
                false
            } finally {
                Binder.restoreCallingIdentity(identity)
            }
        }
    }
}
