package com.pixelstealth.pilot.worker

import android.annotation.SuppressLint
import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.ScriptHandler
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.pixelstealth.pilot.spoof.DeviceSpoofDatabase
import com.pixelstealth.pilot.spoof.SpoofDeviceProfile
import com.pixelstealth.pilot.spoof.StealthScriptBuilder
import com.pixelstealth.pilot.workflow.VisitWorkflowBuilder
import java.security.SecureRandom

/**
 * Isolated per-tab WebView process (:tab1..:tab4).
 * Each process owns:
 * - Its own WebView data directory (isolated cookies, localStorage, IndexedDB, cache)
 * - Its own ProxyController override bound strictly to 127.0.0.1:<localProxyPort> (fail-closed)
 * - Pre-document stealth JS via WebViewCompat.addDocumentStartJavaScript()
 * - Independent randomized workflow execution & destination dwell tracking
 */
abstract class BaseTabWorkerService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val rng = SecureRandom()
    private var webView: WebView? = null
    private var docStartHandler: ScriptHandler? = null
    private var callback: ITabWorkerCallback? = null

    private var currentTabIndex: Int = 1
    private var currentLandingHost: String = ""
    private var currentWorkflowMode: String = "AUTO_6_PERSONA"
    private var currentCustomJs: String = ""
    private var currentClickChance: Float = 0.90f
    private var currentDwellMinSec: Int = 14
    private var currentDwellMaxSec: Int = 26
    private var isTaskActive: Boolean = false
    private var hasRedirectedToDest: Boolean = false
    private var currentStealthScript: String = ""

    private val binder = object : ITabWorker.Stub() {
        override fun registerCallback(cb: ITabWorkerCallback?) {
            callback = cb
        }

        override fun startTask(
            tabIndex: Int,
            targetUrl: String,
            localProxyPort: Int,
            sessionId: String,
            countryCode: String,
            exitIp: String,
            timezone: String,
            locale: String,
            deviceProfileJson: String,
            workflowMode: String,
            customJs: String,
            clickChance: Float,
            dwellMinSec: Int,
            dwellMaxSec: Int
        ) {
            mainHandler.post {
                launchTabSession(
                    tabIndex = tabIndex,
                    targetUrl = targetUrl,
                    localProxyPort = localProxyPort,
                    sessionId = sessionId,
                    countryCode = countryCode,
                    exitIp = exitIp,
                    timezone = timezone,
                    locale = locale,
                    deviceProfileJson = deviceProfileJson,
                    workflowMode = workflowMode,
                    customJs = customJs,
                    clickChance = clickChance,
                    dwellMinSec = dwellMinSec,
                    dwellMaxSec = dwellMaxSec
                )
            }
        }

        override fun stopTask() {
            mainHandler.post {
                stopActiveSession()
            }
        }

        override fun clearSessionData() {
            mainHandler.post {
                wipeWebViewStorage()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        mainHandler.post {
            stopActiveSession()
            runCatching { webView?.destroy() }
            webView = null
        }
        super.onDestroy()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun ensureWebView(profile: SpoofDeviceProfile): WebView {
        val existing = webView
        val wv = if (existing != null) {
            existing
        } else {
            WebView(applicationContext).apply {
                webChromeClient = WebChromeClient()
                webViewClient = createStealthWebViewClient()
                webView = this
            }
        }

        val widthPx = (profile.screenWidth * profile.dpr).toInt().coerceIn(720, 1440)
        val heightPx = (profile.screenHeight * profile.dpr).toInt().coerceIn(1400, 3120)
        wv.measure(
            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY)
        )
        wv.layout(0, 0, widthPx, heightPx)

        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            mediaPlaybackRequiresUserGesture = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            cacheMode = WebSettings.LOAD_DEFAULT
            userAgentString = profile.userAgent
            setSupportMultipleWindows(false)
            if (WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)) {
                // Prevents Android WebView from leaking X-Requested-With: com.pixelstealth.pilot
                WebSettingsCompat.setRequestedWithHeaderOriginAllowList(this, emptySet())
            }
        }

        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)
        return wv
    }

    private fun launchTabSession(
        tabIndex: Int,
        targetUrl: String,
        localProxyPort: Int,
        sessionId: String,
        countryCode: String,
        exitIp: String,
        timezone: String,
        locale: String,
        deviceProfileJson: String,
        workflowMode: String,
        customJs: String,
        clickChance: Float,
        dwellMinSec: Int,
        dwellMaxSec: Int
    ) {
        mainHandler.removeCallbacksAndMessages(null)
        currentTabIndex = tabIndex
        currentWorkflowMode = workflowMode
        currentCustomJs = customJs
        currentClickChance = clickChance
        currentDwellMinSec = dwellMinSec
        currentDwellMaxSec = dwellMaxSec
        hasRedirectedToDest = false
        isTaskActive = true
        currentLandingHost = runCatching {
            android.net.Uri.parse(targetUrl).host.orEmpty().lowercase().removePrefix("www.")
        }.getOrDefault("")

        val profile = runCatching { SpoofDeviceProfile.fromJson(deviceProfileJson) }
            .getOrElse { DeviceSpoofDatabase.profiles.first() }

        notifyState("PREPARING", "Applying proxy 127.0.0.1:$localProxyPort & stealth profile...")
        wipeWebViewStorage()

        val wv = ensureWebView(profile)
        currentStealthScript = StealthScriptBuilder.build(
            profile = profile,
            sessionId = sessionId,
            timezone = timezone,
            locale = locale
        )

        // Remove old document-start script and install new one BEFORE any network request
        runCatching { docStartHandler?.remove() }
        docStartHandler = null
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            docStartHandler = WebViewCompat.addDocumentStartJavaScript(wv, currentStealthScript, setOf("*"))
            notifyLog("STEALTH", "Pre-DOM stealth armed (${profile.displayName} Â· $timezone Â· $locale)")
        }

        // Bind process-wide ProxyController strictly to this tab's Evoni loopback bridge (fail-closed)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            val proxyConfig = ProxyConfig.Builder()
                .addProxyRule("http://127.0.0.1:$localProxyPort")
                .build()
            ProxyController.getInstance().setProxyOverride(
                proxyConfig,
                { r -> mainHandler.post(r) },
                {
                    if (!isTaskActive) return@setProxyOverride
                    val referer = pickRealisticReferer(countryCode)
                    val headers = mapOf(
                        "Referer" to referer,
                        "Accept-Language" to "$locale,en;q=0.9"
                    )
                    notifyState("LOADING", "Opening $targetUrl via $exitIp ($countryCode)")
                    notifyLog("PROXY", "Bound 127.0.0.1:$localProxyPort -> $exitIp [$countryCode] Â· Ref: $referer")
                    wv.loadUrl(targetUrl, headers)
                }
            )
        } else {
            notifyState("ERROR", "WebView PROXY_OVERRIDE unsupported on this WebView version")
        }
    }

    private fun createStealthWebViewClient(): WebViewClient = object : WebViewClient() {
        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
            super.onPageStarted(view, url, favicon)
            if (!isTaskActive || view == null) return
            // Reinforce stealth script immediately on navigation start
            if (currentStealthScript.isNotBlank()) {
                view.evaluateJavascript(currentStealthScript, null)
            }
            val safeUrl = url.orEmpty()
            notifyUrl(safeUrl)
            val host = runCatching {
                android.net.Uri.parse(safeUrl).host.orEmpty().lowercase().removePrefix("www.")
            }.getOrDefault("")
            if (currentLandingHost.isNotBlank() && host.isNotBlank() && host != currentLandingHost && !host.endsWith(".$currentLandingHost")) {
                hasRedirectedToDest = true
                notifyState("REDIRECTED", "Destination reached: $host")
                notifyLog("CTA", "Redirected to destination -> $safeUrl")
            }
        }

        override fun onPageFinished(view: WebView?, url: String?) {
            super.onPageFinished(view, url)
            if (!isTaskActive || view == null) return
            val safeUrl = url.orEmpty()
            if (safeUrl.isBlank() || safeUrl == "about:blank") return

            // Schedule randomized visit workflow with slight natural settle delay
            val settleMs = 900L + rng.nextInt(1400)
            mainHandler.postDelayed({
                if (!isTaskActive) return@postDelayed
                val workflowJs = VisitWorkflowBuilder.buildScript(
                    workflowMode = currentWorkflowMode,
                    customJs = currentCustomJs,
                    clickChance = currentClickChance,
                    dwellMinSec = currentDwellMinSec,
                    dwellMaxSec = currentDwellMaxSec
                )
                view.evaluateJavascript(workflowJs) { rawResult ->
                    val cleaned = rawResult?.trim('"').orEmpty()
                    if (cleaned.startsWith("started:")) {
                        val persona = cleaned.removePrefix("started:")
                        notifyState("BROWSING", "Persona: $persona")
                        notifyLog("FLOW", "Started randomized workflow -> $persona")
                    } else if (cleaned == "dest_dwell") {
                        notifyState("DWELLING", "Reading destination page...")
                        notifyLog("DWELL", "Natural dwell active on destination")
                        scheduleCycleFinish()
                    } else if (cleaned.isNotBlank() && cleaned != "null") {
                        notifyLog("JS", cleaned.take(100))
                    }
                }
            }, settleMs)

            // Safety fallback if workflow doesn't redirect (e.g., browse-only session)
            val maxWaitMs = ((currentDwellMaxSec + 28).coerceAtLeast(35)) * 1000L
            mainHandler.postDelayed({
                if (isTaskActive && !hasRedirectedToDest) {
                    notifyState("CYCLE_DONE", "Browse-only cycle finished cleanly")
                }
            }, maxWaitMs)
        }

        override fun onReceivedError(
            view: WebView?,
            request: WebResourceRequest?,
            error: WebResourceError?
        ) {
            super.onReceivedError(view, request, error)
            if (request?.isForMainFrame == true && isTaskActive) {
                val msg = error?.description?.toString() ?: "network_error"
                notifyLog("ERR", "Main frame error: $msg")
                notifyState("ERROR", "Load failed: $msg")
            }
        }
    }

    private fun scheduleCycleFinish() {
        val dwellSec = currentDwellMinSec + rng.nextInt((currentDwellMaxSec - currentDwellMinSec).coerceAtLeast(1) + 1)
        notifyLog("DWELL", "Holding destination for ${dwellSec}s before rotating IP/Session")
        mainHandler.postDelayed({
            if (isTaskActive) {
                notifyState("CYCLE_DONE", "Completed (${dwellSec}s dwell)")
            }
        }, dwellSec * 1000L)
    }

    private fun stopActiveSession() {
        isTaskActive = false
        mainHandler.removeCallbacksAndMessages(null)
        runCatching { webView?.stopLoading() }
        runCatching { webView?.loadUrl("about:blank") }
        notifyState("IDLE", "Stopped")
    }

    private fun wipeWebViewStorage() {
        runCatching {
            CookieManager.getInstance().removeAllCookies(null)
            CookieManager.getInstance().flush()
        }
        runCatching { WebStorage.getInstance().deleteAllData() }
        runCatching { webView?.clearCache(true) }
        runCatching { webView?.clearHistory() }
    }

    private fun pickRealisticReferer(countryCode: String): String {
        val usRefs = listOf(
            "https://www.google.com/",
            "https://www.google.com/",
            "https://duckduckgo.com/",
            "https://www.bing.com/",
            "https://t.co/"
        )
        val caRefs = listOf(
            "https://www.google.ca/",
            "https://www.google.ca/",
            "https://www.google.com/",
            "https://duckduckgo.com/",
            "https://www.bing.com/"
        )
        val pool = if (countryCode.equals("CA", ignoreCase = true)) caRefs else usRefs
        return pool[rng.nextInt(pool.size)]
    }

    private fun notifyState(status: String, detail: String) {
        runCatching { callback?.onStateChanged(currentTabIndex, status, detail) }
    }

    private fun notifyLog(tag: String, msg: String) {
        runCatching { callback?.onLog(currentTabIndex, tag, msg) }
    }

    private fun notifyUrl(url: String) {
        runCatching { callback?.onUrlChanged(currentTabIndex, url) }
    }
}
