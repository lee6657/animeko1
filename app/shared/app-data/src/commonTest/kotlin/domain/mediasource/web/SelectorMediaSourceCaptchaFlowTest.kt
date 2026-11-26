/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.domain.mediasource.web

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import me.him188.ani.app.data.persistent.database.dao.WebSearchEpisodeInfoDao
import me.him188.ani.app.data.persistent.database.dao.WebSearchEpisodeInfoEntity
import me.him188.ani.app.data.persistent.database.dao.WebSearchSubjectInfoAndEpisodes
import me.him188.ani.app.data.persistent.database.dao.WebSearchSubjectInfoDao
import me.him188.ani.app.data.persistent.database.dao.WebSearchSubjectInfoEntity
import me.him188.ani.app.data.repository.media.SelectorMediaSourceEpisodeCacheRepository
import me.him188.ani.app.domain.mediasource.web.format.SelectorChannelFormatNoChannel
import me.him188.ani.datasources.api.EpisodeSort
import me.him188.ani.datasources.api.source.MediaFetchRequest
import me.him188.ani.datasources.api.source.MediaSourceConfig
import me.him188.ani.datasources.api.source.serializeArguments
import me.him188.ani.utils.ktor.asScopedHttpClient
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration

class SelectorMediaSourceCaptchaFlowTest {
    @Test
    fun `fetch keeps captcha required when auto-solved page still has no searchable subjects`() = runTest {
        val coordinator = FakeWebCaptchaCoordinator(
            solvedPage = WebCaptchaLoadedPage(
                finalUrl = "https://example.com/",
                html = "<html><body><h1>home</h1></body></html>",
            ),
        )
        val source = createSource(
            coordinator,
            MockEngine {
                respond(
                    content = "<html><body>Forbidden</body></html>",
                    status = HttpStatusCode.Forbidden,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Text.Html.toString()),
                )
            },
        )

        val exception = assertFailsWith<CaptchaRequiredException> {
            source.fetch(frierenEpisode).results.toList()
        }

        assertEquals(WebCaptchaKind.Unknown, exception.request.kind)
        assertEquals("https://example.com/", exception.request.pageUrl)
        assertEquals(1, coordinator.autoSolveCount)
    }

    @Test
    fun `a blocked detail page requests verification even though the search succeeded`() = runTest {
        val source = createSource(NoopWebCaptchaCoordinator, detailPages(includeAccessibleSubject = false))

        val exception = assertFailsWith<CaptchaRequiredException> { source.fetch(frierenEpisode).results.toList() }
        assertEquals(
            WebCaptchaRequest("source-1", "https://example.com/detail/1", WebCaptchaKind.Unknown),
            exception.request,
        )
    }

    @Test
    fun `a detail page that still needs verification after retry is reported to the user`() = runTest {
        val detailUrl = "https://example.com/detail/1"
        val coordinator = FakeWebCaptchaCoordinator(
            WebCaptchaLoadedPage(detailUrl, """<html><body><div class="cf-turnstile"></div></body></html>"""),
        )
        val source = createSource(coordinator, detailPages(includeAccessibleSubject = false))

        val exception = assertFailsWith<CaptchaRequiredException> { source.fetch(frierenEpisode).results.toList() }
        assertEquals(WebCaptchaRequest("source-1", detailUrl, WebCaptchaKind.CloudflareTurnstile), exception.request)
        assertEquals(1, coordinator.autoSolveCount)
    }

    @Test
    fun `an accessible episode is returned even when another matching detail page requires verification`() = runTest {
        val source = createSource(NoopWebCaptchaCoordinator, detailPages(includeAccessibleSubject = true))

        val match = source.fetch(frierenEpisode).results.toList().single()
        assertEquals("https://example.com/watch/1", match.media.originalUrl)
    }

    private fun detailPages(includeAccessibleSubject: Boolean) = MockEngine { request ->
        when (request.url.encodedPath) {
            "/search/Frieren" -> {
                val accessible = if (includeAccessibleSubject) """<a href="/detail/2">Frieren</a>""" else ""
                respond("""<div class="video-info-header"><a href="/detail/1">Frieren</a>$accessible</div>""")
            }
            "/detail/1" -> respond("Forbidden", status = HttpStatusCode.Forbidden)
            "/detail/2" -> respond("""<a class="episode" href="https://example.com/watch/1">第1集</a>""")
            else -> error("Unexpected request: ${request.url}")
        }
    }

    private val frierenEpisode = MediaFetchRequest(
        subjectId = "subject-1",
        episodeId = "episode-1",
        subjectNameCN = "Frieren",
        subjectNames = listOf("Frieren"),
        episodeSort = EpisodeSort(1),
        episodeName = "Episode 1",
        episodeEp = EpisodeSort(1),
    )

    private fun createSource(coordinator: WebCaptchaCoordinator, engine: MockEngine): SelectorMediaSource {
        return SelectorMediaSource(
            mediaSourceId = "source-1",
            config = MediaSourceConfig(
                serializedArguments = MediaSourceConfig.serializeArguments(
                    SelectorMediaSourceArguments.serializer(),
                    SelectorMediaSourceArguments(
                        name = "Test Source",
                        description = "",
                        iconUrl = "",
                        searchConfig = SelectorSearchConfig(
                            searchUrl = "https://example.com/search/{keyword}",
                            requestInterval = Duration.ZERO,
                            selectorChannelFormatNoChannel = SelectorChannelFormatNoChannel.Config(
                                selectEpisodes = "a.episode",
                            ),
                        ),
                    ),
                ),
            ),
            repository = SelectorMediaSourceEpisodeCacheRepository(
                webSubjectInfoDao = NoopWebSearchSubjectInfoDao,
                webEpisodeInfoDao = NoopWebSearchEpisodeInfoDao,
            ),
            client = HttpClient(engine).asScopedHttpClient(),
            webCaptchaCoordinator = coordinator,
        )
    }

    private class FakeWebCaptchaCoordinator(
        private val solvedPage: WebCaptchaLoadedPage,
    ) : WebCaptchaCoordinator {
        var autoSolveCount = 0
            private set
        private var isSolved = false

        override suspend fun loadPageInSolvedSession(
            mediaSourceId: String,
            pageUrl: String,
        ): WebCaptchaLoadedPage? {
            return solvedPage.takeIf { isSolved }
        }

        override suspend fun tryAutoSolve(request: WebCaptchaRequest): WebCaptchaSolveResult {
            autoSolveCount++
            isSolved = true
            return WebCaptchaSolveResult.Solved(
                finalUrl = solvedPage.finalUrl,
                cookies = emptyList(),
            )
        }

        override suspend fun solveInteractively(request: WebCaptchaRequest): WebCaptchaSolveResult {
            return WebCaptchaSolveResult.Unsupported
        }
    }

    private data object NoopWebSearchSubjectInfoDao : WebSearchSubjectInfoDao {
        override suspend fun insert(item: WebSearchSubjectInfoEntity): Long = 0L

        override suspend fun upsert(item: List<WebSearchSubjectInfoEntity>) {
        }

        override suspend fun filterByMediaSourceIdAndSubjectName(
            mediaSourceId: String,
            subjectName: String,
        ): List<WebSearchSubjectInfoAndEpisodes> = emptyList()

        override suspend fun deleteAll() {
        }
    }

    private data object NoopWebSearchEpisodeInfoDao : WebSearchEpisodeInfoDao {
        override suspend fun upsert(item: WebSearchEpisodeInfoEntity) {
        }

        override suspend fun upsert(item: List<WebSearchEpisodeInfoEntity>) {
        }
    }
}
