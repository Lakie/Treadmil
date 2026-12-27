package io.github.lakie.treadmill.api

import android.os.Parcel
import android.os.Parcelable

/**
 * Стан доріжки для клієнтів `ITreadmill`. Первинне джерело — кадри клавіатури (ADR 0001, Р1).
 * Нові поля додаються лише в кінець (сумісність з клієнтами старішої версії API).
 */
class TreadmillState(
    val apiVersion: Int,
    /** TreadmillApi.CONNECTION_*. */
    val connection: Int,
    /** TreadmillApi.MOTION_*. */
    val motion: Int,
    /** Чи був хоч один валідний кадр стану (інакше числа нижче — нулі). */
    val hasStatus: Boolean,
    val speedTenthsKmh: Int,
    val inclinePercent: Int,
    val elapsedSeconds: Int,
    val distanceMeters: Int,
    val heartRateBpm: Int,
    val caloriesKcal: Int,
    /** Подія клавіатури з останнього кадру (b5). */
    val eventCode: Int,
    /** Хто зараз керує автоматично: пакет застосунку, `program` або null. */
    val automaticSource: String?,
    val automaticPaused: Boolean,
    /** TreadmillApi.START_*. */
    val startPhase: Int,
    val keyRemovedSinceIdle: Boolean,
    /** Чи можна зараз ставити оновлення (спокій ≥ 3 с). */
    val safeForUpdate: Boolean,
    /** TreadmillApi.MODE_*. */
    val transportMode: Int,
    val portOpen: Boolean,
    val portError: String?,
    val portOpenForMs: Long,
    val bytesSinceOpen: Long,
) : Parcelable {

    override fun describeContents(): Int = 0

    override fun writeToParcel(dest: Parcel, flags: Int) {
        dest.writeInt(apiVersion)
        dest.writeInt(connection)
        dest.writeInt(motion)
        dest.writeInt(if (hasStatus) 1 else 0)
        dest.writeInt(speedTenthsKmh)
        dest.writeInt(inclinePercent)
        dest.writeInt(elapsedSeconds)
        dest.writeInt(distanceMeters)
        dest.writeInt(heartRateBpm)
        dest.writeInt(caloriesKcal)
        dest.writeInt(eventCode)
        dest.writeString(automaticSource)
        dest.writeInt(if (automaticPaused) 1 else 0)
        dest.writeInt(startPhase)
        dest.writeInt(if (keyRemovedSinceIdle) 1 else 0)
        dest.writeInt(if (safeForUpdate) 1 else 0)
        dest.writeInt(transportMode)
        dest.writeInt(if (portOpen) 1 else 0)
        dest.writeString(portError)
        dest.writeLong(portOpenForMs)
        dest.writeLong(bytesSinceOpen)
    }

    override fun toString(): String =
        "TreadmillState(connection=$connection, motion=$motion, speed=$speedTenthsKmh, incline=$inclinePercent, " +
            "t=$elapsedSeconds, d=$distanceMeters, hr=$heartRateBpm, mode=$transportMode, port=$portOpen, safe=$safeForUpdate)"

    companion object {
        @JvmField
        val CREATOR: Parcelable.Creator<TreadmillState> = object : Parcelable.Creator<TreadmillState> {
            override fun createFromParcel(p: Parcel): TreadmillState = TreadmillState(
                apiVersion = p.readInt(),
                connection = p.readInt(),
                motion = p.readInt(),
                hasStatus = p.readInt() != 0,
                speedTenthsKmh = p.readInt(),
                inclinePercent = p.readInt(),
                elapsedSeconds = p.readInt(),
                distanceMeters = p.readInt(),
                heartRateBpm = p.readInt(),
                caloriesKcal = p.readInt(),
                eventCode = p.readInt(),
                automaticSource = p.readString(),
                automaticPaused = p.readInt() != 0,
                startPhase = p.readInt(),
                keyRemovedSinceIdle = p.readInt() != 0,
                safeForUpdate = p.readInt() != 0,
                transportMode = p.readInt(),
                portOpen = p.readInt() != 0,
                portError = p.readString(),
                portOpenForMs = p.readLong(),
                bytesSinceOpen = p.readLong(),
            )

            override fun newArray(size: Int): Array<TreadmillState?> = arrayOfNulls(size)
        }
    }
}
