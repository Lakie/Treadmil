package io.github.lakie.treadmill.garmin

/**
 * Вивантаження з оновленням токена: протермінований OAuth2 — новий за OAuth1; 401 від
 * upload-service — одне оновлення й повтор. OAuth1 не прийнято — [UploadResult.NeedsRelink].
 * Будь-який збій Garmin — результат, а не виняток: консоль не падає, хоч би що змінив Garmin.
 *
 * @param onTokens нові токени — зберегти (зашифровано) до наступного виклику.
 */
public class GarminUploader(private val api: GarminApi, private val consumer: () -> OAuthConsumer, private val clock: () -> Long = System::currentTimeMillis) {
    public fun upload(tokens: GarminTokens, fileName: String, content: ByteArray, onTokens: (GarminTokens) -> Unit): UploadResult {
        var t = tokens
        var refreshed = false
        if (t.accessExpired(clock())) {
            t = when (val r = refresh(t)) {
                is Refresh.Ok -> r.tokens.also(onTokens)
                is Refresh.Failed -> return r.result
            }
            refreshed = true
        }
        val first = guard { api.upload(t, fileName, content) }
        if (first !is UploadResult.NeedsRelink || refreshed) return first
        t = when (val r = refresh(t)) {
            is Refresh.Ok -> r.tokens.also(onTokens)
            is Refresh.Failed -> return r.result
        }
        return guard { api.upload(t, fileName, content) }
    }

    private sealed class Refresh {
        class Ok(val tokens: GarminTokens) : Refresh()
        class Failed(val result: UploadResult) : Refresh()
    }

    private fun refresh(t: GarminTokens): Refresh = try {
        Refresh.Ok(api.refreshAccess(t, consumer()))
    } catch (_: GarminException.AuthRejected) {
        Refresh.Failed(UploadResult.NeedsRelink)
    } catch (e: GarminException) {
        Refresh.Failed(classify(e))
    } catch (e: RuntimeException) {
        Refresh.Failed(UploadResult.Unexpected(e.javaClass.simpleName))
    }

    private fun guard(block: () -> UploadResult): UploadResult = try {
        block()
    } catch (e: GarminException) {
        classify(e)
    } catch (e: RuntimeException) {
        UploadResult.Unexpected(e.javaClass.simpleName)
    }

    private fun classify(e: GarminException): UploadResult = when (e) {
        is GarminException.Network -> UploadResult.Transient(e.message ?: "мережа")
        is GarminException.Http -> if (e.transient) UploadResult.Transient("HTTP ${e.code}") else UploadResult.Rejected("HTTP ${e.code}")
        is GarminException.AuthRejected -> UploadResult.NeedsRelink
        is GarminException.Format -> UploadResult.Unexpected(e.message ?: "формат")
    }
}
