package io.github.lakie.treadmill.app.voice

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.os.Handler
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import io.github.lakie.treadmill.app.console.ConsoleDb
import io.github.lakie.treadmill.app.console.HelperSqlDb
import io.github.lakie.treadmill.console.ProgramStatus
import io.github.lakie.treadmill.console.Telemetry
import io.github.lakie.treadmill.console.ghost.GhostEventListener
import io.github.lakie.treadmill.console.route.RouteEvent
import io.github.lakie.treadmill.console.voice.Phrase
import io.github.lakie.treadmill.console.voice.PhraseQueue
import io.github.lakie.treadmill.console.voice.VoiceCoach
import io.github.lakie.treadmill.console.voice.VoiceEvent
import io.github.lakie.treadmill.console.voice.VoiceLanguage
import io.github.lakie.treadmill.console.voice.VoiceSettings
import io.github.lakie.treadmill.console.voice.VoiceSettingsStore
import io.github.lakie.treadmill.console.voice.VoiceText
import io.github.lakie.treadmill.console.voice.VoiceTone
import java.util.Locale

/**
 * Голосовий тренер у `:app` (`docs/dev/voice-coach.md`): події з [VoiceCoach], черга [PhraseQueue],
 * озвучення через Android `TextToSpeech` або тонові сигнали.
 *
 * - **Мова:** українська, якщо TTS планшета її має (`isLanguageAvailable`); інакше англійська;
 *   інакше — тонові сигнали (`ToneGenerator`). Записаних фраз немає (див. документ).
 * - **Звук:** потік `STREAM_MUSIC` — туди ж, куди музика (динаміки чи Bluetooth). На час фрази —
 *   `AudioFocus` `GAIN_TRANSIENT_MAY_DUCK` (сторонні плеєри приглушуються) і [AudioDuck] (наші).
 * - **Нічого не надсилає доріжці.** Лише читає кадри й стан програми.
 *
 * Усі методи — з головного потоку.
 */
class VoiceRuntime internal constructor(context: Context, db: ConsoleDb, private val main: Handler) {
    private val app = context.applicationContext
    private val store = VoiceSettingsStore(HelperSqlDb(db))
    private val coach = VoiceCoach()
    private val queue = PhraseQueue()
    private val audio = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private var cachedProfile = Long.MIN_VALUE
    private var cached = VoiceSettings()

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var ttsFailed = false
    private var ukAvailable = false
    private var enAvailable = false
    private var spokenLanguage: VoiceLanguage? = null
    private var tones: ToneGenerator? = null
    private var tonesVolume = -1

    private var speaking: Phrase? = null
    private var utterance = 0L
    private var focused = false

    /** Що зараз озвучує тренер — для налаштувань («Українська», «немає української — англійська»…). */
    var engineStatus: String = "Голос ще не запускався"
        private set

    /** Підписка на події Ghost Runner (`GhostRuntime.ghostEvents`). */
    val ghostListener = GhostEventListener { e ->
        main.post { coach.onGhostEvent(e)?.let { offer(it) } }
    }

    /** Підписка на події маршруту (`RouteRuntime.routeEvents`): підйом попереду й кінець. */
    val routeListener: (RouteEvent) -> Unit = { e -> main.post { offer(coach.onRouteEvent(e)) } }

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        // Інший застосунок забрав фокус надовго (дзвінок, голосовий помічник) — фразу обриваємо.
        if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) main.post { stopSpeaking() }
    }

    private val watchdog = Runnable { finished(utterance) }
    private val release = Runnable { releaseFocus() }

    fun settings(profileId: Long): VoiceSettings {
        if (profileId != cachedProfile) {
            cached = try {
                store.get(profileId)
            } catch (e: RuntimeException) {
                Log.w(TAG, "налаштування голосу", e)
                VoiceSettings()
            }
            cachedProfile = profileId
        }
        return cached
    }

    fun save(profileId: Long, s: VoiceSettings) {
        try {
            store.save(profileId, s)
        } catch (e: RuntimeException) {
            Log.w(TAG, "налаштування голосу", e)
        }
        cachedProfile = profileId
        cached = s
        if (s.quiet) {
            queue.clear()
            stopSpeaking()
        }
        if (s.language != VoiceLanguage.TONES) ensureTts()
    }

    /** Кадр доріжки й стан програми — з `ConsoleRuntime.applyState`. */
    fun onFrame(t: Telemetry, status: ProgramStatus, sessionActive: Boolean, profileId: Long) {
        val s = settings(profileId)
        val events = coach.onFrame(t, status, sessionActive, s)
        for (e in events) if (s.allows(e)) offer(e)
    }

    /** «Прослухати» в налаштуваннях: приклад фрази навіть з вимкненими подіями. */
    fun preview(profileId: Long) {
        val s = settings(profileId)
        ensureTts()
        queue.offer(VoiceEvent.SegmentSoon(-1, 10, 60, 3, false), now())
        pump(s)
    }

    private fun offer(e: VoiceEvent) {
        val s = cached
        if (!s.allows(e)) return
        ensureTts()
        queue.offer(e, now())
        val current = speaking
        if (current != null && PhraseQueue.preempts(e, current.event)) stopSpeaking()
        pump(s)
    }

    private fun pump(s: VoiceSettings) {
        if (speaking != null) return
        val p = queue.poll(now()) ?: return
        val mode = mode(s)
        if (mode == null) {
            // TTS ще ініціалізується — фраза дочекається, якщо не застаріє.
            queue.offer(p.event, p.createdAt)
            return
        }
        if (mode == VoiceLanguage.TONES) {
            val tone = VoiceText.tone(p.event) ?: return pump(s)
            if (!requestFocus()) return
            speaking = p
            playTone(tone, s.volume)
            return
        }
        val text = if (mode == VoiceLanguage.UK) VoiceText.uk(p.event) else VoiceText.en(p.event)
        val engine = tts ?: return
        if (spokenLanguage != mode) {
            engine.setLanguage(if (mode == VoiceLanguage.UK) UK else Locale.US)
            spokenLanguage = mode
        }
        if (!requestFocus()) return
        speaking = p
        val id = ++utterance
        val params = Bundle().apply {
            putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC)
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, s.volume.coerceIn(0, 100) / 100f)
        }
        val r = engine.speak(text, TextToSpeech.QUEUE_FLUSH, params, id.toString())
        if (r != TextToSpeech.SUCCESS) {
            finished(id)
            return
        }
        main.removeCallbacks(watchdog)
        main.postDelayed(watchdog, WATCHDOG_MS)
    }

    /** Мова озвучення зараз; null — TTS ще готується. */
    private fun mode(s: VoiceSettings): VoiceLanguage? {
        if (s.language == VoiceLanguage.TONES || ttsFailed) return VoiceLanguage.TONES
        if (!ttsReady) return null
        return when {
            s.language != VoiceLanguage.EN && ukAvailable -> VoiceLanguage.UK
            enAvailable -> VoiceLanguage.EN
            else -> VoiceLanguage.TONES
        }
    }

    private fun ensureTts() {
        if (tts != null || ttsFailed || cached.language == VoiceLanguage.TONES) return
        engineStatus = "Голос запускається…"
        tts = try {
            TextToSpeech(app) { status -> main.post { onTtsInit(status) } }
        } catch (e: RuntimeException) {
            Log.w(TAG, "TTS", e)
            ttsFailed = true
            engineStatus = "Немає синтезу мови — лише сигнали"
            null
        }
    }

    private fun onTtsInit(status: Int) {
        val engine = tts
        if (status != TextToSpeech.SUCCESS || engine == null) {
            ttsFailed = true
            engineStatus = "Немає синтезу мови — лише сигнали"
            pump(cached)
            return
        }
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}

            override fun onDone(utteranceId: String?) {
                val id = utteranceId?.toLongOrNull() ?: return
                main.post { finished(id) }
            }

            @Deprecated("API 21")
            override fun onError(utteranceId: String?) {
                val id = utteranceId?.toLongOrNull() ?: return
                main.post { finished(id) }
            }
        })
        // Android 6 + Google TTS: української може не бути — тоді англійська, далі сигнали.
        ukAvailable = engine.isLanguageAvailable(UK) >= TextToSpeech.LANG_AVAILABLE
        enAvailable = engine.isLanguageAvailable(Locale.US) >= TextToSpeech.LANG_AVAILABLE
        val name = engine.defaultEngine ?: "TTS"
        engineStatus = when {
            ukAvailable -> "Українська є ($name)" + if (enAvailable) ", англійська теж" else ""
            enAvailable -> "Української в синтезі мови немає — англійська ($name)"
            else -> "У синтезі мови немає ні української, ні англійської — лише сигнали"
        }
        ttsReady = true
        pump(cached)
    }

    private fun playTone(tone: VoiceTone, volume: Int) {
        val v = volume.coerceIn(0, 100)
        val gen = tones.takeIf { tonesVolume == v } ?: try {
            tones?.release()
            ToneGenerator(AudioManager.STREAM_MUSIC, v).also {
                tones = it
                tonesVolume = v
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "сигнал", e)
            null
        }
        val (type, ms) = when (tone) {
            VoiceTone.SHORT -> ToneGenerator.TONE_PROP_BEEP to 150
            VoiceTone.DOUBLE -> ToneGenerator.TONE_PROP_BEEP2 to 400
            VoiceTone.LONG -> ToneGenerator.TONE_PROP_ACK to 500
            VoiceTone.ALERT -> ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD to 700
        }
        gen?.startTone(type, ms)
        val id = ++utterance
        main.postDelayed({ finished(id) }, ms + 100L)
    }

    private fun finished(id: Long) {
        if (id != utterance || speaking == null) return
        main.removeCallbacks(watchdog)
        speaking = null
        // Наступна фраза — одразу, з тим самим фокусом; черга порожня — фокус віддаємо трохи згодом.
        pump(cached)
        if (speaking == null) {
            main.removeCallbacks(release)
            main.postDelayed(release, RELEASE_FOCUS_MS)
        }
    }

    private fun stopSpeaking() {
        if (speaking == null) return
        utterance++
        speaking = null
        main.removeCallbacks(watchdog)
        try {
            // Обірвати фразу: порожня фраза з QUEUE_FLUSH (не плутати з командами доріжки — їх тут немає).
            tts?.speak("", TextToSpeech.QUEUE_FLUSH, null, "flush")
            tones?.stopTone()
        } catch (_: RuntimeException) {
        }
        main.removeCallbacks(release)
        main.postDelayed(release, RELEASE_FOCUS_MS)
    }

    private fun requestFocus(): Boolean {
        main.removeCallbacks(release)
        if (focused) return true
        @Suppress("DEPRECATION") // API 23: AudioFocusRequest — з API 26.
        val r = audio.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        if (r != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return false
        focused = true
        AudioDuck.set(true)
        return true
    }

    private fun releaseFocus() {
        if (speaking != null || !focused) return
        @Suppress("DEPRECATION")
        audio.abandonAudioFocus(focusListener)
        focused = false
        AudioDuck.set(false)
    }

    private fun now() = System.currentTimeMillis()

    private companion object {
        const val TAG = "Voice"
        const val WATCHDOG_MS = 15_000L
        const val RELEASE_FOCUS_MS = 400L
        val UK: Locale = Locale("uk", "UA")
    }
}
