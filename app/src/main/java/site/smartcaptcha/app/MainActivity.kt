package site.smartcaptcha.app

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.browser.customtabs.CustomTabsIntent
import com.startapp.sdk.adsbase.Ad
import com.startapp.sdk.adsbase.StartAppAd
import com.startapp.sdk.adsbase.StartAppSDK
import com.startapp.sdk.adsbase.adlisteners.AdDisplayListener
import com.startapp.sdk.adsbase.adlisteners.AdEventListener
import com.startapp.sdk.adsbase.adlisteners.VideoListener
import com.unity3d.ads.IUnityAdsInitializationListener
import com.unity3d.ads.IUnityAdsLoadListener
import com.unity3d.ads.IUnityAdsShowListener
import com.unity3d.ads.UnityAds
import java.security.MessageDigest

class MainActivity : AppCompatActivity() {

    private lateinit var rootContainer: FrameLayout
    private lateinit var fullscreenContainer: FrameLayout
    private lateinit var webView: WebView
    private var customVideoView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private lateinit var backPressedCallback: OnBackPressedCallback

    private val mainHandler = Handler(Looper.getMainLooper())
    private var nativeAdWatchdog: Runnable? = null
    private var maxAdWatchdog: Runnable? = null
    private var focusRecoveryRunnable: Runnable? = null

    // Start.io SDK state (Works on direct sideloaded APK without any store)
    private var rewardedAd: StartAppAd? = null
    private var interstitialAd: StartAppAd? = null
    @Volatile private var rewardedReady = false
    @Volatile private var interstitialReady = false
    @Volatile private var startIoConfigured = false
    @Volatile private var startIoEnabledByAdmin = false
    @Volatile private var startIoVideoFailedThisSession = false

    // Unity Ads SDK state (Highest eCPM Rewarded Video)
    private val unityRewardedPlacement = "Rewarded_Android"
    private val unityInterstitialPlacement = "Interstitial_Android"
    @Volatile private var unityConfigured = false
    @Volatile private var unityRewardedReady = false
    @Volatile private var unityInterstitialReady = false

    @Volatile private var lastNetworkName = "Start.io APK"
    @Volatile private var nativeAdSessionActive = false
    @Volatile private var nativeAdDisplayed = false

    @get:SuppressLint("HardwareIds")
    private val hardwareDeviceId: String by lazy {
        val raw = runCatching {
            Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID) ?: ""
        }.getOrDefault("").trim()
        if (raw.isBlank() || raw == "9774d56d682e549c") {
            ""
        } else {
            runCatching {
                val digest = MessageDigest.getInstance("SHA-256")
                    .digest("scapk:$raw:smartcaptcha_v1".toByteArray(Charsets.UTF_8))
                "scapk_" + digest.joinToString("") { "%02x".format(it) }.take(32)
            }.getOrDefault("")
        }
    }

    private val homeUrl = "https://smartcaptcha.site/"

    private val authPrefs by lazy {
        getSharedPreferences("sc_apk_auth", MODE_PRIVATE)
    }

    private fun resolveTargetUrl(intent: Intent?): String? {
        val uri = intent?.data ?: return null
        val uriStr = uri.toString()
        if (uri.scheme == "smartcaptcha" && uri.host == "app-login") {
            val code = uri.getQueryParameter("code")?.trim().orEmpty()
            if (code.matches(Regex("^[A-Za-z0-9_-]{16,128}$"))) {
                return "${homeUrl}?app_handoff=${Uri.encode(code)}"
            }
        }
        if (uriStr.startsWith("https://smartcaptcha.site")) {
            return uriStr
        }
        return null
    }

    private fun cancelNativeWatchdogs() {
        nativeAdWatchdog?.let { mainHandler.removeCallbacks(it) }
        nativeAdWatchdog = null
        maxAdWatchdog?.let { mainHandler.removeCallbacks(it) }
        maxAdWatchdog = null
        focusRecoveryRunnable?.let { mainHandler.removeCallbacks(it) }
        focusRecoveryRunnable = null
    }

    private fun beginNativeAdSession() {
        cancelNativeWatchdogs()
        nativeAdSessionActive = true
        nativeAdDisplayed = false
        val watchdog = Runnable {
            if (nativeAdSessionActive && !nativeAdDisplayed) {
                notifyWebNativeDone(false)
            }
        }
        nativeAdWatchdog = watchdog
        mainHandler.postDelayed(watchdog, 4500L)

        val safetyWatchdog = Runnable {
            if (nativeAdSessionActive) {
                startIoVideoFailedThisSession = true
                runCatching {
                    val backIntent = Intent(this@MainActivity, MainActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    }
                    startActivity(backIntent)
                }
                notifyWebNativeDone(false)
                if (unityConfigured) {
                    preloadUnityPlacement(unityRewardedPlacement, true)
                    preloadUnityPlacement(unityInterstitialPlacement, false)
                }
                if (startIoConfigured) {
                    preloadInterstitial()
                }
            }
        }
        maxAdWatchdog = safetyWatchdog
        mainHandler.postDelayed(safetyWatchdog, 12000L)
    }

    private fun markNativeAdDisplayed() {
        nativeAdDisplayed = true
        nativeAdWatchdog?.let { mainHandler.removeCallbacks(it) }
        nativeAdWatchdog = null
    }

    private fun openExternalUrl(uri: Uri) {
        val safeUri = if (uri.scheme.equals("http", true)) {
            uri
        } else {
            uri
        }
        runCatching {
            CustomTabsIntent.Builder().build().launchUrl(this@MainActivity, safeUri)
        }.onFailure {
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, safeUri)) }
        }
    }

    private fun hideCustomVideoView() {
        val cv = customVideoView ?: return
        fullscreenContainer.removeAllViews()
        fullscreenContainer.visibility = View.GONE
        if (::webView.isInitialized) webView.visibility = View.VISIBLE
        customVideoView = null
        runCatching { customViewCallback?.onCustomViewHidden() }
        customViewCallback = null
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        initUnityAdsSdk()
        initStartIoSdk()

        rootContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#070C22"))
        }

        fullscreenContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#070C22"))
            visibility = View.GONE
        }

        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#070C22"))
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = true
            isHorizontalScrollBarEnabled = false
            scrollBarStyle = View.SCROLLBARS_INSIDE_OVERLAY
            isFocusable = true
            isFocusableInTouchMode = true
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            settings.mediaPlaybackRequiresUserGesture = false
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = false
            settings.setSupportZoom(false)
            settings.builtInZoomControls = false
            settings.displayZoomControls = false
            settings.setSupportMultipleWindows(true)
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            val pkgInfo = runCatching { packageManager.getPackageInfo(packageName, 0) }.getOrNull()
            val appVerName = pkgInfo?.versionName ?: "1.0.7"
            val appVerCode = if (android.os.Build.VERSION.SDK_INT >= 28) (pkgInfo?.longVersionCode ?: 101L) else @Suppress("DEPRECATION") (pkgInfo?.versionCode?.toLong() ?: 101L)
            settings.userAgentString = "${settings.userAgentString} SmartCaptchaAPK/$appVerName Build/$appVerCode"
        }

        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(webView, true)
        }

        webView.addJavascriptInterface(NativeAdsBridge(), "SmartCaptchaNativeAd")

        webView.webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?
            ): Boolean {
                val hit = view?.hitTestResult
                val hitUrl = if (hit?.type == WebView.HitTestResult.SRC_ANCHOR_TYPE) {
                    hit.extra?.trim().orEmpty()
                } else ""
                if (hitUrl.startsWith("http://", true) || hitUrl.startsWith("https://", true)) {
                    openExternalUrl(Uri.parse(hitUrl))
                    return false
                }
                val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                val tempWebView = WebView(this@MainActivity).apply {
                    settings.javaScriptEnabled = true
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(v: WebView?, req: WebResourceRequest?): Boolean {
                            val target = req?.url ?: return true
                            val s = (target.scheme ?: "").lowercase()
                            val h = (target.host ?: "").lowercase()
                            if (s == "smartcaptcha" && h == "app-login") {
                                val code = target.getQueryParameter("code")?.trim().orEmpty()
                                if (code.matches(Regex("^[A-Za-z0-9_-]{16,128}$"))) {
                                    webView.loadUrl("${homeUrl}?app_handoff=${Uri.encode(code)}")
                                }
                            } else if (s == "http" || s == "https") {
                                openExternalUrl(target)
                            } else {
                                runCatching { startActivity(Intent(Intent.ACTION_VIEW, target)) }
                            }
                            v?.post { runCatching { v.destroy() } }
                            return true
                        }
                    }
                }
                transport.webView = tempWebView
                resultMsg.sendToTarget()
                mainHandler.postDelayed({ runCatching { tempWebView.destroy() } }, 10000L)
                return true
            }

            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                if (view == null) {
                    callback?.onCustomViewHidden()
                    return
                }
                if (customVideoView != null) {
                    callback?.onCustomViewHidden()
                    return
                }
                customVideoView = view
                customViewCallback = callback
                webView.visibility = View.GONE
                fullscreenContainer.removeAllViews()
                fullscreenContainer.addView(
                    view,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
                val closeBtn = Button(this@MainActivity).apply {
                    text = "✕ Close"
                    setTextColor(Color.WHITE)
                    setBackgroundColor(Color.parseColor("#CC0F172A"))
                    setPadding(28, 12, 28, 12)
                    setOnClickListener { hideCustomVideoView() }
                }
                fullscreenContainer.addView(
                    closeBtn,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        Gravity.TOP or Gravity.END
                    ).apply { topMargin = 36; rightMargin = 24 }
                )
                fullscreenContainer.visibility = View.VISIBLE
            }

            override fun onHideCustomView() {
                hideCustomVideoView()
            }
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url ?: return false
                val scheme = (url.scheme ?: "").lowercase()
                val host = (url.host ?: "").lowercase()

                if (scheme == "smartcaptcha" && host == "app-login") {
                    val code = url.getQueryParameter("code")?.trim().orEmpty()
                    if (code.matches(Regex("^[A-Za-z0-9_-]{16,128}$"))) {
                        view?.loadUrl("${homeUrl}?app_handoff=${Uri.encode(code)}")
                    }
                    return true
                }

                if (scheme != "http" && scheme != "https") {
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, url)) }
                    return true
                }

                if (request?.isForMainFrame == false) {
                    return false
                }

                if (host == "smartcaptcha.site" || host.endsWith(".smartcaptcha.site") ||
                    host == "challenges.cloudflare.com" || host.endsWith(".challenges.cloudflare.com")) {
                    return false
                }

                openExternalUrl(url)
                return true
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (request?.isForMainFrame == true) {
                    val failedHost = (request.url?.host ?: "").lowercase()
                    if (failedHost != "smartcaptcha.site" && !failedHost.endsWith(".smartcaptcha.site")) {
                        view?.loadUrl(homeUrl)
                        return
                    }
                    val html = """
                        <!doctype html><html><body style="margin:0;background:#070c22;color:#f8fafc;font-family:sans-serif;display:flex;flex-direction:column;align-items:center;justify-content:center;min-height:100vh;padding:24px;text-align:center">
                        <div style="font-size:38px;margin-bottom:10px">⚡</div>
                        <h2 style="margin:0 0 8px">Connection Slow</h2>
                        <p style="margin:0 0 18px;color:#94a3b8;font-size:14px">Please check internet connection and tap reload.</p>
                        <button onclick="location.href='$homeUrl'" style="background:#10b981;color:#fff;border:0;padding:12px 24px;border-radius:999px;font-weight:800;font-size:15px">Reload SmartCaptcha</button>
                        </body></html>
                    """.trimIndent()
                    view?.loadDataWithBaseURL(homeUrl, html, "text/html", "utf-8", homeUrl)
                }
            }
        }

        rootContainer.addView(
            webView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        rootContainer.addView(
            fullscreenContainer,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        setContentView(rootContainer)

        val initialUrl = resolveTargetUrl(intent)
        if (!initialUrl.isNullOrBlank()) {
            webView.loadUrl(initialUrl)
        } else {
            webView.loadUrl(homeUrl)
        }

        backPressedCallback = object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (customVideoView != null) {
                    hideCustomVideoView()
                    return
                }
                webView.evaluateJavascript(
                    "(function(){try{return window.__scOnAndroidBack?String(window.__scOnAndroidBack()):'false';}catch(e){return 'false';}})();"
                ) { rawResult ->
                    val handled = rawResult?.trim()?.trim('"') == "true"
                    if (handled) return@evaluateJavascript
                    if (webView.canGoBack()) {
                        webView.goBack()
                    } else {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        }
        onBackPressedDispatcher.addCallback(this, backPressedCallback)
    }

    override fun onResume() {
        super.onResume()
        if (::backPressedCallback.isInitialized) {
            backPressedCallback.isEnabled = true
        }
        if (::webView.isInitialized) {
            webView.onResume()
            webView.resumeTimers()
        }
    }

    override fun onPause() {
        if (::webView.isInitialized) {
            webView.onPause()
        }
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && nativeAdSessionActive) {
            focusRecoveryRunnable?.let { mainHandler.removeCallbacks(it) }
            val rec = Runnable {
                if (nativeAdSessionActive) {
                    notifyWebNativeDone(false)
                }
            }
            focusRecoveryRunnable = rec
            mainHandler.postDelayed(rec, 650L)
        }
    }

    override fun onDestroy() {
        cancelNativeWatchdogs()
        hideCustomVideoView()
        if (::webView.isInitialized) {
            runCatching { webView.destroy() }
        }
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val targetUrl = resolveTargetUrl(intent) ?: return
        webView.loadUrl(targetUrl)
    }

    private fun initUnityAdsSdk() {
        val gameId = getString(R.string.unity_game_id).trim()
        if (gameId.isBlank() || gameId == "000000000") {
            unityConfigured = false
            return
        }
        unityConfigured = true
        lastNetworkName = "Unity Ads APK"
        runCatching {
            UnityAds.initialize(applicationContext, gameId, false, object : IUnityAdsInitializationListener {
                override fun onInitializationComplete() {
                    preloadUnityPlacement(unityRewardedPlacement, true)
                    preloadUnityPlacement(unityInterstitialPlacement, false)
                }
                override fun onInitializationFailed(error: UnityAds.UnityAdsInitializationError?, message: String?) {
                    unityRewardedReady = false
                    unityInterstitialReady = false
                }
            })
        }
    }

    private fun preloadUnityPlacement(placementId: String, isRewarded: Boolean) {
        if (!unityConfigured) return
        if (isRewarded) unityRewardedReady = false else unityInterstitialReady = false
        runCatching {
            UnityAds.load(placementId, object : IUnityAdsLoadListener {
                override fun onUnityAdsAdLoaded(pid: String?) {
                    if (isRewarded) unityRewardedReady = true else unityInterstitialReady = true
                }
                override fun onUnityAdsFailedToLoad(pid: String?, error: UnityAds.UnityAdsLoadError?, message: String?) {
                    if (isRewarded) unityRewardedReady = false else unityInterstitialReady = false
                }
            })
        }
    }

    private fun initStartIoSdk() {
        val appId = getString(R.string.startio_app_id).trim()
        if (appId.isBlank() || appId == "000000000") {
            startIoConfigured = false
            return
        }
        startIoConfigured = true
        runCatching {
            StartAppSDK.init(this, appId, false)
            StartAppSDK.setUserConsent(this, "pas", System.currentTimeMillis(), true)
            StartAppSDK.enableReturnAds(false)
            StartAppAd.disableSplash()
            StartAppAd.disableAutoInterstitial()
            preloadRewarded()
            preloadInterstitial()
        }
    }

    private fun preloadRewarded() {
        if (!startIoConfigured || startIoVideoFailedThisSession) return
        val ad = StartAppAd(this)
        rewardedReady = false
        ad.loadAd(StartAppAd.AdMode.REWARDED_VIDEO, object : AdEventListener {
            override fun onReceiveAd(p0: Ad) {
                rewardedReady = true
            }
            override fun onFailedToReceiveAd(p0: Ad?) {
                rewardedReady = false
            }
        })
        rewardedAd = ad
    }

    private fun preloadInterstitial() {
        if (!startIoConfigured) return
        val ad = StartAppAd(this)
        interstitialReady = false
        ad.loadAd(StartAppAd.AdMode.AUTOMATIC, object : AdEventListener {
            override fun onReceiveAd(p0: Ad) {
                interstitialReady = true
            }
            override fun onFailedToReceiveAd(p0: Ad?) {
                interstitialReady = false
            }
        })
        interstitialAd = ad
    }

    private fun notifyWebNativeDone(ok: Boolean) {
        cancelNativeWatchdogs()
        nativeAdSessionActive = false
        nativeAdDisplayed = false
        mainHandler.post {
            if (::webView.isInitialized) {
                webView.onResume()
                webView.resumeTimers()
                webView.evaluateJavascript(
                    "window.__scOnNativeAdDone && window.__scOnNativeAdDone(${if (ok) "true" else "false"});",
                    null
                )
            }
        }
    }

    private fun tryShowStartIoFallback(): Boolean {
        if (!startIoConfigured || !startIoEnabledByAdmin) return false
        val currentRewarded = rewardedAd
        if (!startIoVideoFailedThisSession && rewardedReady && currentRewarded != null && currentRewarded.isReady) {
            lastNetworkName = "Start.io APK"
            rewardedReady = false
            beginNativeAdSession()
            mainHandler.post {
                var completed = false
                if (!currentRewarded.isReady) {
                    notifyWebNativeDone(false)
                    preloadRewarded()
                    return@post
                }
                currentRewarded.setVideoListener(object : VideoListener {
                    override fun onVideoCompleted() {
                        completed = true
                    }
                })
                val shown = runCatching {
                    currentRewarded.showAd(object : AdDisplayListener {
                        override fun adHidden(ad: Ad?) {
                            if (!completed) startIoVideoFailedThisSession = true
                            notifyWebNativeDone(completed)
                            preloadRewarded()
                            preloadInterstitial()
                        }
                        override fun adDisplayed(ad: Ad?) {
                            markNativeAdDisplayed()
                        }
                        override fun adClicked(ad: Ad?) {}
                        override fun adNotDisplayed(ad: Ad?) {
                            startIoVideoFailedThisSession = true
                            notifyWebNativeDone(false)
                            preloadInterstitial()
                        }
                    })
                }.getOrDefault(false)
                if (!shown) {
                    startIoVideoFailedThisSession = true
                    notifyWebNativeDone(false)
                    preloadInterstitial()
                }
            }
            return true
        } else if (rewardedReady) {
            rewardedReady = false
            mainHandler.post { preloadRewarded() }
        }

        val currentInterstitial = interstitialAd
        if (interstitialReady && currentInterstitial != null && currentInterstitial.isReady) {
            lastNetworkName = "Start.io APK"
            interstitialReady = false
            beginNativeAdSession()
            mainHandler.post {
                if (!currentInterstitial.isReady) {
                    notifyWebNativeDone(false)
                    preloadInterstitial()
                    return@post
                }
                val shown = runCatching {
                    currentInterstitial.showAd(object : AdDisplayListener {
                        override fun adHidden(ad: Ad?) {
                            notifyWebNativeDone(true)
                            preloadInterstitial()
                        }
                        override fun adDisplayed(ad: Ad?) {
                            markNativeAdDisplayed()
                        }
                        override fun adClicked(ad: Ad?) {}
                        override fun adNotDisplayed(ad: Ad?) {
                            notifyWebNativeDone(false)
                            preloadInterstitial()
                        }
                    })
                }.getOrDefault(false)
                if (!shown) {
                    notifyWebNativeDone(false)
                    preloadInterstitial()
                }
            }
            return true
        } else if (interstitialReady) {
            interstitialReady = false
            mainHandler.post { preloadInterstitial() }
        }
        return false
    }

    inner class NativeAdsBridge {
        @JavascriptInterface
        fun getDeviceId(): String = hardwareDeviceId

        @JavascriptInterface
        fun getAppVersionCode(): Int {
            return runCatching {
                val pi = packageManager.getPackageInfo(packageName, 0)
                if (android.os.Build.VERSION.SDK_INT >= 28) pi.longVersionCode.toInt()
                else @Suppress("DEPRECATION") pi.versionCode
            }.getOrDefault(0)
        }

        @JavascriptInterface
        fun getAppVersionName(): String {
            return runCatching {
                packageManager.getPackageInfo(packageName, 0).versionName ?: ""
            }.getOrDefault("")
        }

        @JavascriptInterface
        fun openAppUpdateUrl(url: String?): Boolean {
            val raw = (url ?: "").trim()
            if (!raw.startsWith("https://", true)) return false
            mainHandler.post {
                runCatching {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(raw)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }.onFailure {
                    openExternalUrl(Uri.parse(raw))
                }
            }
            return true
        }

        @JavascriptInterface
        fun getQuickToken(): String = authPrefs.getString("quick_token", "") ?: ""

        @JavascriptInterface
        fun getQuickMemberId(): String = authPrefs.getString("quick_member_id", "") ?: ""

        @JavascriptInterface
        fun saveQuickAuth(memberId: String?, token: String?) {
            val mid = (memberId ?: "").trim().uppercase()
            val tok = (token ?: "").trim()
            if (tok.length >= 24) {
                authPrefs.edit()
                    .putString("quick_member_id", mid)
                    .putString("quick_token", tok)
                    .apply()
            }
        }

        @JavascriptInterface
        fun clearQuickAuth() {
            authPrefs.edit()
                .remove("quick_token")
                .remove("quick_member_id")
                .apply()
        }

        @JavascriptInterface
        fun openWebsiteSync(): Boolean {
            mainHandler.post {
                val syncUri = Uri.parse("${homeUrl}?apk_sync=1")
                runCatching {
                    CustomTabsIntent.Builder().build().launchUrl(this@MainActivity, syncUri)
                }.onFailure {
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, syncUri)) }
                }
            }
            return true
        }

        @JavascriptInterface
        fun setStartIoEnabled(enabled: Boolean) {
            startIoEnabledByAdmin = enabled
        }

        @JavascriptInterface
        fun getNetworkName(): String {
            if (unityConfigured && (unityRewardedReady || unityInterstitialReady)) return "Unity Ads APK"
            if (startIoConfigured && startIoEnabledByAdmin && ((rewardedReady && rewardedAd?.isReady == true) || (interstitialReady && interstitialAd?.isReady == true))) return "Start.io APK"
            return lastNetworkName
        }

        @JavascriptInterface
        fun isReady(): Boolean =
            (unityConfigured && (unityRewardedReady || unityInterstitialReady)) ||
            (startIoConfigured && startIoEnabledByAdmin && ((rewardedReady && rewardedAd?.isReady == true) || (interstitialReady && interstitialAd?.isReady == true)))

        @JavascriptInterface
        fun showRewarded(): Boolean {
            // Tier 1: Unity Ads Rewarded Video (Highest CPM)
            if (unityConfigured && unityRewardedReady) {
                unityRewardedReady = false
                lastNetworkName = "Unity Ads APK"
                beginNativeAdSession()
                mainHandler.post {
                    UnityAds.show(this@MainActivity, unityRewardedPlacement, object : IUnityAdsShowListener {
                        override fun onUnityAdsShowFailure(pid: String?, error: UnityAds.UnityAdsShowError?, msg: String?) {
                            preloadUnityPlacement(unityRewardedPlacement, true)
                            if (!tryShowStartIoFallback()) notifyWebNativeDone(false)
                        }
                        override fun onUnityAdsShowStart(pid: String?) {
                            markNativeAdDisplayed()
                        }
                        override fun onUnityAdsShowClick(pid: String?) {}
                        override fun onUnityAdsShowComplete(pid: String?, state: UnityAds.UnityAdsShowCompletionState?) {
                            notifyWebNativeDone(state == UnityAds.UnityAdsShowCompletionState.COMPLETED)
                            preloadUnityPlacement(unityRewardedPlacement, true)
                        }
                    })
                }
                return true
            }

            // Tier 2: Unity Ads Interstitial Video
            if (unityConfigured && unityInterstitialReady) {
                unityInterstitialReady = false
                lastNetworkName = "Unity Ads APK"
                beginNativeAdSession()
                mainHandler.post {
                    UnityAds.show(this@MainActivity, unityInterstitialPlacement, object : IUnityAdsShowListener {
                        override fun onUnityAdsShowFailure(pid: String?, error: UnityAds.UnityAdsShowError?, msg: String?) {
                            preloadUnityPlacement(unityInterstitialPlacement, false)
                            if (!tryShowStartIoFallback()) notifyWebNativeDone(false)
                        }
                        override fun onUnityAdsShowStart(pid: String?) {
                            markNativeAdDisplayed()
                        }
                        override fun onUnityAdsShowClick(pid: String?) {}
                        override fun onUnityAdsShowComplete(pid: String?, state: UnityAds.UnityAdsShowCompletionState?) {
                            notifyWebNativeDone(state != UnityAds.UnityAdsShowCompletionState.SKIPPED)
                            preloadUnityPlacement(unityInterstitialPlacement, false)
                        }
                    })
                }
                return true
            }

            // Tier 3: Start.io Rewarded / Interstitial Video (Works without Play Store!)
            if (tryShowStartIoFallback()) {
                return true
            }

            mainHandler.post {
                if (unityConfigured) {
                    preloadUnityPlacement(unityRewardedPlacement, true)
                    preloadUnityPlacement(unityInterstitialPlacement, false)
                }
                if (startIoConfigured) {
                    preloadRewarded()
                    preloadInterstitial()
                }
            }
            return false
        }
    }
}
