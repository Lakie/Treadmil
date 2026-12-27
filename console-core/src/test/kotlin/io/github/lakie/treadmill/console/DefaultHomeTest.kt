package io.github.lakie.treadmill.console

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DefaultHomeTest {
    private val ours = "io.github.lakie.treadmill"

    @Test
    fun `our activity as the resolved home means the console is the default`() {
        assertTrue(DefaultHome.isOurs(ours, "$ours.app.MainActivity", ours))
    }

    @Test
    fun `the system chooser means no default home is set`() {
        assertFalse(DefaultHome.isOurs("android", "com.android.internal.app.ResolverActivity", ours))
        assertFalse(DefaultHome.isOurs("com.android.internal.app", "com.android.internal.app.ResolverActivity", ours))
        assertFalse(DefaultHome.isOurs(ours, "$ours.ResolverActivity", ours), "чужий клас-вибір навіть у нашому пакеті — ні")
    }

    @Test
    fun `another launcher or nothing resolved means not ours`() {
        assertFalse(DefaultHome.isOurs("com.android.launcher3", "com.android.launcher3.Launcher", ours))
        assertFalse(DefaultHome.isOurs(null, null, ours))
        assertFalse(DefaultHome.isOurs(ours, null, ours))
        assertFalse(DefaultHome.isOurs("$ours.updater", "$ours.updater.UpdaterActivity", ours), "схожий пакет — ні")
    }
}
