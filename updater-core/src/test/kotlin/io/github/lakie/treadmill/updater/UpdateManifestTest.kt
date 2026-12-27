package io.github.lakie.treadmill.updater

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class UpdateManifestTest {
    private val sha = "a".repeat(64)

    private fun manifest(
        schema: String = "1",
        channel: String = "\"dev\"",
        versionCode: String = "1042",
        assets: String = """[{"role":"app","name":"treadmill-app.apk","packageName":"p.q","size":10,"sha256":"$sha"}]""",
        extra: String = "",
    ) = """{"schema":$schema,"channel":$channel,"tag":"dev-main","repo":"Lakie/Treadmil","versionCode":$versionCode,
        |"versionName":"0.1","gitSha":"abc","builtAt":"2026-12-26T00:00:00Z","minUpdaterVersion":0,"minDbVersion":0,
        |"assets":$assets,"notes":"x\n\u0430"$extra}""".trimMargin().toByteArray()

    @Test
    fun `valid manifest parses`() {
        val m = UpdateManifest.parse(manifest())
        assertEquals(1042, m.versionCode)
        assertEquals("x\nа", m.notes)
        assertEquals(10, m.asset("app")?.size)
    }

    @Test
    fun `malformed or unexpected manifests are rejected`() {
        val bad = listOf(
            manifest(schema = "2"),
            manifest(channel = "\"beta\""),
            manifest(versionCode = "0"),
            manifest(versionCode = "1.5"),
            manifest(versionCode = "99999999999"),
            manifest(assets = """[{"role":"app","name":"../x.apk","packageName":"p","size":1,"sha256":"$sha"}]"""),
            manifest(assets = """[{"role":"app","name":"a.apk","packageName":"p","size":1,"sha256":"${"A".repeat(64)}"}]"""),
            manifest(assets = """[{"role":"app","name":"a.apk","packageName":"p","size":0,"sha256":"$sha"}]"""),
            manifest(
                assets = """[{"role":"app","name":"a.apk","packageName":"p","size":1,"sha256":"$sha"},
                    {"role":"app","name":"b.apk","packageName":"p","size":1,"sha256":"$sha"}]""",
            ),
            manifest(extra = ""","schema":1"""),
            "[]".toByteArray(),
            "{".toByteArray(),
            (String(manifest()) + "x").toByteArray(),
            ByteArray(UpdateManifest.MAX_BYTES + 1) { ' '.code.toByte() },
        )
        bad.forEachIndexed { i, bytes -> assertFailsWith<ManifestException>("випадок $i") { UpdateManifest.parse(bytes) } }
    }
}
