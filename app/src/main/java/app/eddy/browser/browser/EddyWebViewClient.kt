package app.eddy.browser.browser

import app.eddy.browser.R
import app.eddy.browser.util.str
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Message
import android.os.SystemClock
import android.util.Log
import android.webkit.HttpAuthHandler
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import app.eddy.browser.data.models.ExternalLinks
import app.eddy.browser.network.SecureDns
import app.eddy.browser.privacy.ContentBlocker
import app.eddy.browser.privacy.NetworkRule
import app.eddy.browser.util.UrlUtils
import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicBoolean

class EddyWebViewClient(
    private val tab: BrowserTab,
    private val host: BrowserHost,
    private val factory: WebViewFactory,
) : WebViewClient() {

    /** Set while a navigation is being decided; a second callback inside that window comes from a wrapper. */
    private val deciding = AtomicBoolean(false)

    /** The URL the current decision is about, so a repeat of it can be recognised and dropped. */
    private var decidedUrl = ""

    /** The last URL handed to another app, so a repeat is neither dispatched twice nor loaded here. */
    private val handoff = HandoffWindow(HANDOFF_MS)

    /**
     * A blocked image answers with a transparent pixel: an error made WebView draw its broken-image placeholder
     * where the ad used to be. Anything else fails like a network error, as in other blockers, so scripts and
     * fetches see the request was blocked instead of loading an empty file.
     */
    private fun blocked(request: WebResourceRequest): WebResourceResponse {
        val accept = request.requestHeaders["Accept"].orEmpty()
        val url = request.url.toString().substringBefore('?').lowercase()
        val image = accept.contains("image/") || IMAGE_SUFFIXES.any { url.endsWith(it) }
        val mime = when {
            image -> "image/gif"
            accept.contains("text/css") || url.endsWith(".css") -> "text/css"
            accept.contains("javascript") || url.endsWith(".js") -> "application/javascript"
            accept.contains("text/html") -> "text/html"
            else -> "text/plain"
        }
        if (image) return WebResourceResponse(mime, null, 200, "OK", mapOf("Cache-Control" to "no-store"), ByteArrayInputStream(TRANSPARENT_GIF))
        return WebResourceResponse(mime, null, 200, "OK", mapOf("Cache-Control" to "no-store"), FailingStream)
    }

    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = try {
        handleUrl(view, request)
    } catch (e: Exception) {
        // A tapped link must never take the app down: log it and let WebView navigate on its own.
        Log.e(TAG, "could not handle ${request.url}, loading it directly", e)
        false
    }

    /**
     * Chromium is in the middle of a navigation decision while this runs. Loading anything from here re-enters
     * that decision, and a vendor WebView (Honor's client wrapper and friends) turns the re-entry into a failed
     * CHECK and a native SIGTRAP — the crash that killed the process with no Java stack. So this function only
     * decides: it either lets WebView continue with `false` or takes over with `true` and loads from
     * [loadAfterCallback]. The guard catches a second callback arriving before the first one is finished.
     */
    private fun handleUrl(view: WebView, request: WebResourceRequest): Boolean {
        val url = request.url.toString()
        if (!deciding.compareAndSet(false, true)) {
            Log.w(TAG, "navigation to $url interrupted a decision about $decidedUrl; leaving it to WebView")
            // The same URL twice within one decision is the wrapper asking again: the first pass owns it.
            return url == decidedUrl
        }
        try {
            decidedUrl = url
            return decide(view, request, url)
        } finally {
            deciding.set(false)
        }
    }

    private fun decide(view: WebView, request: WebResourceRequest, url: String): Boolean {
        val uri = request.url
        val scheme = uri.scheme?.lowercase().orEmpty()
        when (scheme) {
            "http", "https" -> {
                if (request.isForMainFrame && blockAdNavigation(view, url, request.hasGesture() && !request.isRedirect)) return true
                if (request.isForMainFrame && request.hasGesture() && openInApp(view, uri)) return true
                val upgraded = factory.upgrade(url)
                // The upgraded page redirects straight back to http: upgrading again would loop forever.
                if (request.isForMainFrame && request.isRedirect && upgraded != url &&
                    tab.httpsUpgradedFrom?.let { UrlUtils.host(it) == UrlUtils.host(url) } == true
                ) {
                    tab.error = PageError(ErrorKind.INSECURE, url, "")
                    tab.url = url
                    tab.isLoading = false
                    tab.security = Security.INSECURE
                    // stopLoading re-enters the same decision, so it waits for the callback to return too.
                    view.post { runCatching { view.stopLoading() } }
                    return true
                }
                if (request.isForMainFrame && upgraded != url) {
                    tab.httpsUpgradedFrom = url
                    loadAfterCallback(view, upgraded, "https upgrade")
                    return true
                }
                if (request.isForMainFrame) {
                    // Keep the marker for the upgraded URL itself; drop it once the tab moves somewhere else.
                    if (tab.httpsUpgradedFrom?.let { UrlUtils.host(it) != UrlUtils.host(url) } == true) tab.httpsUpgradedFrom = null
                    (view as? EddyWebView)?.let { factory.prepare(tab, it, url) }
                    val clean = factory.stripTracking(tab, url)
                    if (clean != url) {
                        loadAfterCallback(view, clean, "tracking parameters")
                        return true
                    }
                }
                Log.d(TAG, "letting WebView load $url")
                return false
            }
            "about", "data", "blob", "file", "javascript", "view-source" -> return false
            "intent" -> {
                if (!request.isForMainFrame) return true
                val raw = url
                runCatching { Intent.parseUri(raw, Intent.URI_INTENT_SCHEME) }.getOrNull()?.let {
                    // Strip anything that could target our own components or carry selectors.
                    it.selector = null
                    it.component = null
                    host.handleExternalIntent(tab, it, request.hasGesture(), it.getStringExtra("browser_fallback_url"))
                }
                return true
            }
            else -> {
                if (!request.isForMainFrame) return true
                host.handleExternalIntent(tab, Intent(Intent.ACTION_VIEW, uri), request.hasGesture(), null)
                return true
            }
        }
    }

    /** Loads [url] once the navigation callback has returned, which is the only safe moment to call loadUrl. */
    private fun loadAfterCallback(view: WebView, url: String, why: String) {
        Log.d(TAG, "loading $url after the callback returns ($why)")
        view.post {
            runCatching { view.loadUrl(url) }
                .onFailure { Log.e(TAG, "could not load $url after the callback", it) }
        }
    }

    /**
     * A tapped link to another site that an app claims (TikTok, WhatsApp, Telegram, Play Store…) opens in that app,
     * like Chrome does. Links within the current site stay here, so browsing tiktok.com in Eddy keeps working.
     * shortcut: Android 11+ only (FLAG_ACTIVITY_REQUIRE_NON_BROWSER); Android 10 would need QUERY_ALL_PACKAGES.
     */
    private fun openInApp(view: WebView, uri: Uri): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || host.settings.externalLinks == ExternalLinks.NEVER) return false
        if (UrlUtils.host(uri.toString()) == UrlUtils.host(tab.url)) return false
        val url = uri.toString()
        val now = SystemClock.elapsedRealtime()
        // A page can fire the same link twice (the tap and a script); the app is already opening, so do not open
        // it again and never also load the URL here — that is the "external intent just before a load" race.
        if (handoff.isRepeat(url, now)) {
            Log.d(TAG, "$url was already handed to an app, ignoring the repeat")
            return true
        }
        val intent = Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)
            .addFlags(Intent.FLAG_ACTIVITY_REQUIRE_NON_BROWSER or Intent.FLAG_ACTIVITY_NEW_TASK)
        // Throws ActivityNotFoundException when only browsers handle the link.
        if (runCatching { view.context.startActivity(intent) }.isFailure) return false
        handoff.record(url, now)
        Log.d(TAG, "handed $url to an app")
        // A new tab opened only to reach the app would be left empty behind it, like Chrome closes it.
        if (tab.popup && !UrlUtils.isWebUrl(tab.url)) view.post { (view as? EddyWebView)?.let(host::closeWindow) }
        return true
    }

    /**
     * Popunder ads open a window and send it to an ad server, often on a real tap, so the popup gesture
     * check lets them through; tab-under and redirect ads send the current tab there instead. Main-frame
     * loads skip [shouldInterceptRequest], so check the destination here: a popup closes, any other tab
     * stays on its page. A tap the user made shows a warning they can click through instead.
     * Same-site navigations pass so a blocked vendor's own site still works.
     */
    private fun blockAdNavigation(view: WebView, url: String, userTap: Boolean = false): Boolean {
        val h = UrlUtils.host(url)
        if (h.isEmpty() || (!tab.popup && !ContentBlocker.isThirdParty(h, tab.pageHost))) return false
        if (!host.blocker.isBlocked(h, tab.blockingActive, tab.trackerBlockingActive)) return false
        // Private browsing leaves no hosts in the app log.
        if (!tab.incognito) Log.d("ContentBlocker", "Stopped navigation to $h")
        tab.blockedRaw++
        host.blocker.blockedTotal.incrementAndGet()
        tab.publishBlocked()
        if (tab.popup) {
            // stopLoading is a WebView call too: wait until the navigation callback has returned.
            view.post { runCatching { view.stopLoading() } }
            view.post { (view as? EddyWebView)?.let(host::closeWindow) }
        } else if (userTap) {
            tab.error = PageError(ErrorKind.BLOCKED, url, "")
        }
        return true
    }

    override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
        if (url.startsWith(ERROR_SCHEME) || (tab.popup && blockAdNavigation(view, url))) return
        tab.pageHost = UrlUtils.host(url)
        val newPage = tab.url != url
        tab.url = url
        tab.isLoading = true
        tab.progress = 5
        tab.error?.sslHandler?.cancel()
        tab.error = null
        if (newPage) { tab.blockedRaw = 0; tab.blockedCount = 0 }
        tab.security = securityFor(url)
        tab.favicon = host.favicons.peek(UrlUtils.displayHost(url))
        syncNav(view)
    }

    override fun onPageCommitVisible(view: WebView, url: String) {
        tab.painted = true
    }

    override fun onPageFinished(view: WebView, url: String) {
        tab.painted = true // fallback for loads that never report a visible commit
        if (url.startsWith(ERROR_SCHEME)) return
        tab.isLoading = false
        tab.progress = 100
        tab.publishBlocked()
        host.blocker.saveStats()
        syncNav(view)
        // The panel lives in the page, so a navigation wipes it; put it back where the user left it on.
        if (tab.devToolsActive) DevTools.show(view.context, view)
        // Reader mode rewrites the document, so a navigation wipes it too.
        if (tab.readerActive) ReaderMode.show(view.context, view) { ok -> if (!ok) tab.readerActive = false }
        if (tab.error == null) host.onPageFinished(tab)
    }

    override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
        if (url.startsWith(ERROR_SCHEME)) return
        tab.url = url
        if (tab.error == null) tab.security = securityFor(url)
        syncNav(view)
    }

    override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
        if (!request.isForMainFrame) return
        val url = request.url.toString()
        // Compare hosts, not whole URLs: WebView normalises the URL it reports (a trailing slash, for one).
        val upgradedFrom = tab.httpsUpgradedFrom?.takeIf { UrlUtils.isHttps(url) && UrlUtils.host(it) == UrlUtils.host(url) }
        val kind = when {
            !factory.isOnline() -> ErrorKind.OFFLINE
            // The page exists over http and only the upgrade failed, so say that instead of "not available".
            upgradedFrom != null -> ErrorKind.INSECURE
            // With Secure DNS on, WebView only sees a generic proxy failure for an unknown host.
            error.errorCode == ERROR_HOST_LOOKUP || SecureDns.isUnknown(UrlUtils.host(url)) -> ErrorKind.DNS
            error.errorCode == ERROR_TIMEOUT -> ErrorKind.TIMEOUT
            error.errorCode == ERROR_FAILED_SSL_HANDSHAKE -> ErrorKind.SSL
            else -> ErrorKind.UNAVAILABLE
        }
        tab.error?.sslHandler?.cancel()
        tab.error = PageError(
            kind, if (kind == ErrorKind.INSECURE) upgradedFrom ?: url else url,
            error.description?.toString().orEmpty(),
        )
        tab.url = url
        tab.isLoading = false
        tab.security = if (kind == ErrorKind.SSL) Security.ERROR else securityFor(url)
    }

    override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
        val url = error.url ?: view.url.orEmpty()
        // Sub-resource certificate problems must never be waved through.
        if (url != tab.url && url != view.url) { handler.cancel(); return }
        tab.error?.sslHandler?.cancel()
        val reason = when (error.primaryError) {
            SslError.SSL_UNTRUSTED -> str(R.string.the_certificate_is_untrusted)
            SslError.SSL_EXPIRED -> str(R.string.the_certificate_has_expired)
            SslError.SSL_IDMISMATCH -> str(R.string.the_certificate_belongs_to_a_different_s)
            SslError.SSL_NOTYETVALID -> str(R.string.the_certificate_is_not_valid_yet)
            SslError.SSL_DATE_INVALID -> str(R.string.the_certificate_date_is_invalid)
            else -> str(R.string.the_certificate_is_invalid)
        }
        tab.error = PageError(ErrorKind.SSL, url, reason, handler)
        tab.url = url
        tab.isLoading = false
        tab.security = Security.ERROR
    }

    override fun onReceivedHttpAuthRequest(view: WebView, handler: HttpAuthHandler, host: String, realm: String) {
        this.host.requestHttpAuth(tab, handler, host, realm)
    }

    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
        if (request.isForMainFrame || (!tab.blockingActive && !tab.trackerBlockingActive)) return null
        val reqHost = request.url.host?.lowercase() ?: return null
        val pageHost = tab.pageHost
        val url = request.url.toString()
        val type = NetworkRule.typeOf(url, request.requestHeaders["Accept"].orEmpty())
        if (!host.blocker.isRequestBlocked(url, reqHost, pageHost, tab.blockingActive, tab.trackerBlockingActive, type)) return null
        tab.blockedRaw++
        host.blocker.blockedTotal.incrementAndGet()
        if (!tab.incognito) Log.d("ContentBlocker", "Blocked $reqHost on $pageHost")
        return blocked(request)
    }

    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
        // Pages run in their own process; a crash there is a native one and never reaches the uncaught exception
        // handler, so this log line and the priority are the only Java-side evidence of what happened.
        Log.e(TAG, "renderer for ${tab.url} is gone: crashed=${detail.didCrash()} priority=${detail.rendererPriorityAtExit()}")
        runCatching { host.onRenderGone(tab, detail.didCrash()) }
            .onFailure { Log.e(TAG, "could not recover from the dead renderer", it) }
        // Only answering true keeps the platform from killing Eddy along with the renderer.
        return true
    }

    override fun onFormResubmission(view: WebView, dontResend: Message, resend: Message) = dontResend.sendToTarget()

    private fun syncNav(view: WebView) {
        tab.canGoBack = view.canGoBack()
        tab.canGoForward = view.canGoForward()
    }

    private fun securityFor(url: String) = when {
        UrlUtils.isHttps(url) && factory.hasCertificateException(url) -> Security.ERROR
        UrlUtils.isHttps(url) -> Security.SECURE
        url.startsWith("http://", true) -> Security.INSECURE
        else -> Security.NONE
    }

    private companion object {
        const val TAG = "EddyHosts"
        /** How long a URL stays "already given to an app", in milliseconds. */
        const val HANDOFF_MS = 2_000L
        const val ERROR_SCHEME = "chrome-error://"
        /** A body that fails to read makes WebView fail the request, so the page sees a blocked request, not an empty file. */
        private object FailingStream : java.io.InputStream() {
            override fun available(): Int = throw java.io.IOException("blocked")
            override fun read(): Int = throw java.io.IOException("blocked")
        }
        val IMAGE_SUFFIXES = listOf(".png", ".jpg", ".jpeg", ".gif", ".webp", ".svg", ".avif", ".ico", ".bmp")
        /** 1x1 fully transparent GIF. */
        val TRANSPARENT_GIF: ByteArray = android.util.Base64.decode(
            "R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7", android.util.Base64.DEFAULT,
        )
    }
}
