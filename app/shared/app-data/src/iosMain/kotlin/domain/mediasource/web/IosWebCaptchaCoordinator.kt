/*
 * Copyright (C) 2026 OpenAni and contributors.
 * Use of this source code is governed by the GNU AGPLv3 license.
 */

@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)

package me.him188.ani.app.domain.mediasource.web

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.viewinterop.UIKitInteropInteractionMode
import androidx.compose.ui.viewinterop.UIKitInteropProperties
import androidx.compose.ui.viewinterop.UIKitView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.him188.ani.app.data.models.preference.ProxyConfig
import me.him188.ani.app.data.models.preference.VideoResolverSettings
import me.him188.ani.app.domain.media.resolver.IosWebViewVideoExtractor
import me.him188.ani.app.domain.media.resolver.WebViewVideoExtractor
import me.him188.ani.app.ui.lang.Lang
import me.him188.ani.app.ui.lang.media_source_results_captcha_required
import me.him188.ani.app.ui.lang.settings_account_profile_done
import me.him188.ani.app.ui.lang.settings_mediasource_cancel
import me.him188.ani.app.ui.lang.settings_mediasource_network_error
import me.him188.ani.app.ui.lang.settings_mediasource_retry
import org.jetbrains.compose.resources.stringResource
import platform.Foundation.NSThread
import platform.WebKit.WKWebsiteDataStore
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue

class IosWebCaptchaCoordinator : WebCaptchaCoordinator {
    private data class SessionKey(val sourceId: String, val origin: VerificationOrigin)

    private class Prompt(val request: WebCaptchaRequest, val key: SessionKey, val browser: IosVerificationBrowser) {
        val result = CompletableDeferred<WebCaptchaLoadedPage?>()
    }

    private class VerifiedSession(
        val browser: IosVerificationBrowser,
        val requestedUrl: String,
        var firstPage: WebCaptchaLoadedPage?,
    )

    private var prompt by mutableStateOf<Prompt?>(null)
    private val sessions = mutableMapOf<SessionKey, VerifiedSession>()

    // Automatic fetches surface the existing verification action. Only a user action opens the site.
    override suspend fun tryAutoSolve(request: WebCaptchaRequest) = WebCaptchaSolveResult.StillBlocked(request.kind)

    override suspend fun solveInteractively(request: WebCaptchaRequest): WebCaptchaSolveResult =
        withContext(Dispatchers.Main.immediate) {
            val origin = verificationOrigin(request.pageUrl) ?: return@withContext WebCaptchaSolveResult.Unsupported
            if (prompt != null) return@withContext WebCaptchaSolveResult.Cancelled
            val key = SessionKey(request.mediaSourceId, origin)
            val store = sessions[key]?.browser?.store ?: WKWebsiteDataStore.nonPersistentDataStore()
            val browser = IosVerificationBrowser(origin, store)
            val current = Prompt(request, key, browser)
            prompt = current
            try {
                val page = current.result.await()
                if (page == null || prompt !== current) return@withContext WebCaptchaSolveResult.Cancelled
                sessions.put(key, VerifiedSession(browser, request.pageUrl, page))?.browser?.close()
                WebCaptchaSolveResult.Solved(page.finalUrl, emptyList())
            } finally {
                if (prompt === current) prompt = null
                if (sessions[key]?.browser !== browser) browser.close()
            }
        }

    override suspend fun loadPageInSolvedSession(mediaSourceId: String, pageUrl: String): WebCaptchaLoadedPage? =
        withContext(Dispatchers.Main.immediate) {
            val origin = verificationOrigin(pageUrl) ?: return@withContext null
            val session = sessions[SessionKey(mediaSourceId, origin)] ?: return@withContext null
            // The first retry may be a POST result or a canonical redirect. Reuse the page the user saw once.
            session.firstPage?.takeIf { pageUrl == session.requestedUrl || it.matchesRequestedUrl(pageUrl) }?.let {
                session.firstPage = null
                return@withContext it
            }
            session.browser.load(pageUrl)
        }

    internal fun verifiedDataStore(mediaSourceId: String, pageUrl: String): WKWebsiteDataStore? {
        val origin = verificationOrigin(pageUrl) ?: return null
        return sessions[SessionKey(mediaSourceId, origin)]?.browser?.store
    }

    override fun createVideoExtractor(
        mediaSourceId: String,
        proxyConfig: ProxyConfig?,
        settings: VideoResolverSettings,
    ): WebViewVideoExtractor = IosWebViewVideoExtractor(settings.effectiveResourceExtractionTimeoutMillis) { url ->
        verifiedDataStore(mediaSourceId, url)
    }

    override fun resetSolvedSession(mediaSourceId: String) {
        fun reset() {
            prompt?.takeIf { it.key.sourceId == mediaSourceId }?.let {
                prompt = null
                it.result.complete(null)
            }
            sessions.keys.filter { it.sourceId == mediaSourceId }.forEach { sessions.remove(it)?.browser?.close() }
        }
        if (NSThread.isMainThread()) reset() else dispatch_async(dispatch_get_main_queue()) { reset() }
    }

    @Composable
    override fun ComposeContent() {
        val current = prompt ?: return
        key(current) {
            DisposableEffect(current) { onDispose { current.result.complete(null) } }
            VerificationDialog(current)
        }
    }

    @Composable
    private fun VerificationDialog(current: Prompt) {
        val browser = current.browser
        val request = current.request
        val dismiss: () -> Unit = { current.result.complete(null) }
        val scope = rememberCoroutineScope()
        var stillBlocked by remember { mutableStateOf(false) }

        suspend fun checkPage(userConfirmed: Boolean) {
            val revision = browser.navigationRevision
            val page = browser.snapshot()
            val successful = browser.hasSuccessfulResponse()
            val accepted = page != null && withContext(Dispatchers.Default) {
                page.canFinishIosVerification(request, successful, userConfirmed)
            }
            if (revision != browser.navigationRevision || prompt !== current) return
            if (accepted && page != null && page.finalUrl == browser.view.URL?.absoluteString) {
                current.result.complete(page)
            } else if (userConfirmed) {
                stillBlocked = true
            }
        }

        LaunchedEffect(browser.navigationRevision) {
            stillBlocked = false
            if (request.searchProbe != null) checkPage(userConfirmed = false)
        }
        Dialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(modifier = Modifier.fillMaxSize()) {
                Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = dismiss) { Text(stringResource(Lang.settings_mediasource_cancel)) }
                        Text(browser.host, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        TextButton(onClick = { scope.launch { checkPage(userConfirmed = true) } }) {
                            Text(stringResource(Lang.settings_account_profile_done))
                        }
                    }
                    if (browser.loadError) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(stringResource(Lang.settings_mediasource_network_error))
                            TextButton(onClick = { browser.open(request.pageUrl) }) {
                                Text(stringResource(Lang.settings_mediasource_retry))
                            }
                        }
                    } else if (stillBlocked) {
                        Text(stringResource(Lang.media_source_results_captcha_required))
                    }
                    UIKitView(
                        factory = { browser.view.also { browser.open(request.pageUrl) } },
                        modifier = Modifier.fillMaxSize(),
                        properties = UIKitInteropProperties(
                            interactionMode = UIKitInteropInteractionMode.NonCooperative,
                            isNativeAccessibilityEnabled = true,
                        ),
                    )
                }
            }
        }
    }
}

internal fun WebCaptchaLoadedPage.canFinishIosVerification(
    request: WebCaptchaRequest,
    successfulResponse: Boolean,
    userConfirmed: Boolean,
): Boolean {
    if (!successfulResponse) return false
    // A populated results page is affirmative evidence. Other pages need the user's confirmation.
    if (request.searchProbe?.let { hasSearchResults(it) } == true) return true
    return userConfirmed && isUsableSolvedPage(request) &&
        (request.searchProbe == null || matchesRequestedUrl(request.pageUrl))
}
