package com.pixelstealth.pilot.worker

import android.annotation.SuppressLint
import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.net.http.SslError
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.View
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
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
import org.json.JSONObject
import java.security.SecureRandom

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
    private var stealthAudited: Boolean = false
    private var cycleStartMs: Long = 0L
    private var currentStealthScript: String = ""
    private var lastDwellUrl: String = ""

    // Single-slot cancellable runnables prevent multi-hop timer stacking
    private var settleRunnable: Runnable? = null
    private var finishCycleRunnable: Runnable? = null
    private var safetyTimeoutRunnable: Runnable? = null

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
            mainHandler.post { stopActiveSession() }
        }

        override fun clearSessionData() {
            mainHandler.post { wipeWebViewStorage() }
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

    private fun cancelScheduledRunnables() {
        settleRunnable?.let { mainHandler.removeCallbacks(it) }
        finishCycleRunnable?.let { mainHandler.removeCallbacks(it) }
        safetyTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        settleRunnable = null
        finishCycleRunnable = null
        safetyTimeoutRunnable = null
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun ensureWebView(profile: SpoofDeviceProfile): WebView {
        val existing = webView
        val wv = if (existing != null) {
            existing
        } else {
            WebView(applicationContext).apply {
                webChromeClient = createDeepChromeClient()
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
            loadsImagesAutomatically = true
            blockNetworkImage = false
            useWideViewPort = true
            loadWithOverviewMode = true
            mediaPlaybackRequiresUserGesture = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            cacheMode = WebSettings.LOAD_DEFAULT
            userAgentString = profile.userAgent
            setSupportMultipleWindows(false)
            if (WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)) {
                WebSettingsCompat.setRequestedWithHeaderOriginAllowList(this, emptySet())
            }
        }

        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)
        return wv
    }

    private fun createDeepChromeClient(): WebChromeClient = object : WebChromeClient() {
        override fun onConsoleMessage(cm: ConsoleMessage?): Boolean {
            if (cm != null && isTaskActive) {
                val lvl = when (cm.messageLevel()) {
                    // Demote third-party page console errors (e.g. React #418 hydration) to WARN
                    ConsoleMessage.MessageLevel.ERROR -> "WARN"
                    ConsoleMessage.MessageLevel.WARNING -> "DEBUG"
                    else -> null
                }
                if (lvl != null) {
                    val msg = cm.message().orEmpty().take(220)
                    val src = cm.sourceId().orEmpty().take(120)
                    notifyDeepLog(
                        level = lvl,
                        tag = "JS_CONSOLE",
                        msg = "$msg (line ${cm.lineNumber()})",
                        details = mapOf("source" to src, "line" to cm.lineNumber().toString())
                    )
                }
            }
            return super.onConsoleMessage(cm)
        }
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
        cancelScheduledRunnables()
        mainHandler.removeCallbacksAndMessages(null)
        currentTabIndex = tabIndex
        currentWorkflowMode = workflowMode
        currentCustomJs = customJs
        currentClickChance = clickChance
        currentDwellMinSec = dwellMinSec
        currentDwellMaxSec = dwellMaxSec
        hasRedirectedToDest = false
        stealthAudited = false
        lastDwellUrl = ""
        cycleStartMs = System.currentTimeMillis()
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

        runCatching { docStartHandler?.remove() }
        docStartHandler = null
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            docStartHandler = WebViewCompat.addDocumentStartJavaScript(wv, currentStealthScript, setOf("*"))
            notifyDeepLog(
                level = "INFO",
                tag = "STEALTH",
                msg = "Pre-DOM stealth armed (${profile.displayName} | $timezone | $locale)",
                details = mapOf(
                    "device" to profile.displayName,
                    "model" to profile.model,
                    "gpu" to profile.gpuRenderer,
                    "tz" to timezone,
                    "locale" to locale,
                    "sessionId" to sessionId
                )
            )
        }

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
                    notifyDeepLog(
                        level = "INFO",
                        tag = "PROXY",
                        msg = "Bound 127.0.0.1:$localProxyPort -> $exitIp [$countryCode] | Ref: $referer",
                        details = mapOf(
                            "localPort" to localProxyPort.toString(),
                            "exitIp" to exitIp,
                            "country" to countryCode,
                            "referer" to referer,
                            "targetUrl" to targetUrl
                        )
                    )
                    wv.loadUrl(targetUrl, headers)
                }
            )
        } else {
            notifyDeepLog("ERROR", "WEBVIEW", "PROXY_OVERRIDE unsupported on this WebView")
            notifyState("ERROR", "WebView PROXY_OVERRIDE unsupported")
        }
    }

    private fun isLandingHost(host: String): Boolean {
        if (currentLandingHost.isBlank() || host.isBlank()) return false
        return host == currentLandingHost || host.endsWith(".$currentLandingHost")
    }

    private fun createStealthWebViewClient(): WebViewClient = object : WebViewClient() {
        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
            super.onPageStarted(view, url, favicon)
            if (!isTaskActive || view == null) return
            if (currentStealthScript.isNotBlank()) {
                view.evaluateJavascript(currentStealthScript, null)
            }
            val safeUrl = url.orEmpty()
            notifyUrl(safeUrl)

            // Cancel previous hop's pending settle & dwell timers so multi-hop chains never stack
            settleRunnable?.let { mainHandler.removeCallbacks(it) }
            settleRunnable = null

            val elapsedMs = System.currentTimeMillis() - cycleStartMs
            val host = runCatching {
                android.net.Uri.parse(safeUrl).host.orEmpty().lowercase().removePrefix("www.")
            }.getOrDefault("")

            notifyDeepLog(
                level = "DEBUG",
                tag = "URL_NAV",
                msg = "Nav (+${elapsedMs}ms) -> $safeUrl",
                details = mapOf("url" to safeUrl, "host" to host, "elapsedMs" to elapsedMs.toString())
            )

            if (currentLandingHost.isNotBlank() && host.isNotBlank() && !isLandingHost(host)) {
                finishCycleRunnable?.let { mainHandler.removeCallbacks(it) }
                finishCycleRunnable = null
                safetyTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
                safetyTimeoutRunnable = null

                hasRedirectedToDest = true
                notifyState("REDIRECTED", "Destination reached: $host")
                notifyDeepLog(
                    level = "INFO",
                    tag = "CTA",
                    msg = "Redirected to destination -> $safeUrl",
                    details = mapOf("destHost" to host, "destUrl" to safeUrl, "elapsedMs" to elapsedMs.toString())
                )
            }
        }

        override fun onPageFinished(view: WebView?, url: String?) {
            super.onPageFinished(view, url)
            if (!isTaskActive || view == null) return
            val safeUrl = url.orEmpty()
            if (safeUrl.isBlank() || safeUrl == "about:blank") return

            val host = runCatching {
                android.net.Uri.parse(safeUrl).host.orEmpty().lowercase().removePrefix("www.")
            }.getOrDefault("")

            // Ignore stale landing page finish event if we already redirected out
            if (hasRedirectedToDest && isLandingHost(host)) return

            // Prevent repeated onPageFinished spam on the exact same destination URL
            if (hasRedirectedToDest && safeUrl == lastDwellUrl) return

            if (!stealthAudited && isLandingHost(host)) {
                stealthAudited = true
                runStealthSelfAudit(view)
            }

            settleRunnable?.let { mainHandler.removeCallbacks(it) }
            val settleMs = 900L + rng.nextInt(1400)
            val task = Runnable {
                if (!isTaskActive) return@Runnable
                val workflowJs = VisitWorkflowBuilder.buildScript(
                    workflowMode = currentWorkflowMode,
                    customJs = currentCustomJs,
                    clickChance = currentClickChance,
                    dwellMinSec = currentDwellMinSec,
                    dwellMaxSec = currentDwellMaxSec
                )
                view.evaluateJavascript(workflowJs) { rawResult ->
                    if (!isTaskActive) return@evaluateJavascript
                    val cleaned = rawResult?.trim('"').orEmpty()
                    when {
                        cleaned.startsWith("started:") -> {
                            val persona = cleaned.removePrefix("started:")
                            notifyState("BROWSING", "Persona: $persona")
                            notifyDeepLog(
                                level = "INFO",
                                tag = "FLOW",
                                msg = "Started randomized workflow -> $persona",
                                details = mapOf("persona" to persona, "url" to safeUrl)
                            )
                        }
                        cleaned == "dest_dwell" -> {
                            lastDwellUrl = safeUrl
                            notifyState("DWELLING", "Reading destination page...")
                            notifyDeepLog("INFO", "DWELL", "Natural dwell active on destination", mapOf("url" to safeUrl))
                            scheduleCycleFinish()
                        }
                        // Suppress repetitive active:dest_dwell / active:* spam from sub-navigations
                        cleaned.startsWith("active:") || cleaned.isBlank() || cleaned == "null" -> Unit
                        else -> notifyDeepLog("DEBUG", "JS", cleaned.take(140))
                    }
                }
            }
            settleRunnable = task
            mainHandler.postDelayed(task, settleMs)

            // Single safety fallback for browse-only sessions (cancelled once redirected)
            if (!hasRedirectedToDest && safetyTimeoutRunnable == null) {
                val maxWaitMs = ((currentDwellMaxSec + 28).coerceAtLeast(35)) * 1000L
                val safety = Runnable {
                    if (isTaskActive && !hasRedirectedToDest) {
                        notifyState("CYCLE_DONE", "Browse-only cycle finished cleanly")
                    }
                }
                safetyTimeoutRunnable = safety
                mainHandler.postDelayed(safety, maxWaitMs)
            }
        }

        override fun onReceivedError(
            view: WebView?,
            request: WebResourceRequest?,
            error: WebResourceError?
        ) {
            super.onReceivedError(view, request, error)
            if (!isTaskActive) return
            val isMain = request?.isForMainFrame == true
            val code = error?.errorCode ?: -1
            val desc = error?.description?.toString() ?: "network_error"
            val reqUrl = request?.url?.toString().orEmpty().take(180)

            // Aborted sub-resources (e.g. images cancelled during CTA click navigation) are normal Chromium behavior
            val isAbortedSub = !isMain && (code == -1 || desc.contains("ERR_FAILED") || desc.contains("ERR_ABORTED"))
            val lvl = when {
                isMain -> "ERROR"
                isAbortedSub -> "DEBUG"
                else -> "WARN"
            }
            notifyDeepLog(
                level = lvl,
                tag = "NET_ERR",
                msg = "${if (isMain) "MAIN" else "SUB"} error ($code): $desc -> $reqUrl",
                details = mapOf(
                    "isMainFrame" to isMain.toString(),
                    "errorCode" to code.toString(),
                    "description" to desc,
                    "url" to reqUrl
                )
            )
            if (isMain) {
                notifyState("ERROR", "Load failed ($code): $desc")
            }
        }

        override fun onReceivedHttpError(
            view: WebView?,
            request: WebResourceRequest?,
            errorResponse: WebResourceResponse?
        ) {
            super.onReceivedHttpError(view, request, errorResponse)
            if (!isTaskActive) return
            val isMain = request?.isForMainFrame == true
            val status = errorResponse?.statusCode ?: 0
            val reason = errorResponse?.reasonPhrase.orEmpty()
            val reqUrl = request?.url?.toString().orEmpty().take(180)
            if (isMain || status >= 400) {
                notifyDeepLog(
                    level = if (isMain) "ERROR" else "WARN",
                    tag = "HTTP_ERR",
                    msg = "HTTP $status $reason (${if (isMain) "MAIN" else "SUB"}) -> $reqUrl",
                    details = mapOf(
                        "statusCode" to status.toString(),
                        "reason" to reason,
                        "isMainFrame" to isMain.toString(),
                        "url" to reqUrl
                    )
                )
            }
        }

        override fun onReceivedSslError(
            view: WebView?,
            handler: SslErrorHandler?,
            error: SslError?
        ) {
            val primary = error?.primaryError ?: -1
            val errUrl = error?.url.orEmpty().take(180)
            notifyDeepLog(
                level = "ERROR",
                tag = "SSL_ERR",
                msg = "SSL error (code=$primary) -> $errUrl",
                details = mapOf("primaryError" to primary.toString(), "url" to errUrl)
            )
            handler?.cancel()
            notifyState("ERROR", "SSL handshake failed ($primary)")
        }

        override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
            val crashed = detail?.didCrash() == true
            notifyDeepLog(
                level = "ERROR",
                tag = "RENDERER",
                msg = "WebView renderer gone (didCrash=$crashed)",
                details = mapOf("didCrash" to crashed.toString())
            )
            runCatching { webView?.destroy() }
            webView = null
            notifyState("ERROR", "WebView renderer crashed/OOM")
            return true
        }
    }

    private fun runStealthSelfAudit(view: WebView) {
        val auditJs = """
            (function(){
              try {
                var gl = document.createElement('canvas').getContext('webgl');
                var dbg = gl && gl.getExtension('WEBGL_debug_renderer_info');
                var gpu = (gl && dbg) ? gl.getParameter(dbg.UNMASKED_RENDERER_WEBGL) : 'none';
                return JSON.stringify({
                  wd: !!navigator.webdriver,
                  tz: Intl.DateTimeFormat().resolvedOptions().timeZone || '',
                  off: new Date().getTimezoneOffset(),
                  lang: navigator.language,
                  mem: navigator.deviceMemory || 0,
                  cores: navigator.hardwareConcurrency || 0,
                  scr: screen.width + 'x' + screen.height + '@' + window.devicePixelRatio,
                  gpu: String(gpu),
                  uaTail: navigator.userAgent.slice(-42)
                });
              } catch(e) { return JSON.stringify({ err: String(e) }); }
            })();
        """.trimIndent()
        view.evaluateJavascript(auditJs) { raw ->
            if (!isTaskActive || raw.isNullOrBlank() || raw == "null") return@evaluateJavascript
            val unescaped = runCatching {
                JSONObject("{\"v\":$raw}").optString("v")
            }.getOrDefault(raw)
            val details = mutableMapOf<String, String>()
            runCatching {
                val obj = JSONObject(unescaped)
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    details[k] = obj.optString(k)
                }
            }
            notifyDeepLog(
                level = "DEBUG",
                tag = "STEALTH_AUDIT",
                msg = "DOM audit: wd=${details["wd"]} | tz=${details["tz"]} | gpu=${details["gpu"]} | scr=${details["scr"]}",
                details = details
            )
        }
    }

    private fun scheduleCycleFinish() {
        // Always cancel any earlier hop's dwell timer before scheduling a fresh one
        finishCycleRunnable?.let { mainHandler.removeCallbacks(it) }
        val dwellSec = currentDwellMinSec + rng.nextInt((currentDwellMaxSec - currentDwellMinSec).coerceAtLeast(1) + 1)
        notifyDeepLog("INFO", "DWELL", "Holding destination for ${dwellSec}s before rotating IP/Session")
        val finish = Runnable {
            if (isTaskActive) {
                notifyState("CYCLE_DONE", "Completed (${dwellSec}s dwell)")
            }
        }
        finishCycleRunnable = finish
        mainHandler.postDelayed(finish, dwellSec * 1000L)
    }

    private fun stopActiveSession() {
        isTaskActive = false
        cancelScheduledRunnables()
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

    private fun notifyDeepLog(
        level: String,
        tag: String,
        msg: String,
        details: Map<String, String> = emptyMap()
    ) {
        val json = if (details.isEmpty()) "" else JSONObject(details).toString()
        runCatching { callback?.onDeepLog(currentTabIndex, level, tag, msg, json) }
    }

    private fun notifyUrl(url: String) {
        runCatching { callback?.onUrlChanged(currentTabIndex, url) }
    }
}
