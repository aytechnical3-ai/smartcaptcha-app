package site.smartcaptcha.app

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.browser.customtabs.CustomTabsIntent
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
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

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var swipeRefresh: SwipeRefreshLayout

    // Start.io SDK state (Works on direct sideloaded APK without any store)
    private var rewardedAd: StartAppAd? = null
    private var interstitialAd: StartAppAd? = null
    @Volatile private var rewardedReady = false
    @Volatile private var interstitialReady = false
    @Volatile private var startIoConfigured = false

    // Unity Ads SDK state (Highest eCPM Rewarded Video)
    private val unityRewardedPlacement = "Rewarded_Android"
    private val unityInterstitialPlacement = "Interstitial_Android"
    @Volatile private var unityConfigured = false
    @Volatile private var unityRewardedReady = false
    @Volatile private var unityInterstitialReady = false

    @Volatile private var lastNetworkName = "Start.io APK"

    private val homeUrl = "https://smartcaptcha.site/"

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        initUnityAdsSdk()
        initStartIoSdk()

        swipeRefresh = SwipeRefreshLayout(this).apply {
            setColorSchemeColors(Color.parseColor("#10B981"), Color.parseColor("#38BDF8"))
            setProgressBackgroundColorSchemeColor(Color.parseColor("#0B1333"))
        }

        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#070C22"))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            settings.mediaPlaybackRequiresUserGesture = false
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.setSupportMultipleWindows(false)
            settings.userAgentString = "${settings.userAgentString} SmartCaptchaAPK/1.0"
        }

        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(webView, true)
        }

        webView.addJavascriptInterface(NativeAdsBridge(), "SmartCaptchaNativeAd")

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (newProgress >= 90) swipeRefresh.isRefreshing = false
            }
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url ?: return false
                val scheme = (url.scheme ?: "").lowercase()
                val host = (url.host ?: "").lowercase()

                if (scheme != "http" && scheme != "https") {
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, url)) }
                    return true
                }

                if (host == "smartcaptcha.site" || host.endsWith(".smartcaptcha.site") ||
                    host.contains("challenges.cloudflare.com")) {
                    return false
                }

                if (host.contains("t.me") || host.contains("wa.me") || host.contains("whatsapp.com") ||
                    host.contains("play.google.com") || host.contains("github.com")) {
                    runCatching {
                        CustomTabsIntent.Builder().build().launchUrl(this@MainActivity, url)
                    }.onFailure {
                        runCatching { startActivity(Intent(Intent.ACTION_VIEW, url)) }
                    }
                    return true
                }
                return false
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                swipeRefresh.isRefreshing = false
                super.onPageFinished(view, url)
            }
        }

        swipeRefresh.addView(webView)
        swipeRefresh.setOnRefreshListener { webView.reload() }
        swipeRefresh.setOnChildScrollUpCallback { _, _ -> webView.scrollY > 0 }
        setContentView(swipeRefresh)

        val initialUri = intent?.data?.toString()
        if (!initialUri.isNullOrBlank() && initialUri.startsWith("https://smartcaptcha.site")) {
            webView.loadUrl(initialUri)
        } else {
            webView.loadUrl(homeUrl)
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val uriStr = intent.data?.toString() ?: return
        if (uriStr.startsWith("https://smartcaptcha.site")) {
            webView.loadUrl(uriStr)
        }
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
            StartAppAd.disableSplash()
            preloadRewarded()
            preloadInterstitial()
        }
    }

    private fun preloadRewarded() {
        if (!startIoConfigured) return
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
        ad.loadAd(StartAppAd.AdMode.VIDEO, object : AdEventListener {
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
        runOnUiThread {
            webView.evaluateJavascript(
                "window.__scOnNativeAdDone && window.__scOnNativeAdDone(${if (ok) "true" else "false"});",
                null
            )
        }
    }

    private fun tryShowStartIoFallback(): Boolean {
        if (!startIoConfigured) return false
        if (rewardedReady && rewardedAd != null) {
            lastNetworkName = "Start.io APK"
            rewardedReady = false
            runOnUiThread {
                var completed = false
                rewardedAd?.setVideoListener(object : VideoListener {
                    override fun onVideoCompleted() {
                        completed = true
                    }
                })
                rewardedAd?.showAd(object : AdDisplayListener {
                    override fun adHidden(ad: Ad?) {
                        notifyWebNativeDone(completed)
                        preloadRewarded()
                    }
                    override fun adDisplayed(ad: Ad?) {}
                    override fun adClicked(ad: Ad?) {}
                    override fun adNotDisplayed(ad: Ad?) {
                        notifyWebNativeDone(false)
                        preloadRewarded()
                    }
                })
            }
            return true
        }
        if (interstitialReady && interstitialAd != null) {
            lastNetworkName = "Start.io APK"
            interstitialReady = false
            runOnUiThread {
                interstitialAd?.showAd(object : AdDisplayListener {
                    override fun adHidden(ad: Ad?) {
                        notifyWebNativeDone(true)
                        preloadInterstitial()
                    }
                    override fun adDisplayed(ad: Ad?) {}
                    override fun adClicked(ad: Ad?) {}
                    override fun adNotDisplayed(ad: Ad?) {
                        notifyWebNativeDone(false)
                        preloadInterstitial()
                    }
                })
            }
            return true
        }
        return false
    }

    inner class NativeAdsBridge {
        @JavascriptInterface
        fun getNetworkName(): String {
            if (unityConfigured && (unityRewardedReady || unityInterstitialReady)) return "Unity Ads APK"
            if (startIoConfigured && (rewardedReady || interstitialReady)) return "Start.io APK"
            return lastNetworkName
        }

        @JavascriptInterface
        fun isReady(): Boolean =
            (unityConfigured && (unityRewardedReady || unityInterstitialReady)) ||
            (startIoConfigured && (rewardedReady || interstitialReady))

        @JavascriptInterface
        fun showRewarded(): Boolean {
            // Tier 1: Unity Ads Rewarded Video (Highest CPM)
            if (unityConfigured && unityRewardedReady) {
                unityRewardedReady = false
                lastNetworkName = "Unity Ads APK"
                runOnUiThread {
                    UnityAds.show(this@MainActivity, unityRewardedPlacement, object : IUnityAdsShowListener {
                        override fun onUnityAdsShowFailure(pid: String?, error: UnityAds.UnityAdsShowError?, msg: String?) {
                            preloadUnityPlacement(unityRewardedPlacement, true)
                            if (!tryShowStartIoFallback()) notifyWebNativeDone(false)
                        }
                        override fun onUnityAdsShowStart(pid: String?) {}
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
                runOnUiThread {
                    UnityAds.show(this@MainActivity, unityInterstitialPlacement, object : IUnityAdsShowListener {
                        override fun onUnityAdsShowFailure(pid: String?, error: UnityAds.UnityAdsShowError?, msg: String?) {
                            preloadUnityPlacement(unityInterstitialPlacement, false)
                            if (!tryShowStartIoFallback()) notifyWebNativeDone(false)
                        }
                        override fun onUnityAdsShowStart(pid: String?) {}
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

            runOnUiThread {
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
