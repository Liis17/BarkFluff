package com.barkfluff.client.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EarpieceGateTest {
    private val gate = EarpieceGate(maximumRange = 5f, hasGravity = true).apply { onGravity(2f) }

    @Test
    fun entersAfterNearHolds() {
        gate.onProximity(FAR, 0L)
        assertEquals(150L, gate.onProximity(NEAR, 1_000L))
        assertFalse(gate.shouldEnter(1_149L))
        assertTrue(gate.shouldEnter(1_150L))
    }

    @Test
    fun repeatedReadingDoesNotRestartDelay() {
        gate.onProximity(FAR, 0L)
        gate.onProximity(NEAR, 1_000L)
        assertNull(gate.onProximity(NEAR, 1_100L))
        assertTrue(gate.shouldEnter(1_150L))
    }

    @Test
    fun handWaveDoesNotEnter() {
        gate.onProximity(FAR, 0L)
        gate.onProximity(NEAR, 1_000L)
        gate.onProximity(FAR, 1_100L)
        assertFalse(gate.shouldEnter(1_150L))
        gate.onProximity(NEAR, 1_160L)
        assertFalse(gate.shouldEnter(1_300L))
    }

    @Test
    fun sensorCoveredFromStartNeedsFarFirst() {
        gate.onProximity(NEAR, 0L)
        assertFalse(gate.shouldEnter(10_000L))
        gate.onProximity(FAR, 11_000L)
        gate.onProximity(NEAR, 12_000L)
        assertTrue(gate.shouldEnter(12_150L))
    }

    @Test
    fun flatPhoneDoesNotEnterUntilLifted() {
        gate.onProximity(FAR, 0L)
        gate.onProximity(NEAR, 1_000L)
        gate.onGravity(9.8f)
        assertFalse(gate.shouldEnter(2_000L))
        gate.onGravity(-9.8f)
        assertFalse(gate.shouldEnter(2_000L))
        gate.onGravity(3f)
        assertTrue(gate.shouldEnter(2_000L))
    }

    @Test
    fun unknownGravityBlocksButMissingSensorDoesNot() {
        val waiting = EarpieceGate(5f, hasGravity = true)
        val missing = EarpieceGate(5f, hasGravity = false)
        listOf(waiting, missing).forEach { it.onProximity(FAR, 0L); it.onProximity(NEAR, 1_000L) }
        assertFalse(waiting.shouldEnter(2_000L))
        assertTrue(missing.shouldEnter(2_000L))
    }

    @Test
    fun exitsAfterFarHoldsRegardlessOfTilt() {
        gate.onProximity(FAR, 0L)
        gate.onProximity(NEAR, 1_000L)
        gate.onGravity(9.8f)
        assertFalse(gate.shouldExit(5_000L))
        assertEquals(300L, gate.onProximity(FAR, 6_000L))
        assertFalse(gate.shouldExit(6_299L))
        assertTrue(gate.shouldExit(6_300L))
    }

    @Test
    fun shortFarDoesNotExit() {
        gate.onProximity(FAR, 0L)
        gate.onProximity(NEAR, 1_000L)
        gate.onProximity(FAR, 6_000L)
        gate.onProximity(NEAR, 6_200L)
        assertFalse(gate.shouldExit(6_300L))
    }

    @Test
    fun sensorWithSmallRangeSeparatesNearAndFar() {
        val small = EarpieceGate(maximumRange = 1f, hasGravity = false)
        small.onProximity(1f, 0L)
        assertTrue(small.shouldExit(300L))
        small.onProximity(0f, 1_000L)
        assertTrue(small.shouldEnter(1_150L))
    }

    @Test
    fun listensOnlyWhileVoicePlaysInForeground() {
        assertTrue(PLAYING.canListen(foreground = true))
        assertFalse(PLAYING.canListen(foreground = false))
        assertFalse(PLAYING.copy(voiceItem = false).canListen(foreground = true))
        assertFalse(PLAYING.copy(playing = false).canListen(foreground = true))
        assertFalse(PLAYING.copy(externalOutput = true).canListen(foreground = true))
        assertFalse(PLAYING.copy(normalMode = false).canListen(foreground = true))
    }

    @Test
    fun losingEarpiecePausesUnlessAnExternalOutputTakesOver() {
        val speaker = PLAYING.copy(earpieceSelected = false)
        assertFalse(speaker.canListen(foreground = true))
        assertEquals(EarpieceExit.PAUSE, speaker.exitReason())
        val headset = speaker.copy(externalOutput = true)
        assertEquals(EarpieceExit.ROUTE_ONLY, headset.exitReason())
        assertEquals(EarpieceExit.PAUSE, headset.copy(normalMode = false).exitReason())
        assertEquals(EarpieceExit.PAUSE, headset.copy(failed = true).exitReason())
        assertEquals(EarpieceExit.PAUSE, headset.copy(ended = true).exitReason())
    }

    @Test
    fun exitReasonDecidesWhetherToPause() {
        assertNull(PLAYING.exitReason())
        assertEquals(EarpieceExit.ROUTE_ONLY, PLAYING.copy(externalOutput = true).exitReason())
        assertEquals(EarpieceExit.ROUTE_ONLY, PLAYING.copy(voiceItem = false).exitReason())
        assertEquals(EarpieceExit.ROUTE_ONLY, PLAYING.copy(playing = false).exitReason())
        assertEquals(EarpieceExit.PAUSE, PLAYING.copy(playing = false, ended = true).exitReason())
        assertEquals(EarpieceExit.PAUSE, PLAYING.copy(playing = false, failed = true).exitReason())
        // Звонок через гарнитуру: пауза важнее смены вывода.
        assertEquals(EarpieceExit.PAUSE, PLAYING.copy(normalMode = false, externalOutput = true).exitReason())
    }

    private companion object {
        const val FAR = 5f
        const val NEAR = 0f
        val PLAYING = EarpieceConditions(
            voiceItem = true, playing = true, ended = false, failed = false,
            externalOutput = false, earpieceSelected = true, normalMode = true,
        )
    }
}
