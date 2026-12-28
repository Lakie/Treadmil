package io.github.lakie.treadmill.app.console

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import io.github.lakie.treadmill.export.ClockSanity
import java.io.File

/** Мітка поточного завантаження: монотонний час іншого завантаження перераховувати не можна. */
internal object BootId {
    /** null — ядро не дало мітки (тоді [io.github.lakie.treadmill.console.ClockFixStore] перевіряє монотонний час). */
    val current: String? by lazy {
        try {
            File("/proc/sys/kernel/random/boot_id").readText().trim().takeIf { it.isNotEmpty() && it.length <= 64 }
        } catch (_: Exception) {
            null
        }
    }
}

/**
 * Годинник R804 без батарейки RTC (docs/dev/clock.md): після ввімкнення — 2011 рік, доки Android
 * не візьме час з мережі. Коли годинник переставлено (`ACTION_TIME_CHANGED`) і він валідний —
 * [onValid] (у головному потоці). Лише слухає: нічого не шле доріжці й не міняє час.
 */
internal class ClockWatch(private val context: Context, private val onValid: () -> Unit) {
    private var registered = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, intent: Intent?) {
            if (isValid) onValid()
        }
    }

    fun register() {
        if (registered) return
        registered = true
        context.registerReceiver(receiver, IntentFilter(Intent.ACTION_TIME_CHANGED))
        if (isValid) onValid()
    }

    companion object {
        val isValid: Boolean get() = ClockSanity.isValid(System.currentTimeMillis())

        fun monoNow(): Long = SystemClock.elapsedRealtime()
    }
}
