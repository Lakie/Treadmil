package io.github.lakie.treadmill.app.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import android.widget.Toast
import io.github.lakie.treadmill.R
import io.github.lakie.treadmill.console.DefaultHome

/** Типовий домашній екран: перевірка й відкриття вибору (див. [DefaultHome]). */
internal object HomeSetup {
    private fun homeIntent() = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)

    fun isDefault(context: Context): Boolean {
        val info = context.packageManager.resolveActivity(homeIntent(), PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo
        return DefaultHome.isOurs(info?.packageName, info?.name, context.packageName)
    }

    /** Налаштування «Домашній екран», а якщо їх немає — системний вибір HOME з підказкою. */
    fun open(context: Context) {
        val settings = Intent(Settings.ACTION_HOME_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (settings.resolveActivity(context.packageManager) != null) {
            try {
                context.startActivity(settings)
                return
            } catch (_: ActivityNotFoundException) {
            }
        }
        val label = context.getString(R.string.app_name)
        Toast.makeText(context, "Оберіть «$label» → «Завжди»", Toast.LENGTH_LONG).show()
        try {
            context.startActivity(homeIntent().addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: ActivityNotFoundException) {
        }
    }
}
