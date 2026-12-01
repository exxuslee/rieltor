package com.rieltor.infrastructure.config

import com.rieltor.domain.model.RepostDestination
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RepostRateLimitTest {
    @Test fun `tiktok block prevents its reservations until it expires`() {
        JsonSettingsStore(Files.createTempDirectory("limiter-block").resolve("settings.json")).use { settings ->
            settings.updateProfile { it.copy(blockedUntil = 86_401_000, minIntervalMs = 0) }
            assertEquals(86_400_000L, settings.waitMillis(1000))
            assertEquals(86_400_000L, settings.reserve("blocked", 1, 1000))
            assertTrue(settings.profile().slotReservations.isEmpty())
            assertEquals(0L, settings.reserve("allowed", 1, 86_401_000))
            assertEquals(1, settings.profile().slotReservations.size)
        }
    }
    @Test fun `threads quota survives restart independently of legacy tiktok state`() {
        val path = Files.createTempDirectory("threads-limiter-restart").resolve("settings.json")
        Files.writeString(path, """{"blockedUntil":86401000,"minIntervalMs":0,"slotReservations":[{"attemptId":"legacy","listingId":1,"reservedAt":1000}]}""")
        JsonSettingsStore(path).use { settings ->
            assertEquals(10, settings.profile().threadsMaxMessagesPer24Hours)
            repeat(10) { index ->
                assertEquals(0L, settings.reserve("threads-$index", index + 1L, 1000, RepostDestination.THREADS))
            }
            assertEquals(0L, settings.reserve("threads-0", 1, 1000, RepostDestination.THREADS))
            assertEquals(86_400_000L, settings.reserve("eleventh", 11, 1000, RepostDestination.THREADS))
            assertEquals(1, settings.profile().slotReservations.size)
            assertEquals("legacy", settings.profile().slotReservations.single().attemptId)
            assertEquals(86_400_000L, settings.waitMillis(1000))
        }
        JsonSettingsStore(path).use { settings ->
            assertEquals(10, settings.profile().threadsSlotReservations.size)
            assertEquals(1L, settings.waitMillis(86_400_999, RepostDestination.THREADS))
            assertEquals(0L, settings.reserve("eleventh", 11, 86_401_000, RepostDestination.THREADS))
        }
    }
    @Test fun `spacing and rolling quota survive restart without duplicate reservations`() {
        val path = Files.createTempDirectory("limiter-restart").resolve("settings.json")
        JsonSettingsStore(path).use { settings ->
            settings.updateProfile { it.copy(minIntervalMs = 10, maxMessagesPer24Hours = 2) }
            assertEquals(0L, settings.reserve("first", 1, 0))
            assertEquals(10L, settings.reserve("second", 2, 0))
            assertEquals(0L, settings.reserve("second", 2, 10))
            assertEquals(0L, settings.reserve("second", 2, 10))
            assertEquals(2, settings.profile().slotReservations.size)
        }
        JsonSettingsStore(path).use { settings ->
            assertEquals(86_399_990L, settings.waitMillis(10))
            assertEquals(86_399_990L, settings.reserve("third", 3, 10))
            assertEquals(0L, settings.reserve("third", 3, 86_400_000))
        }
    }

    @Test fun `expired reservations are pruned without losing a long tiktok interval`() {
        val day = 86_400_000L
        val path = Files.createTempDirectory("limiter-pruning").resolve("settings.json")
        val history = (1L..100L).map { SlotReservation("old-$it", it, it * day) }
        val now = 101 * day + 1
        JsonSettingsStore(path, LocalSettings(profiles = defaultProfiles(RepostProfile(
            minIntervalMs = 2 * day, slotReservations = history, threadsSlotReservations = history,
        )))).use { settings ->
            assertEquals(day - 1, settings.waitMillis(now))
            assertEquals(0L, settings.reserve("new-threads", 101, now, RepostDestination.THREADS))
            assertEquals(listOf(history.last()), settings.profile().slotReservations)
            assertEquals(2, settings.profile().threadsSlotReservations.size)
            assertEquals(day - 1, settings.waitMillis(now))
            assertEquals(0L, settings.reserve("new-threads", 101, now, RepostDestination.THREADS))
            assertEquals(2, settings.profile().threadsSlotReservations.size)
        }
        JsonSettingsStore(path).use { settings ->
            assertEquals(day - 1, settings.waitMillis(now))
            assertEquals(0L, settings.reserve("new-tiktok", 101, 102 * day))
        }
    }

    @Test fun `quota release uses reservation times even when legacy history is unordered`() {
        val path = Files.createTempDirectory("limiter-unordered").resolve("settings.json")
        JsonSettingsStore(path, LocalSettings(profiles = defaultProfiles(RepostProfile(
            minIntervalMs = 0, maxMessagesPer24Hours = 2,
            slotReservations = listOf(SlotReservation("newer", 1, 20), SlotReservation("older", 2, 10)),
        )))).use { settings ->
            assertEquals(86_399_980L, settings.waitMillis(30))
            assertEquals(0L, settings.reserve("next", 3, 86_400_010))
        }
    }
    @Test fun `legacy limits copy to Kateryna without Iryna history or pause`() {
        val path = Files.createTempDirectory("profile-quotas").resolve("settings.json")
        Files.writeString(path, """{"schemaVersion":1,"maxMessagesPer24Hours":2,"minIntervalMs":900,
            "threadsMaxMessagesPer24Hours":1,"blockedUntil":5000,"threadsEnabled":true,
            "slotReservations":[{"attemptId":"legacy","listingId":1,"reservedAt":1000}],
            "tiktokCaptionRotation":{"nextStyle":"BALANCED"}}""")
        repeat(2) {
            JsonSettingsStore(path).use { settings ->
                val a = settings.profile(IRYNA)
                val b = settings.profile(KATERYNA)
                assertEquals(a.minIntervalMs, b.minIntervalMs)
                assertEquals(2, b.maxMessagesPer24Hours)
                assertEquals(1, b.threadsMaxMessagesPer24Hours)
                assertEquals(1, a.slotReservations.size)
                assertEquals("BALANCED", a.tiktokCaptionRotation.nextStyle.name)
                assertEquals("STANDARD", b.tiktokCaptionRotation.nextStyle.name)
                assertTrue(!b.threadsEnabled && !b.tiktokEnabled)
                assertEquals(4000, settings.waitMillis(1000, RepostDestination.TIKTOK, IRYNA))
                assertEquals(0, settings.reserve("b", 2, 1000, RepostDestination.TIKTOK, KATERYNA))
                assertEquals(900, settings.waitMillis(1000, RepostDestination.TIKTOK, KATERYNA))
            }
        }
    }

}
