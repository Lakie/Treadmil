package io.github.lakie.treadmill.usbmedia

public enum class PlayerStatus { IDLE, PREPARING, READY, PLAYING, PAUSED, COMPLETED, ERROR }

/** Стан плеєра для UI — однаковий для будь-якої реалізації рушія (PlaybackEngine у :app). */
public data class PlayerState(
    val status: PlayerStatus = PlayerStatus.IDLE,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val title: String? = null,
    val error: String? = null,
)
