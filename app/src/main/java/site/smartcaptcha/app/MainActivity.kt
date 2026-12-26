package site.smartcaptcha.app

import android.app.AlertDialog
import android.os.Build
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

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
import com.unity3d.ads.IUnityAdsInitializationListener
import com.unity3d.ads.IUnityAdsLoadListener
import com.unity3d.ads.IUnityAdsShowListener
import com.unity3d.ads.UnityAds
import com.unity3d.ads.UnityAdsShowOptions
import org.json.JSONObject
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
    @Volatile private var startIoRetryCount = 0
    @Volatile private var startIoLastError = ""
    private var startIoRetryRunnable: Runnable? = null

    // Unity Ads SDK state (Highest eCPM Rewarded Video)
    private val unityRewardedPlacement = "Rewarded_Android"
    private val unityInterstitialPlacement = "Interstitial_Android"
    @Volatile private var unityConfigured = false
    @Volatile private var unityRewardedReady = false
    @Volatile private var unityInterstitialReady = false
    @Volatile private var configuredUnityGameId = ""
    @Volatile private var unityLastError = ""
    @Volatile private var unityRetryCount = 0
    private var unityRetryRunnable: Runnable? = null

    @Volatile private var lastNetworkName = "Start.io APK"
    @Volatile private var activeNativeNetwork = ""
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

    private fun bringMainActivityToFront() {
        runCatching {
            val backIntent = Intent(this@MainActivity, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            startActivity(backIntent)
        }
    }

    private fun beginNativeAdSession(networkKey: String, loadTimeoutMs: Long = 6500L) {
        cancelNativeWatchdogs()
        activeNativeNetwork = networkKey
        nativeAdSessionActive = true
        nativeAdDisplayed = false
        val watchdog = Runnable {
            if (nativeAdSessionActive && !nativeAdDisplayed) {
                if (activeNativeNetwork == "startio") {
                    startIoVideoFailedThisSession = true
                }
                bringMainActivityToFront()
                notifyWebNativeDone(false)
                if (unityConfigured) {
                    preloadUnityPlacement(unityRewardedPlacement, true)
                    preloadUnityPlacement(unityInterstitialPlacement, false)
                }
                if (startIoConfigured) {
                    preloadRewarded()
                    preloadInterstitial()
                }
            }
        }
        nativeAdWatchdog = watchdog
        mainHandler.postDelayed(watchdog, loadTimeoutMs)

        val safetyWatchdog = Runnable {
            if (nativeAdSessionActive) {
                if (activeNativeNetwork == "startio") {
                    startIoVideoFailedThisSession = true
                }
                bringMainActivityToFront()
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
        mainHandler.postDelayed(safetyWatchdog, if (networkKey == "unity") 90000L else 45000L)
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
            settings.loadsImagesAutomatically = true
            settings.blockNetworkImage = false
            settings.blockNetworkLoads = false
            settings.mediaPlaybackRequiresUserGesture = false
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = false
            settings.setSupportZoom(false)
            settings.builtInZoomControls = false
            settings.displayZoomControls = false
            settings.setSupportMultipleWindows(true)
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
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
        val queuedApk = pendingInstallApkFile
        if (queuedApk != null && queuedApk.exists()) {
            val canInstall = Build.VERSION.SDK_INT < Build.VERSION_CODES.O || packageManager.canRequestPackageInstalls()
            if (canInstall) {
                pendingInstallApkFile = null
                mainHandler.postDelayed({ launchApkInstaller(queuedApk) }, 250L)
            }
        }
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
                    notifyWebNativeDone(nativeAdDisplayed)
                }
            }
            focusRecoveryRunnable = rec
            mainHandler.postDelayed(rec, 2200L)
        }
    }

    override fun onDestroy() {
        runCatching { apkProgressDialog?.dismiss() }
        apkProgressDialog = null
        startIoRetryRunnable?.let { mainHandler.removeCallbacks(it) }
        startIoRetryRunnable = null
        unityRetryRunnable?.let { mainHandler.removeCallbacks(it) }
        unityRetryRunnable = null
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
        val resId = getString(R.string.unity_game_id).trim()
        val gameId = if (resId.matches(Regex("^\\d{4,12}$")) && resId != "000000000") {
            resId
        } else {
            (authPrefs.getString("unity_game_id", "") ?: "").trim()
        }
        initUnityAdsWithId(gameId)
    }

    private fun initUnityAdsWithId(rawGameId: String) {
        val gameId = rawGameId.trim()
        if (!gameId.matches(Regex("^\\d{4,12}$")) || gameId == "000000000") {
            if (configuredUnityGameId.isBlank()) unityConfigured = false
            return
        }
        if (unityConfigured && configuredUnityGameId == gameId) return
        configuredUnityGameId = gameId
        unityConfigured = true
        unityRewardedReady = false
        unityInterstitialReady = false
        lastNetworkName = "Unity Ads APK"
        runCatching {
            UnityAds.initialize(applicationContext, gameId, false, object : IUnityAdsInitializationListener {
                override fun onInitializationComplete() {
                    unityLastError = ""
                    mainHandler.post {
                        preloadUnityPlacement(unityRewardedPlacement, true)
                        preloadUnityPlacement(unityInterstitialPlacement, false)
                    }
                }
                override fun onInitializationFailed(error: UnityAds.UnityAdsInitializationError?, message: String?) {
                    unityRewardedReady = false
                    unityInterstitialReady = false
                    unityLastError = listOfNotNull(error?.name, message?.takeIf { it.isNotBlank() }).joinToString(": ").ifBlank { "UNITY_INIT_FAILED" }
                }
            })
        }
    }

    private fun scheduleUnityRetry() {
        if (!unityConfigured || isFinishing || isDestroyed) return
        if (unityRetryCount >= 5) return
        unityRetryRunnable?.let { mainHandler.removeCallbacks(it) }
        val delayMs = when (unityRetryCount) {
            0 -> 5000L
            1 -> 10000L
            2 -> 20000L
            3 -> 30000L
            else -> 60000L
        }
        unityRetryCount += 1
        val r = Runnable {
            if (!isFinishing && !isDestroyed && unityConfigured) {
                if (!unityRewardedReady) preloadUnityPlacement(unityRewardedPlacement, true)
                if (!unityInterstitialReady) preloadUnityPlacement(unityInterstitialPlacement, false)
            }
        }
        unityRetryRunnable = r
        mainHandler.postDelayed(r, delayMs)
    }

    private fun showUnityPlacement(placement: String, allowInterstitialFallback: Boolean, onFinalFailure: () -> Unit) {
        if (isFinishing || isDestroyed) {
            onFinalFailure()
            return
        }
        beginNativeAdSession("unity", 22000L)
        mainHandler.post {
            if (isFinishing || isDestroyed) {
                notifyWebNativeDone(false)
                return@post
            }
            runCatching {
                UnityAds.show(this@MainActivity, placement, UnityAdsShowOptions(), object : IUnityAdsShowListener {
                    override fun onUnityAdsShowFailure(pid: String?, error: UnityAds.UnityAdsShowError?, msg: String?) {
                        val errTxt = listOfNotNull(error?.name, msg?.takeIf { it.isNotBlank() }).joinToString(": ").ifBlank { "UNITY_SHOW_FAILED" }
                        unityLastError = errTxt
                        preloadUnityPlacement(placement, placement == unityRewardedPlacement)
                        if (allowInterstitialFallback && placement == unityRewardedPlacement && unityInterstitialReady) {
                            unityInterstitialReady = false
                            showUnityPlacement(unityInterstitialPlacement, false, onFinalFailure)
                        } else {
                            onFinalFailure()
                        }
                    }
                    override fun onUnityAdsShowStart(pid: String?) { markNativeAdDisplayed() }
                    override fun onUnityAdsShowClick(pid: String?) {}
                    override fun onUnityAdsShowComplete(pid: String?, state: UnityAds.UnityAdsShowCompletionState?) {
                        notifyWebNativeDone(state != UnityAds.UnityAdsShowCompletionState.SKIPPED)
                        preloadUnityPlacement(placement, placement == unityRewardedPlacement)
                    }
                })
            }.onFailure { e ->
                unityLastError = e.message?.take(120) ?: "UNITY_SHOW_EXCEPTION"
                preloadUnityPlacement(placement, placement == unityRewardedPlacement)
                onFinalFailure()
            }
        }
    }

    private fun preloadUnityPlacement(placementId: String, isRewarded: Boolean) {
        if (!unityConfigured) return
        if (isRewarded) unityRewardedReady = false else unityInterstitialReady = false
        runCatching {
            UnityAds.load(placementId, object : IUnityAdsLoadListener {
                override fun onUnityAdsAdLoaded(pid: String?) {
                    if (isRewarded) unityRewardedReady = true else unityInterstitialReady = true
                    unityRetryCount = 0
                    unityLastError = ""
                }
                override fun onUnityAdsFailedToLoad(pid: String?, error: UnityAds.UnityAdsLoadError?, message: String?) {
                    if (isRewarded) unityRewardedReady = false else unityInterstitialReady = false
                    unityLastError = listOfNotNull(error?.name, message?.takeIf { it.isNotBlank() }).joinToString(": ").ifBlank { "UNITY_LOAD_FAILED" }
                    scheduleUnityRetry()
                }
            })
        }
    }

    private fun scheduleStartIoRetry() {
        if (!startIoConfigured || isFinishing || isDestroyed) return
        if (startIoRetryCount >= 6) return
        startIoRetryRunnable?.let { mainHandler.removeCallbacks(it) }
        val delayMs = when (startIoRetryCount) {
            0 -> 4000L
            1 -> 8000L
            2 -> 15000L
            else -> 30000L
        }
        startIoRetryCount += 1
        val r = Runnable {
            if (!isFinishing && !isDestroyed) {
                if (!rewardedReady) preloadRewarded()
                if (!interstitialReady) preloadInterstitial()
            }
        }
        startIoRetryRunnable = r
        mainHandler.postDelayed(r, delayMs)
    }

    private fun initStartIoSdk() {
        val appId = getString(R.string.startio_app_id).trim()
        if (appId.isBlank() || appId == "000000000") {
            startIoConfigured = false
            startIoLastError = "MISSING_APP_ID"
            return
        }
        startIoConfigured = true
        runCatching {
            StartAppSDK.setUserConsent(applicationContext, "pas", System.currentTimeMillis(), true)
            StartAppSDK.initParams(applicationContext, appId)
                .setReturnAdsEnabled(false)
                .setCallback {
                    mainHandler.post {
                        startIoRetryCount = 0
                        preloadRewarded()
                        preloadInterstitial()
                    }
                }
                .init()
            // Safety kick in case initParams callback is delayed or skipped
            mainHandler.postDelayed({
                if (startIoConfigured && !rewardedReady && !interstitialReady && !isFinishing && !isDestroyed) {
                    preloadRewarded()
                    preloadInterstitial()
                }
            }, 2500L)
        }.onFailure {
            startIoLastError = it.message ?: "INIT_FAILED"
        }
    }

    private fun preloadRewarded() {
        if (!startIoConfigured || isFinishing || isDestroyed) return
        val ad = StartAppAd(this)
        rewardedReady = false
        ad.loadAd(StartAppAd.AdMode.AUTOMATIC, object : AdEventListener {
            override fun onReceiveAd(p0: Ad) {
                rewardedReady = true
                rewardedAd = ad
                startIoLastError = ""
            }
            override fun onFailedToReceiveAd(p0: Ad?) {
                rewardedReady = false
                startIoLastError = p0?.errorMessage?.takeIf { it.isNotBlank() } ?: "REWARDED_NO_FILL"
                scheduleStartIoRetry()
            }
        })
    }

    private fun preloadInterstitial() {
        if (!startIoConfigured || isFinishing || isDestroyed) return
        val ad = StartAppAd(this)
        interstitialReady = false
        ad.loadAd(StartAppAd.AdMode.FULLPAGE, object : AdEventListener {
            override fun onReceiveAd(p0: Ad) {
                interstitialReady = true
                interstitialAd = ad
                startIoLastError = ""
            }
            override fun onFailedToReceiveAd(p0: Ad?) {
                interstitialReady = false
                startIoLastError = p0?.errorMessage?.takeIf { it.isNotBlank() } ?: "INTERSTITIAL_NO_FILL"
                scheduleStartIoRetry()
            }
        })
    }

    private fun notifyWebNativeDone(ok: Boolean) {
        cancelNativeWatchdogs()
        activeNativeNetwork = ""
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

    private fun tryShowStartIoFallback(forceAdmin: Boolean = false): Boolean {
        if (!startIoConfigured || (!startIoEnabledByAdmin && !forceAdmin) || isFinishing || isDestroyed) return false
        val currentRewarded = rewardedAd
        if (rewardedReady && currentRewarded != null) {
            lastNetworkName = "Start.io APK"
            rewardedReady = false
            beginNativeAdSession("startio", 6500L)
            mainHandler.post {
                val shown = runCatching {
                    currentRewarded.showAd(object : AdDisplayListener {
                        override fun adHidden(ad: Ad?) {
                            notifyWebNativeDone(true)
                            preloadRewarded()
                            preloadInterstitial()
                        }
                        override fun adDisplayed(ad: Ad?) {
                            markNativeAdDisplayed()
                        }
                        override fun adClicked(ad: Ad?) {}
                        override fun adNotDisplayed(ad: Ad?) {
                            startIoLastError = "AD_NOT_DISPLAYED"
                            if (!tryStartIoAdDirectly(forceAdmin)) {
                                bringMainActivityToFront()
                                notifyWebNativeDone(false)
                            }
                            preloadInterstitial()
                        }
                    })
                }.getOrDefault(false)
                if (!shown) {
                    if (!tryStartIoAdDirectly(forceAdmin)) {
                        notifyWebNativeDone(false)
                    }
                    preloadInterstitial()
                }
            }
            return true
        }

        val currentInterstitial = interstitialAd
        if (interstitialReady && currentInterstitial != null) {
            lastNetworkName = "Start.io APK"
            interstitialReady = false
            beginNativeAdSession("startio", 6500L)
            mainHandler.post {
                val shown = runCatching {
                    currentInterstitial.showAd(object : AdDisplayListener {
                        override fun adHidden(ad: Ad?) {
                            notifyWebNativeDone(true)
                            preloadInterstitial()
                            preloadRewarded()
                        }
                        override fun adDisplayed(ad: Ad?) {
                            markNativeAdDisplayed()
                        }
                        override fun adClicked(ad: Ad?) {}
                        override fun adNotDisplayed(ad: Ad?) {
                            startIoLastError = "AD_NOT_DISPLAYED"
                            if (!tryStartIoAdDirectly(forceAdmin)) {
                                bringMainActivityToFront()
                                notifyWebNativeDone(false)
                            }
                            preloadRewarded()
                        }
                    })
                }.getOrDefault(false)
                if (!shown) {
                    if (!tryStartIoAdDirectly(forceAdmin)) {
                        notifyWebNativeDone(false)
                    }
                    preloadRewarded()
                }
            }
            return true
        }
        return false
    }

    private fun tryStartIoAdDirectly(forceAdmin: Boolean = false): Boolean {
        if (!startIoConfigured || (!startIoEnabledByAdmin && !forceAdmin) || isFinishing || isDestroyed) return false
        lastNetworkName = "Start.io APK"
        beginNativeAdSession("startio", 10000L)
        mainHandler.post {
            runCatching {
                val ad = StartAppAd(this@MainActivity)
                ad.loadAd(StartAppAd.AdMode.AUTOMATIC, object : AdEventListener {
                    override fun onReceiveAd(p0: Ad) {
                        runCatching {
                            ad.showAd(object : AdDisplayListener {
                                override fun adHidden(ad: Ad?) { notifyWebNativeDone(true); preloadRewarded(); preloadInterstitial() }
                                override fun adDisplayed(ad: Ad?) { markNativeAdDisplayed() }
                                override fun adClicked(ad: Ad?) {}
                                override fun adNotDisplayed(ad: Ad?) {
                                    startIoLastError = "AD_NOT_DISPLAYED"
                                    bringMainActivityToFront()
                                    notifyWebNativeDone(false)
                                    preloadRewarded()
                                }
                            })
                        }.onFailure {
                            startIoLastError = it.message ?: "SHOW_EXCEPTION"
                            bringMainActivityToFront()
                            notifyWebNativeDone(false)
                        }
                    }
                    override fun onFailedToReceiveAd(p0: Ad?) {
                        startIoLastError = p0?.errorMessage?.takeIf { it.isNotBlank() } ?: "STARTIO_NO_FILL"
                        scheduleStartIoRetry()
                        mainHandler.post {
                            bringMainActivityToFront()
                            notifyWebNativeDone(false)
                        }
                    }
                })
            }.onFailure {
                startIoLastError = it.message ?: "LOAD_EXCEPTION"
                bringMainActivityToFront()
                notifyWebNativeDone(false)
            }
        }
        return true
    }

    @Volatile private var apkDownloadInFlight = false
    @Volatile private var apkDownloadCancelled = false
    private var apkProgressDialog: AlertDialog? = null
    private var pendingInstallApkFile: File? = null

    private fun startInAppApkUpdate(downloadUrl: String) {
        if (isFinishing || isDestroyed) return
        if (apkDownloadInFlight) {
            runCatching { apkProgressDialog?.show() }
            return
        }
        apkDownloadInFlight = true
        apkDownloadCancelled = false

        val pad = (18 * resources.displayMetrics.density).toInt()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad / 2)
        }
        val statusTv = TextView(this).apply {
            text = "Downloading SmartCaptcha update..."
            textSize = 14f
            setPadding(0, 0, 0, (12 * resources.displayMetrics.density).toInt())
        }
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            max = 100
        }
        box.addView(statusTv)
        box.addView(bar)

        val dlg = AlertDialog.Builder(this)
            .setTitle("Updating SmartCaptcha")
            .setView(box)
            .setCancelable(false)
            .setNegativeButton("Cancel") { d, _ ->
                apkDownloadCancelled = true
                apkDownloadInFlight = false
                runCatching { d.dismiss() }
            }
            .create()
        apkProgressDialog = dlg
        runCatching { dlg.show() }

        Thread {
            val outDir = File(cacheDir, "updates").apply { mkdirs() }
            runCatching { outDir.listFiles()?.forEach { it.delete() } }
            val tmpFile = File(outDir, "SmartCaptcha-update.tmp")
            val finalFile = File(outDir, "SmartCaptcha-update.apk")
            var errMsg: String? = null

            try {
                var currentUrl = downloadUrl
                var conn: HttpURLConnection? = null
                for (hop in 0..4) {
                    val c = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 15000
                        readTimeout = 60000
                        instanceFollowRedirects = false
                        setRequestProperty("User-Agent", "SmartCaptchaAPK/1.0")
                    }
                    val code = c.responseCode
                    if (code in 301..308) {
                        val loc = c.getHeaderField("Location").orEmpty().trim()
                        c.disconnect()
                        if (loc.isEmpty()) throw IllegalStateException("Empty redirect")
                        val resolved = URL(URL(currentUrl), loc)
                        if (!resolved.protocol.equals("https", true)) throw IllegalStateException("Invalid redirect")
                        currentUrl = resolved.toString()
                        continue
                    }
                    conn = c
                    break
                }
                val activeConn = conn ?: throw IllegalStateException("Connection failed")
                try {
                    if (activeConn.responseCode !in 200..299) {
                        throw IllegalStateException("HTTP " + activeConn.responseCode)
                    }
                    val total = activeConn.contentLength.toLong()
                    var downloaded = 0L
                    var lastPct = -1
                    var magic0 = -1
                    var magic1 = -1
                    activeConn.inputStream.use { input ->
                        FileOutputStream(tmpFile).use { output ->
                            val buf = ByteArray(16384)
                            while (true) {
                                if (apkDownloadCancelled) throw InterruptedException("Cancelled")
                                val n = input.read(buf)
                                if (n <= 0) break
                                if (downloaded == 0L && n >= 2) {
                                    magic0 = buf[0].toInt() and 0xFF
                                    magic1 = buf[1].toInt() and 0xFF
                                }
                                output.write(buf, 0, n)
                                downloaded += n
                                if (total > 0L) {
                                    val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                                    if (pct != lastPct && (pct - lastPct >= 2 || pct == 100)) {
                                        lastPct = pct
                                        mainHandler.post {
                                            if (!apkDownloadCancelled) {
                                                bar.isIndeterminate = false
                                                bar.progress = pct
                                                statusTv.text = "Downloading update... $pct%"
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (downloaded < 100_000L || magic0 != 0x50 || magic1 != 0x4B) {
                        throw IllegalStateException("Invalid APK file")
                    }
                    if (!tmpFile.renameTo(finalFile)) {
                        tmpFile.copyTo(finalFile, overwrite = true)
                        tmpFile.delete()
                    }
                } finally {
                    runCatching { activeConn.disconnect() }
                }
            } catch (e: Throwable) {
                errMsg = e.message ?: "Download failed"
                runCatching { tmpFile.delete() }
            }

            mainHandler.post {
                apkDownloadInFlight = false
                runCatching { apkProgressDialog?.dismiss() }
                apkProgressDialog = null
                if (apkDownloadCancelled) return@post
                if (errMsg == null && finalFile.exists()) {
                    val archiveInfo = runCatching {
                        packageManager.getPackageArchiveInfo(finalFile.absolutePath, 0)
                    }.getOrNull()
                    val archiveCode = if (archiveInfo != null) {
                        if (Build.VERSION.SDK_INT >= 28) archiveInfo.longVersionCode
                        else @Suppress("DEPRECATION") archiveInfo.versionCode.toLong()
                    } else 0L
                    val curInfo = runCatching { packageManager.getPackageInfo(packageName, 0) }.getOrNull()
                    val curCode = if (curInfo != null) {
                        if (Build.VERSION.SDK_INT >= 28) curInfo.longVersionCode
                        else @Suppress("DEPRECATION") curInfo.versionCode.toLong()
                    } else 0L
                    if (archiveCode > 0L && curCode > 0L && archiveCode <= curCode) {
                        runCatching { finalFile.delete() }
                        Toast.makeText(this@MainActivity, "App already latest version par hai.", Toast.LENGTH_SHORT).show()
                    } else {
                        launchApkInstaller(finalFile)
                    }
                } else {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("Update Download Failed")
                        .setMessage("Network issue ki wajah se update download complete nahi ho paya. Dobara koshish karein?")
                        .setPositiveButton("Retry") { _, _ -> startInAppApkUpdate(downloadUrl) }
                        .setNegativeButton("Browser") { _, _ -> openExternalUrl(Uri.parse(downloadUrl)) }
                        .show()
                }
            }
        }.start()
    }

    private fun launchApkInstaller(apkFile: File) {
        if (isFinishing || isDestroyed || !apkFile.exists()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
            pendingInstallApkFile = apkFile
            AlertDialog.Builder(this)
                .setTitle("Allow App Update")
                .setMessage("Update install karne ke liye agle screen par 'Allow from this source' ON karein, phir Back aayein.")
                .setPositiveButton("Allow") { _, _ ->
                    runCatching {
                        startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:$packageName")
                            )
                        )
                    }.onFailure {
                        pendingInstallApkFile = null
                        openExternalUrl(Uri.parse("https://api.smartcaptcha.site/api/download/SmartCaptcha.apk"))
                    }
                }
                .setNegativeButton("Cancel") { _, _ ->
                    pendingInstallApkFile = null
                }
                .show()
            return
        }
        runCatching {
            val apkUri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", apkFile)
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(installIntent)
        }.onFailure {
            openExternalUrl(Uri.parse("https://api.smartcaptcha.site/api/download/SmartCaptcha.apk"))
        }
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
        fun installAppUpdateUrl(url: String?): Boolean {
            val raw = (url ?: "").trim()
            val uri = runCatching { Uri.parse(raw) }.getOrNull() ?: return false
            val host = (uri.host ?: "").lowercase()
            if (!raw.startsWith("https://", true)) return false
            if (host == "smartcaptcha.site" || host.endsWith(".smartcaptcha.site")) {
                mainHandler.post { startInAppApkUpdate(raw) }
                return true
            }
            return openAppUpdateUrl(raw)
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
            if (enabled && startIoConfigured && !rewardedReady && !interstitialReady) {
                mainHandler.post {
                    startIoRetryCount = 0
                    if (!rewardedReady) preloadRewarded()
                    if (!interstitialReady) preloadInterstitial()
                }
            }
        }

        @JavascriptInterface
        fun getLastAdError(): String = startIoLastError

        @JavascriptInterface
        fun getSdkStatusJson(): String {
            return runCatching {
                val pi = packageManager.getPackageInfo(packageName, 0)
                val vCode = if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
                val vName = pi.versionName ?: ""
                JSONObject().apply {
                    put("apk_version_code", vCode)
                    put("apk_version_name", vName)
                    put("startio_app_id", getString(R.string.startio_app_id).trim())
                    put("startio_configured", startIoConfigured)
                    put("startio_enabled_by_admin", startIoEnabledByAdmin)
                    put("startio_rewarded_ready", rewardedReady && rewardedAd != null)
                    put("startio_interstitial_ready", interstitialReady && interstitialAd != null)
                    put("startio_last_error", startIoLastError)
                    put("unity_game_id", configuredUnityGameId.ifBlank { getString(R.string.unity_game_id).trim() })
                    put("unity_configured", unityConfigured)
                    put("unity_rewarded_ready", unityRewardedReady)
                    put("unity_interstitial_ready", unityInterstitialReady)
                    put("unity_last_error", unityLastError)
                }.toString()
            }.getOrDefault("{}")
        }

        @JavascriptInterface
        fun testSdkAd(mode: String?): Boolean {
            val target = (mode ?: "auto").trim().lowercase()
            if (target == "unity") {
                if (unityConfigured && (unityRewardedReady || unityInterstitialReady)) {
                    val placement = if (unityRewardedReady) { unityRewardedReady = false; unityRewardedPlacement } else { unityInterstitialReady = false; unityInterstitialPlacement }
                    showUnityPlacement(placement, allowInterstitialFallback = true) {
                        bringMainActivityToFront()
                        notifyWebNativeDone(false)
                    }
                    return true
                }
                mainHandler.post {
                    if (unityConfigured) {
                        if (unityLastError.isBlank()) unityLastError = "UNITY_AD_LOADING_RETRY_IN_3S"
                        preloadUnityPlacement(unityRewardedPlacement, true)
                        preloadUnityPlacement(unityInterstitialPlacement, false)
                    } else if (unityLastError.isBlank()) {
                        unityLastError = "UNITY_GAME_ID_NOT_SET"
                    }
                }
                return false
            }
            if (target == "startio") {
                if (tryShowStartIoFallback(forceAdmin = true)) return true
                return tryStartIoAdDirectly(forceAdmin = true)
            }
            if (showRewarded()) return true
            if (tryShowStartIoFallback(forceAdmin = true)) return true
            return tryStartIoAdDirectly(forceAdmin = true)
        }

        @JavascriptInterface
        fun setUnityGameId(gameId: String?) {
            val clean = (gameId ?: "").trim()
            if (clean.matches(Regex("^\\d{4,12}$")) && clean != "000000000") {
                authPrefs.edit().putString("unity_game_id", clean).apply()
                mainHandler.post { initUnityAdsWithId(clean) }
            }
        }

        @JavascriptInterface
        fun getNetworkName(): String {
            if (unityConfigured && (unityRewardedReady || unityInterstitialReady)) return "Unity Ads APK"
            if (startIoConfigured && startIoEnabledByAdmin && (rewardedReady || interstitialReady)) return "Start.io APK"
            return lastNetworkName
        }

        @JavascriptInterface
        fun isReady(): Boolean {
            if (unityConfigured && (unityRewardedReady || unityInterstitialReady)) return true
            if (startIoConfigured && startIoEnabledByAdmin) return true
            return false
        }

        @JavascriptInterface
        fun showRewarded(): Boolean {
            if (unityConfigured && (unityRewardedReady || unityInterstitialReady)) {
                val placement = if (unityRewardedReady) { unityRewardedReady = false; unityRewardedPlacement } else { unityInterstitialReady = false; unityInterstitialPlacement }
                showUnityPlacement(placement, allowInterstitialFallback = true) {
                    if (!tryShowStartIoFallback() && !tryStartIoAdDirectly()) {
                        bringMainActivityToFront()
                        notifyWebNativeDone(false)
                    }
                }
                return true
            }

            if (tryShowStartIoFallback()) {
                return true
            }

            if (tryStartIoAdDirectly()) {
                return true
            }

            mainHandler.post {
                if (unityConfigured) { preloadUnityPlacement(unityRewardedPlacement, true); preloadUnityPlacement(unityInterstitialPlacement, false) }
                if (startIoConfigured) { preloadRewarded(); preloadInterstitial() }
            }
            return false
        }
    }
}
