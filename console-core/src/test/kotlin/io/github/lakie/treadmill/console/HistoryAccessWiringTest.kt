package io.github.lakie.treadmill.console

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Історія — лише зі згоди на консолі: перевірка проводки в `:app` (логіку дозволу перевіряє
 * `HistoryAccessTest` у `:control`). Читає джерела й маніфест `:app`.
 */
class HistoryAccessWiringTest {
    private val app = File("../app/src/main")
    private fun src(path: String) = File(app, "kotlin/io/github/lakie/treadmill/app/$path").readText()

    @Test
    fun `every history query asks the link process for consent before touching the database`() {
        val provider = src("export/HistoryProvider.kt")
        val query = provider.substringAfter("override fun query(").substringBefore("\n    }")
        val body = query.substringAfter("{").lines().map { it.trim() }.filter { it.isNotEmpty() }
        assertEquals("requireHistoryAccess()", body.first(), "перший рядок query — перевірка згоди")
        assertTrue(Regex("""if \(uid == Process\.myUid\(\)\) return""").containsMatchIn(provider), "без перевірки — лише власний процес")
        assertTrue(provider.contains("HistoryAccessProvider.check(context!!, uid, pkg)"))
        assertTrue(provider.contains("throw SecurityException"))
        // Запис заборонено.
        listOf("insert", "update", "delete").forEach { m ->
            assertTrue(Regex("""override fun $m\([^)]*\)[^=]*=\s*throw UnsupportedOperationException""").containsMatchIn(provider), m)
        }
    }

    @Test
    fun `history changes are never announced to observers, who need no permission`() {
        // registerContentObserver на URI провайдера дозволу не потребує: notifyChange сказав би будь-кому, коли людина тренується.
        app.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { f ->
            val text = f.readText()
            listOf("notifyChange(", "setNotificationUri(").forEach { assertTrue(!text.contains(it), "${f.name}: $it") }
        }
    }

    @Test
    fun `the consent check fails closed and accepts only our own uid`() {
        val access = src("service/HistoryAccessProvider.kt")
        assertTrue(access.contains("if (Binder.getCallingUid() != Process.myUid()) throw SecurityException"))
        assertTrue(access.contains("pm.getPackagesForUid(uid)?.contains(pkg) != true) return false"), "пакет має належати uid")
        assertTrue(Regex("""catch \(_: RuntimeException\) \{\s*false""").containsMatchIn(access), "помилка — відмова")
        assertTrue(access.contains("HistoryAccess.allowed("))
    }

    @Test
    fun `the manifest keeps READ_HISTORY a plain claim and the grants provider private to the link process`() {
        val manifest = File(app, "AndroidManifest.xml").readText()
        val perm = manifest.substringAfter("permission.READ_HISTORY\"").substringBefore("/>")
        assertTrue(perm.contains("android:protectionLevel=\"normal\""), perm)
        val history = manifest.substringAfter(".app.export.HistoryProvider\"").substringBefore("/>")
        assertTrue(history.contains("android:readPermission=\"\${applicationId}.permission.READ_HISTORY\""), history)
        val access = manifest.substringAfter(".app.service.HistoryAccessProvider\"").substringBefore("/>")
        assertTrue(access.contains("android:exported=\"false\"") && access.contains("android:process=\":link\""), access)
    }

    @Test
    fun `only apps that claimed READ_HISTORY can raise the consent dialog`() {
        val service = src("service/TreadmillService.kt")
        val method = service.substringAfter("override fun requestHistoryAccess(): Int {").substringBefore("\n        }")
        assertTrue(method.contains("TreadmillApi.HISTORY_PERMISSION_SUFFIX"), method)
        assertTrue(method.contains("return ResultCode.NOT_ALLOWED"))
        assertTrue(method.contains("runtime.core.requestHistoryAccess(caller)"))
    }
}
