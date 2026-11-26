/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.domain.mediasource.web

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import me.him188.ani.app.domain.mediasource.web.format.SelectorSubjectFormatIndexed
import platform.Foundation.NSThread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IosWebCaptchaCoordinatorTest {
    private val request = WebCaptchaRequest("source-a", "https://example.test/search?q=test", WebCaptchaKind.Image)

    @BeforeTest
    fun installMainDispatcher() {
        // The native test runner starts on the main thread. Let suspended work progress on it.
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @AfterTest
    fun restoreMainDispatcher() {
        Dispatchers.resetMain()
    }

    @Test
    fun onlySameOriginPagesCanShareAVerifiedSession() {
        val origin = assertNotNull(verificationOrigin(request.pageUrl))
        assertEquals(origin, verificationOrigin("HTTPS://EXAMPLE.TEST:443/episode/1"))
        assertNotEquals(origin, verificationOrigin("http://example.test/episode/1"))
        assertNotEquals(origin, verificationOrigin("https://example.test:8443/episode/1"))
        assertNotEquals(origin, verificationOrigin("https://www.example.test/episode/1"))
        assertNotEquals(origin, verificationOrigin("https://example.test.other.test/episode/1"))
    }

    @Test
    fun searchVerificationUsesResultsOrExplicitConfirmationOnTheRequestedPage() {
        val probe = WebCaptchaSearchProbe(
            SelectorSearchConfig(searchUrl = request.pageUrl, subjectFormatId = SelectorSubjectFormatIndexed.id),
        )
        val search = request.copy(searchProbe = probe)
        val empty = WebCaptchaLoadedPage(request.pageUrl, "<html><body>No results</body></html>")
        assertFalse(empty.canFinishIosVerification(search, successfulResponse = true, userConfirmed = false))
        assertTrue(empty.canFinishIosVerification(search, successfulResponse = true, userConfirmed = true))
        val home = empty.copy(finalUrl = "https://example.test/")
        assertFalse(home.canFinishIosVerification(search, successfulResponse = true, userConfirmed = true))
        val results = empty.copy(
            finalUrl = "https://example.test/results?q=test",
            html = """<div class="search-box"><div class="thumb-content"><span class="thumb-txt">Test</span></div>
                <div class="thumb-menu"><a href="/episode/1">Test</a></div></div>""",
        )
        assertTrue(results.canFinishIosVerification(search, successfulResponse = true, userConfirmed = false))
        assertFalse(results.canFinishIosVerification(search, successfulResponse = false, userConfirmed = true))
    }

    @Test
    fun anUnverifiedSourceRequiresUserInteraction() = runTest {
        val coordinator = IosWebCaptchaCoordinator()
        assertEquals(WebCaptchaSolveResult.StillBlocked(request.kind), coordinator.tryAutoSolve(request))
        assertNull(coordinator.loadPageInSolvedSession(request.mediaSourceId, request.pageUrl))
    }

    @Test
    fun resettingTheActiveSourceCancelsOnlyItsPendingVerification() = runTest {
        withContext(Dispatchers.Main.immediate) {
            assertTrue(NSThread.isMainThread())
            val coordinator = IosWebCaptchaCoordinator()
            val pending = async(start = CoroutineStart.UNDISPATCHED) { coordinator.solveInteractively(request) }
            try {
                coordinator.resetSolvedSession("source-b")
                assertFalse(pending.isCompleted)
                // A concurrent request cannot take over the original prompt.
                assertEquals(
                    WebCaptchaSolveResult.Cancelled,
                    coordinator.solveInteractively(request.copy(mediaSourceId = "source-b")),
                )
                coordinator.resetSolvedSession(request.mediaSourceId)
                assertEquals(WebCaptchaSolveResult.Cancelled, pending.await())
                assertNull(coordinator.loadPageInSolvedSession(request.mediaSourceId, request.pageUrl))
            } finally {
                pending.cancel()
            }
        }
    }

    @Test
    fun nonWebUrlsCannotStartVerification() = runTest {
        val coordinator = IosWebCaptchaCoordinator()
        for (url in listOf("/search", "//example.test/search", "file:///search", "about:blank")) {
            assertNull(verificationOrigin(url))
            assertEquals(WebCaptchaSolveResult.Unsupported, coordinator.solveInteractively(request.copy(pageUrl = url)))
        }
    }
}
