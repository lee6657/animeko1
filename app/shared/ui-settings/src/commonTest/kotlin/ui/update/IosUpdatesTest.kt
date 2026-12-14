package me.him188.ani.app.ui.update

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class IosUpdatesTest {
    private fun release(
        tag: String,
        draft: Boolean = false,
        prerelease: Boolean = false,
        filename: String = "Animeko.ipa",
        state: String = "uploaded",
        size: Long = 12345,
        body: String? = null,
    ) = """
        {"tag_name":"$tag","draft":$draft,"prerelease":$prerelease,
         "name":"Build $tag","body":${body?.let { "\"$it\"" } ?: "null"},"published_at":"2026-12-13T10:00:00Z",
         "assets":[{"name":"$filename","state":"$state","size":$size,
                    "browser_download_url":"https://example.org/untrusted"}]}
    """.trimIndent()

    private suspend fun checkUpdates(installed: Long, vararg releases: String) = IosUpdates.check(installed) { path ->
        assertEquals("releases?per_page=100", path)
        releases.joinToString(prefix = "[", postfix = "]")
    }

    @Test
    fun latestBuildUsesDirectIpaUrlFromFixedRepository() = runTest {
        val version = checkUpdates(
            5, release("ios-9-aaadf0e"), release("ios-10-f5df9ff", body = "- MKV support"), release("ios-8-00acaf0"),
        )
        assertEquals("iOS #10", version?.name)
        assertEquals("2026-12-13", version?.publishedAt)
        assertEquals(listOf("MKV support"), version?.majorChanges)
        assertEquals(
            "https://github.com/lee6657/animeko1/releases/download/ios-10-f5df9ff/Animeko.ipa",
            version?.downloadUrlAlternatives?.single(),
        )
    }

    @Test
    fun skipsUnavailableAndUnrelatedReleasesAndFallsBackToTitle() = runTest {
        val version = checkUpdates(
            5, release("ios-11-f5df9ff", draft = true), release("ios-10-f5df9ff", prerelease = true),
            release("ios-9-f5df9ff", filename = "Animeko.ipa.zip"), release("ios-8-f5df9ff", size = 0),
            release("ios-7-f5df9ff", state = "starter"), release("ios-6-f5df9ff"),
            release("v6.0.0"), release("ios-99-f5df9ff/extra"), release("ios-12345678901234567890123-f5df9ff"),
            """{"tag_name":"ios-12-1234567","assets":[]}""",
        )
        assertEquals("iOS #6", version?.name)
        assertEquals(listOf("Build ios-6-f5df9ff"), version?.majorChanges)
    }

    @Test
    fun doesNotOfferTheInstalledBuildOrOlderOnes() = runTest {
        assertNull(checkUpdates(6, release("ios-6-f5df9ff"), release("ios-5-f5df9ff")))
        assertNull(checkUpdates(6))
    }
}
