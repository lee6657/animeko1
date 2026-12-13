package me.him188.ani.app.ui.update

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class IosUpdatesTest {
    private fun runInfo(id: Long, event: String = "push", status: String = "success") = """
        {"id":$id,"run_number":$id,"event":"$event","conclusion":"$status",
         "head_repository":{"full_name":"lee6657/animeko1"},"updated_at":"2026-12-13T10:00:00Z",
         "display_title":"Test build $id","html_url":"https://example.org/untrusted"}
    """.trimIndent()

    @Test
    fun skipsUntrustedRunsAndExpiredArtifacts() = runTest {
        val version = IosUpdates.check(5) { path ->
            when (path) {
                "workflows/ios-ipa.yml/runs?status=success&per_page=10" -> """
                    {"workflow_runs":[${runInfo(10, "pull_request")},${runInfo(9, status = "failure")},
                    ${runInfo(8).replace("lee6657", "other")},${runInfo(7)},${runInfo(6, "workflow_dispatch")}]}
                """
                "runs/7/artifacts" -> """{"artifacts":[{"id":1,"name":"Animeko-iPhone","expired":true}]}"""
                "runs/6/artifacts" -> """{"artifacts":[{"id":16682090957,"name":"Animeko-iPhone","expired":false}]}"""
                else -> error(path)
            }
        }
        assertEquals("iOS #6", version?.name)
        assertEquals(
            "https://github.com/lee6657/animeko1/actions/runs/6/artifacts/16682090957",
            version?.downloadUrlAlternatives?.single(),
        )
    }

    @Test
    fun doesNotOfferTheInstalledBuildOrOlderOnes() = runTest {
        assertNull(IosUpdates.check(6) { path ->
            check(path.startsWith("workflows/"))
            """{"workflow_runs":[${runInfo(6)},${runInfo(5)}]}"""
        })
    }
}
