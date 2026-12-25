// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

package dev.rotateyes.sensor

import org.junit.Assert.assertEquals
import org.junit.Test

class GravityMonitorClockTest {

    @Test
    fun batchedRotationVectorsKeepHardwareCadenceAndRejectHighRateDuplicates() {
        for ((period, gate) in listOf(50L to 42L, 100L to 85L)) {
            val clock = SensorSampleClock()
            val delivery = 30_000L
            for (step in 0..3) {
                val sampleMs = 1000L + step * period
                assertEquals(true, clock.advance(sampleMs * 1_000_000L, delivery, gate))
                assertEquals(sampleMs, clock.timeMs)
                assertEquals(false, clock.advance((sampleMs + 5L) * 1_000_000L, delivery, gate))
                assertEquals(sampleMs, clock.timeMs)
            }
        }
    }

    @Test
    fun fallbackTimestampsThrottleAgainstTheLastAcceptedDelivery() {
        val clock = SensorSampleClock()
        assertEquals(true, clock.advance(0L, 1000L, 42L))
        assertEquals(false, clock.advance(0L, 1041L, 42L))
        assertEquals(true, clock.advance(0L, 1042L, 42L))
        assertEquals(1042L, clock.timeMs)
    }

    @Test
    fun resolveSampleTimestampMs_usesSensorClockWhenPositiveWithoutMixingBoottime() {
        // Simulate OEM Sensor Hub on CLOCK_MONOTONIC lagging 8 hours behind CLOCK_BOOTTIME after overnight sleep
        val monotonicSensorNs = 12_345_000_000L // 12_345 ms
        val boottimeWallMs = 28_812_345L // +8 hours
        assertEquals(12_345L, GravityMonitor.resolveSampleTimestampMs(monotonicSensorNs, boottimeWallMs))
    }

    @Test
    fun resolveSampleTimestampMs_fallsBackToWallClockWhenHalTimestampIsInvalid() {
        assertEquals(50_000L, GravityMonitor.resolveSampleTimestampMs(0L, 50_000L))
        assertEquals(50_000L, GravityMonitor.resolveSampleTimestampMs(-100L, 50_000L))
    }

    @Test
    fun oneInvalidTimestampCannotStrandAStreamOnBoottime() {
        val clock = SensorSampleClock()
        val wall = 28_812_345L
        assertEquals(true, clock.advance(12_345_000_000L, wall))
        assertEquals(true, clock.advance(0L, wall + 50))
        assertEquals(12_395L, clock.timeMs)
        assertEquals(true, clock.advance(12_445_000_000L, wall + 100))
        assertEquals(12_445L, clock.timeMs)
        assertEquals(false, clock.advance(12_445_000_000L, wall + 120))
        assertEquals(false, clock.advance(12_420_000_000L, wall + 130))
        assertEquals(true, clock.advance(12_495_000_000L, wall + 135))
        assertEquals(12_495L, clock.timeMs)
    }

    @Test
    fun fallbackFirstAndRestartBothAcceptTheNextValidHardwareSample() {
        val clock = SensorSampleClock()
        assertEquals(true, clock.advance(0L, 30_000L))
        assertEquals(true, clock.advance(0L, 30_050L))
        assertEquals(true, clock.advance(200_000_000L, 30_100L))
        assertEquals(30_100L, clock.timeMs)
        clock.reset()
        assertEquals(true, clock.advance(100_000_000L, 32_100L))
        assertEquals(100L, clock.timeMs)
    }
}
