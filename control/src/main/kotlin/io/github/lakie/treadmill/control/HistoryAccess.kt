package io.github.lakie.treadmill.control

/**
 * Хто читає історію тренувань (`HistoryProvider`). Окремо від [ControlCore], щоб процес `:link`
 * міг відповісти провайдеру без підняття лінку: досить сховища дозволів і власних сертифікатів.
 *
 * Дозволено: наш сертифікат (або signature-дозвіл адміністратора) — без діалогу; інакше — лише
 * пара пакет + **точний набір сертифікатів**, для якої людина на консолі дала [Capability.HISTORY].
 */
public object HistoryAccess {
    public fun allowed(caller: Caller, ownCerts: Set<String>, grants: GrantStore): Boolean {
        if (caller.hasSignaturePermission || (caller.certSha256.isNotEmpty() && caller.certSha256 == ownCerts)) return true
        if (caller.certSha256.isEmpty()) return false
        return Capability.HISTORY in grants.granted(caller.packageName, caller.certSha256)
    }
}
