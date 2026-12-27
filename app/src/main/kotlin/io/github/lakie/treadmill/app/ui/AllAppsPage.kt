package io.github.lakie.treadmill.app.ui

import android.view.Gravity
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.ScrollView

/**
 * «Усі застосунки» (5.1): установлені застосунки + «Стандартний лаунчер» (аварійний вихід у
 * Launcher3) і «Налаштування Android».
 */
class AllAppsPage(shell: Shell) : PageView(shell) {
    private val a = activity
    override val view: LinearLayout = a.vertical().apply { setPadding(a.dp(24), a.dp(16), a.dp(24), a.dp(16)) }
    private val grid = GridLayout(a).apply { columnCount = 5 }

    init {
        val top = a.horizontal()
        top.addView(a.button("Стандартний лаунчер", 24, Palette.SURFACE_3) { Apps.openStockLauncher(a) }, lp(WRAP, a.dp(72)))
        top.space(a.dp(16))
        top.addView(a.button("Налаштування Android", 24, Palette.SURFACE_3) { Apps.openAndroidSettings(a) }, lp(WRAP, a.dp(72)))
        view.addView(top)
        val scroll = ScrollView(a)
        scroll.addView(grid)
        view.addView(scroll, lp(MATCH, 0, 1f).apply { topMargin = a.dp(16) })
    }

    override fun onShow() {
        grid.removeAllViews()
        val pm = a.packageManager
        Apps.installed(a).forEach { info ->
            val b = a.button(info.loadLabel(pm), 22, Palette.SURFACE_2, radiusDp = 16) { Apps.openResolved(a, info) }.apply {
                gravity = Gravity.CENTER
                val icon = info.loadIcon(pm)
                icon.setBounds(0, 0, a.dp(64), a.dp(64))
                setCompoundDrawables(null, icon, null, null)
                compoundDrawablePadding = a.dp(8)
                setPadding(a.dp(8), a.dp(12), a.dp(8), a.dp(12))
                maxLines = 2
            }
            grid.addView(b, GridLayout.LayoutParams().apply {
                width = a.dp(280)
                height = a.dp(170)
                setMargins(0, 0, a.dp(16), a.dp(16))
            })
        }
    }
}
