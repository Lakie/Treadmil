package io.github.lakie.treadmill.updater

/** Актив релізу з маніфесту (`tools/release/make_manifest.py`). */
public data class ManifestAsset(
    val role: String,
    val name: String,
    val packageName: String,
    val size: Long,
    /** Малими літерами, 64 hex. */
    val sha256: String,
)

/** Маніфест OTA, schema 1 (ADR 0001, Р7.2). Створюється лише з байтів із валідним підписом. */
public data class UpdateManifest(
    val schema: Int,
    val channel: String,
    val tag: String,
    val repo: String,
    val versionCode: Int,
    val versionName: String,
    val gitSha: String,
    val builtAt: String,
    val minUpdaterVersion: Int,
    val minDbVersion: Int,
    val assets: List<ManifestAsset>,
    val notes: String,
) {
    public fun asset(role: String): ManifestAsset? = assets.firstOrNull { it.role == role }

    public companion object {
        public const val SCHEMA: Int = 1
        public const val MAX_BYTES: Int = 64 * 1024

        /** Розбирає маніфест. Кидає [ManifestException], якщо формат не той. */
        public fun parse(bytes: ByteArray): UpdateManifest {
            if (bytes.size > MAX_BYTES) throw ManifestException("маніфест завеликий: ${bytes.size} байтів")
            val root = try {
                Json.parse(String(bytes, Charsets.UTF_8))
            } catch (e: Json.JsonException) {
                throw ManifestException("не JSON: ${e.message}")
            }
            val o = root as? Map<*, *> ?: throw ManifestException("корінь не об'єкт")
            val schema = o.int("schema")
            if (schema != SCHEMA) throw ManifestException("непідтримувана schema $schema")
            val channel = o.string("channel")
            if (channel !in CHANNELS) throw ManifestException("невідомий канал '$channel'")
            val versionCode = o.int("versionCode")
            if (versionCode <= 0) throw ManifestException("versionCode має бути > 0")
            val assetsRaw = o["assets"] as? List<*> ?: throw ManifestException("немає assets")
            val assets = assetsRaw.map { a ->
                val m = a as? Map<*, *> ?: throw ManifestException("asset не об'єкт")
                val name = m.string("name")
                if (!SAFE_NAME.matches(name)) throw ManifestException("недопустиме ім'я активу '$name'")
                val sha = m.string("sha256")
                if (!SHA256_HEX.matches(sha)) throw ManifestException("поганий sha256 у '$name'")
                val size = m.long("size")
                if (size <= 0) throw ManifestException("поганий size у '$name'")
                ManifestAsset(m.string("role"), name, m.string("packageName"), size, sha)
            }
            if (assets.map { it.role }.toSet().size != assets.size) throw ManifestException("повторна роль активу")
            return UpdateManifest(
                schema = schema,
                channel = channel,
                tag = o.string("tag"),
                repo = o.string("repo"),
                versionCode = versionCode,
                versionName = o.string("versionName"),
                gitSha = o.string("gitSha"),
                builtAt = o.string("builtAt"),
                minUpdaterVersion = o.int("minUpdaterVersion"),
                minDbVersion = o.int("minDbVersion"),
                assets = assets,
                notes = o.optString("notes"),
            )
        }

        private val CHANNELS = setOf("stable", "dev")
        private val SAFE_NAME = Regex("[A-Za-z0-9._-]{1,100}")
        private val SHA256_HEX = Regex("[0-9a-f]{64}")

        private fun Map<*, *>.string(key: String): String =
            this[key] as? String ?: throw ManifestException("поле '$key' — не рядок або відсутнє")

        private fun Map<*, *>.optString(key: String): String = this[key] as? String ?: ""

        private fun Map<*, *>.long(key: String): Long =
            this[key] as? Long ?: throw ManifestException("поле '$key' — не ціле число або відсутнє")

        private fun Map<*, *>.int(key: String): Int {
            val v = long(key)
            if (v !in Int.MIN_VALUE..Int.MAX_VALUE) throw ManifestException("поле '$key' поза межами")
            return v.toInt()
        }
    }
}

public class ManifestException(message: String) : Exception(message)
