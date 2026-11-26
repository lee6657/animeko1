/*
 * Copyright (C) 2026 OpenAni and contributors.
 * Use of this source code is governed by the GNU AGPLv3 license.
 */

@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package me.him188.ani.app.domain.mediasource.web

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.cinterop.ObjCSignatureOverride
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import platform.CoreGraphics.CGRectMake
import platform.Foundation.NSError
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSURL
import platform.Foundation.NSURLRequest
import platform.WebKit.WKNavigation
import platform.WebKit.WKNavigationDelegateProtocol
import platform.WebKit.WKNavigationResponse
import platform.WebKit.WKNavigationResponsePolicy
import platform.WebKit.WKWebView
import platform.WebKit.WKWebViewConfiguration
import platform.WebKit.WKWebsiteDataStore
import platform.darwin.NSObject

internal data class VerificationOrigin(val scheme: String, val host: String, val port: Int)

internal fun verificationOrigin(pageUrl: String): VerificationOrigin? {
    val url = NSURL.URLWithString(pageUrl) ?: return null
    val scheme = url.scheme?.lowercase() ?: return null
    val defaultPort = when (scheme) {
        "https" -> 443
        "http" -> 80
        else -> return null
    }
    val host = url.host?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
    return VerificationOrigin(scheme, host, url.port?.intValue ?: defaultPort)
}

/** Confined to the main thread. Search and episode requests reuse the tab the user verified. */
internal class IosVerificationBrowser(val origin: VerificationOrigin, val store: WKWebsiteDataStore) {
    val view = WKWebView(
        frame = CGRectMake(0.0, 0.0, 375.0, 667.0),
        configuration = WKWebViewConfiguration().apply { websiteDataStore = store },
    )
    var host by mutableStateOf(origin.host)
        private set
    var navigationRevision by mutableStateOf(0)
        private set
    var loadError by mutableStateOf(false)
        private set
    private var documentReady = false
    private var httpStatus = 0L
    private var pendingNavigation: WKNavigation? = null
    private var pendingResult: CompletableDeferred<Boolean>? = null
    private val navigationLock = Mutex()
    private var closed = false

    // WKWebView only weakly retains its delegate.
    private val delegate = object : NSObject(), WKNavigationDelegateProtocol {
        @ObjCSignatureOverride
        override fun webView(webView: WKWebView, didStartProvisionalNavigation: WKNavigation?) {
            documentReady = false
            loadError = false
            httpStatus = 0L
            navigationRevision++
            webView.URL?.host?.let { host = it }
        }

        override fun webView(
            webView: WKWebView,
            decidePolicyForNavigationResponse: WKNavigationResponse,
            decisionHandler: (WKNavigationResponsePolicy) -> Unit,
        ) {
            if (decidePolicyForNavigationResponse.isForMainFrame()) {
                val response = decidePolicyForNavigationResponse.response
                response.URL?.host?.let { host = it }
                httpStatus = (response as? NSHTTPURLResponse)?.statusCode ?: 0L
            }
            decisionHandler(WKNavigationResponsePolicy.WKNavigationResponsePolicyAllow)
        }

        @ObjCSignatureOverride
        override fun webView(webView: WKWebView, didFinishNavigation: WKNavigation?) {
            documentReady = true
            webView.URL?.host?.let { host = it }
            navigationRevision++
            if (pendingNavigation == didFinishNavigation) pendingResult?.complete(true)
        }

        @ObjCSignatureOverride
        override fun webView(webView: WKWebView, didFailNavigation: WKNavigation?, withError: NSError) {
            failed(didFailNavigation, withError)
        }

        @ObjCSignatureOverride
        override fun webView(webView: WKWebView, didFailProvisionalNavigation: WKNavigation?, withError: NSError) {
            failed(didFailProvisionalNavigation, withError)
        }
    }

    init {
        view.navigationDelegate = delegate
    }

    private fun failed(navigation: WKNavigation?, error: NSError) {
        if (pendingNavigation == navigation) pendingResult?.complete(false)
        if (error.code == -999L) return // WebKit cancelled a superseded navigation.
        loadError = true
        documentReady = false
        navigationRevision++
    }

    fun open(url: String): WKNavigation? {
        if (closed) return null
        val target = NSURL.URLWithString(url) ?: return null
        documentReady = false
        loadError = false
        navigationRevision++
        return view.loadRequest(NSURLRequest.requestWithURL(target))
    }

    suspend fun snapshot(): WebCaptchaLoadedPage? {
        val expectedUrl = view.URL?.absoluteString ?: return null
        if (!documentReady || verificationOrigin(expectedUrl) != origin) return null
        val result = CompletableDeferred<WebCaptchaLoadedPage?>()
        // Read the URL and the document together so a redirect cannot pair two different pages.
        view.evaluateJavaScript("[location.href, document.body && document.documentElement.outerHTML]") { value, _ ->
            val values = value as? List<*>
            val url = values?.getOrNull(0) as? String
            val html = values?.getOrNull(1) as? String
            result.complete(
                if (url != null && html != null && url == view.URL?.absoluteString &&
                    verificationOrigin(url) == origin && documentReady
                ) WebCaptchaLoadedPage(url, html) else null,
            )
        }
        return withTimeoutOrNull(3_000) { result.await() }
    }

    fun hasSuccessfulResponse(): Boolean = httpStatus in 200L..399L

    suspend fun load(url: String): WebCaptchaLoadedPage? = navigationLock.withLock {
        if (closed) return@withLock null
        val finished = CompletableDeferred<Boolean>()
        try {
            pendingResult = finished
            pendingNavigation = open(url) ?: return@withLock null
            if (withTimeoutOrNull(15_000) { finished.await() } != true) return@withLock null
            // Let the normal HTTP path classify blocked status codes, including bare 403 responses.
            if (hasSuccessfulResponse()) snapshot() else null
        } finally {
            pendingResult = null
            pendingNavigation = null
            if (!finished.isCompleted) view.stopLoading()
        }
    }

    fun close() {
        closed = true
        view.navigationDelegate = null
        view.stopLoading()
        documentReady = false
        pendingResult?.complete(false)
    }
}
