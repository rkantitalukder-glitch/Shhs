package com.example.automation

import android.annotation.SuppressLint
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient

/**
 * Centralizes WebView production hardening, hardware/software layer setup,
 * heavy-media blocking, and leak-free destruction to eliminate black screens and freezes.
 */
object WebViewLifecycleManager {

    @Volatile
    private var globalDefaultsInitialized = false

    /**
     * Disables WebView remote debugging for smoother production performance across all devices.
     */
    fun initGlobalDefaults() {
        if (globalDefaultsInitialized) return
        TabThreadPool.runOnUiThread {
            if (globalDefaultsInitialized) return@runOnUiThread
            runCatching {
                WebView.setWebContentsDebuggingEnabled(false)
            }
            globalDefaultsInitialized = true
        }
    }

    /**
     * Configures a WebView for smooth, memory-safe multi-tab automation:
     * - Native Chromium hardware rendering (LAYER_TYPE_NONE avoids extra GPU FBO blackouts across 4 tabs)
     * - High render priority & LOAD_NO_CACHE to prevent memory bloat/freeze
     * - Keeps images enabled so Meta logos & reCAPTCHA challenge tiles always render cleanly
     * - Restricts auto-playing video/audio media to save RAM & CPU
     */
    @SuppressLint("SetJavaScriptEnabled")
    fun configureWebView(
        wv: WebView,
        blockHeavyMedia: Boolean = false,
        useHardwareLayer: Boolean = true
    ) {
        initGlobalDefaults()
        wv.setLayerType(
            if (useHardwareLayer) View.LAYER_TYPE_NONE else View.LAYER_TYPE_SOFTWARE,
            null
        )
        wv.overScrollMode = View.OVER_SCROLL_NEVER
        wv.isVerticalScrollBarEnabled = false
        wv.isHorizontalScrollBarEnabled = false
        wv.isNestedScrollingEnabled = true
        wv.isFocusable = true
        wv.isFocusableInTouchMode = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            wv.isForceDarkAllowed = false
        }

        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            javaScriptCanOpenWindowsAutomatically = true
            setSupportMultipleWindows(true)
            loadWithOverviewMode = true
            useWideViewPort = true
            textZoom = 100
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            cacheMode = WebSettings.LOAD_NO_CACHE
            @Suppress("DEPRECATION")
            setRenderPriority(WebSettings.RenderPriority.HIGH)
            loadsImagesAutomatically = !blockHeavyMedia
            blockNetworkImage = blockHeavyMedia
            mediaPlaybackRequiresUserGesture = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                isAlgorithmicDarkeningAllowed = false
            }
        }
    }

    /**
     * Dynamically toggles image loading when needed.
     */
    fun setHeavyMediaBlocked(wv: WebView?, blocked: Boolean) {
        if (wv == null) return
        TabThreadPool.runOnUiThread {
            runCatching {
                wv.settings.loadsImagesAutomatically = !blocked
                wv.settings.blockNetworkImage = blocked
            }
        }
    }

    /**
     * Recovers a WebView surface if rendering stalls.
     */
    fun refreshRenderLayer(wv: WebView?, useSoftwareFallback: Boolean = false) {
        if (wv == null) return
        TabThreadPool.runOnUiThread {
            runCatching {
                val targetLayer = if (useSoftwareFallback) {
                    View.LAYER_TYPE_SOFTWARE
                } else {
                    View.LAYER_TYPE_NONE
                }
                wv.setLayerType(targetLayer, null)
                wv.onResume()
                wv.requestLayout()
                wv.invalidate()
            }
        }
    }

    /**
     * Cleanly tears down and destroys an unused, stopped, or detached WebView on the Main thread
     * so native Chromium renderer memory is immediately reclaimed.
     */
    fun destroyWebView(
        wv: WebView?,
        bridgeNames: List<String> = listOf("__AT_EXT_BRIDGE__")
    ) {
        if (wv == null) return
        TabThreadPool.runOnUiThread {
            runCatching {
                bridgeNames.forEach { bridge ->
                    runCatching { wv.removeJavascriptInterface(bridge) }
                }
                wv.webChromeClient = null
                wv.webViewClient = WebViewClient()
                wv.stopLoading()
                wv.loadUrl("about:blank")
                wv.clearHistory()
                wv.clearCache(true)
                wv.onPause()
                (wv.parent as? ViewGroup)?.removeView(wv)
                wv.removeAllViews()
                wv.destroy()
            }
        }
    }
}
