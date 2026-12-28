package io.github.lakie.treadmill.app.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.provider.Settings
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import io.github.lakie.treadmill.api.TreadmillApi
import io.github.lakie.treadmill.api.TreadmillState
import io.github.lakie.treadmill.app.console.ConsoleRuntime
import io.github.lakie.treadmill.app.hr.FoundSensor
import io.github.lakie.treadmill.app.hr.HrScanner
import io.github.lakie.treadmill.app.hr.LocationPermission
import io.github.lakie.treadmill.hr.SignalLevel

/** Підписи стану пульсометра з `TreadmillState` (API 4) — для налаштувань і плитки пульсу. */
object HeartRateText {
    fun sensorConfigured(s: TreadmillState?): Boolean = s != null && s.hrSensorState != TreadmillApi.HR_SENSOR_OFF

    /** «●●○» — рівень сигналу; порожньо, якщо невідомо. */
    fun signal(rssi: Int): String {
        val level = SignalLevel.of(rssi.takeIf { it != 0 })
        return if (level == 0) "" else "●".repeat(level) + "○".repeat(3 - level)
    }

    /** Короткий підпис під пульсом: джерело, батарея, сигнал або причина, чому пульс з поручнів. */
    fun source(s: TreadmillState?): String? {
        s ?: return null
        val battery = s.hrSensorBatteryPercent.takeIf { it in 0..100 }?.let { " · бат. $it %" }.orEmpty()
        return when {
            s.heartRateSource == TreadmillApi.HR_SOURCE_BLE -> "пульсометр$battery ${signal(s.hrSensorRssi)}".trimEnd()
            !sensorConfigured(s) -> null
            s.heartRateSource == TreadmillApi.HR_SOURCE_HANDRAIL -> "поручні — ${state(s).lowercase()}"
            else -> state(s)
        }
    }

    fun state(s: TreadmillState?): String = when (s?.hrSensorState) {
        TreadmillApi.HR_SENSOR_CONNECTED -> if (s.heartRateSource == TreadmillApi.HR_SOURCE_BLE) "Під'єднано" else "Під'єднано, пульс застарів"
        TreadmillApi.HR_SENSOR_CONNECTING -> "Під'єднуємо…"
        TreadmillApi.HR_SENSOR_RECONNECTING -> "Немає сигналу, перепідключаємо…"
        TreadmillApi.HR_SENSOR_BLUETOOTH_OFF -> "Bluetooth вимкнено"
        else -> "Не під'єднано"
    }
}

/**
 * «Налаштування › Пульсометр» (docs/dev/heart-rate.md): пошук лише дотиком (на Android 6 — з
 * дозволом на місцезнаходження), список з RSSI, «Під'єднати» / «Забути» для поточного профілю.
 * Під'єднується процес `:link`; тут лише вибір датчика.
 */
class HeartRateSettings(
    private val a: Activity,
    private val rt: ConsoleRuntime,
    private val content: LinearLayout,
    private val reopen: () -> Unit,
) {
    private var status: TextView? = null
    private val found = a.vertical()
    private var searchButton: TextView? = null

    fun build() {
        val profile = rt.profile()
        val bound = rt.hrBindings.get(profile.id)
        text("Нарукавний чи нагрудний пульсометр з Bluetooth (стандартний профіль пульсу, наприклад XOSS X2). " +
            "Поки він дає свіжий пульс, поручні не потрібні; замовкне — консоль сама перейде на поручні.", Palette.TEXT_2, 22)
        text("Профіль: ${profile.name}", Palette.TEXT, 24)
        if (!HrScanner.hasBluetooth()) {
            text("На цьому планшеті немає Bluetooth.", Palette.WARN, 24)
            return
        }
        if (bound != null) {
            val card = a.vertical().apply {
                background = rounded(Palette.SURFACE_2, a.dp(16))
                setPadding(a.dp(20), a.dp(16), a.dp(20), a.dp(16))
            }
            card.addView(a.label(bound.name, 26, Palette.TEXT, bold = true))
            status = a.label("", 22, Palette.TEXT_2).also { card.addView(it, lp(MATCH, WRAP).apply { topMargin = a.dp(8) }) }
            card.addView(a.button("Забути", 20, Palette.DANGER_BG, Palette.DANGER) {
                rt.hrBindings.forget(profile.id)
                rt.applyHeartRateSensor()
                reopen()
            }, lp(WRAP, a.dp(60)).apply { topMargin = a.dp(12) })
            content.addView(card, lp(MATCH, WRAP).apply { bottomMargin = a.dp(24) })
        } else {
            text("Пульсометр для цього профілю не вибрано.", Palette.TEXT_3, 22)
        }
        val row = a.horizontal()
        searchButton = a.button(if (HrScanner.scanning) "Шукаємо…" else "Шукати", 22) { search() }
        row.addView(searchButton, lp(WRAP, a.dp(72)).apply { rightMargin = a.dp(12) })
        row.addView(a.button("Налаштування Bluetooth", 20, Palette.SURFACE, Palette.TEXT_2) {
            runCatching { a.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
        }, lp(WRAP, a.dp(72)))
        content.addView(row, lp(MATCH, WRAP).apply { bottomMargin = a.dp(16) })
        content.addView(found, lp(MATCH, WRAP))
        text("Перед пошуком увімкніть пульсометр (на XOSS X2 — довге натискання) і вдягніть його. " +
            "Якщо список порожній — увімкніть «Місцезнаходження» в налаштуваннях Android: без нього Android 6 не показує Bluetooth-пристрої.",
            Palette.TEXT_3, 20)
        refresh()
    }

    /** З `SettingsPage.render()`: стан пульсометра наживо. */
    fun refresh() {
        val s = rt.state
        status?.text = buildString {
            append(HeartRateText.state(s))
            if (s != null && s.heartRateSource == TreadmillApi.HR_SOURCE_BLE && s.heartRateBpm > 0) append(" · ${s.heartRateBpm} уд/хв")
            s?.hrSensorBatteryPercent?.takeIf { it in 0..100 }?.let { append(" · батарея $it %") }
            s?.let { HeartRateText.signal(it.hrSensorRssi).takeIf { x -> x.isNotEmpty() }?.let { x -> append(" · сигнал $x") } }
        }
    }

    fun onHide() {
        HrScanner.cancel()
    }

    // ACTION_REQUEST_ENABLE: lint вимагає BLUETOOTH_CONNECT (API 31+); у нас targetSdk 23, BLUETOOTH — normal, є в маніфесті.
    @SuppressLint("MissingPermission")
    private fun search() {
        if (HrScanner.scanning) return
        if (!HrScanner.bluetoothOn()) {
            toast("Увімкніть Bluetooth")
            runCatching { a.startActivity(Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_ENABLE)) }
            return
        }
        LocationPermission.request(a) { granted ->
            if (!granted) {
                toast("Без дозволу Android 6 не шукає Bluetooth-пристрої")
                return@request
            }
            found.removeAllViews()
            searchButton?.text = "Шукаємо…"
            HrScanner.start(onUpdate = ::showFound) { error ->
                searchButton?.text = "Шукати"
                if (error != null) toast(error) else if (found.childCount == 0) toast("Нічого не знайдено")
            }
        }
    }

    private fun showFound(list: List<FoundSensor>) {
        found.removeAllViews()
        list.forEach { f ->
            val row = a.horizontal().apply {
                background = rounded(Palette.SURFACE_2, a.dp(12))
                setPadding(a.dp(16), a.dp(8), a.dp(16), a.dp(8))
            }
            val tag = if (f.heartRate) "пульсометр" else "інший пристрій"
            row.addView(a.label("${f.name}\n$tag · ${f.rssi} дБм ${HeartRateText.signal(f.rssi)}", 22, if (f.heartRate) Palette.TEXT else Palette.TEXT_3), lp(0, WRAP, 1f))
            row.addView(a.button("Під'єднати", 20) {
                HrScanner.cancel()
                searchButton?.text = "Шукати"
                rt.hrBindings.set(rt.profile().id, f)
                rt.applyHeartRateSensor()
                toast("${f.name}: під'єднуємо")
                reopen()
            }, lp(WRAP, a.dp(60)))
            found.addView(row, lp(MATCH, WRAP).apply { bottomMargin = a.dp(8) })
        }
    }

    private fun text(t: String, color: Int, size: Int) {
        content.addView(a.label(t, size, color), lp(MATCH, WRAP).apply { bottomMargin = a.dp(16) })
    }

    private fun toast(t: String) = Toast.makeText(a, t, Toast.LENGTH_LONG).show()
}
