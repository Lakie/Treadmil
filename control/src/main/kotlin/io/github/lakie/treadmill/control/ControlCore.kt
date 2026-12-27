package io.github.lakie.treadmill.control

import io.github.lakie.treadmill.link.CommandResult
import io.github.lakie.treadmill.link.ControlSource
import io.github.lakie.treadmill.link.ExternalPolicy
import io.github.lakie.treadmill.link.ArbiterState
import io.github.lakie.treadmill.link.LinkConfig
import io.github.lakie.treadmill.link.LinkSnapshot
import io.github.lakie.treadmill.link.Motion
import io.github.lakie.treadmill.link.TreadmillLink
import io.github.lakie.treadmill.protocol.TreadmillLimits

/**
 * Ядро `ITreadmill` без Android (ADR 0001, Р3a, Р4, Р5): хто може керувати і чим.
 *
 * - **Наші застосунки** (той самий сертифікат, що й у сервісу, або наш signature-дозвіл) отримують
 *   токен одразу, з роллю UI (дії людини), PROGRAM або EXTERNAL.
 * - **Сторонні** — завжди EXTERNAL(пакет). Дозвіл «керування» (швидкість, нахил, STOP) і «запуск»
 *   (START) видає людина на консолі ([ConsentRequest]), окремо, на пару пакет + сертифікат.
 *   Перший `requestControl` без дозволу «керування» і перший `start` без дозволу «запуск» дають
 *   [ResultCode.NEEDS_CONSENT] і показують запит; дію після згоди клієнт повторює сам — сервіс
 *   нічого не запускає «відкладено».
 * - Токен прив'язаний до uid викликача і до його Binder-ключа ([clientKey]): чужий uid з тим самим
 *   числом токена отримує [ResultCode.INVALID_TOKEN].
 *
 * **Інваріант «жодного автоматичного STOP»:** смерть клієнта ([clientDied]), [releaseControl],
 * перемикання лінку ([attach]) і [prepareForUpdate] нічого не шлють. Клієнт втрачає керування,
 * його команди руху викидаються з черги (`TreadmillLink.release`), полотно лишається як було.
 */
public class ControlCore(
    private val ownCerts: Set<String>,
    private val grants: GrantStore,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Після відмови той самий запит не показується стільки часу (захист від нав'язливих запитів). */
    private val denyCooldownMs: Long = DEFAULT_DENY_COOLDOWN_MS,
    /** Новий запит згоди — показати діалог на консолі. Викликається поза замком. */
    private val onConsentRequested: (ConsentRequest) -> Unit = {},
    /** Запит прийшов під час руху — неблокувальне сповіщення; діалог — пізніше, у спокої. Під замком: лише сигнал. */
    private val onConsentDeferred: (ConsentRequest) -> Unit = {},
    /** Показаний запит знято, бо полотно рушило (BUG-17): закрити діалог; запит знову відкладено. */
    private val onConsentWithdrawn: (ConsentRequest) -> Unit = {},
) : ExternalPolicy {

    private class Client(val token: Long, val caller: Caller, val clientKey: Any, val source: ControlSource)

    private val lock = Any()
    private var link: TreadmillLink? = null
    private var nextToken = 1L
    private var nextConsentId = 1L
    private val clients = LinkedHashMap<Long, Client>()
    private val consents = LinkedHashMap<Long, ConsentRequest>()
    private val deniedUntil = HashMap<String, Long>()
    private val shownConsents = HashSet<Long>()

    /** Коли запит показано (мс за [clock]): загублений діалог показується знову (BUG-15). */
    private val shownAtMs = HashMap<Long, Long>()

    /** Пакети з дозволами для політики лінку; незмінний знімок, читається без замка (лінк кличе з-під свого замка). */
    @Volatile
    private var policy: Map<String, Set<Capability>> = emptyMap()

    /**
     * Стан арбітра між лінками (🔴 рев'ю етапу 2): хто автоматичний і чи на паузі після ручного
     * втручання. Новий процес сервісу починає з утримання всіх автоматичних джерел.
     */
    private var carried: ArbiterState = ArbiterState.RESTART
    private var limits: TreadmillLimits = TreadmillLimits.DEFAULT

    /**
     * Новий лінк для нового транспорту: зі станом арбітра попереднього лінку і **утриманням** усіх
     * автоматичних джерел, доки полотно не побачимо в спокої або людина не натисне «Продовжити».
     */
    public fun newLink(config: LinkConfig = LinkConfig()): TreadmillLink = synchronized(lock) {
        val from = link?.arbiterState() ?: carried
        TreadmillLink(config, policy = this, arbiterState = from.copy(hold = true)).also { it.setLimits(limits) }
    }

    /** Підключити лінк (новий транспорт) або відключити (`null`). Старий лінк закриває власник — STOP не шлеться. */
    public fun attach(newLink: TreadmillLink?) {
        synchronized(lock) {
            link?.let { carried = it.arbiterState() }
            link = newLink
        }
    }

    /** Ліміти профілю (етап 3): діють на поточний і наступні лінки; обрізаються системними. */
    public fun setLimits(profileLimits: TreadmillLimits) {
        synchronized(lock) {
            limits = profileLimits
            link?.setLimits(profileLimits)
        }
    }

    public fun isTrusted(caller: Caller): Boolean =
        caller.hasSignaturePermission || (caller.certSha256.isNotEmpty() && caller.certSha256 == ownCerts)

    public fun snapshot(nowNanos: Long): LinkSnapshot? = synchronized(lock) { link }?.snapshot(nowNanos)

    // ------------------------------------------------------------------ Токени

    public fun requestControl(caller: Caller, role: ClientRole, clientKey: Any): TokenResult {
        var consent: ConsentRequest? = null
        val result = synchronized(lock) {
            val trusted = isTrusted(caller)
            val effectiveRole = if (trusted) role else ClientRole.EXTERNAL
            if (!trusted && Capability.CONTROL !in grants.granted(caller.packageName, caller.certSha256)) {
                val (code, show) = consentLocked(caller, Capability.CONTROL)
                consent = show
                return@synchronized TokenResult.rejected(code)
            }
            if (clients.values.count { it.caller.uid == caller.uid } >= MAX_TOKENS_PER_UID &&
                clients.values.none { it.clientKey == clientKey && it.caller.uid == caller.uid }
            ) {
                return@synchronized TokenResult.rejected(ResultCode.LIMIT)
            }
            clients.values.firstOrNull { it.clientKey == clientKey && it.caller.uid == caller.uid && it.source == sourceOf(caller, effectiveRole) }
                ?.let { return@synchronized TokenResult(it.token, ResultCode.OK) }
            val token = nextToken++
            clients[token] = Client(token, caller, clientKey, sourceOf(caller, effectiveRole))
            refreshPolicy()
            TokenResult(token, ResultCode.OK)
        }
        consent?.let(onConsentRequested)
        return result
    }

    /** Клієнт відмовився від керування. Його команди руху викидаються; STOP не шлеться. */
    public fun releaseControl(caller: Caller, token: Long): Int = synchronized(lock) {
        val client = clientLocked(caller, token) ?: return@synchronized ResultCode.INVALID_TOKEN
        removeLocked(listOf(client))
        ResultCode.OK
    }

    /**
     * Процес клієнта помер (`IBinder.DeathRecipient`). **Нічого не шлемо** — лише знімаємо його
     * керування і викидаємо його команди руху (якщо цим джерелом більше ніхто не керує).
     */
    public fun clientDied(clientKey: Any) {
        synchronized(lock) { removeLocked(clients.values.filter { it.clientKey == clientKey }) }
    }

    // ------------------------------------------------------------------ Керування

    public fun start(caller: Caller, token: Long, targetSpeedTenthsKmh: Int, targetInclinePercent: Int): Int {
        var consent: ConsentRequest? = null
        val code = synchronized(lock) {
            val client = clientLocked(caller, token) ?: return@synchronized ResultCode.INVALID_TOKEN
            val source = client.source
            if (source is ControlSource.External && !isTrusted(caller) &&
                Capability.START !in grants.granted(caller.packageName, caller.certSha256)
            ) {
                val (code, show) = consentLocked(caller, Capability.START)
                consent = show
                return@synchronized code
            }
            withLink { it.start(source, targetSpeedTenthsKmh, targetInclinePercent) }
        }
        consent?.let(onConsentRequested)
        return code
    }

    public fun setSpeed(caller: Caller, token: Long, speedTenthsKmh: Int): Int = synchronized(lock) {
        val client = clientLocked(caller, token) ?: return@synchronized ResultCode.INVALID_TOKEN
        withLink { it.setSpeed(client.source, speedTenthsKmh) }
    }

    public fun setIncline(caller: Caller, token: Long, inclinePercent: Int): Int = synchronized(lock) {
        val client = clientLocked(caller, token) ?: return@synchronized ResultCode.INVALID_TOKEN
        withLink { it.setIncline(client.source, inclinePercent) }
    }

    /** STOP — явна дія людини (UI) або стороннього застосунку з дозволом «керування». Програмі заборонено (лінк). */
    public fun stop(caller: Caller, token: Long): Int = synchronized(lock) {
        val client = clientLocked(caller, token) ?: return@synchronized ResultCode.INVALID_TOKEN
        withLink { it.stop(client.source) }
    }

    /** Повернути керування автоматичному джерелу після ручного втручання — лише людина (UI). */
    public fun resume(caller: Caller, token: Long): Int = synchronized(lock) {
        val client = clientLocked(caller, token) ?: return@synchronized ResultCode.INVALID_TOKEN
        if (client.source != ControlSource.LocalUi) return@synchronized ResultCode.NOT_ALLOWED
        val l = link ?: return@synchronized ResultCode.UNAVAILABLE
        l.resumeAutomatic()
        ResultCode.OK
    }

    /**
     * Р7.6: перед самопереустановкою — лише наш сертифікат і лише в спокої. Виняток — порт
     * відкритий довше за пробу і з нього не прийшло жодного байта ([silentPort], планшет без
     * доріжки). Лінк закривається, **STOP не шлеться**. Порт закриває власник лінку.
     */
    public fun prepareForUpdate(caller: Caller, nowNanos: Long, silentPort: Boolean): Int = synchronized(lock) {
        if (!isTrusted(caller)) return@synchronized ResultCode.NOT_ALLOWED
        // Без лінку стан полотна невідомий: лише тихий порт (планшет без доріжки).
        val l = link ?: return@synchronized if (silentPort) ResultCode.OK else ResultCode.NOT_SAFE
        val s = l.snapshot(nowNanos)
        if (!s.safeForUpdate && !(silentPort && s.status == null)) return@synchronized ResultCode.NOT_SAFE
        l.prepareForUpdate()
        ResultCode.OK
    }

    // ------------------------------------------------------------------ Історія

    /**
     * Запит доступу до історії тренувань (`ITreadmill.requestHistoryAccess`). Наш сертифікат — OK
     * без діалогу; вже дозволено — OK; інакше діалог згоди на консолі з тими самими захистами, що й
     * для керування: лише в спокої (під час руху — в черзі), ліміт запитів, пауза після відмови,
     * повторний показ.
     */
    public fun requestHistoryAccess(caller: Caller): Int {
        var consent: ConsentRequest? = null
        val code = synchronized(lock) {
            if (HistoryAccess.allowed(caller, ownCerts, grants)) return@synchronized ResultCode.OK
            val (code, show) = consentLocked(caller, Capability.HISTORY)
            consent = show
            code
        }
        consent?.let(onConsentRequested)
        return code
    }

    /** Чи може [caller] читати історію зараз (перевірка провайдера, без діалогу). */
    public fun hasHistoryAccess(caller: Caller): Boolean = synchronized(lock) { HistoryAccess.allowed(caller, ownCerts, grants) }

    // ------------------------------------------------------------------ Згода

    /** Запити, які вже можна показати людині (показані в спокої). */
    public fun pendingConsents(): List<ConsentRequest> = synchronized(lock) {
        withdrawIfMovingLocked()
        consents.values.filter { it.id in shownConsents }
    }

    /**
     * Відкладені запити (прийшли під час руху) — показати, якщо полотно зараз стоїть. Викликати
     * періодично; повертає щойно дозволені до показу.
     */
    public fun releaseDeferredConsents(nowNanos: Long): List<ConsentRequest> = synchronized(lock) {
        withdrawIfMovingLocked(nowNanos)
        // Лише стійкий спокій, не одиночний кадр зі швидкістю 0 посеред бігу (BUG-16).
        if (link?.snapshot(nowNanos)?.idleSettled != true) return@synchronized emptyList()
        val ready = consents.values.filter { it.id !in shownConsents }
        ready.forEach { markShownLocked(it.id) }
        ready
    }

    /**
     * Полотно рушило (зокрема кнопкою клавіатури), поки діалог згоди на екрані: запит знову
     * відкладається, діалог закривається ([onConsentWithdrawn]); схвалити його посеред бігу не можна.
     */
    private fun withdrawIfMovingLocked(nowNanos: Long = Long.MIN_VALUE) {
        if (shownConsents.isEmpty()) return
        val motion = link?.snapshot(nowNanos)?.motion ?: return
        if (motion != Motion.COUNTDOWN && motion != Motion.MOVING && motion != Motion.BRAKING) return
        val withdrawn = consents.values.filter { it.id in shownConsents }
        withdrawn.forEach {
            shownConsents -= it.id
            shownAtMs -= it.id
            onConsentWithdrawn(it)
        }
    }

    private fun markShownLocked(id: Long) {
        shownConsents += id
        shownAtMs[id] = clock()
    }

    /** Рішення людини на консолі. Дозвіл зберігається для пари пакет + сертифікат. */
    public fun resolveConsent(id: Long, allow: Boolean): Boolean = synchronized(lock) {
        withdrawIfMovingLocked()
        if (id !in shownConsents) return@synchronized false
        val request = consents.remove(id) ?: return@synchronized false
        shownConsents -= id
        shownAtMs -= id
        if (allow) {
            grants.grant(request.packageName, request.certSha256, request.capability)
        } else {
            deniedUntil[GrantKeys.key(request.packageName, request.certSha256) + "#" + request.capability] = clock() + denyCooldownMs
        }
        refreshPolicy()
        true
    }

    /** Відкликати дозвіл (налаштування). Активні клієнти пакета втрачають керування; STOP не шлеться. */
    public fun revoke(packageName: String, capability: Capability) {
        synchronized(lock) {
            grants.revoke(packageName, capability)
            if (capability == Capability.CONTROL) {
                removeLocked(clients.values.filter { it.source == ControlSource.External(packageName) && !isTrusted(it.caller) })
            }
            refreshPolicy()
        }
    }

    /** Відкликати всі дозволи пакета: активний клієнт втрачає керування, STOP не шлеться. */
    public fun revokeAll(packageName: String) {
        Capability.entries.forEach { revoke(packageName, it) }
    }

    public fun grantedPackages(): Map<String, Set<Capability>> = synchronized(lock) { grants.grantedPackages() }

    public fun activeClients(): List<Pair<String, ClientRole>> = synchronized(lock) {
        clients.values.map { it.caller.packageName to roleOf(it.source) }
    }

    // ------------------------------------------------------------------ ExternalPolicy (для лінку)

    override fun canControl(packageName: String): Boolean = Capability.CONTROL in policy[packageName].orEmpty()

    override fun canStart(packageName: String): Boolean = Capability.START in policy[packageName].orEmpty()

    // ------------------------------------------------------------------ Внутрішнє

    private inline fun withLink(block: (TreadmillLink) -> CommandResult): Int {
        val l = link ?: return ResultCode.UNAVAILABLE
        return ResultCode.of(block(l))
    }

    private fun clientLocked(caller: Caller, token: Long): Client? = clients[token]?.takeIf { it.caller.uid == caller.uid && it.caller.packageName == caller.packageName }

    private fun removeLocked(gone: List<Client>) {
        if (gone.isEmpty()) return
        gone.forEach { clients.remove(it.token) }
        val l = link
        for (source in gone.map { it.source }.toSet()) {
            if (clients.values.any { it.source == source }) continue
            l?.release(source)
            // Без лінку джерело забуваємо і в перенесеному стані, щоб воно не тримало «зайнято».
            if (l == null && carried.automatic == source) carried = carried.copy(automatic = null, paused = false)
        }
        refreshPolicy()
    }

    private fun sourceOf(caller: Caller, role: ClientRole): ControlSource = when (role) {
        ClientRole.UI -> ControlSource.LocalUi
        ClientRole.PROGRAM -> ControlSource.Program
        ClientRole.EXTERNAL -> ControlSource.External(caller.packageName)
    }

    private fun roleOf(source: ControlSource): ClientRole = when (source) {
        ControlSource.LocalUi -> ClientRole.UI
        ControlSource.Program -> ClientRole.PROGRAM
        else -> ClientRole.EXTERNAL
    }

    /**
     * Код для дії без дозволу і запит, який треба показати зараз. Діалог згоди — **лише в спокої**:
     * під час бігу повноекранний запит міг би відволікти людину на доріжці. Тоді запит чекає в
     * черзі ([ResultCode.NEEDS_CONSENT_LATER]), а сервіс показує неблокувальне сповіщення.
     */
    private fun consentLocked(caller: Caller, capability: Capability): Pair<Int, ConsentRequest?> {
        withdrawIfMovingLocked()
        val existing = consents.values.firstOrNull { it.packageName == caller.packageName && it.certSha256 == caller.certSha256 && it.capability == capability }
        if (existing != null) {
            if (existing.id !in shownConsents) return ResultCode.NEEDS_CONSENT_LATER to null
            // Діалог могли закрити не кнопкою (HOME, рестарт процесу): через [CONSENT_RESHOW_MS] показуємо знову (BUG-15).
            val shownAt = shownAtMs[existing.id] ?: Long.MIN_VALUE
            if (clock() - shownAt >= CONSENT_RESHOW_MS && idleLocked(Long.MIN_VALUE)) {
                shownAtMs[existing.id] = clock()
                return ResultCode.NEEDS_CONSENT to existing
            }
            return ResultCode.NEEDS_CONSENT to null
        }
        val request = requestConsentLocked(caller, capability) ?: return ResultCode.NOT_ALLOWED to null
        if (!idleLocked(Long.MIN_VALUE)) {
            onConsentDeferred(request)
            return ResultCode.NEEDS_CONSENT_LATER to null
        }
        markShownLocked(request.id)
        return ResultCode.NEEDS_CONSENT to request
    }

    private fun idleLocked(nowNanos: Long): Boolean = link?.snapshot(nowNanos)?.motion == Motion.IDLE

    private fun hasPendingConsent(caller: Caller, capability: Capability): Boolean =
        consents.values.any { it.packageName == caller.packageName && it.certSha256 == caller.certSha256 && it.capability == capability }

    /** Новий запит або `null`, якщо такий уже чекає чи нещодавно відхилений. */
    private fun requestConsentLocked(caller: Caller, capability: Capability): ConsentRequest? {
        if (hasPendingConsent(caller, capability)) return null
        val deniedKey = GrantKeys.key(caller.packageName, caller.certSha256) + "#" + capability
        deniedUntil[deniedKey]?.let { if (clock() < it) return null else deniedUntil.remove(deniedKey) }
        if (consents.size >= MAX_PENDING_CONSENTS) return null
        val request = ConsentRequest(nextConsentId++, caller.packageName, caller.certSha256, capability)
        consents[request.id] = request
        return request
    }

    /**
     * Політика лінку: сторонній пакет має дозвіл, лише поки в нього є активний токен, і лише
     * для сертифіката, з яким цей токен видано.
     */
    private fun refreshPolicy() {
        val map = HashMap<String, MutableSet<Capability>>()
        for (c in clients.values) {
            val source = c.source as? ControlSource.External ?: continue
            val caps = if (isTrusted(c.caller)) Capability.entries.toSet() else grants.granted(c.caller.packageName, c.caller.certSha256)
            map.getOrPut(source.packageName) { HashSet() } += caps
        }
        policy = map
    }

    public companion object {
        public const val DEFAULT_DENY_COOLDOWN_MS: Long = 10 * 60 * 1000L
        public const val MAX_PENDING_CONSENTS: Int = 4
        public const val MAX_TOKENS_PER_UID: Int = 8

        /** Показаний, але без відповіді запит показується знову після цього часу (BUG-15). */
        public const val CONSENT_RESHOW_MS: Long = 2 * 60 * 1000L
    }
}
