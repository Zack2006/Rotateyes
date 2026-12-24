package dev.rotateyes.sensor

import org.junit.Assert.assertEquals
import org.junit.Test

class GravityMonitorClockTest {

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
}
