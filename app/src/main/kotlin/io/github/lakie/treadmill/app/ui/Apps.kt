package io.github.lakie.treadmill.app.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ResolveInfo
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import io.github.lakie.treadmill.R
import io.github.lakie.treadmill.app.panel.PanelService
import io.github.lakie.treadmill.console.LauncherTile

/** Запуск чужих застосунків на весь екран з тонкою панеллю поверх (5.8, ADR Р13). */
object Apps {
    fun tiles(context: Context): List<LauncherTile> =
        LauncherTile.parse(context.resources.getStringArray(R.array.launcher_tiles).toList())

    fun isInstalled(context: Context, pkg: String?): Boolean = pkg != null && try {
        context.packageManager.getPackageInfo(pkg, 0)
        true
    } catch (_: Exception) {
        false
    }

    /** @return false, якщо застосунку немає. Полотно це ніяк не зачіпає. */
    fun open(activity: Activity, tile: LauncherTile): Boolean {
        val pkg = tile.packageName ?: return false
        val intent = if (tile.url != null) {
            Intent(Intent.ACTION_VIEW, Uri.parse(tile.url)).setPackage(pkg)
        } else {
            activity.packageManager.getLaunchIntentForPackage(pkg)
        } ?: return notInstalled(activity, tile.label)
        return launch(activity, intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), tile.label)
    }

    fun openResolved(activity: Activity, info: ResolveInfo) {
        val intent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setComponent(ComponentName(info.activityInfo.packageName, info.activityInfo.name))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        launch(activity, intent, info.loadLabel(activity.packageManager).toString())
    }

    /** Установлені застосунки з іконкою в лаунчері, крім нас. */
    fun installed(context: Context): List<ResolveInfo> {
        val pm = context.packageManager
        return pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .filter { it.activityInfo.packageName != context.packageName }
            .sortedBy { it.loadLabel(pm).toString().lowercase() }
    }

    /** «Стандартний лаунчер» — аварійний вихід у Launcher3 (5.1). */
    fun openStockLauncher(activity: Activity) {
        val pm = activity.packageManager
        val home = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)
            .firstOrNull { it.activityInfo.packageName != activity.packageName }
        if (home == null) {
            Toast.makeText(activity, "Стандартного лаунчера не знайдено", Toast.LENGTH_LONG).show()
            return
        }
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            .setComponent(ComponentName(home.activityInfo.packageName, home.activityInfo.name))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        launch(activity, intent, "Стандартний лаунчер", panel = false)
    }

    fun openAndroidSettings(activity: Activity) {
        launch(activity, Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), "Налаштування Android")
    }

    private fun launch(activity: Activity, intent: Intent, label: String, panel: Boolean = true): Boolean = try {
        if (panel) PanelService.externalOpened(activity, label, intent)
        activity.startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        if (panel) PanelService.externalClosed(activity)
        notInstalled(activity, label)
    } catch (_: SecurityException) {
        if (panel) PanelService.externalClosed(activity)
        notInstalled(activity, label)
    }

    private fun notInstalled(context: Context, label: String): Boolean {
        Toast.makeText(context, "«$label» не встановлено", Toast.LENGTH_LONG).show()
        return false
    }
}
