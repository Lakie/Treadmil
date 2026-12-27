package io.github.lakie.treadmill.updater.agent

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Looper
import android.os.RemoteException
import io.github.lakie.treadmill.api.ITreadmill
import io.github.lakie.treadmill.api.TreadmillApi
import io.github.lakie.treadmill.updater.ChangeLog
import io.github.lakie.treadmill.updater.ServiceGateView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Клієнт `ITreadmill` для агента (ADR 0001, Р7.1, Р7.6): стан доріжки для гейту і
 * `prepareForUpdate()` перед встановленням `:app`. Викликати лише з робочого потоку агента
 * (відповідь `bindService` приходить у головний потік).
 *
 * Сервіс не запускаємо (`flags = 0`): якщо він не працює, порт ніхто не тримає — агент читає його сам.
 */
class TreadmillClient(private val context: Context, private val appPackage: String, private val log: (String) -> Unit, private val changes: ChangeLog? = null) {

    /** Останній гейт узято із сервісу (а не зондом порту): тоді недоступний сервіс на prepare — «відкласти». */
    @Volatile
    private var gateFromService = false

    /** Стан для гейту або `null`, якщо сервіс недоступний. */
    fun gateView(): ServiceGateView? = withService { s ->
        val st = s.state
        ServiceGateView(
            treadmillPort = st.transportMode == TreadmillApi.MODE_TREADMILL,
            portOpen = st.portOpen,
            portError = st.portError != null,
            openForMs = st.portOpenForMs,
            bytesSinceOpen = st.bytesSinceOpen,
            safeForUpdate = st.safeForUpdate,
        ).also { v ->
            // Лише зміна стану гейту; лічильники байтів і часу відкриття — не стан.
            val state = "${v.treadmillPort} ${v.portOpen} ${v.portError} ${v.safeForUpdate} ${st.portError}"
            if (changes != null) changes.log("service", state, "сервіс доріжки: $st") else log("сервіс доріжки: $st")
        }
    }.also { gateFromService = it != null && it.treadmillPort }

    /**
     * `true` — сервіс закрив порт без STOP, або сервісу немає, а гейт перевірено зондом порту.
     * `false` — сервіс відмовив (доріжка не в спокої) **або** гейт брався із сервісу, а тепер він
     * не відповідає: стан полотна невідомий, відкладаємо (fail-closed).
     */
    fun prepareForUpdate(): Boolean {
        val code = withService { it.prepareForUpdate() } ?: return !gateFromService.also {
            if (it) log("prepareForUpdate: сервіс доріжки не відповідає — відкладено")
        }
        log("prepareForUpdate: код $code")
        return code == TreadmillApi.RESULT_OK
    }

    private fun <T> withService(block: (ITreadmill) -> T): T? {
        check(Looper.myLooper() != Looper.getMainLooper()) { "TreadmillClient — не з головного потоку" }
        val latch = CountDownLatch(1)
        var binder: IBinder? = null
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                binder = service
                latch.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName?) = Unit
        }
        val intent = Intent(TreadmillApi.ACTION_BIND).setPackage(appPackage)
        val bound = try {
            context.bindService(intent, connection, 0)
        } catch (e: SecurityException) {
            log("сервіс доріжки: ${e.message}")
            false
        }
        try {
            if (!bound || !latch.await(BIND_TIMEOUT_MS, TimeUnit.MILLISECONDS)) return null
            return block(ITreadmill.Stub.asInterface(binder ?: return null))
        } catch (e: RemoteException) {
            log("сервіс доріжки: ${e.message}")
            return null
        } catch (e: SecurityException) {
            log("сервіс доріжки: ${e.message}")
            return null
        } finally {
            if (bound) context.unbindService(connection)
        }
    }

    private companion object {
        const val BIND_TIMEOUT_MS = 3_000L
    }
}
