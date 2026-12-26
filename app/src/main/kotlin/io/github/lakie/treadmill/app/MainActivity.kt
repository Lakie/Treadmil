package io.github.lakie.treadmill.app

import android.app.Activity
import android.os.Bundle
import android.widget.TextView
import io.github.lakie.treadmill.BuildConfig
import io.github.lakie.treadmill.R

/**
 * Етап 0: мінімальний домашній екран — назва, версія і номер збірки, щоб бачити,
 * яка збірка стоїть на планшеті. Класичні View (Compose — після спайку С1, ADR 0001, Р2).
 */
class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        findViewById<TextView>(R.id.version).text =
            getString(R.string.version_format, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)
        findViewById<TextView>(R.id.build).text =
            getString(R.string.build_format, BuildConfig.BUILD_NUMBER, BuildConfig.GIT_SHA.take(SHORT_SHA), BuildConfig.OTA_CHANNEL)
        val key = if (BuildConfig.OTA_MANIFEST_PUBKEY.isNotEmpty()) R.string.ota_key_set else R.string.ota_key_missing
        findViewById<TextView>(R.id.ota).text = getString(R.string.ota_format, BuildConfig.OTA_REPO, getString(key))
    }

    // HOME-активність: «Назад» нікуди не веде.
    @Deprecated("Activity.onBackPressed застарів з API 33, але minSdk = 23")
    override fun onBackPressed() = Unit

    private companion object {
        const val SHORT_SHA = 7
    }
}
