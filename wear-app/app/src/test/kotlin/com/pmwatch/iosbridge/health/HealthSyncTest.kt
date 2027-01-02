package com.pmwatch.iosbridge.health

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HealthSyncTest {

    @Test
    fun `mergeSnapshot keeps max cumulative counters and deduplicates heart samples`() {
        val initial = LocalHealthSnapshot(
            day = "2026-12-30",
            steps = 3200L,
            calories = 140L,
            distanceMeters = 2300L,
            floors = 3L,
            elevationGainMeters = 10L,
            lastBpm = 70.0,
            lastBpmAt = 1000L,
            heartRateSamples = listOf(HealthHeartSample(bpm = 70.0, timestampSec = 1000L)),
        )

        val merged = HealthLocalStore.mergeSnapshot(
            current = initial,
            steps = 2900L, // lower out-of-order reading must not regress daily max
            calories = 195L,
            distanceMeters = 2600L,
            floors = 5L,
            elevationGainMeters = 8L,
            heartSamples = listOf(
                HealthHeartSample(bpm = 72.0, timestampSec = 1000L), // same timestamp updates value
                HealthHeartSample(bpm = 88.0, timestampSec = 1200L),
            ),
        )

        assertEquals(3200L, merged.steps)
        assertEquals(195L, merged.calories)
        assertEquals(2600L, merged.distanceMeters)
        assertEquals(5L, merged.floors)
        assertEquals(10L, merged.elevationGainMeters)
        assertEquals(88.0, merged.lastBpm, 0.01)
        assertEquals(1200L, merged.lastBpmAt)
        assertEquals(2, merged.heartRateSamples.size)
        assertEquals(72.0, merged.heartRateSamples[0].bpm, 0.01)
    }

    @Test
    fun `applySleepTransition accumulates valid sleep session and ignores brief blips`() {
        val base = LocalHealthSnapshot(day = "2026-12-30")
        val (sleeping, pendingStart) = HealthLocalStore.applySleepTransition(
            current = base,
            pendingSleepStartSec = 0L,
            isAsleep = true,
            transitionAtSec = 10_000L,
        )
        assertTrue(sleeping.isSleeping)
        assertEquals(10_000L, pendingStart)

        // Wake up after 7h 15m (26,100 sec = 435 minutes)
        val (awake, nextPending) = HealthLocalStore.applySleepTransition(
            current = sleeping,
            pendingSleepStartSec = pendingStart,
            isAsleep = false,
            transitionAtSec = 36_100L,
        )
        assertEquals(0L, nextPending)
        assertEquals(435L, awake.sleepMinutes)
        assertEquals(10_000L, awake.sleepStartAt)
        assertEquals(36_100L, awake.sleepEndAt)

        // Brief 60-second false reading should be ignored cleanly
        val (_, blipStart) = HealthLocalStore.applySleepTransition(awake, 0L, true, 40_000L)
        val (afterBlip, cleared) = HealthLocalStore.applySleepTransition(awake, blipStart, false, 40_060L)
        assertEquals(0L, cleared)
        assertEquals(435L, afterBlip.sleepMinutes)
    }

    @Test
    fun `computeHardwareStepProgress handles baseline, increments, reboot, and midnight rollover`() {
        val empty = HealthLocalStore.HardwareStepState("", -1L, -1L, 0L)
        val (s1, st1) = HealthLocalStore.computeHardwareStepProgress("2026-12-31", 0L, 2500L, empty)
        assertEquals(0L, s1)
        assertEquals(2500L, st1.baselineRaw)

        val (s2, st2) = HealthLocalStore.computeHardwareStepProgress("2026-12-31", s1, 2680L, st1)
        assertEquals(180L, s2)

        // Watch rebooted mid-day: raw counter restarted at 45
        val (s3, st3) = HealthLocalStore.computeHardwareStepProgress("2026-12-31", s2, 45L, st2)
        assertEquals(225L, s3)
        assertEquals(180L, st3.carriedSteps)

        // Midnight rollover without reboot: baseline becomes yesterday's lastRaw (45)
        val (s4, st4) = HealthLocalStore.computeHardwareStepProgress("2027-01-01", 0L, 120L, st3)
        assertEquals(75L, s4)
        assertEquals(45L, st4.baselineRaw)
        assertEquals(0L, st4.carriedSteps)
    }

    @Test
    fun `buildSyncJson serializes required health fields`() {
        val snap = LocalHealthSnapshot(
            day = "2026-12-30",
            steps = 5100L,
            calories = 280L,
            distanceMeters = 3900L,
            floors = 7L,
            elevationGainMeters = 22L,
            sleepMinutes = 420L,
            sleepStartAt = 1000L,
            sleepEndAt = 26200L,
            lastBpm = 76.0,
            lastBpmAt = 1500L,
            heartRateSamples = listOf(HealthHeartSample(bpm = 76.0, timestampSec = 1500L)),
        )

        val json = HealthApiClient.buildSyncJson(snap)
        assertTrue(json.contains(""""day":"2026-12-30""""))
        assertTrue(json.contains(""""steps":5100"""))
        assertTrue(json.contains(""""calories":280"""))
        assertTrue(json.contains(""""distanceMeters":3900"""))
        assertTrue(json.contains(""""floors":7"""))
        assertTrue(json.contains(""""elevationGainMeters":22"""))
        assertTrue(json.contains(""""sleepMinutes":420"""))
        assertTrue(json.contains(""""sleepStartAt":1000"""))
        assertTrue(json.contains(""""sleepEndAt":26200"""))
        assertTrue(json.contains(""""source":"watch6""""))
        assertTrue(json.contains(""""bpm":76.0,"timestamp":1500"""))
    }
}
