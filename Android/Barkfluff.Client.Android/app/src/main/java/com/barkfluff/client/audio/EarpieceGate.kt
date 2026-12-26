package com.barkfluff.client.audio

import kotlin.math.abs
import kotlin.math.min

/** Решает по датчикам, поднесён ли телефон к уху. Создаётся заново при каждой регистрации датчиков. */
internal class EarpieceGate(maximumRange: Float, hasGravity: Boolean) {
    private val nearThreshold = min(5f, maximumRange)
    private var near: Boolean? = null
    private var changedAt = 0L
    private var seenFar = false
    // Пока датчик гравитации не дал первый отсчёт, положение неизвестно и вход запрещён.
    private var flat = hasGravity

    /** Возвращает, через сколько мс проверить [shouldEnter] или [shouldExit]; null, если состояние не изменилось. */
    fun onProximity(value: Float, now: Long): Long? {
        val isNear = value < nearThreshold
        if (isNear == near) return null
        near = isNear
        changedAt = now
        if (!isNear) seenFar = true
        return if (isNear) ENTER_DELAY_MS else EXIT_DELAY_MS
    }

    fun onGravity(z: Float) {
        flat = abs(z) >= FLAT_GRAVITY
    }

    fun shouldEnter(now: Long): Boolean =
        near == true && seenFar && !flat && now - changedAt >= ENTER_DELAY_MS

    fun shouldExit(now: Long): Boolean = near == false && now - changedAt >= EXIT_DELAY_MS

    private companion object {
        const val ENTER_DELAY_MS = 150L
        const val EXIT_DELAY_MS = 300L
        /** Наклон меньше 30 градусов от горизонтали, экраном вверх или вниз. */
        const val FLAT_GRAVITY = 8.5f
    }
}

internal data class EarpieceConditions(
    val voiceItem: Boolean,
    val playing: Boolean,
    val ended: Boolean,
    val failed: Boolean,
    val externalOutput: Boolean,
    val earpieceSelected: Boolean,
    val normalMode: Boolean,
)

internal enum class EarpieceExit { ROUTE_ONLY, PAUSE }

internal fun EarpieceConditions.canListen(foreground: Boolean): Boolean =
    foreground && exitReason() == null

/** Причина покинуть режим; null, если он может продолжаться. */
internal fun EarpieceConditions.exitReason(): EarpieceExit? = when {
    !normalMode || ended || failed -> EarpieceExit.PAUSE
    externalOutput -> EarpieceExit.ROUTE_ONLY
    !earpieceSelected -> EarpieceExit.PAUSE
    !voiceItem || !playing -> EarpieceExit.ROUTE_ONLY
    else -> null
}
