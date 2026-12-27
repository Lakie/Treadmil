package io.github.lakie.treadmill.updater

import java.security.MessageDigest

/**
 * Канал OTA і прямі URL активів GitHub Releases (ADR 0001, Р7.2). REST API не використовуємо
 * (ліміт 60 запитів/год без токена) — лише `github.com/<repo>/releases/.../download/...`.
 */
public sealed class OtaChannel {
    /** `stable`: останній реліз (тег `vX.Y.Z` з main). */
    public data object Stable : OtaChannel()

    /** `dev`: ковзний pre-release гілки з тегом `dev-<slug>`. */
    public data class Dev(val branch: String) : OtaChannel() {
        init {
            require(branch.isNotBlank()) { "порожня гілка" }
        }

        /** Тег так само, як його рахує `.github/workflows/release.yml` (job plan). */
        val tag: String get() = "dev-" + slug(branch)
    }

    public val name: String get() = if (this is Stable) "stable" else "dev"

    public fun manifestUrl(repo: String): String = releaseBase(repo) + when (this) {
        Stable -> "latest/download/$MANIFEST"
        is Dev -> "download/$tag/$MANIFEST"
    }

    public fun signatureUrl(repo: String): String = manifestUrl(repo) + SIGNATURE_SUFFIX

    /**
     * URL активу. Для `stable` — за тегом з маніфесту, а не `latest`: інакше між завантаженням
     * маніфесту й APK «останній» реліз може змінитись (sha256 тоді все одно не зійдеться).
     */
    public fun assetUrl(repo: String, manifest: UpdateManifest, asset: ManifestAsset): String =
        releaseBase(repo) + "download/${manifest.tag}/${asset.name}"

    /** Чи маніфест справді з цього каналу й репозиторію (захист від підкладання чужого підписаного маніфесту). */
    public fun accepts(repo: String, manifest: UpdateManifest): String? = when {
        !manifest.repo.equals(repo, ignoreCase = true) -> "маніфест з іншого репозиторію: ${manifest.repo}"
        manifest.channel != name -> "маніфест каналу ${manifest.channel}, а очікується $name"
        this is Dev && manifest.tag != tag -> "маніфест гілки з тегом ${manifest.tag}, а очікується $tag"
        this is Stable && !STABLE_TAG.matches(manifest.tag) -> "тег stable має бути vX.Y.Z: ${manifest.tag}"
        !TAG.matches(manifest.tag) -> "недопустимий тег ${manifest.tag}"
        else -> null
    }

    public companion object {
        public const val MANIFEST: String = "manifest.json"
        public const val SIGNATURE_SUFFIX: String = ".sig"
        private val REPO = Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")
        private val TAG = Regex("[A-Za-z0-9._-]{1,200}")
        private val STABLE_TAG = Regex("v[0-9]+\\.[0-9]+\\.[0-9]+([.-][A-Za-z0-9.-]+)?")

        private fun releaseBase(repo: String): String {
            require(REPO.matches(repo)) { "некоректний репозиторій '$repo'" }
            return "https://github.com/$repo/releases/"
        }

        /**
         * Слаг гілки: символи поза `A-Za-z0-9._-` → `-`, повтори `-` стискаються, крайні прибираються;
         * якщо слаг відрізняється від імені — додається `-` і 6 hex SHA-256 імені (як у release.yml).
         */
        public fun slug(branch: String): String {
            val replaced = branch.map { if (it.isLetterOrDigit() && it.code < 128 || it in "._-") it else '-' }.joinToString("")
            val slug = replaced.replace(Regex("-+"), "-").trim('-')
            require(slug.isNotEmpty()) { "гілка '$branch' дає порожній тег" }
            if (slug == branch) return slug
            val hash = MessageDigest.getInstance("SHA-256").digest(branch.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            return slug + "-" + hash.take(6)
        }
    }
}
