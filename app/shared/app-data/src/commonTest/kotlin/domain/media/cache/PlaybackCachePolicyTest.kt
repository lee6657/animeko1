package me.him188.ani.app.domain.media.cache

import me.him188.ani.app.data.models.preference.MediaCacheSettings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PlaybackCachePolicyTest {
    private val enabled = MediaCacheSettings(playbackCleanupEnabled = true)
    private val day = 86_400_000L
    private val now = 100 * day
    private val gb = 1024L * 1024 * 1024

    private fun item(name: String, ageDays: Int, watched: Boolean, size: Long = gb) =
        PlaybackCandidate(name, size, now - ageDays * day, watched)

    @Test
    fun disabledOrUnlimitedDoesNotPurge() {
        val items = listOf(item("old", 60, true, 9 * gb))
        assertTrue(cleanupPlan(MediaCacheSettings(), items, now).isEmpty())
        assertTrue(cleanupPlan(enabled.copy(playbackRetentionDays = 0, playbackLimitGb = 0), items, now).isEmpty())
    }

    @Test
    fun respectsLimitBoundaryAndPrefersOldestWatched() {
        val items = listOf(item("unfinished", 5, false, 3 * gb), item("watched", 1, true, 2 * gb))
        assertTrue(cleanupPlan(enabled, items, now).isEmpty())
        val above = items + item("earlier", 2, true, 1)
        assertEquals(listOf("earlier"), cleanupPlan(enabled, above, now))
    }

    @Test
    fun expiryBeforeCapacityAndNoDoubleDeletion() {
        val items = listOf(item("expired", 7, false, 2 * gb), item("new", 3, true, 4 * gb))
        assertEquals(listOf("expired"), cleanupPlan(enabled, items, now))
        assertEquals(
            listOf("expired", "new"),
            cleanupPlan(enabled.copy(deleteWatchedPlayback = true), items, now),
        )
    }
}
