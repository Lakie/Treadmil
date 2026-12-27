package io.github.lakie.treadmill.console

/**
 * Чи консоль — типовий домашній екран. На API 23 без root і system-прав задати HOME програмно не
 * можна, тож лаунчер лише підказує людині (R804, stage4-p4-output.md: після перезавантаження —
 * вибір домашнього екрана).
 *
 * Вхід — результат `PackageManager.resolveActivity(ACTION_MAIN + CATEGORY_HOME, MATCH_DEFAULT_ONLY)`:
 * пакет і клас знайденої активності (`null` — нічого). Типового немає, якщо резолвиться вибір
 * (`com.android.internal.app.ResolverActivity` у пакеті `android` або інший «chooser»).
 */
public object DefaultHome {
    public const val BANNER_TEXT: String = "Зробіть консоль домашнім екраном, щоб вона відкривалась після вмикання"

    public fun isOurs(resolvedPackage: String?, resolvedClass: String?, ourPackage: String): Boolean {
        if (resolvedPackage == null || resolvedClass == null) return false
        if (isChooser(resolvedPackage, resolvedClass)) return false
        return resolvedPackage == ourPackage
    }

    /** Системний вибір застосунку замість типового. */
    public fun isChooser(resolvedPackage: String, resolvedClass: String): Boolean =
        resolvedPackage == "android" || resolvedClass.endsWith(".ResolverActivity") || resolvedClass.endsWith(".ChooserActivity")
}
