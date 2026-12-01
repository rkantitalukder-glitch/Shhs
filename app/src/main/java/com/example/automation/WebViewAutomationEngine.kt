package com.example.automation

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.util.Base64
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.webkit.CookieManager
import android.webkit.JsResult
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebViewDatabase
import androidx.core.content.FileProvider
import androidx.webkit.Profile
import androidx.webkit.ProfileStore
import androidx.webkit.ScriptHandler
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.example.extensions.ExtensionJsBridge
import com.example.extensions.ExtensionManager
import com.example.model.AutomationStep
import com.example.model.Country2Fa
import com.example.model.SavedAccountRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.coroutines.resume
import kotlin.random.Random

class WebViewAutomationEngine(
    private val tempMailClient: TempMailClient,
    private val profileName: String? = null,
    private val allowSharedCookieWipe: () -> Boolean = { true },
    private val onRequestWebViewRebuild: (() -> Unit)? = null,
    private val tabDispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    @Volatile
    private var webView: WebView? = null

    @Volatile
    private var tabProfile: Profile? = null

    @Volatile
    private var multiProfileActive = false

    @Volatile
    private var isPageLoading = false

    @Volatile
    private var currentLoadedUrl = ""

    @Volatile
    private var isStopped = true

    @Volatile
    private var rendererGone = false

    @Volatile
    private var lastTargetUrl = ""

    @Volatile
    private var isGridCompact = true

    @Volatile
    private var lastLoadProgress = 0

    @Volatile
    private var lastMainFrameError: String? = null

    @Volatile
    private var lastMainFrameHttpStatus: Int = 0

    @Volatile
    private var documentStartStealthActive: Boolean = false

    @Volatile
    private var stealthRegisteredWebView: WebView? = null

    @Volatile
    private var stealthScriptHandler: ScriptHandler? = null

    @Volatile
    private var extensionRegisteredWebView: WebView? = null

    @Volatile
    private var extensionScriptHandler: ScriptHandler? = null

    @Volatile
    private var extensionManager: ExtensionManager? = null

    @Volatile
    private var consecutiveAccessDenied = 0

    @Volatile
    private var cycleAlreadyWiped = false

    private val tabNumber: Int = profileName?.lastOrNull()?.digitToIntOrNull()?.coerceIn(1, 4) ?: 1

    @Volatile
    private var deviceRotationCount = 0

    @Volatile
    private var activeDeviceProfile: SimulatedDeviceProfile = DeviceProfileCatalog.profileFor(tabNumber - 1, 0)

    @Volatile
    private var sessionSeed: Int = Random.nextInt(1, 30_000)

    @Volatile
    private var activeProfileName: String? = null

    @Volatile
    private var intentionalRebuildInProgress = false

    @Volatile
    private var cachedChromeVersions: Pair<String, String>? = null

    private var onRendererGoneCallback: (() -> Unit)? = null
    private val stateDetector = WebViewStateDetector()

    @Volatile
    private var watchdogForceResetReason: String? = null

    @Volatile
    private var useSoftwareLayerFallback: Boolean = false

    @Volatile
    private var lastRendererRecoveryAtMs: Long = 0L

    @Volatile
    private var autoUploadSelfieArmed: Boolean = false

    @Volatile
    private var selfieFileChosenCount: Int = 0

    fun currentDeviceLabel(): String =
        "${activeDeviceProfile.id} (${activeDeviceProfile.model}, A${activeDeviceProfile.androidVersion})"

    private fun getChromeVersions(context: Context): Pair<String, String> {
        cachedChromeVersions?.let { return it }
        return DeviceProfileCatalog.extractChromeVersion(context).also {
            cachedChromeVersions = it
        }
    }

    internal fun materializeVerificationSelfieFile(context: Context): File {
        val assetBytes = context.assets.open(SELFIE_ASSET_NAME).use { it.readBytes() }
        val outFile = File(context.cacheDir, "verification_selfie_tab_$tabNumber.jpg")
        if (!outFile.exists() || outFile.length() != assetBytes.size.toLong()) {
            outFile.outputStream().use { it.write(assetBytes) }
        }
        return outFile
    }

    internal fun getVerificationSelfieUri(context: Context): Uri {
        val file = materializeVerificationSelfieFile(context)
        return runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        }.getOrElse { Uri.fromFile(file) }
    }

    private fun getVerificationSelfieBase64(context: Context): String {
        cachedSelfieBase64?.let { return it }
        val bytes = context.assets.open(SELFIE_ASSET_NAME).use { it.readBytes() }
        return Base64.encodeToString(bytes, Base64.NO_WRAP).also { cachedSelfieBase64 = it }
    }

    private data class CycleContext(
        var email: String = "",
        var initialHotmail: String = "",
        var swappedToTempMail: Boolean = false,
        var token: String = "",
        var emailGeneratedInCycle: Boolean = false,
        var emailDeleted: Boolean = false,
        var password: String = "",
        var country: Country2Fa = Country2Fa.BD,
        var dobYear: Int = 1999,
        var dobMonth: Int = 6,
        var dobDay: Int = 15,
        var username: String = "",
        var displayName: String = "",
        var metaOtpCode: String = "",
        var preOtpMailIds: Set<String> = emptySet(),
        var preOtpSnapshotTaken: Boolean = false,
        var phone2fa: String = "",
        var phone2faNational: String = "",
        var twoFactorKey: String = "",
        var twoFactorEnabled: Boolean = false,
        var isStandaloneDobPage: Boolean = false,
        var passwordHideResets: Int = 0
    )

    private class AccessDeniedResetException(reason: String) : RuntimeException("ACCESS_DENIED_RESET:$reason")
    private class PasswordHideResetException(num: Int) : RuntimeException("PASSWORD_HIDE_RESET:$num")
    private class RendererRecoveredException(reason: String) : RuntimeException("RENDERER_RECOVERED:$reason")
    private class WatchdogTimeoutResetException(reason: String) : RuntimeException("WATCHDOG_RESET:$reason")

    companion object {
        private val sharedCookieWipeMutex = Mutex()
        private val metaEntryMutex = Mutex()
        private const val SELFIE_ASSET_NAME = "verification_selfie.jpg"
        @Volatile
        private var cachedSelfieBase64: String? = null
        @Volatile
        private var lastMetaEntryAtMs = 0L
        @Volatile
        private var lastGlobalAccessDeniedAtMs = 0L
        private const val MAX_STEP_RETRIES = 6
        private const val MAX_PASSWORD_HIDE_RESETS = 3
        private const val POLL_ELEMENT_MS = 30_000L
        private const val LONG_POLL_MS = 36_000L
        private const val MAIL_POLL_MS = 40_000L
        private const val CODE_TIMEOUT_MS = 120_000L
        private const val PASSWORD_HIDE_WAIT_MS = 3600L

        private const val DARK_CANVAS_COLOR = 0xFF070D1A.toInt()

        internal fun isPostOtpMetaAiHomeSnapshot(
            url: String,
            lowerBody: String,
            hasVisiblePasswordOrOtpInput: Boolean,
            hasVisibleComposer: Boolean,
            hasVisibleLoginButton: Boolean,
            hasSelfieText: Boolean = false
        ): Boolean {
            val u = url.lowercase()
            if (!u.contains("meta.ai") || u.contains("auth.meta.com") || u.contains("checkpoint")) {
                return false
            }
            if (hasVisiblePasswordOrOtpInput || hasVisibleLoginButton || hasSelfieText) {
                return false
            }
            val norm = lowerBody.replace('\u2018', '\'').replace('\u2019', '\'').replace(Regex("\\s+"), " ")
            val hardBlockers = listOf(
                "confirm your account", "enter your code", "enter confirmation code",
                "enter the confirmation code", "enter the 6-digit code", "enter 6-digit code",
                "check your email", "we sent a code", "log in or create an account",
                "use mobile number or email", "log in with your meta account",
                "choose an account", "edit mobile number", "confirm that you're human",
                "confirm you're human", "upload verification selfie", "upload a selfie",
                "take a selfie", "upload your selfie"
            )
            if (hardBlockers.any { norm.contains(it) }) return false

            val hasPostOtpPrompt = norm.contains("where should we start") ||
                norm.contains("what can i do for you") ||
                norm.contains("where do we start")
            val hasChipRow = norm.contains("create images") &&
                (norm.contains("learn and grow") || norm.contains("analyze this"))
            val hasChatText = norm.contains("ask meta ai") ||
                norm.contains("message meta ai") ||
                norm.contains("ask anything")
            return hasPostOtpPrompt || hasChipRow || (hasVisibleComposer && (hasChatText || norm.contains("new chat") || norm.contains("discover"))) || hasVisibleComposer
        }

        internal fun isCheckpointExcludedFromRateLimit(url: String, lowerBody: String, hasVerificationInputs: Boolean): Boolean {
            val u = url.lowercase()
            val isMetaDomain = u.contains("auth.meta.com") || u.contains("meta.com") || u.contains("meta.ai")
            if (!isMetaDomain) return false
            return u.contains("checkpoint") ||
                lowerBody.contains("confirm that you") ||
                lowerBody.contains("confirm you") ||
                lowerBody.contains("human") ||
                lowerBody.contains("upload verification selfie") ||
                lowerBody.contains("upload a selfie") ||
                lowerBody.contains("upload image") ||
                lowerBody.contains("take a selfie") ||
                lowerBody.contains("log in with your meta account") ||
                (lowerBody.contains("meta quest") && lowerBody.contains("log out")) ||
                hasVerificationInputs
        }

        internal fun isMetaQuestLoggedInText(url: String, lowerBody: String, hasBlockingInputs: Boolean): Boolean {
            val u = url.lowercase()
            val isMetaDomain = u.contains("meta.com") || u.contains("meta.ai") || u.contains("facebook.com")
            if (!isMetaDomain || hasBlockingInputs) return false
            val norm = lowerBody.replace('\u2018', '\'').replace('\u2019', '\'')
            val blockers = listOf(
                "confirm that you", "confirm you", "upload verification selfie",
                "upload a selfie", "upload image", "take a selfie",
                "enter your password", "enter your code", "enter confirmation code",
                "log in or create an account", "use mobile number or email",
                "log in with your meta account", "choose an account"
            )
            if (blockers.any { norm.contains(it) }) return false
            val hasQuestHeader = norm.contains("meta quest") && norm.contains("log out")
            val hasQuestLanguage = norm.contains("log out") && norm.contains("language")
            return hasQuestHeader || hasQuestLanguage
        }

        private val FIRST_NAMES = listOf(
            "Liam", "Noah", "Ethan", "Mason", "Logan", "Lucas", "Oliver", "Elijah",
            "Caleb", "Owen", "Julian", "Daniel", "Nathan", "Henry", "Leo", "Jack",
            "Maya", "Aria", "Nora", "Elena", "Clara", "Hannah", "Grace", "Chloe"
        )
        private val LAST_NAMES = listOf(
            "Carter", "Brooks", "Parker", "Miller", "Turner", "Reed", "Hayes", "Pierce",
            "Bennett", "Foster", "Morgan", "Cooper", "Howard", "Ward", "Gray", "Price"
        )
        private val MONTH_NAMES = listOf(
            "January", "February", "March", "April", "May", "June",
            "July", "August", "September", "October", "November", "December"
        )

        fun generateRandomHotmail(): String {
            val first = FIRST_NAMES.random().lowercase()
            val last = LAST_NAMES.random().lowercase()
            val num = Random.nextInt(100, 9999)
            val tail = (('a'..'z').random().toString() + ('a'..'z').random().toString())
            val sep = if (Random.nextBoolean()) "" else "."
            return "${first}${sep}${last}${num}${tail}@hotmail.com"
        }

        private val EMAIL_INPUT_SELECTORS = listOf(
            "input[aria-label*=\"mobile number or email\" i]",
            "input[placeholder*=\"mobile number or email\" i]",
            "input[aria-label*=\"mobile number\" i]",
            "input[placeholder*=\"mobile number\" i]",
            "input[type=\"email\"]",
            "input[inputmode=\"email\"]",
            "input[name=\"email\"]",
            "input[aria-label*=\"email\" i]",
            "input[placeholder*=\"email\" i]",
            "input[name*=\"contact\" i]",
            "input[autocomplete=\"email\"]",
            "input[autocomplete=\"username\"]",
            "input[type=\"text\"]:not([autocomplete=\"one-time-code\"]):not([maxlength=\"1\"]):not([maxlength=\"6\"]):not([inputmode=\"numeric\"])",
            "input:not([type]):not([autocomplete=\"one-time-code\"]):not([maxlength=\"1\"]):not([maxlength=\"6\"]):not([inputmode=\"numeric\"])"
        )

        private val META_OTP_ONLY_TARGETS = listOf(
            "Enter your code to sign up",
            "Enter your code",
            "Enter confirmation code",
            "Enter the confirmation code",
            "Enter the 6-digit code",
            "Enter 6-digit code",
            "We sent a code",
            "Security code",
            "Verify your email",
            "Confirm your email",
            "input[autocomplete=\"one-time-code\"]",
            "input[maxlength=\"1\"]",
            "input[maxlength=\"6\"]",
            "input[name*=\"code\" i]",
            "input[aria-label*=\"code\" i]",
            "input[placeholder*=\"code\" i]",
            "input[name*=\"otp\" i]"
        )

        private val CODE_SCREEN_TARGETS = META_OTP_ONLY_TARGETS + listOf(
            "Check your email"
        )

        private val PASSWORD_SELECTORS = listOf(
            "input[type=\"password\"]",
            "input[name=\"password\"]",
            "input[name*=\"pass\" i]",
            "input[autocomplete=\"new-password\"]",
            "input[autocomplete=\"current-password\"]",
            "input[aria-label*=\"Password\" i]",
            "input[placeholder*=\"Password\" i]"
        )

        private val META_DETAILS_OR_CONFIRM_TARGETS = listOf(
            "Edit your Meta AI details",
            "input[name*=\"username\" i]",
            "input[autocomplete=\"username\"]",
            "input[aria-label*=\"Username\" i]",
            "input[placeholder*=\"Username\" i]",
            "Choose your username",
            "Create a username",
            "Confirm Your account",
            "Confirm your account"
        )

        private val META_CONFIRM_SCREEN_TARGETS = listOf(
            "Confirm Your account",
            "Confirm your account",
            "Confirmation"
        )

        private val META_LOGGED_IN_TARGETS = listOf(
            "Where should we start?",
            "What can I do for you?",
            "Ask Meta AI",
            "Message Meta AI",
            "New chat",
            "Imagine",
            "textarea"
        )

        private const val JS_SCROLL_IF_NEEDED = """
          var resetHorizontalDrift = function(node) {
            try {
              if (window.scrollX && window.scrollX !== 0) {
                window.scrollTo(0, window.scrollY || window.pageYOffset || 0);
              }
              if (document.documentElement && document.documentElement.scrollLeft) {
                document.documentElement.scrollLeft = 0;
              }
              if (document.body && document.body.scrollLeft) {
                document.body.scrollLeft = 0;
              }
              var cur = node ? node.parentElement : null;
              while (cur && cur.nodeType === 1) {
                if (cur.scrollLeft && cur.scrollLeft !== 0) {
                  var cs = window.getComputedStyle(cur);
                  if (cs && cs.overflowX !== 'auto' && cs.overflowX !== 'scroll') {
                    cur.scrollLeft = 0;
                  }
                }
                cur = cur.parentElement;
              }
            } catch(e) {}
          };
          var scrollIfOffscreen = function(el) {
            if (!el || !el.getBoundingClientRect) return;
            try {
              var r = el.getBoundingClientRect();
              var vv = window.visualViewport;
              var ih = (vv && vv.height > 0) ? vv.height : (window.innerHeight || 800);
              if (!r || r.width <= 0 || r.height <= 0) return;
              if (r.top < 14 || r.bottom > ih - 14) {
                var targetCenter = ih * 0.45;
                var deltaY = (r.top + r.height / 2) - targetCenter;
                var scrolledAncestor = false;
                var cur = el.parentElement;
                while (cur && cur !== document.body && cur !== document.documentElement) {
                  var st = window.getComputedStyle(cur);
                  if (st && (st.overflowY === 'auto' || st.overflowY === 'scroll') && cur.scrollHeight > cur.clientHeight + 4) {
                    cur.scrollTop += deltaY;
                    scrolledAncestor = true;
                    break;
                  }
                  cur = cur.parentElement;
                }
                if (!scrolledAncestor) {
                  window.scrollBy(0, deltaY);
                }
              }
              resetHorizontalDrift(el);
            } catch(e) {}
          };
          var safeFocusNoScroll = function(el) {
            if (!el || !el.focus) return;
            try { el.focus({ preventScroll: true }); } catch(e) { try { el.focus(); } catch(e2) {} }
            resetHorizontalDrift(el);
          };
        """

        private const val STANDBY_HTML = """
            <!doctype html>
            <html>
            <head>
              <meta name="viewport" content="width=device-width,initial-scale=1">
              <style>
                html, body {
                  margin: 0; padding: 0; height: 100%; width: 100%;
                  background: #070d1a; color: #94a3b8;
                  font-family: -apple-system, BlinkMacSystemFont, sans-serif;
                  display: flex; align-items: center; justify-content: center;
                }
                .card {
                  text-align: center; padding: 20px 24px;
                  border: 1px solid #1e293b; border-radius: 14px;
                  background: #0f172a; max-width: 280px;
                }
                .dot {
                  width: 10px; height: 10px; border-radius: 50%;
                  background: #10b981; display: inline-block; margin-right: 8px;
                }
                .title { color: #f8fafc; font-size: 14px; font-weight: 600; margin-bottom: 6px; }
                .sub { font-size: 12px; line-height: 1.4; }
              </style>
            </head>
            <body>
              <div class="card">
                <div class="title"><span class="dot"></span>Browser Ready</div>
                <div class="sub">Enter password, select 2FA country, and tap Start to begin Meta AI automation.</div>
              </div>
            </body>
            </html>
        """
    }

    private fun activeCookieManager(): CookieManager =
        runCatching { tabProfile?.cookieManager }.getOrNull() ?: CookieManager.getInstance()

    private fun activeWebStorage(): WebStorage =
        runCatching { tabProfile?.webStorage }.getOrNull() ?: WebStorage.getInstance()

    fun isProfileIsolated(): Boolean = multiProfileActive

    fun setGridCompactMode(compact: Boolean) {
        if (isGridCompact == compact) return
        isGridCompact = compact
        val wv = webView ?: return
        wv.post {
            runCatching {
                wv.settings.textZoom = 100
                wv.requestLayout()
                wv.invalidate()
            }
        }
    }

    private fun applyRendererPriority(wv: WebView, important: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                val prio = if (important) WebView.RENDERER_PRIORITY_IMPORTANT else WebView.RENDERER_PRIORITY_WAIVED
                wv.setRendererPriorityPolicy(prio, !important)
            }
        }
    }

    @SuppressLint("RequiresFeature")
    private fun applyDeviceIdentityToSettings(wv: WebView, registerDocumentStart: Boolean) {
        val (chromeFull, chromeMajor) = getChromeVersions(wv.context)
        wv.settings.userAgentString = activeDeviceProfile.buildUserAgent(chromeFull)
        if (runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST) }.getOrDefault(false)) {
            runCatching {
                WebSettingsCompat.setRequestedWithHeaderOriginAllowList(wv.settings, emptySet())
            }
        }
        if (runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA) }.getOrDefault(false)) {
            runCatching {
                val includeFormFactors = runCatching {
                    WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA_FORM_FACTORS)
                }.getOrDefault(false)
                val metadata = activeDeviceProfile.buildUserAgentMetadata(
                    chromeFullVersion = chromeFull,
                    chromeMajorVersion = chromeMajor,
                    includeFormFactors = includeFormFactors
                )
                WebSettingsCompat.setUserAgentMetadata(wv.settings, metadata)
            }
        }
        if (registerDocumentStart &&
            runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) }.getOrDefault(false)
        ) {
            runCatching {
                stealthScriptHandler?.remove()
                val stealthJs = activeDeviceProfile.buildDocumentStartStealthJs(
                    chromeFullVersion = chromeFull,
                    chromeMajorVersion = chromeMajor,
                    sessionSeed = sessionSeed
                )
                stealthScriptHandler = WebViewCompat.addDocumentStartJavaScript(wv, stealthJs, setOf("*"))
                stealthRegisteredWebView = wv
                documentStartStealthActive = true
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "RequiresFeature")
    fun attachWebView(
        wv: WebView,
        onUrlChanged: (String) -> Unit = {},
        onRendererGone: () -> Unit = {}
    ) {
        val wasRecovering = rendererGone || intentionalRebuildInProgress || (!isStopped && lastTargetUrl.isNotBlank())
        rendererGone = false
        lastMainFrameError = null
        lastMainFrameHttpStatus = 0
        documentStartStealthActive = false
        onRendererGoneCallback = onRendererGone
        val extMgr = extensionManager ?: ExtensionManager.getInstance(wv.context).also { extensionManager = it }

        val baseProfile = profileName?.trim()?.takeIf { it.isNotEmpty() }
        if (baseProfile != null &&
            runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) }.getOrDefault(false)
        ) {
            runCatching {
                WebViewCompat.setProfile(wv, baseProfile)
                tabProfile = runCatching { WebViewCompat.getProfile(wv) }.getOrNull()
                    ?: ProfileStore.getInstance().getOrCreateProfile(baseProfile)
                activeProfileName = baseProfile
                multiProfileActive = true
            }.onFailure {
                tabProfile = null
                multiProfileActive = false
            }
        } else {
            tabProfile = null
            multiProfileActive = false
        }

        wv.setBackgroundColor(DARK_CANVAS_COLOR)
        WebViewLifecycleManager.configureWebView(
            wv = wv,
            blockHeavyMedia = false,
            useHardwareLayer = !useSoftwareLayerFallback
        )
        wv.onResume()
        wv.resumeTimers()
        applyDeviceIdentityToSettings(wv, registerDocumentStart = stealthRegisteredWebView !== wv)
        runCatching { wv.removeJavascriptInterface("__AT_EXT_BRIDGE__") }
        wv.addJavascriptInterface(ExtensionJsBridge(tabNumber - 1, extMgr), "__AT_EXT_BRIDGE__")
        if (runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) }.getOrDefault(false)) {
            runCatching {
                extensionScriptHandler?.remove()
                extensionScriptHandler = WebViewCompat.addDocumentStartJavaScript(
                    wv,
                    extMgr.buildDocumentStartScript(),
                    setOf("*")
                )
                extensionRegisteredWebView = wv
            }
        }
        applyRendererPriority(wv, important = !isStopped)
        activeCookieManager().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(wv, true)
        }
        wv.webChromeClient = object : WebChromeClient() {
            override fun onJsBeforeUnload(
                view: WebView?,
                url: String?,
                message: String?,
                result: JsResult?
            ): Boolean {
                result?.confirm()
                return true
            }

            override fun onJsConfirm(
                view: WebView?,
                url: String?,
                message: String?,
                result: JsResult?
            ): Boolean {
                result?.confirm()
                return true
            }

            override fun onJsAlert(
                view: WebView?,
                url: String?,
                message: String?,
                result: JsResult?
            ): Boolean {
                result?.confirm()
                return true
            }

            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                val liveUrl = view?.url.orEmpty().lowercase()
                val staleBlank = lastTargetUrl.startsWith("http", ignoreCase = true) &&
                    (liveUrl.isBlank() || liveUrl == "about:blank" || liveUrl.startsWith("https://localhost/"))
                if (staleBlank) return
                lastLoadProgress = newProgress
                if (newProgress in 1..99) {
                    stateDetector.markHeartbeat("progress:$newProgress")
                }
                if (newProgress >= 95) {
                    isPageLoading = false
                } else if (newProgress in 1..85) {
                    isPageLoading = true
                }
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                val wv = webView ?: run {
                    filePathCallback?.onReceiveValue(null)
                    return false
                }
                val acceptImage = fileChooserParams?.acceptTypes?.any {
                    it.isNullOrBlank() || it.contains("image", ignoreCase = true) || it == "*/*"
                } ?: true
                val shouldAutoSupply = autoUploadSelfieArmed || (
                    !isStopped && acceptImage && (
                        currentLoadedUrl.contains("auth.meta.com", ignoreCase = true) ||
                        currentLoadedUrl.contains("checkpoint", ignoreCase = true) ||
                        currentLoadedUrl.contains("meta.com", ignoreCase = true)
                    )
                )
                if (shouldAutoSupply) {
                    val uri = runCatching { getVerificationSelfieUri(wv.context) }.getOrNull()
                    if (uri != null) {
                        autoUploadSelfieArmed = false
                        selfieFileChosenCount++
                        stateDetector.markHeartbeat("selfie_file_chosen:$selfieFileChosenCount")
                        filePathCallback?.onReceiveValue(arrayOf(uri))
                        return true
                    }
                }
                filePathCallback?.onReceiveValue(null)
                return false
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: android.os.Message?
            ): Boolean {
                val mainWv = view ?: return false
                val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                val openerRef = mainWv.url?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
                    ?: "https://www.meta.ai/"
                val tempWv = WebView(mainWv.context).apply {
                    val activeProfName = activeProfileName ?: tabProfile?.name ?: profileName?.trim()?.takeIf { it.isNotEmpty() }
                    if (multiProfileActive && activeProfName != null) {
                        runCatching { WebViewCompat.setProfile(this, activeProfName) }
                    }
                    WebViewLifecycleManager.configureWebView(
                        this,
                        blockHeavyMedia = false,
                        useHardwareLayer = !useSoftwareLayerFallback
                    )
                    applyDeviceIdentityToSettings(this, registerDocumentStart = false)
                    if (runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) }.getOrDefault(false)) {
                        runCatching {
                            val (chromeFull, chromeMajor) = getChromeVersions(mainWv.context)
                            val stealthJs = activeDeviceProfile.buildDocumentStartStealthJs(chromeFull, chromeMajor, sessionSeed)
                            WebViewCompat.addDocumentStartJavaScript(this, stealthJs, setOf("*"))
                        }
                    }
                    activeCookieManager().setAcceptThirdPartyCookies(this, true)
                    webViewClient = object : WebViewClient() {
                        private var redirected = false
                        private fun forward(u: String?) {
                            if (!redirected && !u.isNullOrBlank() && (u.startsWith("http://") || u.startsWith("https://"))) {
                                redirected = true
                                mainWv.post {
                                    mainWv.loadUrl(u, mapOf("Referer" to openerRef))
                                }
                                WebViewLifecycleManager.destroyWebView(this@apply, emptyList())
                            }
                        }

                        override fun shouldOverrideUrlLoading(v: WebView?, req: WebResourceRequest?): Boolean {
                            val u = req?.url?.toString()
                            forward(u)
                            return true
                        }

                        override fun onPageStarted(v: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                            forward(url)
                        }

                        override fun onRenderProcessGone(
                            v: WebView?,
                            detail: RenderProcessGoneDetail?
                        ): Boolean {
                            WebViewLifecycleManager.destroyWebView(v, emptyList(), rendererAlreadyGone = true)
                            return true
                        }
                    }
                }
                mainWv.postDelayed({
                    WebViewLifecycleManager.destroyWebView(tempWv, emptyList())
                }, 10_000L)
                transport.webView = tempWv
                resultMsg.sendToTarget()
                return true
            }
        }
        wv.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                return extensionManager?.interceptRequest(request)
                    ?: super.shouldInterceptRequest(view, request)
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val scheme = request?.url?.scheme?.lowercase() ?: return false
                return scheme != "http" && scheme != "https"
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                val lowerUrl = url.orEmpty().lowercase()
                val staleBlankDuringHttp = lastTargetUrl.startsWith("http", ignoreCase = true) &&
                    (lowerUrl.isBlank() || lowerUrl == "about:blank" || lowerUrl.startsWith("https://localhost/"))
                if (staleBlankDuringHttp) {
                    view?.setBackgroundColor(DARK_CANVAS_COLOR)
                    return
                }
                isPageLoading = true
                lastLoadProgress = 10
                lastMainFrameError = null
                lastMainFrameHttpStatus = 0
                stateDetector.markHeartbeat("page_start:${url.orEmpty()}")
                view?.let { wvRef ->
                    if (!documentStartStealthActive) {
                        val (chromeFull, chromeMajor) = getChromeVersions(wvRef.context)
                        wvRef.evaluateJavascript(
                            activeDeviceProfile.buildDocumentStartStealthJs(chromeFull, chromeMajor, sessionSeed),
                            null
                        )
                    }
                }
                if (!url.isNullOrBlank()) {
                    if (lowerUrl == "about:blank" || lowerUrl.startsWith("https://localhost/") || (lowerUrl.contains("meta.ai") && !lowerUrl.contains("auth.meta.com"))) {
                        view?.setBackgroundColor(DARK_CANVAS_COLOR)
                    }
                    val displayUrl = if (url.startsWith("https://localhost/")) "about:blank" else url
                    currentLoadedUrl = displayUrl
                    onUrlChanged(displayUrl)
                }
            }

            override fun onPageCommitVisible(view: WebView?, url: String?) {
                if (!url.isNullOrBlank()) {
                    val lowerU = url.lowercase()
                    if (lastTargetUrl.startsWith("http", ignoreCase = true) &&
                        (lowerU == "about:blank" || lowerU.startsWith("https://localhost/"))
                    ) {
                        view?.setBackgroundColor(DARK_CANVAS_COLOR)
                        return
                    }
                    val keepDark = lowerU == "about:blank" ||
                        lowerU.startsWith("https://localhost/") ||
                        (lowerU.contains("meta.ai") && !lowerU.contains("auth.meta.com"))
                    view?.setBackgroundColor(if (keepDark) DARK_CANVAS_COLOR else Color.WHITE)
                    val displayUrl = if (url.startsWith("https://localhost/")) "about:blank" else url
                    currentLoadedUrl = displayUrl
                    onUrlChanged(displayUrl)
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                val lowerU = url.orEmpty().lowercase()
                if (lastTargetUrl.startsWith("http", ignoreCase = true) &&
                    (lowerU.isBlank() || lowerU == "about:blank" || lowerU.startsWith("https://localhost/"))
                ) {
                    view?.setBackgroundColor(DARK_CANVAS_COLOR)
                    return
                }
                isPageLoading = false
                lastLoadProgress = 100
                stateDetector.markHeartbeat("page_finish:${url.orEmpty()}")
                view?.let { wvRef ->
                    if (!documentStartStealthActive) {
                        val (chromeFull, chromeMajor) = getChromeVersions(wvRef.context)
                        wvRef.evaluateJavascript(
                            activeDeviceProfile.buildDocumentStartStealthJs(chromeFull, chromeMajor, sessionSeed),
                            null
                        )
                    }
                }
                if (!url.isNullOrBlank()) {
                    val keepDark = lowerU == "about:blank" ||
                        lowerU.startsWith("https://localhost/") ||
                        (lowerU.contains("meta.ai") && !lowerU.contains("auth.meta.com"))
                    view?.setBackgroundColor(if (keepDark) DARK_CANVAS_COLOR else Color.WHITE)
                    val displayUrl = if (url.startsWith("https://localhost/")) "about:blank" else url
                    currentLoadedUrl = displayUrl
                    onUrlChanged(displayUrl)
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (request?.isForMainFrame == true) {
                    lastMainFrameError = error?.description?.toString() ?: "Page load error"
                    isPageLoading = false
                }
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: WebResourceResponse?
            ) {
                if (request?.isForMainFrame == true) {
                    val code = errorResponse?.statusCode ?: 0
                    if (code >= 400) {
                        lastMainFrameHttpStatus = code
                    }
                }
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                isPageLoading = false
                rendererGone = true
                if (detail?.didCrash() == true) {
                    useSoftwareLayerFallback = true
                }
                if (webView === view) {
                    webView = null
                }
                if (stealthRegisteredWebView === view) {
                    stealthRegisteredWebView = null
                    stealthScriptHandler = null
                    documentStartStealthActive = false
                }
                if (extensionRegisteredWebView === view) {
                    extensionRegisteredWebView = null
                    extensionScriptHandler = null
                }
                WebViewLifecycleManager.destroyWebView(view, rendererAlreadyGone = true)
                val now = System.currentTimeMillis()
                if (!isStopped && now - lastRendererRecoveryAtMs >= 3_000L) {
                    lastRendererRecoveryAtMs = now
                    onRendererGoneCallback?.invoke()
                }
                return true
            }
        }
        webView = wv
        if (!wasRecovering && (wv.url.isNullOrBlank() || wv.url == "about:blank")) {
            val tabOffsetMs = ((profileName?.lastOrNull()?.digitToIntOrNull() ?: 1) - 1).coerceIn(0, 3) * 120L
            wv.postDelayed({
                if (webView === wv && isStopped && !rendererGone && (wv.url.isNullOrBlank() || wv.url == "about:blank")) {
                    runCatching {
                        wv.loadDataWithBaseURL("https://localhost/", STANDBY_HTML, "text/html", "utf-8", null)
                    }
                }
            }, tabOffsetMs)
        }
    }

    @SuppressLint("RequiresFeature")
    fun refreshExtensionScripts() {
        val wv = webView ?: return
        val extMgr = extensionManager ?: ExtensionManager.getInstance(wv.context).also { extensionManager = it }
        wv.post {
            if (webView !== wv || rendererGone) return@post
            if (runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) }.getOrDefault(false)) {
                runCatching {
                    extensionScriptHandler?.remove()
                    extensionScriptHandler = WebViewCompat.addDocumentStartJavaScript(
                        wv,
                        extMgr.buildDocumentStartScript(),
                        setOf("*")
                    )
                    extensionRegisteredWebView = wv
                }
            }
        }
    }

    fun detachWebView(wv: WebView) {
        if (webView === wv) {
            webView = null
        }
        if (stealthRegisteredWebView === wv) {
            runCatching { stealthScriptHandler?.remove() }
            stealthScriptHandler = null
            stealthRegisteredWebView = null
            documentStartStealthActive = false
        }
        if (extensionRegisteredWebView === wv) {
            runCatching { extensionScriptHandler?.remove() }
            extensionScriptHandler = null
            extensionRegisteredWebView = null
        }
    }

    fun requestStop() {
        isStopped = true
        watchdogForceResetReason = null
        webView?.let { wv ->
            TabThreadPool.runOnUiThread {
                runCatching {
                    wv.stopLoading()
                    applyRendererPriority(wv, important = false)
                }
            }
        }
    }

    fun dispose() {
        requestStop()
        val wv = webView
        webView = null
        WebViewLifecycleManager.destroyWebView(wv)
    }

    private fun checkNotStopped() {
        if (isStopped) throw CancellationException("Aborted")
        val watchdogReason = watchdogForceResetReason
        if (watchdogReason != null) {
            watchdogForceResetReason = null
            throw WatchdogTimeoutResetException(watchdogReason)
        }
    }

    private suspend fun waitTick(ms: Long) {
        val end = System.currentTimeMillis() + ms.coerceAtLeast(0L)
        while (System.currentTimeMillis() < end) {
            checkNotStopped()
            val rem = end - System.currentTimeMillis()
            delay(rem.coerceAtMost(120L).coerceAtLeast(1L))
        }
    }

    private suspend fun awaitMountedWebView(timeoutMs: Long = 7_500L): WebView {
        val deadline = System.currentTimeMillis() + timeoutMs
        var waitedForRecovery = false
        var triggeredLazyRebuild = false
        while (System.currentTimeMillis() < deadline) {
            checkNotStopped()
            val wv = webView
            if (!intentionalRebuildInProgress && wv != null && !rendererGone) {
                if (waitedForRecovery) {
                    throw RendererRecoveredException("WebView reattached cleanly")
                }
                return wv
            }
            if (!intentionalRebuildInProgress) {
                waitedForRecovery = true
                if ((wv == null || rendererGone) && !triggeredLazyRebuild) {
                    triggeredLazyRebuild = true
                    lastRendererRecoveryAtMs = System.currentTimeMillis()
                    onRequestWebViewRebuild?.let { cb ->
                        withContext(Dispatchers.Main) { cb.invoke() }
                    }
                }
            }
            delay(80L)
        }
        throw IllegalStateException("WebView is not mounted")
    }

    private suspend fun getWebViewUrl(): String {
        val wv = runCatching { awaitMountedWebView(4_000L) }.getOrNull() ?: webView
        return withContext(Dispatchers.Main) {
            wv?.url ?: currentLoadedUrl
        }
    }

    private suspend fun evalJs(script: String, timeoutMs: Long = 6_000L): String {
        for (attempt in 0..1) {
            val wv = awaitMountedWebView(7_500L)
            val result = withContext(Dispatchers.Main) {
                if (rendererGone || webView !== wv) return@withContext null
                withTimeoutOrNull(timeoutMs) {
                    suspendCancellableCoroutine<String> { cont ->
                        runCatching {
                            wv.evaluateJavascript(script) { raw ->
                                if (cont.isActive) {
                                    cont.resume(raw ?: "null")
                                }
                            }
                        }.onFailure {
                            if (cont.isActive) cont.resume("null")
                        }
                    }
                }
            }
            if (result != null) {
                if (result != "null") {
                    stateDetector.markHeartbeat()
                }
                return result
            }
            if (attempt == 0 && (rendererGone || webView !== wv)) {
                delay(150L)
                continue
            }
        }
        return "null"
    }

    private suspend fun evalJsJson(script: String): JSONObject? {
        val raw = evalJs(script).trim()
        if (raw == "null" || raw.isEmpty()) return null
        return try {
            if (raw.startsWith("\"")) {
                val unwrapped = org.json.JSONTokener(raw).nextValue().toString()
                JSONObject(unwrapped)
            } else {
                JSONObject(raw)
            }
        } catch (_: Throwable) {
            null
        }
    }

    private suspend fun evalJsString(script: String): String? {
        val raw = evalJs(script).trim()
        if (raw == "null" || raw.isEmpty()) return null
        return try {
            org.json.JSONTokener(raw).nextValue().toString()
        } catch (_: Throwable) {
            raw.trim('"')
        }
    }

    private fun buildCleanMobileUserAgent(context: Context): String {
        val (chromeFull, _) = getChromeVersions(context)
        return activeDeviceProfile.buildUserAgent(chromeFull)
    }

    private suspend fun rotateDeviceInPlace(onLog: (String, Boolean) -> Unit) {
        checkNotStopped()
        deviceRotationCount++
        activeDeviceProfile = DeviceProfileCatalog.profileFor(tabNumber - 1, deviceRotationCount)
        sessionSeed = Random.nextInt(1, 30_000)
        val label = currentDeviceLabel()
        val curWv = webView
        if (curWv != null && !rendererGone) {
            withContext(Dispatchers.Main) {
                runCatching {
                    WebViewLifecycleManager.configureWebView(
                        wv = curWv,
                        blockHeavyMedia = false,
                        useHardwareLayer = true
                    )
                    applyDeviceIdentityToSettings(curWv, registerDocumentStart = true)
                    curWv.onResume()
                    curWv.resumeTimers()
                    curWv.invalidate()
                }
            }
            refreshExtensionScripts()
        }
        onLog("Switched to new device $label with fresh browser session.", false)
    }

    private suspend fun acquireMetaEntrySlot(afterAccessDenied: Boolean) {
        metaEntryMutex.withLock {
            checkNotStopped()
            val now = System.currentTimeMillis()
            val recentGlobalDenial = (now - lastGlobalAccessDeniedAtMs) < 6_000L
            val requiredGapMs = when {
                afterAccessDenied || recentGlobalDenial -> 400L
                else -> 220L
            }
            val elapsed = now - lastMetaEntryAtMs
            if (lastMetaEntryAtMs > 0L && elapsed < requiredGapMs) {
                waitTick((requiredGapMs - elapsed) + Random.nextLong(20L, 70L))
            }
            lastMetaEntryAtMs = System.currentTimeMillis()
        }
    }

    suspend fun wipeSessionAndCookies(
        loadStandbyAfterWipe: Boolean = true,
        forceCookieWipe: Boolean = false,
        log: (String) -> Unit = {}
    ) {
        withTimeoutOrNull(450L) {
            runCatching {
                evalJs(
                    """
                    (function() {
                      try { window.onbeforeunload = null; } catch(e) {}
                      try { localStorage.clear(); sessionStorage.clear(); } catch(e) {}
                      try {
                        if (typeof caches !== 'undefined') caches.keys().then(function(ks) { ks.forEach(function(k) { caches.delete(k); }); });
                        if (typeof indexedDB !== 'undefined' && indexedDB.databases) {
                          indexedDB.databases().then(function(dbs) { dbs.forEach(function(d) { if (d && d.name) indexedDB.deleteDatabase(d.name); }); });
                        }
                        if (navigator && navigator.serviceWorker && navigator.serviceWorker.getRegistrations) {
                          navigator.serviceWorker.getRegistrations().then(function(regs) { regs.forEach(function(r) { r.unregister(); }); });
                        }
                        if (navigator && navigator.credentials && navigator.credentials.preventSilentAccess) {
                          navigator.credentials.preventSilentAccess();
                        }
                      } catch(e) {}
                      return true;
                    })();
                    """.trimIndent()
                )
            }
        }
        // Unload active external origin onto dark canvas BEFORE clearing cookies so Meta/auth scripts cannot re-write flagged cookies
        currentLoadedUrl = ""
        lastTargetUrl = ""
        withContext(Dispatchers.Main) {
            webView?.let { wv ->
                runCatching { wv.stopLoading() }
                runCatching { wv.setBackgroundColor(DARK_CANVAS_COLOR) }
                val liveWUrl = runCatching { wv.url.orEmpty() }.getOrDefault("")
                if (liveWUrl.isNotBlank() && liveWUrl != "about:blank" && !liveWUrl.startsWith("https://localhost/")) {
                    runCatching { wv.loadUrl("about:blank") }
                }
                wv.onResume()
            }
            isPageLoading = false
            lastLoadProgress = 0
            lastMainFrameError = null
            lastMainFrameHttpStatus = 0
        }
        stateDetector.reset()

        val canWipeCookies = multiProfileActive || forceCookieWipe || allowSharedCookieWipe()
        var clearedSharedOrIsolatedCookies = false

        val doCookieClear: suspend () -> Unit = {
            withContext(Dispatchers.Main) {
                val cm = activeCookieManager()
                if (canWipeCookies) {
                    clearedSharedOrIsolatedCookies = true
                    runCatching { cm.removeSessionCookies(null) }
                    withTimeoutOrNull(1_600L) {
                        suspendCancellableCoroutine<Unit> { cont ->
                            runCatching {
                                cm.removeAllCookies {
                                    runCatching { cm.flush() }
                                    if (cont.isActive) cont.resume(Unit)
                                }
                            }.onFailure {
                                if (cont.isActive) cont.resume(Unit)
                            }
                        }
                    }
                    val metaDomains = listOf(
                        "https://www.meta.ai",
                        "https://meta.ai",
                        "https://auth.meta.com",
                        "https://www.meta.com",
                        "https://accountscenter.meta.com",
                        "https://www.facebook.com"
                    )
                    val hasResidualCookies = metaDomains.any { d ->
                        !runCatching { cm.getCookie(d) }.getOrNull().isNullOrBlank()
                    }
                    if (hasResidualCookies) {
                        val rootDomainAttrs = listOf(
                            "Path=/",
                            "Domain=.meta.com; Path=/",
                            "Domain=.meta.ai; Path=/",
                            "Domain=.facebook.com; Path=/"
                        )
                        for (domainUrl in metaDomains) {
                            val cookieHeader = runCatching { cm.getCookie(domainUrl) }.getOrNull().orEmpty()
                            if (cookieHeader.isNotBlank()) {
                                cookieHeader.split(";").forEach { pair ->
                                    val name = pair.substringBefore("=").trim()
                                    if (name.isNotEmpty()) {
                                        for (attr in rootDomainAttrs) {
                                            runCatching {
                                                cm.setCookie(domainUrl, "$name=; Expires=Thu, 01 Jan 1970 00:00:00 GMT; $attr")
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    runCatching { activeWebStorage().deleteAllData() }
                }
                runCatching {
                    cm.setAcceptCookie(true)
                    webView?.let { cm.setAcceptThirdPartyCookies(it, true) }
                    cm.flush()
                }
                webView?.let { wv ->
                    runCatching { WebViewDatabase.getInstance(wv.context).clearHttpAuthUsernamePassword() }
                    runCatching { wv.clearFormData() }
                    runCatching { wv.clearHistory() }
                    if (loadStandbyAfterWipe) {
                        wv.loadDataWithBaseURL("https://localhost/", STANDBY_HTML, "text/html", "utf-8", null)
                    }
                }
            }
        }

        if (multiProfileActive) {
            doCookieClear()
        } else {
            sharedCookieWipeMutex.withLock {
                doCookieClear()
            }
        }

        delay(25)
        if (clearedSharedOrIsolatedCookies) {
            log("Cleared this tab's cookies, WebStorage, cache, and DOM storage.")
        } else {
            log("Cleared this tab's DOM storage, cache, and history (shared cookie jar preserved while other tab runs).")
        }
    }

    private fun isDeviceNetworkOnline(context: Context): Boolean {
        return runCatching {
            val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return true
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN))
        }.getOrDefault(true)
    }

    private suspend fun waitForNetworkIfOffline(
        onLog: ((String, Boolean) -> Unit)? = null,
        maxWaitMs: Long = 45_000L
    ): Boolean {
        val ctx = webView?.context ?: return false
        if (isDeviceNetworkOnline(ctx)) return false
        onLog?.invoke("Network disconnected — waiting for internet connection...", true)
        val deadline = System.currentTimeMillis() + maxWaitMs
        while (System.currentTimeMillis() < deadline) {
            checkNotStopped()
            if (isDeviceNetworkOnline(ctx)) {
                onLog?.invoke("Network reconnected — resuming automation.", false)
                waitTick(350L)
                return true
            }
            waitTick(600L)
        }
        return false
    }

    private suspend fun recoverFromNetworkErrorIfNeeded(
        onLog: ((String, Boolean) -> Unit)? = null
    ): Boolean {
        val wvCtx = webView?.context
        val offlineWaited = if (wvCtx != null && !isDeviceNetworkOnline(wvCtx)) {
            waitForNetworkIfOffline(onLog)
        } else {
            false
        }

        val netCheck = evalJsJson(
            """
            (function() {
              var u = (window.location.href || '').toLowerCase();
              var b = ((document.body && document.body.innerText) || '').replace(/\s+/g, ' ').toLowerCase();
              var isChromeErr = u.startsWith('chrome-error://') ||
                b.includes('webpage not available') ||
                b.includes("this site can't be reached") ||
                b.includes('net::err_') ||
                b.includes('err_internet_disconnected') ||
                b.includes('err_name_not_resolved') ||
                b.includes('err_connection_timed_out') ||
                b.includes('err_connection_reset') ||
                b.includes('err_connection_closed') ||
                b.includes('err_ssl_protocol_error');
              var isBlank = !u.startsWith('https://localhost/') && u !== 'about:blank' &&
                document.readyState === 'complete' && b.trim().length === 0 &&
                !document.querySelector('button, input, a, textarea, [role="button"]');
              return JSON.stringify({ isChromeErr: isChromeErr, isBlank: isBlank, url: u });
            })();
            """.trimIndent()
        )
        val hasHttpErr = lastMainFrameHttpStatus >= 500
        val hasLoadErr = lastMainFrameError != null
        val isChromeErr = netCheck?.optBoolean("isChromeErr") == true
        var isBlank = netCheck?.optBoolean("isBlank") == true
        if (isBlank && !isChromeErr && !hasLoadErr && !hasHttpErr) {
            // Give slow 4G JS bundles time to hydrate before deciding the viewport is blank
            waitForLoadingToFinish(3_500L)
            val recheck = evalJsJson(
                """
                (function() {
                  var b = ((document.body && document.body.innerText) || '').replace(/\s+/g, ' ').trim();
                  var hasDom = !!document.querySelector('button, input, a, textarea, select, iframe, img, svg, [role="button"]');
                  return JSON.stringify({ isBlank: b.length === 0 && !hasDom && document.readyState === 'complete' });
                })();
                """.trimIndent()
            )
            isBlank = recheck?.optBoolean("isBlank") == true
        }

        if (offlineWaited || hasLoadErr || hasHttpErr || isChromeErr || isBlank) {
            val domUrl = netCheck?.optString("url", "")?.takeIf {
                it.startsWith("http") && !it.startsWith("https://localhost/") && !it.startsWith("chrome-error://")
            }
            val liveUrl = currentLoadedUrl.takeIf {
                it.startsWith("http") && !it.startsWith("https://localhost/") && !it.startsWith("chrome-error://")
            }
            val targetUrl = domUrl ?: liveUrl ?: lastTargetUrl.takeIf { it.startsWith("http") }
            if (targetUrl != null) {
                onLog?.invoke("Detected network/page load issue — reloading current page...", true)
                navigateAndWait(targetUrl, 320L)
                return true
            }
        }
        return false
    }

    private suspend fun waitForLoadingToFinish(maxWaitMs: Long = 5_500L) {
        val deadline = System.currentTimeMillis() + maxWaitMs
        while (System.currentTimeMillis() < deadline) {
            checkNotStopped()
            val state = evalJsJson(
                """
                (function() {
                  var bodyTxt = ((document.body && document.body.innerText) || '').replace(/\s+/g, ' ').toLowerCase();
                  if (bodyTxt.includes('you are not allowed to access this page at this time') ||
                      bodyTxt.includes('not allowed to access this page') ||
                      bodyTxt.includes("you don't have permission to access") ||
                      (bodyTxt.includes('access denied') && bodyTxt.length < 320)) {
                    return JSON.stringify({ accessDenied: true });
                  }
                  var rs = document.readyState || '';
                  var pb = document.querySelectorAll('[role="progressbar"], [aria-busy="true"], [data-visualcompletion="loading-state"], svg[aria-label*="Loading" i]');
                  var activeSpinner = false;
                  for (var i = 0; i < pb.length; i++) {
                    var r = pb[i].getBoundingClientRect();
                    if (r && r.width >= 8 && r.height >= 8) { activeSpinner = true; break; }
                  }
                  var hasControls = !!document.querySelector('a[href], button:not([disabled]), input:not([disabled]), textarea:not([disabled]), [role="button"]:not([aria-disabled="true"])');
                  return JSON.stringify({
                    accessDenied: false,
                    readyComplete: rs === 'complete',
                    loading: rs === 'loading',
                    spinner: activeSpinner,
                    hasControls: hasControls,
                    hasText: bodyTxt.length > 20
                  });
                })();
                """.trimIndent()
            )
            if (state?.optBoolean("accessDenied") == true) {
                throw AccessDeniedResetException("You are not allowed to access this page at this time")
            }
            val readyComplete = state?.optBoolean("readyComplete") == true
            val loadingDom = state?.optBoolean("loading") == true
            val spinner = state?.optBoolean("spinner") == true
            val hasControls = state?.optBoolean("hasControls") == true
            val hasText = state?.optBoolean("hasText") == true
            if (readyComplete && !spinner && (hasControls || (hasText && lastLoadProgress >= 85))) {
                isPageLoading = false
                return
            }
            if (!isPageLoading && !loadingDom && !spinner && (hasControls || hasText)) {
                return
            }
            delay(45L)
        }
    }

    private suspend fun navigateAndWait(
        url: String,
        settleMs: Long = 70L,
        extraHeaders: Map<String, String> = emptyMap()
    ): String {
        checkNotStopped()
        lastTargetUrl = url
        waitForNetworkIfOffline(null)
        val wv = awaitMountedWebView(7_500L)
        val parsed = runCatching { android.net.Uri.parse(url) }.getOrNull()
        val targetHost = parsed?.host?.lowercase().orEmpty().removePrefix("www.")
        val targetPathSeg = parsed?.path?.trim('/')?.substringAfterLast('/')?.lowercase().orEmpty()
        val isMetaFamilyTarget = targetHost.contains("meta.") || targetHost.contains("facebook.")
        val urlBefore = withContext(Dispatchers.Main) { wv.url.orEmpty().lowercase() }
        var startMs = System.currentTimeMillis()
        var retriedLoad = 0
        var standbyRetries = 0
        var rebuiltStuckBlank = false
        val loadWithHeaders: (WebView) -> Unit = { targetWv ->
            if (extraHeaders.isNotEmpty()) {
                targetWv.loadUrl(url, extraHeaders)
            } else {
                targetWv.loadUrl(url)
            }
        }
        withContext(Dispatchers.Main) {
            isPageLoading = true
            lastLoadProgress = 5
            lastMainFrameError = null
            lastMainFrameHttpStatus = 0
            wv.stopLoading()
            wv.onResume()
            wv.evaluateJavascript("try{window.onbeforeunload=null;}catch(e){}", null)
            loadWithHeaders(wv)
        }
        delay(25)
        val deadline = System.currentTimeMillis() + 35_000L
        while (System.currentTimeMillis() < deadline) {
            checkNotStopped()
            val curWv = webView
            if (curWv == null || rendererGone) {
                val recovered = awaitMountedWebView(7_500L)
                withContext(Dispatchers.Main) {
                    isPageLoading = true
                    lastMainFrameError = null
                    lastMainFrameHttpStatus = 0
                    recovered.onResume()
                    loadWithHeaders(recovered)
                }
                startMs = System.currentTimeMillis()
                delay(90)
                continue
            }
            if (!isDeviceNetworkOnline(curWv.context)) {
                waitForNetworkIfOffline(null)
                withContext(Dispatchers.Main) {
                    isPageLoading = true
                    lastMainFrameError = null
                    lastMainFrameHttpStatus = 0
                    loadWithHeaders(curWv)
                }
                startMs = System.currentTimeMillis()
                delay(120)
                continue
            }
            val elapsed = System.currentTimeMillis() - startMs
            stateDetector.markHeartbeat("nav:${elapsed / 1500}")
            val liveWvUrl = withContext(Dispatchers.Main) { curWv.url.orEmpty().lowercase() }
            val stuckOnStandbyUrl = url.startsWith("http", ignoreCase = true) &&
                (liveWvUrl.isBlank() || liveWvUrl == "about:blank" || liveWvUrl.startsWith("https://localhost/"))
            if (stuckOnStandbyUrl && elapsed > 2_300L) {
                if (standbyRetries < 2) {
                    standbyRetries++
                    withContext(Dispatchers.Main) {
                        isPageLoading = true
                        lastLoadProgress = 5
                        lastMainFrameError = null
                        lastMainFrameHttpStatus = 0
                        curWv.stopLoading()
                        curWv.onResume()
                        loadWithHeaders(curWv)
                    }
                    startMs = System.currentTimeMillis()
                    delay(220)
                    continue
                } else if (!rebuiltStuckBlank && onRequestWebViewRebuild != null) {
                    rebuiltStuckBlank = true
                    standbyRetries = 0
                    intentionalRebuildInProgress = true
                    try {
                        withContext(Dispatchers.Main) { onRequestWebViewRebuild.invoke() }
                        val rebuildDeadline = System.currentTimeMillis() + 5_000L
                        while (System.currentTimeMillis() < rebuildDeadline && !isStopped) {
                            val mounted = webView
                            if (mounted != null && mounted !== curWv && !rendererGone) break
                            delay(50L)
                        }
                    } finally {
                        intentionalRebuildInProgress = false
                    }
                    val freshWv = webView
                    if (freshWv != null && !rendererGone) {
                        withContext(Dispatchers.Main) {
                            isPageLoading = true
                            lastLoadProgress = 5
                            lastMainFrameError = null
                            lastMainFrameHttpStatus = 0
                            freshWv.onResume()
                            loadWithHeaders(freshWv)
                        }
                    }
                    startMs = System.currentTimeMillis()
                    delay(180)
                    continue
                }
            }
            if (retriedLoad < 4 && (lastMainFrameError != null || lastMainFrameHttpStatus >= 500 || (elapsed > 14_000L && !isPageLoading && lastLoadProgress < 35))) {
                retriedLoad++
                withContext(Dispatchers.Main) {
                    isPageLoading = true
                    lastMainFrameError = null
                    lastMainFrameHttpStatus = 0
                    loadWithHeaders(curWv)
                }
                startMs = System.currentTimeMillis()
                delay(350)
                continue
            }
            // Avoid spamming evaluateJavascript + layout recalcs across 4 tabs while initial HTML/JS is still streaming
            if (isPageLoading && lastLoadProgress < 45 && elapsed < 900L && lastMainFrameError == null && lastMainFrameHttpStatus < 400) {
                delay(75)
                continue
            }
            val readyInfo = evalJsJson(
                """
                (function() {
                  var txt = ((document.body && document.body.textContent) || '').trim();
                  var lower = txt.replace(/\s+/g, ' ').toLowerCase();
                  var href = (window.location.href || '').toLowerCase();
                  var hasInteractive = !!document.querySelector('a[href], button, input, textarea, [contenteditable="true"], [role="textbox"], [role="button"]');
                  var hasSpinner = !!document.querySelector('[role="progressbar"], [aria-busy="true"]');
                  var hasAccessDenied = lower.includes('you are not allowed to access this page at this time') || lower.includes('not allowed to access this page') || (lower.includes('access denied') && txt.length < 320);
                  var hasRateLimit = lower.includes('too many requests') || lower.includes("you're temporarily blocked") || lower.includes('temporarily blocked');
                  var hasNetError = href.startsWith('chrome-error://') || lower.includes('webpage not available') || lower.includes("this site can't be reached") || lower.includes('err_internet_disconnected') || lower.includes('err_name_not_resolved') || lower.includes('err_connection_timed_out');
                  return JSON.stringify({
                    ready: document.readyState === 'complete',
                    interactive: document.readyState === 'interactive',
                    hasContent: txt.length > 16,
                    hasInteractive: hasInteractive,
                    hasSpinner: hasSpinner,
                    hasAccessDenied: hasAccessDenied,
                    hasRateLimit: hasRateLimit,
                    hasNetError: hasNetError,
                    isStandby: href.startsWith('https://localhost/') || href === 'about:blank' || href === '',
                    url: href
                  });
                })();
                """.trimIndent()
            )
            if (readyInfo == null && elapsed > 4_800L && !rebuiltStuckBlank && onRequestWebViewRebuild != null) {
                rebuiltStuckBlank = true
                intentionalRebuildInProgress = true
                try {
                    withContext(Dispatchers.Main) { onRequestWebViewRebuild.invoke() }
                    val rebuildDeadline = System.currentTimeMillis() + 5_000L
                    while (System.currentTimeMillis() < rebuildDeadline && !isStopped) {
                        val mounted = webView
                        if (mounted != null && mounted !== curWv && !rendererGone) break
                        delay(50L)
                    }
                } finally {
                    intentionalRebuildInProgress = false
                }
                webView?.let { freshWv ->
                    withContext(Dispatchers.Main) {
                        isPageLoading = true
                        lastLoadProgress = 5
                        lastMainFrameError = null
                        lastMainFrameHttpStatus = 0
                        freshWv.onResume()
                        loadWithHeaders(freshWv)
                    }
                }
                startMs = System.currentTimeMillis()
                delay(180)
                continue
            }
            if (readyInfo != null) {
                if (readyInfo.optBoolean("hasAccessDenied", false)) {
                    isPageLoading = false
                    throw AccessDeniedResetException("You are not allowed to access this page at this time")
                }
                if (readyInfo.optBoolean("hasRateLimit", false) || lastMainFrameHttpStatus == 429) {
                    isPageLoading = false
                    throw IllegalStateException("Rate limit detected during navigation")
                }
                if (readyInfo.optBoolean("hasNetError", false) && retriedLoad < 4) {
                    retriedLoad++
                    waitForNetworkIfOffline(null)
                    withContext(Dispatchers.Main) {
                        isPageLoading = true
                        lastMainFrameError = null
                        lastMainFrameHttpStatus = 0
                        curWv.loadUrl(url)
                    }
                    startMs = System.currentTimeMillis()
                    delay(200)
                    continue
                }
                val isStandby = readyInfo.optBoolean("isStandby", false)
                if (isStandby && url.startsWith("http", ignoreCase = true) && elapsed > 2_000L && standbyRetries < 3) {
                    standbyRetries++
                    withContext(Dispatchers.Main) {
                        isPageLoading = true
                        lastLoadProgress = 5
                        lastMainFrameError = null
                        lastMainFrameHttpStatus = 0
                        curWv.stopLoading()
                        curWv.onResume()
                        loadWithHeaders(curWv)
                    }
                    startMs = System.currentTimeMillis()
                    delay(220)
                    continue
                }
                val ready = readyInfo.optBoolean("ready", false)
                val interactive = readyInfo.optBoolean("interactive", false)
                val hasContent = readyInfo.optBoolean("hasContent", false)
                val hasInteractive = readyInfo.optBoolean("hasInteractive", false)
                val hasSpinner = readyInfo.optBoolean("hasSpinner", false)
                val currentUrl = readyInfo.optString("url", "")
                val sameUrlAsBefore = urlBefore.isNotBlank() &&
                    currentUrl.substringBefore('?') == urlBefore.substringBefore('?') &&
                    !urlBefore.contains(targetHost)
                val isAccountCenterTarget = targetHost == "accountscenter.meta.com"
                val hostMatched = targetHost.isBlank() ||
                    currentUrl.contains(targetHost) ||
                    (isMetaFamilyTarget && !isAccountCenterTarget && elapsed > 5_500L && !isPageLoading && !sameUrlAsBefore &&
                        (currentUrl.contains("meta.com") || currentUrl.contains("meta.ai") || currentUrl.contains("facebook.com"))) ||
                    (isAccountCenterTarget && elapsed > 10_500L && !isPageLoading && !sameUrlAsBefore &&
                        currentUrl.contains("auth.meta.com"))
                val pathMatched = targetPathSeg.isBlank() ||
                    currentUrl.contains(targetPathSeg) ||
                    (currentUrl.contains(targetHost) && !isPageLoading && elapsed > 380L) ||
                    elapsed > 2_000L
                val domReadyEnough = !sameUrlAsBefore && (
                    ready ||
                        (interactive && (hasInteractive || !hasSpinner) && elapsed > 180L) ||
                        (hasInteractive && elapsed > 240L) ||
                        (!isPageLoading && elapsed > 300L) ||
                        elapsed > 2_200L
                    )
                if (!isStandby && hostMatched && pathMatched && (hasContent || hasInteractive) && domReadyEnough) {
                    isPageLoading = false
                    break
                }
            }
            delay(if (isPageLoading) 65 else 30)
        }
        if (settleMs > 0L) waitTick(settleMs)
        return getWebViewUrl()
    }

    private suspend fun detectRateLimitOrBlock(): Pair<Boolean, String?> {
        if (lastMainFrameHttpStatus == 403) {
            throw AccessDeniedResetException("HTTP 403 Access Denied")
        }
        if (lastMainFrameHttpStatus == 429) {
            return true to "http 429"
        }
        val info = evalJsJson(
            """
            (function() {
              var u = (window.location.href || '').toLowerCase();
              var b = ((document.body && document.body.innerText) || '').replace(/[\u2018\u2019]/g, "'").replace(/\s+/g, ' ').toLowerCase();
              var denied = ['you are not allowed to access this page at this time', 'not allowed to access this page', "you don't have permission to access", 'access denied'];
              for (var i = 0; i < denied.length; i++) {
                if (b.includes(denied[i]) && (i < 2 || b.length < 360)) {
                  return JSON.stringify({ accessDenied: true, limited: true, reason: denied[i] });
                }
              }
              var limits = ['too many requests', "you're temporarily blocked", 'temporarily blocked', 'temporarily restricted', 'rate limit', 'http 429', 'action blocked', 'try again later'];
              for (var j = 0; j < limits.length; j++) {
                if (b.includes(limits[j])) return JSON.stringify({ accessDenied: false, limited: true, reason: limits[j] });
              }
              var isHumanOrAuthCheckpoint = (u.includes('auth.meta.com') || u.includes('meta.com') || u.includes('meta.ai')) && (
                u.includes('checkpoint') ||
                b.includes('confirm that you') ||
                b.includes('confirm you') ||
                b.includes('human') ||
                b.includes('upload verification selfie') ||
                b.includes('upload a selfie') ||
                b.includes('upload image') ||
                b.includes('take a selfie') ||
                b.includes('log in with your meta account') ||
                !!document.querySelector('input[type="file"], input[type="checkbox"], [role="checkbox"], iframe[src*="captcha" i], iframe[src*="recaptcha" i], iframe[src*="turnstile" i], iframe[src*="hcaptcha" i], iframe[src*="arkose" i], .recaptcha-checkbox-border')
              );
              if ((u.includes('/checkpoint/') && !isHumanOrAuthCheckpoint) || u.includes('rate_limit')) {
                return JSON.stringify({ accessDenied: false, limited: true, reason: 'checkpoint:' + u });
              }
              return JSON.stringify({ accessDenied: false, limited: false, reason: '' });
            })();
            """.trimIndent()
        ) ?: return false to null

        if (info.optBoolean("accessDenied")) {
            throw AccessDeniedResetException(info.optString("reason", "access denied"))
        }
        return if (info.optBoolean("limited")) {
            true to info.optString("reason", "rate limit")
        } else {
            false to null
        }
    }

    private suspend fun waitForElement(targets: List<String>, timeoutMs: Long = POLL_ELEMENT_MS): String? {
        val targetsJson = JSONArray(targets).toString()
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            checkNotStopped()
            val res = evalJsString(
                """
                (function() {
                  var targetList = $targetsJson;
                  var bodyLower = ((document.body && document.body.innerText) || '').replace(/\s+/g, ' ').toLowerCase();
                  if (bodyLower.includes('you are not allowed to access this page at this time') || bodyLower.includes('not allowed to access this page') || (bodyLower.includes('access denied') && bodyLower.length < 320)) return '__META_ACCESS_DENIED__';
                  var shadowRootsCache = null;
                  var getRoots = function() {
                    if (shadowRootsCache) return shadowRootsCache;
                    var r = [document];
                    try {
                      var maybeHost = document.querySelectorAll('*');
                      var cap = Math.min(maybeHost.length, 320);
                      for (var hi = 0; hi < cap; hi++) {
                        if (maybeHost[hi].shadowRoot) r.push(maybeHost[hi].shadowRoot);
                      }
                    } catch(e) {}
                    shadowRootsCache = r;
                    return r;
                  };
                  var queryDeep = function(sel) {
                    var out = [];
                    try {
                      var direct = document.querySelectorAll(sel);
                      for (var i = 0; i < direct.length; i++) out.push(direct[i]);
                    } catch(e) {}
                    if (out.length > 0) return out;
                    var roots = getRoots();
                    for (var r = 1; r < roots.length; r++) {
                      try {
                        var nl = roots[r].querySelectorAll(sel);
                        for (var j = 0; j < nl.length; j++) out.push(nl[j]);
                      } catch(e) {}
                    }
                    return out;
                  };
                  var vv = window.visualViewport;
                  var vw = (vv && vv.width > 0) ? vv.width : (window.innerWidth || 1080);
                  var isVisible = function(node) {
                    if (!node || !node.isConnected) return false;
                    if (node.getClientRects && node.getClientRects().length === 0) return false;
                    var r = node.getBoundingClientRect();
                    if (!r || r.width < 2 || r.height < 2) return false;
                    if (r.right <= 2 || r.left >= vw - 2) return false;
                    if (node.closest && node.closest('[aria-hidden="true"], [inert]')) return false;
                    var cur = node;
                    for (var depth = 0; depth < 6 && cur && cur.nodeType === 1 && cur.tagName !== 'BODY'; depth++) {
                      try {
                        var st = window.getComputedStyle(cur);
                        if (st.display === 'none' || st.visibility === 'hidden' || st.visibility === 'collapse' || st.opacity === '0') return false;
                      } catch(e) {}
                      cur = cur.parentElement;
                    }
                    return true;
                  };
                  var getLabel = function(node) {
                    return (node.innerText || node.textContent || node.value || node.getAttribute('aria-label') || '')
                      .replace(/[\u200B-\u200D\uFEFF]/g, '').replace(/\s+/g, ' ').trim().toLowerCase();
                  };
                  var interactiveNodes = null;
                  var allTextCandidates = null;
                  var getInteractive = function() {
                    if (!interactiveNodes) {
                      interactiveNodes = queryDeep('a, button, [role="button"], [role="link"], input[type="button"], input[type="submit"], [tabindex="0"]').filter(isVisible);
                    }
                    return interactiveNodes;
                  };
                  var getTextCandidates = function() {
                    if (!allTextCandidates) {
                      allTextCandidates = queryDeep('h1, h2, h3, h4, p, span, label, div');
                    }
                    return allTextCandidates;
                  };
                  for (var tIdx = 0; tIdx < targetList.length; tIdx++) {
                    var target = targetList[tIdx];
                    if (!target) continue;
                    var looksLikeCss = target.indexOf('[') >= 0 || target.indexOf('.') >= 0 || target.indexOf('#') >= 0 || target.indexOf('>') >= 0 || target.startsWith('input') || target.startsWith('button') || target.startsWith('select') || target.startsWith('a[');
                    if (looksLikeCss) {
                      try {
                        if (queryDeep(target).some(isVisible)) return target;
                      } catch(e) {}
                    }
                    var needle = String(target).replace(/\s+/g, ' ').trim().toLowerCase();
                    if (!needle) continue;
                    if (getInteractive().some(function(n) { var l = getLabel(n); return l === needle || l.includes(needle); })) return target;
                    if (bodyLower.includes(needle)) {
                      var tc = getTextCandidates();
                      for (var ti = 0; ti < tc.length; ti++) {
                        var l = getLabel(tc[ti]);
                        if ((l === needle || l.includes(needle)) && isVisible(tc[ti])) return target;
                      }
                    }
                  }
                  return null;
                })();
                """.trimIndent()
            )
            if (res == "__META_ACCESS_DENIED__") {
                throw AccessDeniedResetException("You are not allowed to access this page")
            }
            if (!res.isNullOrBlank() && res != "null") {
                return res
            }
            val rem = deadline - System.currentTimeMillis()
            if (rem <= 0L) break
            val pollGap = if (isPageLoading) 45L else 24L
            waitTick(rem.coerceAtMost(pollGap))
        }
        return null
    }

    private suspend fun clickElement(targets: List<String>, waitForEnabledMs: Long = 4000L): JSONObject {
        val targetsJson = JSONArray(targets).toString()
        val deadline = System.currentTimeMillis() + waitForEnabledMs
        var lastError = "Clickable element not found"

        while (true) {
            checkNotStopped()
            val res = evalJsJson(
                """
                (function() {
                  var targetList = $targetsJson;
                  var shadowRootsCache = null;
                  var getRoots = function() {
                    if (shadowRootsCache) return shadowRootsCache;
                    var r = [document];
                    try {
                      var maybeHost = document.querySelectorAll('*');
                      var cap = Math.min(maybeHost.length, 320);
                      for (var hi = 0; hi < cap; hi++) {
                        if (maybeHost[hi].shadowRoot) r.push(maybeHost[hi].shadowRoot);
                      }
                    } catch(e) {}
                    shadowRootsCache = r;
                    return r;
                  };
                  var queryDeep = function(sel) {
                    var out = [];
                    try {
                      var direct = document.querySelectorAll(sel);
                      for (var i = 0; i < direct.length; i++) out.push(direct[i]);
                    } catch(e) {}
                    if (out.length > 0) return out;
                    var roots = getRoots();
                    for (var r = 1; r < roots.length; r++) {
                      try {
                        var nl = roots[r].querySelectorAll(sel);
                        for (var j = 0; j < nl.length; j++) out.push(nl[j]);
                      } catch(e) {}
                    }
                    return out;
                  };
                  var vv0 = window.visualViewport;
                  var vw0 = (vv0 && vv0.width > 0) ? vv0.width : (window.innerWidth || 1080);
                  var isVisible = function(node) {
                    if (!node || !node.isConnected) return false;
                    if (node.getClientRects && node.getClientRects().length === 0) return false;
                    var r = node.getBoundingClientRect();
                    if (!r || r.width < 2 || r.height < 2) return false;
                    if (r.right <= 2 || r.left >= vw0 - 2) return false;
                    if (node.closest && node.closest('[aria-hidden="true"], [inert]')) return false;
                    var cur = node;
                    for (var depth = 0; depth < 6 && cur && cur.nodeType === 1 && cur.tagName !== 'BODY'; depth++) {
                      try {
                        var st = window.getComputedStyle(cur);
                        if (st.display === 'none' || st.visibility === 'hidden' || st.visibility === 'collapse' || st.opacity === '0') return false;
                      } catch(e) {}
                      cur = cur.parentElement;
                    }
                    return true;
                  };
                  var isEnabled = function(node) {
                    return !node.disabled && node.getAttribute('aria-disabled') !== 'true' && !(node.closest && node.closest('[aria-disabled="true"]'));
                  };
                  var isOnTop = function(n) {
                    var r = n.getBoundingClientRect();
                    var vv = window.visualViewport;
                    var iw = (vv && vv.width > 0) ? vv.width : window.innerWidth;
                    var ih = (vv && vv.height > 0) ? vv.height : window.innerHeight;
                    var cx = r.left + r.width / 2;
                    var cy = r.top + r.height / 2;
                    if (cx <= 0 || cy <= 0 || cx >= iw || cy >= ih) return false;
                    var doc = n.ownerDocument || document;
                    var topEl = doc.elementFromPoint(cx, cy);
                    if (!topEl) return true;
                    return n === topEl || n.contains(topEl) || topEl.contains(n);
                  };
                  var getLabel = function(node) {
                    return (node.innerText || node.textContent || node.value || node.getAttribute('aria-label') || '')
                      .replace(/[\u200B-\u200D\uFEFF]/g, '').replace(/\s+/g, ' ').trim().toLowerCase();
                  };
                  var pickSmallest = function(list) {
                    if (!list || list.length === 0) return null;
                    return list.slice().sort(function(a, b) {
                      var aTop = isOnTop(a) ? 0 : 1;
                      var bTop = isOnTop(b) ? 0 : 1;
                      if (aTop !== bTop) return aTop - bTop;
                      var la = getLabel(a).length;
                      var lb = getLabel(b).length;
                      if (la !== lb) return la - lb;
                      var ra = a.getBoundingClientRect();
                      var rb = b.getBoundingClientRect();
                      return (ra.width * ra.height) - (rb.width * rb.height);
                    })[0];
                  };
                  var interactiveQuery = 'a, button, label, [role="button"], [role="link"], [role="radio"], [role="option"], [role="menuitem"], [role="listitem"], [aria-haspopup], input[type="button"], input[type="submit"], input[type="radio"], input[type="checkbox"], [tabindex="0"]';
                  var clickableClosest = 'a, button, label, [role="button"], [role="link"], [role="radio"], [role="option"], [role="menuitem"], [role="listitem"], [tabindex="0"], input[type="button"], input[type="submit"], input[type="radio"]';
                  var interactive = queryDeep(interactiveQuery).filter(function(n) { return isVisible(n) && isEnabled(n); });
                  var el = null;
                  for (var i = 0; i < targetList.length && !el; i++) {
                    var target = targetList[i];
                    if (!target) continue;
                    var looksLikeCss = target.indexOf('[') >= 0 || target.indexOf('.') >= 0 || target.indexOf('#') >= 0 || target.indexOf('>') >= 0 || target.startsWith('input') || target.startsWith('button') || target.startsWith('a[');
                    if (looksLikeCss) {
                      try {
                        var bySel = queryDeep(target).filter(function(n) { return isVisible(n) && isEnabled(n); });
                        if (bySel.length > 0) { el = pickSmallest(bySel); break; }
                      } catch(e) {}
                    }
                    var needle = String(target).replace(/\s+/g, ' ').trim().toLowerCase();
                    if (!needle) continue;
                    var exactHits = interactive.filter(function(n) { return getLabel(n) === needle; });
                    if (exactHits.length > 0) { el = pickSmallest(exactHits); break; }
                  }
                  for (var j = 0; j < targetList.length && !el; j++) {
                    var t2 = targetList[j];
                    if (!t2) continue;
                    var n2 = String(t2).replace(/\s+/g, ' ').trim().toLowerCase();
                    if (!n2) continue;
                    var incHits = interactive.filter(function(n) { return getLabel(n).includes(n2); });
                    if (incHits.length > 0) { el = pickSmallest(incHits); break; }
                  }
                  var fbRaw = null;
                  for (var k = 0; k < targetList.length && !el; k++) {
                    var t3 = targetList[k];
                    if (!t3) continue;
                    var n3 = String(t3).replace(/\s+/g, ' ').trim().toLowerCase();
                    if (!n3) continue;
                    if (!fbRaw) fbRaw = queryDeep('span, div, label, p');
                    var fbExact = [];
                    var fbInc = [];
                    for (var fi = 0; fi < fbRaw.length; fi++) {
                      var fn = fbRaw[fi];
                      var fl = getLabel(fn);
                      if (fl === n3) { if (isVisible(fn)) fbExact.push(fn); }
                      else if (fl.includes(n3)) { if (isVisible(fn)) fbInc.push(fn); }
                    }
                    var hit = pickSmallest(fbExact) || pickSmallest(fbInc);
                    if (hit) {
                      var ancestor = hit.closest(clickableClosest);
                      if (ancestor && isVisible(ancestor) && isEnabled(ancestor)) {
                        el = ancestor;
                        break;
                      }
                      var p = hit;
                      for (var d = 0; d < 4 && p && p !== document.body; d++) {
                        try {
                          var pst = window.getComputedStyle(p);
                          var pr = p.getBoundingClientRect();
                          if ((pst.cursor === 'pointer' || d === 0) && isVisible(p) && isEnabled(p) && pr.width >= 20 && pr.height >= 16 && pr.width <= window.innerWidth * 0.99 && pr.height <= Math.max(window.innerHeight * 0.58, 160)) {
                            el = p;
                            break;
                          }
                        } catch(e) {}
                        p = p.parentElement;
                      }
                      if (el) break;
                    }
                  }
                  if (!el) return JSON.stringify({ ok: false, error: 'Element not found: ' + targetList.join(' | ') });
                  $JS_SCROLL_IF_NEEDED
                  var clickable = el.closest(clickableClosest) || el;
                  if (clickable.tagName === 'A' && clickable.getAttribute('target') === '_blank') {
                    clickable.setAttribute('target', '_self');
                  }
                  scrollIfOffscreen(clickable);
                  safeFocusNoScroll(clickable);
                  var r = clickable.getBoundingClientRect();
                  var vv = window.visualViewport;
                  var ox = vv ? (vv.offsetLeft || 0) : 0;
                  var oy = vv ? (vv.offsetTop || 0) : 0;
                  var iw = (vv && vv.width > 0) ? vv.width : window.innerWidth;
                  var ih = (vv && vv.height > 0) ? vv.height : window.innerHeight;
                  var cx = r.left + r.width / 2 - ox;
                  var cy = r.top + r.height / 2 - oy;
                  var onTop = isOnTop(clickable);
                  var opts = { bubbles: true, cancelable: true, composed: true, view: window, clientX: r.left + r.width / 2, clientY: r.top + r.height / 2, button: 0 };
                  try {
                    if (typeof Touch !== 'undefined' && typeof TouchEvent !== 'undefined') {
                      var tObj = new Touch({ identifier: 1, target: clickable, clientX: opts.clientX, clientY: opts.clientY, pageX: opts.clientX + window.scrollX, pageY: opts.clientY + window.scrollY });
                      clickable.dispatchEvent(new TouchEvent('touchstart', { bubbles: true, cancelable: true, composed: true, touches: [tObj], targetTouches: [tObj], changedTouches: [tObj] }));
                      clickable.dispatchEvent(new TouchEvent('touchend', { bubbles: true, cancelable: true, composed: true, touches: [], targetTouches: [], changedTouches: [tObj] }));
                    }
                  } catch(e) {}
                  try { clickable.dispatchEvent(new PointerEvent('pointerdown', Object.assign({ pointerId: 1, pointerType: 'touch', isPrimary: true }, opts))); } catch(e) {}
                  clickable.dispatchEvent(new MouseEvent('mousedown', opts));
                  try { clickable.dispatchEvent(new PointerEvent('pointerup', Object.assign({ pointerId: 1, pointerType: 'touch', isPrimary: true }, opts))); } catch(e) {}
                  clickable.dispatchEvent(new MouseEvent('mouseup', opts));
                  clickable.click();
                  var linkEl = clickable.tagName === 'A' ? clickable : (clickable.querySelector('a[href]') || (clickable.closest && clickable.closest('a[href]')));
                  var resolvedHref = (linkEl && (linkEl.href || linkEl.getAttribute('href'))) || clickable.href || clickable.getAttribute('href') || '';
                  return JSON.stringify({
                    ok: true,
                    onTop: onTop,
                    tag: clickable.tagName || '',
                    text: (clickable.innerText || clickable.textContent || '').trim().slice(0, 60),
                    href: resolvedHref,
                    cx: cx,
                    cy: cy,
                    iw: iw,
                    ih: ih
                  });
                })();
                """.trimIndent()
            )
            if (res != null && res.optBoolean("ok")) {
                return res
            }
            if (res != null) {
                lastError = res.optString("error", lastError)
            }
            val rem = deadline - System.currentTimeMillis()
            if (rem <= 0L) break
            waitTick(rem.coerceAtMost(38L))
        }
        throw IllegalStateException(lastError)
    }

    private suspend fun measureElementCenter(targets: List<String>): JSONObject? {
        val targetsJson = JSONArray(targets).toString()
        val firstPass = evalJsJson(
            """
            (function() {
              var targetList = $targetsJson;
              var shadowRootsCache = null;
              var getRoots = function() {
                if (shadowRootsCache) return shadowRootsCache;
                var r = [document];
                try {
                  var maybeHost = document.querySelectorAll('*');
                  var cap = Math.min(maybeHost.length, 320);
                  for (var hi = 0; hi < cap; hi++) {
                    if (maybeHost[hi].shadowRoot) r.push(maybeHost[hi].shadowRoot);
                  }
                } catch(e) {}
                shadowRootsCache = r;
                return r;
              };
              var queryDeep = function(sel) {
                var out = [];
                try {
                  var direct = document.querySelectorAll(sel);
                  for (var i = 0; i < direct.length; i++) out.push(direct[i]);
                } catch(e) {}
                if (out.length > 0) return out;
                var roots = getRoots();
                for (var r = 1; r < roots.length; r++) {
                  try {
                    var nl = roots[r].querySelectorAll(sel);
                    for (var j = 0; j < nl.length; j++) out.push(nl[j]);
                  } catch(e) {}
                }
                return out;
              };
              var vv0 = window.visualViewport;
              var vw0 = (vv0 && vv0.width > 0) ? vv0.width : (window.innerWidth || 1080);
              var isVisible = function(node) {
                if (!node || !node.isConnected) return false;
                if (node.getClientRects && node.getClientRects().length === 0) return false;
                var r = node.getBoundingClientRect();
                if (!r || r.width < 2 || r.height < 2) return false;
                if (r.right <= 2 || r.left >= vw0 - 2) return false;
                if (node.closest && node.closest('[aria-hidden="true"], [inert]')) return false;
                var cur = node;
                for (var depth = 0; depth < 6 && cur && cur.nodeType === 1 && cur.tagName !== 'BODY'; depth++) {
                  try {
                    var st = window.getComputedStyle(cur);
                    if (st.display === 'none' || st.visibility === 'hidden' || st.visibility === 'collapse' || st.opacity === '0') return false;
                  } catch(e) {}
                  cur = cur.parentElement;
                }
                return true;
              };
              var isEnabled = function(node) {
                return !node.disabled && node.getAttribute('aria-disabled') !== 'true' && !(node.closest && node.closest('[aria-disabled="true"]'));
              };
              var getLabel = function(node) {
                return (node.innerText || node.textContent || node.value || node.getAttribute('aria-label') || '')
                  .replace(/[\u200B-\u200D\uFEFF]/g, '').replace(/\s+/g, ' ').trim().toLowerCase();
              };
              var interactiveQuery = 'a, button, label, [role="button"], [role="link"], [role="radio"], [role="option"], [role="menuitem"], [role="listitem"], [aria-haspopup], input[type="button"], input[type="submit"], [tabindex="0"]';
              var clickableClosest = 'a, button, label, [role="button"], [role="link"], [role="radio"], [role="option"], [role="menuitem"], [role="listitem"], [tabindex="0"], input[type="button"], input[type="submit"]';
              var interactive = queryDeep(interactiveQuery).filter(function(n) { return isVisible(n) && isEnabled(n); });
              var el = null;
              for (var i = 0; i < targetList.length && !el; i++) {
                var target = targetList[i];
                if (!target) continue;
                var looksLikeCss = target.indexOf('[') >= 0 || target.indexOf('.') >= 0 || target.indexOf('#') >= 0 || target.indexOf('>') >= 0 || target.startsWith('input') || target.startsWith('button') || target.startsWith('a[');
                if (looksLikeCss) {
                  try {
                    var bySel = queryDeep(target).filter(function(n) { return isVisible(n) && isEnabled(n); });
                    if (bySel.length > 0) { el = bySel[0]; break; }
                  } catch(e) {}
                }
                var needle = String(target).replace(/\s+/g, ' ').trim().toLowerCase();
                if (!needle) continue;
                var exactHits = interactive.filter(function(n) { return getLabel(n) === needle; });
                if (exactHits.length > 0) { el = exactHits[0]; break; }
              }
              for (var j = 0; j < targetList.length && !el; j++) {
                var n2 = String(targetList[j] || '').replace(/\s+/g, ' ').trim().toLowerCase();
                if (!n2) continue;
                var incHits = interactive.filter(function(n) { return getLabel(n).includes(n2); });
                if (incHits.length > 0) { el = incHits[0]; break; }
              }
              if (!el) return JSON.stringify({ ok: false });
              var clickable = el.closest(clickableClosest) || el;
              var r = clickable.getBoundingClientRect();
              var vv = window.visualViewport;
              var ox = vv ? (vv.offsetLeft || 0) : 0;
              var oy = vv ? (vv.offsetTop || 0) : 0;
              var iw = (vv && vv.width > 0) ? vv.width : window.innerWidth;
              var ih = (vv && vv.height > 0) ? vv.height : window.innerHeight;
              var cy0 = r.top + r.height / 2 - oy;
              var scrolled = false;
              if (cy0 < 14 || cy0 > ih - 14) {
                var deltaY = (r.top + r.height / 2) - (ih * 0.45);
                var scrolledAnc = false;
                var cur = clickable.parentElement;
                while (cur && cur !== document.body && cur !== document.documentElement) {
                  var st = window.getComputedStyle(cur);
                  if (st && (st.overflowY === 'auto' || st.overflowY === 'scroll') && cur.scrollHeight > cur.clientHeight + 4) {
                    cur.scrollTop += deltaY;
                    scrolledAnc = true;
                    break;
                  }
                  cur = cur.parentElement;
                }
                if (!scrolledAnc) window.scrollBy(0, deltaY);
                if (window.scrollX) window.scrollTo(0, window.scrollY || 0);
                scrolled = true;
                r = clickable.getBoundingClientRect();
                vv = window.visualViewport;
                ox = vv ? (vv.offsetLeft || 0) : 0;
                oy = vv ? (vv.offsetTop || 0) : 0;
                iw = (vv && vv.width > 0) ? vv.width : window.innerWidth;
                ih = (vv && vv.height > 0) ? vv.height : window.innerHeight;
              }
              var linkEl = clickable.tagName === 'A' ? clickable : (clickable.querySelector('a[href]') || (clickable.closest && clickable.closest('a[href]')));
              var resolvedHref = (linkEl && (linkEl.href || linkEl.getAttribute('href'))) || clickable.href || clickable.getAttribute('href') || '';
              return JSON.stringify({
                ok: true,
                scrolled: scrolled,
                text: (clickable.innerText || clickable.textContent || '').trim().slice(0, 60),
                href: resolvedHref,
                cx: r.left + r.width / 2 - ox,
                cy: r.top + r.height / 2 - oy,
                iw: iw,
                ih: ih
              });
            })();
            """.trimIndent()
        )
        if (firstPass != null && firstPass.optBoolean("ok") && firstPass.optBoolean("scrolled")) {
            delay(28)
            return measureElementCenterNoScroll(targets) ?: firstPass
        }
        return firstPass
    }

    private suspend fun measureElementCenterNoScroll(targets: List<String>): JSONObject? {
        val targetsJson = JSONArray(targets).toString()
        return evalJsJson(
            """
            (function() {
              var targetList = $targetsJson;
              var interactiveQuery = 'a, button, label, [role="button"], [role="link"], [role="radio"], [role="option"], [role="menuitem"], [role="listitem"], [aria-haspopup], input[type="button"], input[type="submit"], [tabindex="0"]';
              var clickableClosest = 'a, button, label, [role="button"], [role="link"], [role="radio"], [role="option"], [role="menuitem"], [role="listitem"], [tabindex="0"], input[type="button"], input[type="submit"]';
              var isVis = function(node) {
                if (!node || !node.isConnected) return false;
                var r = node.getBoundingClientRect();
                return r && r.width >= 2 && r.height >= 2;
              };
              var getLabel = function(node) {
                return (node.innerText || node.textContent || node.value || node.getAttribute('aria-label') || '')
                  .replace(/[\u200B-\u200D\uFEFF]/g, '').replace(/\s+/g, ' ').trim().toLowerCase();
              };
              var interactive = Array.from(document.querySelectorAll(interactiveQuery)).filter(isVis);
              var el = null;
              for (var i = 0; i < targetList.length && !el; i++) {
                var t = targetList[i];
                if (!t) continue;
                var looksLikeCss = t.indexOf('[') >= 0 || t.indexOf('.') >= 0 || t.indexOf('#') >= 0 || t.indexOf('>') >= 0 || t.startsWith('input') || t.startsWith('button') || t.startsWith('a[');
                if (looksLikeCss) {
                  try {
                    var bySel = Array.from(document.querySelectorAll(t)).filter(isVis);
                    if (bySel.length > 0) { el = bySel[0]; break; }
                  } catch(e) {}
                }
                var needle = String(t).replace(/\s+/g, ' ').trim().toLowerCase();
                el = interactive.find(function(n) { return getLabel(n) === needle; }) || null;
              }
              for (var j = 0; j < targetList.length && !el; j++) {
                var n2 = String(targetList[j] || '').replace(/\s+/g, ' ').trim().toLowerCase();
                if (!n2) continue;
                el = interactive.find(function(n) { return getLabel(n).includes(n2); }) || null;
              }
              if (!el) return JSON.stringify({ ok: false });
              var clickable = el.closest(clickableClosest) || el;
              var r = clickable.getBoundingClientRect();
              var vv = window.visualViewport;
              var ox = vv ? (vv.offsetLeft || 0) : 0;
              var oy = vv ? (vv.offsetTop || 0) : 0;
              var iw = (vv && vv.width > 0) ? vv.width : window.innerWidth;
              var ih = (vv && vv.height > 0) ? vv.height : window.innerHeight;
              var linkEl = clickable.tagName === 'A' ? clickable : (clickable.querySelector('a[href]') || (clickable.closest && clickable.closest('a[href]')));
              var resolvedHref = (linkEl && (linkEl.href || linkEl.getAttribute('href'))) || clickable.href || clickable.getAttribute('href') || '';
              return JSON.stringify({
                ok: true,
                text: (clickable.innerText || clickable.textContent || '').trim().slice(0, 60),
                href: resolvedHref,
                cx: r.left + r.width / 2 - ox,
                cy: r.top + r.height / 2 - oy,
                iw: iw,
                ih: ih
              });
            })();
            """.trimIndent()
        )
    }

    private suspend fun getDomFingerprint(): String {
        return evalJsString(
            """
            (function() {
              var u = (window.location.href || '');
              var t = ((document.body && document.body.innerText) || '').replace(/\s+/g, ' ').trim();
              return u + '|' + t.length + '|' + t.slice(0, 120);
            })();
            """.trimIndent()
        ).orEmpty()
    }

    private suspend fun clickUntilNextScreen(
        clickTargets: List<String>,
        nextTargets: List<String>,
        maxClicks: Int = 8,
        perClickWaitMs: Long = 2_600L,
        finalPollMs: Long = LONG_POLL_MS
    ) {
        if (waitForElement(nextTargets, 80L) != null) return
        val dismissOverlays = listOf(
            "Decline optional cookies",
            "Only allow essential cookies",
            "Allow all cookies",
            "Not now",
            "Continue on web",
            "Stay on web"
        )
        for (clickTry in 1..maxClicks) {
            checkNotStopped()
            stateDetector.markHeartbeat("click_try:$clickTry")
            if (isPageLoading) {
                waitForLoadingToFinish(4_000L)
            }
            if (lastMainFrameError != null || lastMainFrameHttpStatus >= 500) {
                recoverFromNetworkErrorIfNeeded()
            }
            val (limited, reason) = detectRateLimitOrBlock()
            if (limited) throw IllegalStateException("Rate limit detected ($reason)")

            if (waitForElement(nextTargets, 90L) != null) return

            val urlBefore = getWebViewUrl()
            val fpBefore = getDomFingerprint()
            val blockingBanner = waitForElement(dismissOverlays, 65L)
            if (blockingBanner != null &&
                clickTargets.none { it.equals(blockingBanner, ignoreCase = true) } &&
                nextTargets.none { it.equals(blockingBanner, ignoreCase = true) }
            ) {
                runCatching { clickElement(listOf(blockingBanner), 900L) }
                waitTick(140L)
                if (waitForElement(nextTargets, 160L) != null) return
            }

            val clicked = runCatching { clickElement(clickTargets, 1400L) }.getOrNull()
            // Wait up to 170ms for fast transition or native loading before fallback tap
            val reactDeadline = System.currentTimeMillis() + 170L
            while (System.currentTimeMillis() < reactDeadline) {
                if (waitForElement(nextTargets, 28L) != null) return
                if (isPageLoading || getWebViewUrl() != urlBefore || getDomFingerprint() != fpBefore) break
                delay(24L)
            }

            val urlAfterDom = getWebViewUrl()
            val fpAfterDom = getDomFingerprint()
            val shouldFallbackTap = !isPageLoading && urlAfterDom == urlBefore && fpAfterDom == fpBefore
            if (shouldFallbackTap) {
                val fresh = measureElementCenter(clickTargets)?.takeIf { it.optBoolean("ok") } ?: clicked
                if (fresh != null) {
                    val cx = fresh.optDouble("cx", -1.0)
                    val cy = fresh.optDouble("cy", -1.0)
                    val iw = fresh.optDouble("iw", 0.0)
                    val ih = fresh.optDouble("ih", 0.0)
                    if (cx > 0 && cy > 0 && iw > 0 && ih > 0) {
                        tapWebViewAtCssPoint(cx, cy, iw, ih)
                        waitTick(110L)
                        if (waitForElement(nextTargets, 180L) != null) return
                    }
                }
                if (clickTry >= 2 && !isPageLoading && getWebViewUrl() == urlBefore && getDomFingerprint() == fpBefore) {
                    pressEnterOnWebView()
                    waitTick(110L)
                }
            }
            if (isPageLoading) {
                waitForLoadingToFinish(perClickWaitMs.coerceAtLeast(4_000L))
            }
            if (waitForElement(nextTargets, perClickWaitMs) != null) return
        }
        waitForElement(nextTargets, finalPollMs)
            ?: throw IllegalStateException("Timed out waiting for next screen after $maxClicks click attempts")
    }

    private suspend fun getInputValueBySelectors(selectors: List<String>): String? {
        val selArray = JSONArray(selectors).toString()
        return evalJsString(
            """
            (function() {
              var selList = $selArray;
              var queryDeep = function(s) {
                var out = [];
                try { out = Array.from(document.querySelectorAll(s)); } catch(e) {}
                if (out.length > 0) return out;
                var visit = function(root) {
                  if (!root || typeof root.querySelectorAll !== 'function') return;
                  if (root !== document) {
                    try { out.push.apply(out, Array.from(root.querySelectorAll(s))); } catch(e) {}
                  }
                  var all = root.querySelectorAll('*');
                  for (var i = 0; i < all.length; i++) {
                    if (all[i] && all[i].shadowRoot) visit(all[i].shadowRoot);
                    if (all[i] && all[i].tagName === 'IFRAME') {
                      try { if (all[i].contentDocument) visit(all[i].contentDocument); } catch(e) {}
                    }
                  }
                };
                visit(document);
                return out;
              };
              var isVisible = function(n) {
                if (!n) return false;
                var cur = n;
                while (cur && cur.nodeType === 1) {
                  var st = window.getComputedStyle(cur);
                  if (st.display === 'none' || st.visibility === 'hidden' || st.opacity === '0') return false;
                  cur = cur.parentElement;
                }
                var r = n.getBoundingClientRect();
                return r.width > 12 && r.height > 8;
              };
              for (var i = 0; i < selList.length; i++) {
                var hits = queryDeep(selList[i]).filter(function(n) { return isVisible(n) && !n.disabled; });
                if (hits.length > 0) return String(hits[0].value || '');
              }
              return null;
            })();
            """.trimIndent()
        )
    }

    private suspend fun fillInput(
        selectors: List<String>,
        value: String,
        matchDigitsOnly: Boolean = false
    ) {
        val selArray = JSONArray(selectors).toString()
        val valQuoted = JSONObject.quote(value)
        val targetDigits = value.filter { it.isDigit() }

        repeat(5) { attempt ->
            checkNotStopped()
            val res = evalJsJson(
                """
                (function() {
                  var selList = $selArray;
                  var val = $valQuoted;
                  var queryDeep = function(s) {
                    var out = [];
                    try { out = Array.from(document.querySelectorAll(s)); } catch(e) {}
                    if (out.length > 0) return out;
                    var visit = function(root) {
                      if (!root || typeof root.querySelectorAll !== 'function') return;
                      if (root !== document) {
                        try { out.push.apply(out, Array.from(root.querySelectorAll(s))); } catch(e) {}
                      }
                      var all = root.querySelectorAll('*');
                      for (var i = 0; i < all.length; i++) {
                        if (all[i] && all[i].shadowRoot) visit(all[i].shadowRoot);
                        if (all[i] && all[i].tagName === 'IFRAME') {
                          try { if (all[i].contentDocument) visit(all[i].contentDocument); } catch(e) {}
                        }
                      }
                    };
                    visit(document);
                    return out;
                  };
                  var isVisible = function(n) {
                    if (!n) return false;
                    if (n.closest && n.closest('[aria-hidden="true"], [inert]')) return false;
                    var cur = n;
                    while (cur && cur.nodeType === 1) {
                      var st = window.getComputedStyle(cur);
                      if (st.display === 'none' || st.visibility === 'hidden' || st.opacity === '0') return false;
                      cur = cur.parentElement;
                    }
                    var r = n.getBoundingClientRect();
                    return r.width > 12 && r.height > 8;
                  };
                  var getMeta = function(i) {
                    var parts = [
                      i.name || '', i.id || '', i.placeholder || '',
                      i.getAttribute('aria-label') || '', i.getAttribute('autocomplete') || ''
                    ];
                    var labelledBy = i.getAttribute('aria-labelledby');
                    if (labelledBy) {
                      labelledBy.split(/\s+/).forEach(function(lid) {
                        var le = document.getElementById(lid);
                        if (le) parts.push(le.innerText || le.textContent || '');
                      });
                    }
                    var p = i.parentElement;
                    for (var depth = 0; depth < 3 && p; depth++) {
                      var nested = p.querySelectorAll ? p.querySelectorAll('input').length : 99;
                      if (nested <= 1) parts.push(p.innerText || p.textContent || '');
                      p = p.parentElement;
                    }
                    return parts.join(' ').replace(/\s+/g, ' ').toLowerCase();
                  };

                  var el = null;
                  for (var sIdx = 0; sIdx < selList.length && !el; sIdx++) {
                    var candidates = queryDeep(selList[sIdx]);
                    el = candidates.find(function(n) { return isVisible(n) && !n.disabled && !n.readOnly; })
                      || candidates.find(function(n) { return isVisible(n) && !n.disabled; });
                  }
                  if (!el) {
                    var allEditable = queryDeep('input:not([type="hidden"]):not([type="password"]):not([type="checkbox"]):not([type="radio"]):not([type="submit"]):not([type="button"])')
                      .filter(function(n) { return isVisible(n) && !n.disabled && !n.readOnly; });
                    el = allEditable.find(function(n) {
                      var m = getMeta(n);
                      return m.includes('email') || m.includes('mobile') || m.includes('phone') || m.includes('number') || m.includes('contact');
                    }) || (allEditable.length === 1 ? allEditable[0] : null);
                  }
                  if (!el) return JSON.stringify({ ok: false, error: 'Input not found' });

                  $JS_SCROLL_IF_NEEDED
                  scrollIfOffscreen(el);
                  safeFocusNoScroll(el);
                  var win = (el.ownerDocument && el.ownerDocument.defaultView) || window;
                  var proto = el instanceof win.HTMLTextAreaElement ? win.HTMLTextAreaElement.prototype : win.HTMLInputElement.prototype;
                  var setter = (Object.getOwnPropertyDescriptor(proto, 'value') || {}).set;
                  var resetTracker = function(n) { try { if (n._valueTracker && n._valueTracker.setValue) n._valueTracker.setValue('__reset__'); } catch(e) {} };
                  resetTracker(el);
                  if (setter) setter.call(el, ''); else el.value = '';
                  try {
                    el.dispatchEvent(new win.InputEvent('input', { bubbles: true, cancelable: true, composed: true, inputType: 'deleteContentBackward', data: null }));
                  } catch(e) {
                    el.dispatchEvent(new win.Event('input', { bubbles: true }));
                  }
                  resetTracker(el);
                  if (setter) setter.call(el, val); else el.value = val;
                  try {
                    el.dispatchEvent(new win.InputEvent('input', { bubbles: true, cancelable: true, composed: true, inputType: 'insertText', data: val }));
                  } catch(e) {
                    el.dispatchEvent(new win.Event('input', { bubbles: true }));
                  }
                  el.dispatchEvent(new win.Event('change', { bubbles: true }));
                  return JSON.stringify({ ok: true, value: String(el.value || '') });
                })();
                """.trimIndent()
            )
            waitTick(40L)
            val liveVal = getInputValueBySelectors(selectors) ?: res?.optString("value", "").orEmpty()
            val retained = liveVal.trim() == value.trim() ||
                (matchDigitsOnly && targetDigits.length >= 6 && liveVal.filter { it.isDigit() }.endsWith(targetDigits))
            if (retained) return
            if (attempt < 4) waitTick(50L)
        }
        throw IllegalStateException("Input did not retain filled value")
    }

    private suspend fun fillPasswordFieldIfVisible(): Boolean {
        val pwdQuoted = JSONObject.quote(currentPasswordCache)
        val deadline = System.currentTimeMillis() + PASSWORD_HIDE_WAIT_MS
        while (System.currentTimeMillis() < deadline) {
            checkNotStopped()
            val res = evalJsJson(
                """
                (function() {
                  var val = $pwdQuoted;
                  var inputs = Array.from(document.querySelectorAll('input'));
                  var pwdEl = inputs.find(function(i) {
                    if (i.disabled || i.readOnly) return false;
                    var cur = i;
                    while (cur && cur.nodeType === 1) {
                      var st = window.getComputedStyle(cur);
                      if (st.display === 'none' || st.visibility === 'hidden' || st.opacity === '0') return false;
                      cur = cur.parentElement;
                    }
                    var r = i.getBoundingClientRect();
                    if (r.width <= 16 || r.height <= 8) return false;
                    var t = (i.type || '').toLowerCase();
                    var meta = ((i.placeholder || '') + ' ' + (i.getAttribute('aria-label') || '') + ' ' + (i.name || '')).toLowerCase();
                    return t === 'password' || meta.includes('password');
                  });
                  if (!pwdEl) return JSON.stringify({ found: false, filled: false });
                  try { pwdEl.focus({ preventScroll: true }); } catch(e) { pwdEl.focus(); }
                  try { if (pwdEl._valueTracker && pwdEl._valueTracker.setValue) pwdEl._valueTracker.setValue('__reset__'); } catch(e) {}
                  var setter = (Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value') || {}).set;
                  if (setter) setter.call(pwdEl, val); else pwdEl.value = val;
                  try {
                    pwdEl.dispatchEvent(new InputEvent('input', { bubbles: true, cancelable: true, composed: true, inputType: 'insertText', data: val }));
                  } catch(e) { pwdEl.dispatchEvent(new Event('input', { bubbles: true })); }
                  pwdEl.dispatchEvent(new Event('change', { bubbles: true }));
                  return JSON.stringify({ found: true, filled: String(pwdEl.value || '') === val });
                })();
                """.trimIndent()
            )
            if (res != null && res.optBoolean("found") && res.optBoolean("filled")) {
                waitTick(65L)
                return true
            }
            delay(65L)
        }
        return false
    }

    private suspend fun fillDobFields(year: Int, month: Int, day: Int) {
        if (isPageLoading) waitForLoadingToFinish(2_400L)
        val mName = MONTH_NAMES[(month - 1).coerceIn(0, 11)]

        // Pass 1: Visible & enabled native <select> / <input> controls across DOM & Shadow DOM
        val nativeScript = """
            (function() {
              var targetYear = ${JSONObject.quote(year.toString())};
              var targetMonthName = ${JSONObject.quote(mName)};
              var targetMonthShort = ${JSONObject.quote(mName.take(3))};
              var targetMonthNum = ${JSONObject.quote(month.toString())};
              var targetMonthPad = ${JSONObject.quote(month.toString().padStart(2, '0'))};
              var targetDay = ${JSONObject.quote(day.toString())};
              var targetDayPad = ${JSONObject.quote(day.toString().padStart(2, '0'))};

              var queryDeep = function(sel) {
                var out = [];
                var visit = function(root) {
                  if (!root || typeof root.querySelectorAll !== 'function') return;
                  try { out.push.apply(out, Array.from(root.querySelectorAll(sel))); } catch(e) {}
                  var all = root.querySelectorAll('*');
                  for (var i = 0; i < all.length; i++) {
                    if (all[i] && all[i].shadowRoot) visit(all[i].shadowRoot);
                  }
                };
                visit(document);
                return out;
              };

              var isVisibleAndEnabled = function(n) {
                if (!n || !n.isConnected || n.disabled || n.getAttribute('aria-disabled') === 'true') return false;
                if (n.closest && n.closest('[aria-hidden="true"], [inert]')) return false;
                if (n.getClientRects && n.getClientRects().length === 0) return false;
                var cur = n;
                while (cur && cur.nodeType === 1 && cur.tagName !== 'BODY') {
                  var st = window.getComputedStyle(cur);
                  if (st.display === 'none' || st.visibility === 'hidden' || st.visibility === 'collapse' || st.opacity === '0' || st.pointerEvents === 'none') return false;
                  cur = cur.parentElement;
                }
                var r = n.getBoundingClientRect();
                return r && r.width >= 14 && r.height >= 14;
              };

              var ensureInViewport = function(el) {
                var r = el.getBoundingClientRect();
                var vv = window.visualViewport;
                var ih = (vv && vv.height > 0) ? vv.height : window.innerHeight;
                if (r.top < 14 || r.bottom > ih - 14) {
                  var deltaY = (r.top + r.height / 2) - (ih * 0.45);
                  window.scrollBy(0, deltaY);
                  if (window.scrollX) window.scrollTo(0, window.scrollY || 0);
                }
              };

              var firePointerSequence = function(el) {
                var r = el.getBoundingClientRect();
                var cx = r.left + r.width / 2;
                var cy = r.top + r.height / 2;
                var opts = { bubbles: true, cancelable: true, composed: true, view: window, clientX: cx, clientY: cy, button: 0 };
                try { el.dispatchEvent(new PointerEvent('pointerdown', Object.assign({ pointerId: 1, pointerType: 'touch', isPrimary: true }, opts))); } catch(e) {}
                el.dispatchEvent(new MouseEvent('mousedown', opts));
                try { el.dispatchEvent(new PointerEvent('pointerup', Object.assign({ pointerId: 1, pointerType: 'touch', isPrimary: true }, opts))); } catch(e) {}
                el.dispatchEvent(new MouseEvent('mouseup', opts));
              };

              var selects = queryDeep('select').filter(isVisibleAndEnabled);
              var updatedSelects = 0;
              var setSelect = function(el, cands) {
                var opts = Array.from(el.options || []);
                var match = opts.find(function(o) {
                  var v = String(o.value || '').trim().toLowerCase();
                  var t = String(o.textContent || '').trim().toLowerCase();
                  return cands.some(function(c) {
                    var cl = c.toLowerCase();
                    return v === cl || t === cl || t.startsWith(cl + ' ');
                  });
                });
                if (!match) return false;
                ensureInViewport(el);
                el.focus();
                firePointerSequence(el);
                var setter = (Object.getOwnPropertyDescriptor(HTMLSelectElement.prototype, 'value') || {}).set;
                if (setter) setter.call(el, match.value); else el.value = match.value;
                el.dispatchEvent(new Event('input', { bubbles: true }));
                el.dispatchEvent(new Event('change', { bubbles: true }));
                try { el.dispatchEvent(new Event('blur', { bubbles: true })); } catch(e) {}
                return String(el.value || '') === String(match.value || '');
              };

              for (var i = 0; i < selects.length; i++) {
                var s = selects[i];
                var meta = ((s.name || '') + ' ' + (s.id || '') + ' ' + (s.getAttribute('aria-label') || '')).toLowerCase();
                if (meta.includes('year') && setSelect(s, [targetYear])) updatedSelects++;
                else if (meta.includes('month') && setSelect(s, [targetMonthName, targetMonthShort, targetMonthNum, targetMonthPad])) updatedSelects++;
                else if (meta.includes('day') && setSelect(s, [targetDay, targetDayPad])) updatedSelects++;
              }

              // Also support native <input type="date"> if rendered
              var dateInputs = queryDeep('input[type="date"]').filter(isVisibleAndEnabled);
              for (var di = 0; di < dateInputs.length; di++) {
                var dEl = dateInputs[di];
                ensureInViewport(dEl);
                dEl.focus();
                var isoDob = targetYear + '-' + targetMonthPad + '-' + targetDayPad;
                var dSetter = (Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value') || {}).set;
                if (dSetter) dSetter.call(dEl, isoDob); else dEl.value = isoDob;
                dEl.dispatchEvent(new Event('input', { bubbles: true }));
                dEl.dispatchEvent(new Event('change', { bubbles: true }));
                updatedSelects += 3;
              }

              return JSON.stringify({ selectCount: selects.length, updatedSelects: updatedSelects });
            })();
        """.trimIndent()
        val nativeRes = evalJsJson(nativeScript)
        if ((nativeRes?.optInt("updatedSelects") ?: 0) >= 3) {
            waitTick(140L)
            return
        }

        // Pass 2: Custom ARIA / React comboboxes & modal pickers with strict visibility,
        // bounding-box viewport checks, scrollIntoView, and mousedown/mouseup + verified option matching
        val dobFields = listOf(
            Triple("year", year.toString(), listOf(year.toString())),
            Triple("month", mName, listOf(mName, mName.take(3), month.toString())),
            Triple("day", day.toString(), listOf(day.toString(), day.toString().padStart(2, '0')))
        )

        for ((roleNeedle, primaryLabel, allAliases) in dobFields) {
            val aliasesJson = JSONArray(allAliases).toString()
            repeat(3) { attempt ->
                checkNotStopped()
                val triggerInfo = evalJsJson(
                    """
                    (function() {
                      var needle = ${JSONObject.quote(roleNeedle)};
                      var aliases = $aliasesJson;
                      var queryDeep = function(sel) {
                        var out = [];
                        var visit = function(root) {
                          if (!root || typeof root.querySelectorAll !== 'function') return;
                          try { out.push.apply(out, Array.from(root.querySelectorAll(sel))); } catch(e) {}
                          var all = root.querySelectorAll('*');
                          for (var i = 0; i < all.length; i++) {
                            if (all[i] && all[i].shadowRoot) visit(all[i].shadowRoot);
                          }
                        };
                        visit(document);
                        return out;
                      };
                      var isVisibleAndClickable = function(n) {
                        if (!n || !n.isConnected || n.disabled || n.getAttribute('aria-disabled') === 'true') return false;
                        if (n.closest && n.closest('[aria-hidden="true"], [inert]')) return false;
                        if (n.getClientRects && n.getClientRects().length === 0) return false;
                        var cur = n;
                        while (cur && cur.nodeType === 1 && cur.tagName !== 'BODY') {
                          var st = window.getComputedStyle(cur);
                          if (st.display === 'none' || st.visibility === 'hidden' || st.visibility === 'collapse' || st.opacity === '0' || st.pointerEvents === 'none') return false;
                          cur = cur.parentElement;
                        }
                        var r = n.getBoundingClientRect();
                        return r && r.width >= 24 && r.height >= 18;
                      };
                      var getLabel = function(c) {
                        return ((c.getAttribute('aria-label') || '') + ' ' + (c.getAttribute('placeholder') || '') + ' ' + (c.innerText || c.textContent || '')).replace(/\s+/g, ' ').trim().toLowerCase();
                      };
                      var combos = queryDeep('[role="combobox"], [aria-haspopup="listbox"], [aria-haspopup="menu"], select, button, [role="button"]')
                        .filter(isVisibleAndClickable);
                      var match = combos.find(function(c) {
                        var role = (c.getAttribute('role') || '').toLowerCase();
                        var hasPopup = c.getAttribute('aria-haspopup');
                        if (!role.includes('combobox') && !hasPopup && c.tagName !== 'SELECT') {
                          var lbl = (c.getAttribute('aria-label') || '').toLowerCase();
                          if (!lbl.includes(needle)) return false;
                        }
                        return getLabel(c).includes(needle);
                      });
                      if (!match) return JSON.stringify({ status: 'not_found' });

                      var curTxt = ((match.innerText || match.textContent || match.value || '')).replace(/\s+/g, ' ').trim().toLowerCase();
                      var alreadySet = aliases.some(function(a) {
                        var al = a.toLowerCase();
                        return curTxt === al || curTxt.includes(' ' + al) || curTxt.startsWith(al + ' ');
                      });
                      if (alreadySet) return JSON.stringify({ status: 'already' });

                      var r = match.getBoundingClientRect();
                      var vv = window.visualViewport;
                      var ox = vv ? (vv.offsetLeft || 0) : 0;
                      var oy = vv ? (vv.offsetTop || 0) : 0;
                      var iw = (vv && vv.width > 0) ? vv.width : window.innerWidth;
                      var ih = (vv && vv.height > 0) ? vv.height : window.innerHeight;
                      var needsScroll = (r.top < 14 || r.bottom > ih - 14);
                      if (needsScroll) {
                        var deltaY = (r.top + r.height / 2) - (ih * 0.45);
                        window.scrollBy(0, deltaY);
                        if (window.scrollX) window.scrollTo(0, window.scrollY || 0);
                        r = match.getBoundingClientRect();
                      }
                      var cx = r.left + r.width / 2;
                      var cy = r.top + r.height / 2;
                      var topEl = (cx > 0 && cy > 0 && cx < iw && cy < ih) ? document.elementFromPoint(cx, cy) : null;
                      var unobstructed = !topEl || topEl === match || match.contains(topEl) || topEl.contains(match);
                      var opts = { bubbles: true, cancelable: true, composed: true, view: window, clientX: cx, clientY: cy, button: 0 };
                      if (match.focus) { try { match.focus({ preventScroll: true }); } catch(e) { match.focus(); } }
                      try { match.dispatchEvent(new PointerEvent('pointerdown', Object.assign({ pointerId: 1, pointerType: 'touch', isPrimary: true }, opts))); } catch(e) {}
                      match.dispatchEvent(new MouseEvent('mousedown', opts));
                      try { match.dispatchEvent(new PointerEvent('pointerup', Object.assign({ pointerId: 1, pointerType: 'touch', isPrimary: true }, opts))); } catch(e) {}
                      match.dispatchEvent(new MouseEvent('mouseup', opts));
                      match.click();
                      return JSON.stringify({
                        status: 'opened',
                        needsScroll: needsScroll,
                        unobstructed: unobstructed,
                        cx: cx - ox,
                        cy: cy - oy,
                        iw: iw,
                        ih: ih
                      });
                    })();
                    """.trimIndent()
                ) ?: break

                val status = triggerInfo.optString("status")
                if (status == "already" || status == "not_found") break

                if (triggerInfo.optBoolean("needsScroll")) {
                    waitTick(110L)
                } else {
                    waitTick(150L)
                }

                // Verify a listbox/menu actually opened; if not, tap using native coordinates
                val hasOpenMenu = evalJsString(
                    """
                    (function() {
                      var menus = Array.from(document.querySelectorAll('[role="listbox"], [role="menu"], [role="option"], [role="menuitem"]'));
                      var anyVis = menus.some(function(m) {
                        var st = window.getComputedStyle(m);
                        var r = m.getBoundingClientRect();
                        return st.display !== 'none' && st.visibility !== 'hidden' && r.width > 16 && r.height > 14;
                      });
                      return anyVis ? 'open' : 'closed';
                    })();
                    """.trimIndent()
                )
                if (hasOpenMenu != "open") {
                    val cx = triggerInfo.optDouble("cx", -1.0)
                    val cy = triggerInfo.optDouble("cy", -1.0)
                    val iw = triggerInfo.optDouble("iw", 0.0)
                    val ih = triggerInfo.optDouble("ih", 0.0)
                    if (cx > 0 && cy > 0 && iw > 0 && ih > 0) {
                        tapWebViewAtCssPoint(cx, cy, iw, ih)
                        waitTick(180L)
                    }
                }

                // Locate option inside visible listbox/menu with strict bounding-box & viewport verification
                val optClickInfo = evalJsJson(
                    """
                    (function() {
                      var aliases = $aliasesJson;
                      var queryDeep = function(sel) {
                        var out = [];
                        var visit = function(root) {
                          if (!root || typeof root.querySelectorAll !== 'function') return;
                          try { out.push.apply(out, Array.from(root.querySelectorAll(sel))); } catch(e) {}
                          var all = root.querySelectorAll('*');
                          for (var i = 0; i < all.length; i++) {
                            if (all[i] && all[i].shadowRoot) visit(all[i].shadowRoot);
                          }
                        };
                        visit(document);
                        return out;
                      };
                      var isVisibleItem = function(n) {
                        if (!n || !n.isConnected || n.disabled || n.getAttribute('aria-disabled') === 'true') return false;
                        if (n.closest && n.closest('[aria-hidden="true"], [inert]')) return false;
                        if (n.getClientRects && n.getClientRects().length === 0) return false;
                        var cur = n;
                        while (cur && cur.nodeType === 1 && cur.tagName !== 'BODY') {
                          var st = window.getComputedStyle(cur);
                          if (st.display === 'none' || st.visibility === 'hidden' || st.visibility === 'collapse' || st.opacity === '0' || st.pointerEvents === 'none') return false;
                          cur = cur.parentElement;
                        }
                        var r = n.getBoundingClientRect();
                        return r && r.width >= 20 && r.height >= 16 && r.height <= 110;
                      };
                      var menus = queryDeep('[role="listbox"], [role="menu"]').filter(function(m) {
                        var r = m.getBoundingClientRect();
                        return r && r.width > 20 && r.height > 20 && window.getComputedStyle(m).display !== 'none';
                      });
                      var scopeNodes = function(sel) {
                        if (menus.length > 0) {
                          var scoped = [];
                          menus.forEach(function(m) {
                            scoped.push.apply(scoped, Array.from(m.querySelectorAll(sel)));
                          });
                          if (scoped.length > 0) return scoped;
                        }
                        return queryDeep(sel);
                      };
                      var primaryOpts = scopeNodes('[role="option"], [role="menuitem"], option, li, button').filter(isVisibleItem);
                      var matchesAlias = function(node, exactOnly) {
                        var t = (node.innerText || node.textContent || '').replace(/\s+/g, ' ').trim().toLowerCase();
                        if (!t || t.length > 32) return false;
                        return aliases.some(function(a) {
                          var al = a.toLowerCase();
                          if (t === al) return true;
                          return !exactOnly && (t.startsWith(al + ' ') || t === al);
                        });
                      };
                      var item = primaryOpts.find(function(o) { return matchesAlias(o, true); })
                        || primaryOpts.find(function(o) { return matchesAlias(o, false); });
                      if (!item) {
                        // Leaf-node fallback inside open menus only (prevents miss-clicking large dialog/div wrappers)
                        var leafNodes = scopeNodes('div, span').filter(function(n) {
                          return n.children.length <= 2 && isVisibleItem(n);
                        });
                        item = leafNodes.find(function(o) { return matchesAlias(o, true); });
                      }
                      if (!item) return JSON.stringify({ clicked: false });

                      var target = (item.closest && item.closest('[role="option"], [role="menuitem"], li, button')) || item;
                      var vv = window.visualViewport;
                      var ox = vv ? (vv.offsetLeft || 0) : 0;
                      var oy = vv ? (vv.offsetTop || 0) : 0;
                      var iw = (vv && vv.width > 0) ? vv.width : window.innerWidth;
                      var ih = (vv && vv.height > 0) ? vv.height : window.innerHeight;
                      var r = target.getBoundingClientRect();
                      if (r.top < 14 || r.bottom > ih - 14) {
                        var deltaY2 = (r.top + r.height / 2) - (ih * 0.45);
                        var sc = target.parentElement;
                        var didSc = false;
                        while (sc && sc !== document.body) {
                          var cs = window.getComputedStyle(sc);
                          if (cs && (cs.overflowY === 'auto' || cs.overflowY === 'scroll') && sc.scrollHeight > sc.clientHeight + 4) {
                            sc.scrollTop += deltaY2;
                            didSc = true;
                            break;
                          }
                          sc = sc.parentElement;
                        }
                        if (!didSc) window.scrollBy(0, deltaY2);
                        if (window.scrollX) window.scrollTo(0, window.scrollY || 0);
                        r = target.getBoundingClientRect();
                      }
                      if (r.width < 12 || r.height < 12 || r.bottom <= 0 || r.top >= ih) {
                        return JSON.stringify({ clicked: false, reason: 'offscreen' });
                      }
                      var cx = r.left + r.width / 2;
                      var cy = r.top + r.height / 2;
                      var topEl = (cx > 0 && cy > 0 && cx < iw && cy < ih) ? document.elementFromPoint(cx, cy) : null;
                      var unobstructed = !topEl || topEl === target || target.contains(topEl) || topEl.contains(target);
                      var opts = { bubbles: true, cancelable: true, composed: true, view: window, clientX: cx, clientY: cy, button: 0 };
                      try { target.dispatchEvent(new PointerEvent('pointerdown', Object.assign({ pointerId: 1, pointerType: 'touch', isPrimary: true }, opts))); } catch(e) {}
                      target.dispatchEvent(new MouseEvent('mousedown', opts));
                      try { target.dispatchEvent(new PointerEvent('pointerup', Object.assign({ pointerId: 1, pointerType: 'touch', isPrimary: true }, opts))); } catch(e) {}
                      target.dispatchEvent(new MouseEvent('mouseup', opts));
                      target.click();
                      return JSON.stringify({
                        clicked: true,
                        unobstructed: unobstructed,
                        cx: cx - ox,
                        cy: cy - oy,
                        iw: iw,
                        ih: ih
                      });
                    })();
                    """.trimIndent()
                )
                waitTick(110L)
                if (optClickInfo?.optBoolean("clicked") == true && !optClickInfo.optBoolean("unobstructed", true)) {
                    val cx = optClickInfo.optDouble("cx", -1.0)
                    val cy = optClickInfo.optDouble("cy", -1.0)
                    val iw = optClickInfo.optDouble("iw", 0.0)
                    val ih = optClickInfo.optDouble("ih", 0.0)
                    if (cx > 0 && cy > 0 && iw > 0 && ih > 0) {
                        tapWebViewAtCssPoint(cx, cy, iw, ih)
                        waitTick(120L)
                    }
                }

                // Verify selected value actually applied on the combobox before moving on
                val verified = evalJsString(
                    """
                    (function() {
                      var needle = ${JSONObject.quote(roleNeedle)};
                      var aliases = $aliasesJson;
                      var combos = Array.from(document.querySelectorAll('[role="combobox"], [aria-haspopup="listbox"], [aria-haspopup="menu"], select, button, [role="button"]'));
                      var match = combos.find(function(c) {
                        var lbl = ((c.getAttribute('aria-label') || '') + ' ' + (c.innerText || '')).toLowerCase();
                        return lbl.includes(needle);
                      });
                      if (!match) return 'done';
                      var curTxt = ((match.innerText || match.textContent || match.value || '')).replace(/\s+/g, ' ').trim().toLowerCase();
                      var ok = aliases.some(function(a) {
                        var al = a.toLowerCase();
                        return curTxt === al || curTxt.includes(' ' + al) || curTxt.startsWith(al + ' ');
                      });
                      return ok ? 'done' : 'retry';
                    })();
                    """.trimIndent()
                )
                if (verified == "done") break
                if (attempt < 2) waitTick(140L)
            }
        }
    }

    private suspend fun isDetailsNameInputEmpty(): Boolean {
        val res = evalJsJson(
            """
            (function() {
              var queryDeep = function(sel) {
                var out = [];
                var visit = function(root) {
                  if (!root || typeof root.querySelectorAll !== 'function') return;
                  try { out.push.apply(out, Array.from(root.querySelectorAll(sel))); } catch(e) { return; }
                  var all = root.querySelectorAll('*');
                  for (var i = 0; i < all.length; i++) if (all[i] && all[i].shadowRoot) visit(all[i].shadowRoot);
                };
                visit(document);
                return out;
              };
              var isVisible = function(n) {
                if (!n) return false;
                var cur = n;
                while (cur && cur.nodeType === 1) {
                  var st = window.getComputedStyle(cur);
                  if (st.display === 'none' || st.visibility === 'hidden' || st.opacity === '0') return false;
                  cur = cur.parentElement;
                }
                var r = n.getBoundingClientRect();
                return r.width > 12 && r.height > 8;
              };
              var body = ((document.body && document.body.innerText) || '').toLowerCase();
              var isDetails = body.includes('edit your meta ai details') || body.includes('name (optional)');
              if (!isDetails) return JSON.stringify({ isDetails: false, empty: false });
              var inputs = queryDeep('input:not([type="hidden"]):not([type="password"]):not([type="checkbox"]):not([type="radio"]):not([type="submit"]):not([type="button"])')
                .filter(function(i) { return isVisible(i) && !i.disabled && !i.readOnly; });
              var anyEmpty = inputs.some(function(i) { return !String(i.value || '').trim(); });
              return JSON.stringify({ isDetails: true, empty: anyEmpty });
            })();
            """.trimIndent()
        ) ?: return false
        return res.optBoolean("isDetails") && res.optBoolean("empty")
    }

    private suspend fun fillDetailsNameAndReadUsername(displayName: String): String {
        val nameQuoted = JSONObject.quote(displayName)
        var lastUsername = ""

        repeat(5) { attempt ->
            checkNotStopped()
            val res = evalJsJson(
                """
                (function() {
                  var val = $nameQuoted;
                  var queryDeep = function(sel) {
                    var out = [];
                    var visit = function(root) {
                      if (!root || typeof root.querySelectorAll !== 'function') return;
                      try { out.push.apply(out, Array.from(root.querySelectorAll(sel))); } catch(e) { return; }
                      var all = root.querySelectorAll('*');
                      for (var i = 0; i < all.length; i++) if (all[i] && all[i].shadowRoot) visit(all[i].shadowRoot);
                    };
                    visit(document);
                    return out;
                  };
                  var isVisible = function(n) {
                    if (!n) return false;
                    var cur = n;
                    while (cur && cur.nodeType === 1) {
                      var st = window.getComputedStyle(cur);
                      if (st.display === 'none' || st.visibility === 'hidden' || st.opacity === '0') return false;
                      cur = cur.parentElement;
                    }
                    var r = n.getBoundingClientRect();
                    return r.width > 12 && r.height > 8;
                  };
                  var getMeta = function(i) {
                    var parts = [
                      i.name || '',
                      i.id || '',
                      i.placeholder || '',
                      i.getAttribute('aria-label') || '',
                      i.getAttribute('autocomplete') || ''
                    ];
                    var labelledBy = i.getAttribute('aria-labelledby');
                    if (labelledBy) {
                      labelledBy.split(/\s+/).forEach(function(lid) {
                        var le = document.getElementById(lid);
                        if (le) parts.push(le.innerText || le.textContent || '');
                      });
                    }
                    if (i.id) {
                      try {
                        var forLbl = document.querySelector('label[for="' + CSS.escape(i.id) + '"]');
                        if (forLbl) parts.push(forLbl.innerText || forLbl.textContent || '');
                      } catch(e) {}
                    }
                    var wrapLbl = i.closest && i.closest('label');
                    if (wrapLbl) parts.push(wrapLbl.innerText || wrapLbl.textContent || '');
                    var p = i.parentElement;
                    for (var depth = 0; depth < 3 && p; depth++) {
                      var nestedInputs = p.querySelectorAll ? p.querySelectorAll('input').length : 99;
                      if (nestedInputs <= 1) {
                        parts.push(p.innerText || p.textContent || '');
                      }
                      p = p.parentElement;
                    }
                    return parts.join(' ').replace(/\s+/g, ' ').toLowerCase();
                  };

                  var inputs = queryDeep('input:not([type="hidden"]):not([type="password"]):not([type="checkbox"]):not([type="radio"]):not([type="submit"]):not([type="button"])')
                    .filter(isVisible);

                  var uInput = inputs.find(function(i) {
                    var m = getMeta(i);
                    return m.includes('username');
                  }) || (inputs.length >= 2 && String(inputs[0].value || '').trim().length > 0 ? inputs[0] : null);

                  var username = uInput ? String(uInput.value || '').trim() : '';

                  var nInput = inputs.find(function(i) {
                    if (i === uInput || i.disabled || i.readOnly) return false;
                    var m = getMeta(i);
                    return m.includes('name (optional)') || (m.includes('name') && !m.includes('username'));
                  });
                  if (!nInput) {
                    nInput = inputs.find(function(i) {
                      if (i === uInput || i.disabled || i.readOnly) return false;
                      var m = getMeta(i);
                      return m.includes('optional');
                    });
                  }
                  if (!nInput) {
                    nInput = inputs.find(function(i) {
                      return i !== uInput && !i.disabled && !i.readOnly;
                    });
                  }

                  if (!nInput) {
                    return JSON.stringify({ username: username, nameFound: false, retained: false, inputCount: inputs.length });
                  }

                  $JS_SCROLL_IF_NEEDED
                  scrollIfOffscreen(nInput);
                  safeFocusNoScroll(nInput);
                  try { if (nInput._valueTracker && nInput._valueTracker.setValue) nInput._valueTracker.setValue('__reset__'); } catch(e) {}
                  var setter = (Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value') || {}).set;
                  if (setter) setter.call(nInput, val); else nInput.value = val;
                  try {
                    nInput.dispatchEvent(new InputEvent('input', { bubbles: true, cancelable: true, composed: true, inputType: 'insertText', data: val }));
                  } catch(e) {
                    nInput.dispatchEvent(new Event('input', { bubbles: true }));
                  }
                  nInput.dispatchEvent(new Event('change', { bubbles: true }));
                  try { nInput.dispatchEvent(new Event('blur', { bubbles: true })); } catch(e) {}

                  return JSON.stringify({
                    username: username,
                    nameFound: true,
                    value: String(nInput.value || ''),
                    inputCount: inputs.length
                  });
                })();
                """.trimIndent()
            )
            if (res != null) {
                val u = res.optString("username", "").trim()
                if (u.isNotEmpty()) lastUsername = u
                if (res.optBoolean("nameFound")) {
                    waitTick(180L)
                    val verified = evalJsJson(
                        """
                        (function() {
                          var val = $nameQuoted;
                          var queryDeep = function(sel) {
                            var out = [];
                            var visit = function(root) {
                              if (!root || typeof root.querySelectorAll !== 'function') return;
                              try { out.push.apply(out, Array.from(root.querySelectorAll(sel))); } catch(e) { return; }
                              var all = root.querySelectorAll('*');
                              for (var i = 0; i < all.length; i++) if (all[i] && all[i].shadowRoot) visit(all[i].shadowRoot);
                            };
                            visit(document);
                            return out;
                          };
                          var inputs = queryDeep('input:not([type="hidden"]):not([type="password"]):not([type="checkbox"]):not([type="radio"]):not([type="submit"]):not([type="button"])');
                          var matched = inputs.some(function(i) { return String(i.value || '').trim() === val.trim(); });
                          return JSON.stringify({ matched: matched });
                        })();
                        """.trimIndent()
                    )
                    if (verified?.optBoolean("matched") == true) {
                        return lastUsername.ifBlank { "meta_user" }
                    }
                }
            }
            if (attempt < 4) waitTick(180L)
        }
        throw IllegalStateException("Could not fill Name (Optional) field on Meta AI details page")
    }

    private suspend fun tapWebViewAtCssPoint(cx: Double, cy: Double, innerW: Double, innerH: Double) {
        var wv = webView ?: runCatching { awaitMountedWebView(2_000L) }.getOrNull() ?: return
        if (innerW <= 0.0 || innerH <= 0.0) return
        val jitterX = (Random.nextFloat() - 0.5f) * 2.2f
        val jitterY = (Random.nextFloat() - 0.5f) * 2.2f
        val touchPressure = 0.56f + Random.nextFloat() * 0.24f
        val touchMajorPx = 14f + Random.nextFloat() * 7f
        val touchMinorPx = touchMajorPx * (0.86f + Random.nextFloat() * 0.14f)
        var coords = withContext(Dispatchers.Main) {
            if (wv.width < 10 || wv.height < 10) return@withContext null
            wv.isFocusable = true
            wv.isFocusableInTouchMode = true
            if (!wv.hasFocus()) wv.requestFocus()
            val x = ((cx * (wv.width.toDouble() / innerW)).toFloat() + jitterX).coerceIn(2f, (wv.width - 2).toFloat())
            val y = ((cy * (wv.height.toDouble() / innerH)).toFloat() + jitterY).coerceIn(2f, (wv.height - 2).toFloat())
            x to y
        }
        if (coords == null) {
            delay(70)
            wv = webView ?: return
            coords = withContext(Dispatchers.Main) {
                if (wv.width < 10 || wv.height < 10) return@withContext null
                if (!wv.hasFocus()) wv.requestFocus()
                val x = ((cx * (wv.width.toDouble() / innerW)).toFloat() + jitterX).coerceIn(2f, (wv.width - 2).toFloat())
                val y = ((cy * (wv.height.toDouble() / innerH)).toFloat() + jitterY).coerceIn(2f, (wv.height - 2).toFloat())
                x to y
            } ?: return
        }
        val downTime = SystemClock.uptimeMillis()
        withContext(Dispatchers.Main) {
            val props = arrayOf(
                MotionEvent.PointerProperties().apply {
                    id = 0
                    toolType = MotionEvent.TOOL_TYPE_FINGER
                }
            )
            val pCoords = arrayOf(
                MotionEvent.PointerCoords().apply {
                    x = coords.first
                    y = coords.second
                    pressure = touchPressure
                    size = 0.72f
                    touchMajor = touchMajorPx
                    touchMinor = touchMinorPx
                }
            )
            val down = MotionEvent.obtain(
                downTime,
                downTime,
                MotionEvent.ACTION_DOWN,
                1,
                props,
                pCoords,
                0,
                0,
                1.0f,
                1.0f,
                0,
                0,
                InputDevice.SOURCE_TOUCHSCREEN,
                0
            )
            wv.dispatchTouchEvent(down)
            down.recycle()
        }
        delay(Random.nextLong(38L, 68L))
        withContext(Dispatchers.Main) {
            val upTime = SystemClock.uptimeMillis()
            val props = arrayOf(
                MotionEvent.PointerProperties().apply {
                    id = 0
                    toolType = MotionEvent.TOOL_TYPE_FINGER
                }
            )
            val pCoords = arrayOf(
                MotionEvent.PointerCoords().apply {
                    x = coords.first
                    y = coords.second
                    pressure = touchPressure
                    size = 0.72f
                    touchMajor = touchMajorPx
                    touchMinor = touchMinorPx
                }
            )
            val up = MotionEvent.obtain(
                downTime,
                upTime,
                MotionEvent.ACTION_UP,
                1,
                props,
                pCoords,
                0,
                0,
                1.0f,
                1.0f,
                0,
                0,
                InputDevice.SOURCE_TOUCHSCREEN,
                0
            )
            wv.dispatchTouchEvent(up)
            up.recycle()
        }
    }

    private suspend fun pressEnterOnWebView() {
        val wv = webView ?: return
        withContext(Dispatchers.Main) {
            wv.isFocusable = true
            wv.isFocusableInTouchMode = true
            wv.requestFocus()
            wv.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
            wv.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
        }
    }

    private suspend fun typeDigitsViaKeyEvents(digits: String) {
        val wv = webView ?: return
        withContext(Dispatchers.Main) {
            wv.isFocusable = true
            wv.isFocusableInTouchMode = true
            wv.requestFocus()
        }
        delay(60)
        for (ch in digits) {
            checkNotStopped()
            val keyCode = when (ch) {
                '0' -> KeyEvent.KEYCODE_0
                '1' -> KeyEvent.KEYCODE_1
                '2' -> KeyEvent.KEYCODE_2
                '3' -> KeyEvent.KEYCODE_3
                '4' -> KeyEvent.KEYCODE_4
                '5' -> KeyEvent.KEYCODE_5
                '6' -> KeyEvent.KEYCODE_6
                '7' -> KeyEvent.KEYCODE_7
                '8' -> KeyEvent.KEYCODE_8
                '9' -> KeyEvent.KEYCODE_9
                else -> continue
            }
            withContext(Dispatchers.Main) {
                wv.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
                wv.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
            }
            delay(40)
        }
    }

    private suspend fun fillOtpCode(code: String): Boolean {
        val codeQuoted = JSONObject.quote(code)
        repeat(4) { attempt ->
            checkNotStopped()
            val res = evalJsJson(
                """
                (function() {
                  var otp = $codeQuoted;
                  var bodyLower = ((document.body && document.body.innerText) || '').replace(/\s+/g, ' ').toLowerCase();
                  var queryDeep = function(sel) {
                    var out = [];
                    var visit = function(root) {
                      if (!root || typeof root.querySelectorAll !== 'function') return;
                      try { out.push.apply(out, Array.from(root.querySelectorAll(sel))); } catch(e) {}
                      var all = root.querySelectorAll('*');
                      for (var i = 0; i < all.length; i++) {
                        if (all[i] && all[i].shadowRoot) visit(all[i].shadowRoot);
                        if (all[i] && all[i].tagName === 'IFRAME') {
                          try { if (all[i].contentDocument) visit(all[i].contentDocument); } catch(e) {}
                        }
                      }
                    };
                    visit(document);
                    return out;
                  };
                  var isRendered = function(n) {
                    if (!n || !n.isConnected) return false;
                    if (n.closest && n.closest('[aria-hidden="true"], [inert]')) return false;
                    var cur = n;
                    while (cur && cur.nodeType === 1) {
                      var st = window.getComputedStyle(cur);
                      if (st.display === 'none' || st.visibility === 'hidden' || parseFloat(st.opacity || '1') < 0.05) return false;
                      cur = cur.parentElement;
                    }
                    var r = n.getBoundingClientRect();
                    return r && r.width > 4 && r.height > 4;
                  };
                  var getFieldMeta = function(el) {
                    var labelTxt = '';
                    try {
                      if (el.id) {
                        var forLbl = document.querySelector('label[for="' + CSS.escape(el.id) + '"]');
                        if (forLbl) labelTxt += ' ' + (forLbl.innerText || forLbl.textContent || '');
                      }
                      var lbl = el.closest && el.closest('label');
                      if (lbl) labelTxt += ' ' + (lbl.innerText || lbl.textContent || '');
                      var wrap = el.parentElement;
                      if (wrap && !labelTxt.trim()) {
                        var wt = (wrap.innerText || wrap.textContent || '');
                        if (wt.length <= 60) labelTxt += ' ' + wt;
                      }
                    } catch(e) {}
                    return ((el.name || '') + ' ' + (el.id || '') + ' ' + (el.getAttribute('aria-label') || '') + ' ' + (el.placeholder || '') + ' ' + labelTxt).toLowerCase();
                  };
                  var uLower = (window.location.href || '').toLowerCase();
                  var isLoginContactInput = function(el) {
                    var tag = (el.tagName || '').toUpperCase();
                    if (tag === 'TEXTAREA' || el.isContentEditable) return true;
                    var t = (el.type || '').toLowerCase();
                    var ac = (el.getAttribute('autocomplete') || '').toLowerCase();
                    var im = (el.getAttribute('inputmode') || '').toLowerCase();
                    var role = (el.getAttribute('role') || '').toLowerCase();
                    var meta = getFieldMeta(el);
                    if (ac === 'one-time-code' || el.maxLength === 1 || el.maxLength === 6) return false;
                    if (meta.includes('code') || meta.includes('otp') || meta.includes('verification') || meta.includes('digit')) return false;
                    if (role === 'searchbox' || role === 'combobox') return true;
                    if (meta.includes('ask') || meta.includes('anything') || meta.includes('message') || meta.includes('prompt') || meta.includes('chat') || meta.includes('search') || meta.includes('imagine')) return true;
                    if (t === 'email' || t === 'tel' || ac === 'email' || ac === 'username' || ac === 'tel' || im === 'email') return true;
                    return meta.includes('mobile number') || meta.includes('phone') || meta.includes('email') || meta.includes('username') || meta.includes('contact');
                  };
                  $JS_SCROLL_IF_NEEDED
                  var setVal = function(el, val) {
                    safeFocusNoScroll(el);
                    var win = (el.ownerDocument && el.ownerDocument.defaultView) || window;
                    var setter = (Object.getOwnPropertyDescriptor(win.HTMLInputElement.prototype, 'value') || {}).set;
                    try { if (el._valueTracker && el._valueTracker.setValue) el._valueTracker.setValue('__reset__'); } catch(e) {}
                    try {
                      el.dispatchEvent(new win.InputEvent('beforeinput', { bubbles: true, cancelable: true, composed: true, inputType: 'insertText', data: val }));
                    } catch(e) {}
                    if (setter) setter.call(el, val); else el.value = val;
                    try {
                      el.dispatchEvent(new win.InputEvent('input', { bubbles: true, cancelable: true, composed: true, inputType: 'insertText', data: val }));
                    } catch(e) {
                      el.dispatchEvent(new win.Event('input', { bubbles: true }));
                    }
                    el.dispatchEvent(new win.Event('change', { bubbles: true }));
                    try { el.dispatchEvent(new win.Event('blur', { bubbles: true })); } catch(e) {}
                  };

                  var allInputs = queryDeep('input:not([type="hidden"]):not([type="password"]):not([type="checkbox"]):not([type="radio"]):not([type="submit"]):not([type="button"]):not([type="search"])')
                    .filter(function(el) { return isRendered(el) && !el.disabled && !el.readOnly && !isLoginContactInput(el); });

                  var singleChar = allInputs.filter(function(el) { return el.maxLength === 1 || el.getAttribute('maxlength') === '1'; });
                  var otpNamed = allInputs.filter(function(el) {
                    var ac = (el.getAttribute('autocomplete') || '').toLowerCase();
                    var im = (el.getAttribute('inputmode') || '').toLowerCase();
                    var meta = getFieldMeta(el);
                    return ac === 'one-time-code' || im === 'numeric' || el.maxLength === 6 || meta.includes('code') || meta.includes('otp') || meta.includes('verification') || meta.includes('digit');
                  });

                  var isOtpPrompt = bodyLower.includes('enter your code') ||
                    bodyLower.includes('enter code') ||
                    bodyLower.includes('confirmation code') ||
                    bodyLower.includes('6-digit code') ||
                    bodyLower.includes('get your code') ||
                    bodyLower.includes('authentication app') ||
                    bodyLower.includes('check your email') ||
                    bodyLower.includes('we sent a code') ||
                    bodyLower.includes('verify your email') ||
                    bodyLower.includes('security code');
                  var hasChatBarOrLogin = uLower.includes('meta.ai') && !uLower.includes('auth.meta.com') &&
                    (!!document.querySelector('textarea') || bodyLower.includes('ask anything') || bodyLower.includes('message meta ai') ||
                      Array.from(document.querySelectorAll('a, button, [role="button"]')).some(function(b) {
                        var t = (b.innerText || b.textContent || '').trim().toLowerCase();
                        return t === 'log in' || t === 'sign in';
                      }));
                  var hasNonEditContactPrompt = (bodyLower.includes('mobile number or email') && !bodyLower.includes('edit mobile number or email')) ||
                    bodyLower.includes('log in or create an account') ||
                    bodyLower.includes('log in with your meta account');
                  if (!isOtpPrompt && otpNamed.length === 0 && singleChar.length === 0 &&
                      (hasNonEditContactPrompt || hasChatBarOrLogin || uLower.includes('/checkpoints'))) {
                    return JSON.stringify({ ok: false, count: 0, mode: 'wrong_screen' });
                  }

                  var targetBoxes = singleChar.length >= otp.length
                    ? singleChar
                    : (allInputs.length >= otp.length ? allInputs : null);

                  if (targetBoxes && targetBoxes.length >= otp.length) {
                    scrollIfOffscreen(targetBoxes[0]);
                    for (var i = 0; i < otp.length; i++) setVal(targetBoxes[i], otp[i]);
                    var joined = targetBoxes.slice(0, otp.length).map(function(e) { return e.value || ''; }).join('');
                    return JSON.stringify({ ok: joined === otp, count: targetBoxes.length, mode: 'multi' });
                  }

                  var single = otpNamed[0] || allInputs[allInputs.length - 1] || allInputs[0];
                  if (single) {
                    scrollIfOffscreen(single);
                    safeFocusNoScroll(single);
                    var existing = String(single.value || '').trim();
                    if (existing && existing !== otp) {
                      setVal(single, '');
                    }
                    setVal(single, otp);
                    if (String(single.value || '').replace(/\s+/g, '') !== otp) {
                      try {
                        var dt = new DataTransfer();
                        dt.setData('text/plain', otp);
                        single.dispatchEvent(new ClipboardEvent('paste', { bubbles: true, cancelable: true, clipboardData: dt }));
                      } catch(e) {}
                    }
                    return JSON.stringify({ ok: String(single.value || '').replace(/\s+/g, '') === otp, count: allInputs.length, mode: 'single' });
                  }
                  return JSON.stringify({ ok: false, count: 0, mode: 'none' });
                })();
                """.trimIndent()
            )
            if (res?.optString("mode") == "wrong_screen") {
                return false
            }
            waitTick(80L)
            val confirmEnabled = evalJsJson(
                """
                (function() {
                  var queryDeep = function(sel) {
                    var out = [];
                    var visit = function(root) {
                      if (!root || typeof root.querySelectorAll !== 'function') return;
                      try { out.push.apply(out, Array.from(root.querySelectorAll(sel))); } catch(e) {}
                      var all = root.querySelectorAll('*');
                      for (var i = 0; i < all.length; i++) {
                        if (all[i] && all[i].shadowRoot) visit(all[i].shadowRoot);
                        if (all[i] && all[i].tagName === 'IFRAME') {
                          try { if (all[i].contentDocument) visit(all[i].contentDocument); } catch(e) {}
                        }
                      }
                    };
                    visit(document);
                    return out;
                  };
                  var isLoginContactInput = function(el) {
                    var tag = (el.tagName || '').toUpperCase();
                    if (tag === 'TEXTAREA' || el.isContentEditable) return true;
                    var t = (el.type || '').toLowerCase();
                    var ac = (el.getAttribute('autocomplete') || '').toLowerCase();
                    var im = (el.getAttribute('inputmode') || '').toLowerCase();
                    var meta = ((el.name || '') + ' ' + (el.id || '') + ' ' + (el.getAttribute('aria-label') || '') + ' ' + (el.placeholder || '')).toLowerCase();
                    if (ac === 'one-time-code' || el.maxLength === 1 || el.maxLength === 6) return false;
                    if (meta.includes('code') || meta.includes('otp') || meta.includes('verification') || meta.includes('digit')) return false;
                    if (meta.includes('ask') || meta.includes('anything') || meta.includes('message') || meta.includes('prompt') || meta.includes('chat') || meta.includes('search')) return true;
                    if (t === 'email' || t === 'tel' || ac === 'email' || ac === 'username' || ac === 'tel' || im === 'email') return true;
                    return meta.includes('mobile number') || meta.includes('phone') || meta.includes('email') || meta.includes('username') || meta.includes('contact');
                  };
                  var btns = queryDeep('button, [role="button"], input[type="submit"]');
                  var c = btns.find(function(b) {
                    var t = (b.innerText || b.textContent || b.value || '').trim().toLowerCase();
                    return t === 'confirm' || t === 'verify' || t === 'continue' || t === 'next' || t === 'done' || t === 'submit';
                  });
                  var inputs = queryDeep('input:not([type="hidden"]):not([type="password"]):not([type="checkbox"]):not([type="radio"]):not([type="submit"]):not([type="button"]):not([type="search"])')
                    .filter(function(el) { return !isLoginContactInput(el); });
                  var digits = inputs.map(function(i) { return (i.value || '').replace(/\s+/g, '').trim(); }).join('');
                  var enabled = c ? (!c.disabled && c.getAttribute('aria-disabled') !== 'true') : false;
                  return JSON.stringify({ digitsOk: digits.includes($codeQuoted), enabled: enabled });
                })();
                """.trimIndent()
            )
            if (res?.optBoolean("ok") == true &&
                confirmEnabled?.optBoolean("digitsOk") == true
            ) {
                if (confirmEnabled.optBoolean("enabled") || attempt >= 1) {
                    return true
                }
            }

            // Native Android KeyEvent typing fallback: only if a real OTP input exists
            val focusedOtpInput = evalJsString(
                """
                (function() {
                  var queryDeep = function(sel) {
                    var out = [];
                    var visit = function(root) {
                      if (!root || typeof root.querySelectorAll !== 'function') return;
                      try { out.push.apply(out, Array.from(root.querySelectorAll(sel))); } catch(e) {}
                      var all = root.querySelectorAll('*');
                      for (var i = 0; i < all.length; i++) {
                        if (all[i] && all[i].shadowRoot) visit(all[i].shadowRoot);
                        if (all[i] && all[i].tagName === 'IFRAME') {
                          try { if (all[i].contentDocument) visit(all[i].contentDocument); } catch(e) {}
                        }
                      }
                    };
                    visit(document);
                    return out;
                  };
                  var isRendered = function(n) {
                    if (!n || !n.isConnected) return false;
                    var cur = n;
                    while (cur && cur.nodeType === 1) {
                      var st = window.getComputedStyle(cur);
                      if (st.display === 'none' || st.visibility === 'hidden' || parseFloat(st.opacity || '1') < 0.05) return false;
                      cur = cur.parentElement;
                    }
                    var r = n.getBoundingClientRect();
                    return r && r.width > 4 && r.height > 4;
                  };
                  var isLoginContactInput = function(el) {
                    var tag = (el.tagName || '').toUpperCase();
                    if (tag === 'TEXTAREA' || el.isContentEditable) return true;
                    var t = (el.type || '').toLowerCase();
                    var ac = (el.getAttribute('autocomplete') || '').toLowerCase();
                    var im = (el.getAttribute('inputmode') || '').toLowerCase();
                    var meta = ((el.name || '') + ' ' + (el.id || '') + ' ' + (el.getAttribute('aria-label') || '') + ' ' + (el.placeholder || '')).toLowerCase();
                    if (ac === 'one-time-code' || el.maxLength === 1 || el.maxLength === 6) return false;
                    if (meta.includes('code') || meta.includes('otp') || meta.includes('verification') || meta.includes('digit')) return false;
                    if (meta.includes('ask') || meta.includes('anything') || meta.includes('message') || meta.includes('prompt') || meta.includes('chat') || meta.includes('search')) return true;
                    if (t === 'email' || t === 'tel' || ac === 'email' || ac === 'username' || ac === 'tel' || im === 'email') return true;
                    return meta.includes('mobile number') || meta.includes('phone') || meta.includes('email') || meta.includes('username') || meta.includes('contact');
                  };
                  var uLower2 = (window.location.href || '').toLowerCase();
                  var bLower2 = ((document.body && document.body.innerText) || '').replace(/\s+/g, ' ').toLowerCase();
                  if (uLower2.includes('meta.ai') && !uLower2.includes('auth.meta.com') && !bLower2.includes('enter your code') && !bLower2.includes('confirmation code') && !bLower2.includes('check your email')) {
                    return 'none';
                  }
                  var inputs = queryDeep('input:not([type="hidden"]):not([type="password"]):not([type="checkbox"]):not([type="radio"]):not([type="submit"]):not([type="button"]):not([type="search"])')
                    .filter(function(el) { return isRendered(el) && !el.disabled && !el.readOnly && !isLoginContactInput(el); });
                  if (inputs.length === 0) return 'none';
                  for (var i = 0; i < inputs.length; i++) {
                    try {
                      var win = (inputs[i].ownerDocument && inputs[i].ownerDocument.defaultView) || window;
                      var setter = (Object.getOwnPropertyDescriptor(win.HTMLInputElement.prototype, 'value') || {}).set;
                      if (setter) setter.call(inputs[i], ''); else inputs[i].value = '';
                      inputs[i].dispatchEvent(new win.Event('input', { bubbles: true }));
                    } catch(e) {}
                  }
                  var target = inputs.find(function(el) {
                    var ac = (el.getAttribute('autocomplete') || '').toLowerCase();
                    var im = (el.getAttribute('inputmode') || '').toLowerCase();
                    var meta = ((el.name || '') + ' ' + (el.getAttribute('aria-label') || '') + ' ' + (el.placeholder || '')).toLowerCase();
                    return ac === 'one-time-code' || im === 'numeric' || el.maxLength === 1 || el.maxLength === 6 || meta.includes('code') || meta.includes('otp');
                  }) || inputs[inputs.length - 1] || inputs[0];
                  if (target) {
                    $JS_SCROLL_IF_NEEDED
                    scrollIfOffscreen(target);
                    safeFocusNoScroll(target);
                    try { target.click(); } catch(e) {}
                    return 'focused';
                  }
                  return 'none';
                })();
                """.trimIndent()
            )
            if (focusedOtpInput == "focused") {
                typeDigitsViaKeyEvents(code)
                waitTick(200L)
            }

            val afterKeys = evalJsJson(
                """
                (function() {
                  var queryDeep = function(sel) {
                    var out = [];
                    var visit = function(root) {
                      if (!root || typeof root.querySelectorAll !== 'function') return;
                      try { out.push.apply(out, Array.from(root.querySelectorAll(sel))); } catch(e) {}
                      var all = root.querySelectorAll('*');
                      for (var i = 0; i < all.length; i++) {
                        if (all[i] && all[i].shadowRoot) visit(all[i].shadowRoot);
                        if (all[i] && all[i].tagName === 'IFRAME') {
                          try { if (all[i].contentDocument) visit(all[i].contentDocument); } catch(e) {}
                        }
                      }
                    };
                    visit(document);
                    return out;
                  };
                  var isLoginContactInput = function(el) {
                    var t = (el.type || '').toLowerCase();
                    var ac = (el.getAttribute('autocomplete') || '').toLowerCase();
                    var im = (el.getAttribute('inputmode') || '').toLowerCase();
                    var meta = ((el.name || '') + ' ' + (el.id || '') + ' ' + (el.getAttribute('aria-label') || '') + ' ' + (el.placeholder || '')).toLowerCase();
                    if (ac === 'one-time-code' || el.maxLength === 1 || el.maxLength === 6) return false;
                    if (meta.includes('code') || meta.includes('otp') || meta.includes('verification') || meta.includes('digit')) return false;
                    if (t === 'email' || t === 'tel' || ac === 'email' || ac === 'username' || ac === 'tel' || im === 'email') return true;
                    return meta.includes('mobile number') || meta.includes('phone') || meta.includes('email') || meta.includes('username') || meta.includes('contact');
                  };
                  var inputs = queryDeep('input:not([type="hidden"]):not([type="password"]):not([type="checkbox"]):not([type="radio"]):not([type="submit"]):not([type="button"]):not([type="search"])')
                    .filter(function(el) { return !isLoginContactInput(el); });
                  var digits = inputs.map(function(i) { return (i.value || '').replace(/\s+/g, '').trim(); }).join('');
                  var btns = queryDeep('button, [role="button"], input[type="submit"]');
                  var c = btns.find(function(b) {
                    var t = (b.innerText || b.textContent || b.value || '').trim().toLowerCase();
                    return t === 'confirm' || t === 'verify' || t === 'continue' || t === 'next' || t === 'done' || t === 'submit';
                  });
                  var enabled = c ? (!c.disabled && c.getAttribute('aria-disabled') !== 'true') : false;
                  return JSON.stringify({ digitsOk: digits.includes($codeQuoted), enabled: enabled });
                })();
                """.trimIndent()
            )
            if (afterKeys?.optBoolean("digitsOk") == true) {
                return true
            }
            if (attempt < 3) waitTick(160L)
        }
        return false
    }

    private suspend fun isSms2FaSelected(): Boolean {
        val res = evalJsJson(
            """
            (function() {
              var queryDeep = function(sel) {
                var out = [];
                var visit = function(root) {
                  if (!root || typeof root.querySelectorAll !== 'function') return;
                  try { out.push.apply(out, Array.from(root.querySelectorAll(sel))); } catch(e) {}
                  var all = root.querySelectorAll('*');
                  for (var i = 0; i < all.length; i++) if (all[i] && all[i].shadowRoot) visit(all[i].shadowRoot);
                };
                visit(document);
                return out;
              };
              var getText = function(n) {
                return ((n && (n.innerText || n.textContent)) || '').replace(/\s+/g, ' ').trim().toLowerCase();
              };
              var hasBothMethods = function(t) {
                return t.includes('authentication app') && (t.includes('text message') || t.includes('sms') || t.includes('whatsapp'));
              };
              var isRowVisible = function(n) {
                if (!n || !n.isConnected) return false;
                if (n.closest && n.closest('[aria-hidden="true"], [inert]')) return false;
                var cur = n;
                while (cur && cur.nodeType === 1) {
                  var st = window.getComputedStyle(cur);
                  if (st.display === 'none' || st.visibility === 'hidden' || st.opacity === '0') return false;
                  cur = cur.parentElement;
                }
                var r = n.getBoundingClientRect();
                return r && r.width > 12 && r.height > 8;
              };
              var getOptionRow = function(radio) {
                var cur = radio;
                var best = radio;
                for (var d = 0; d < 7 && cur && cur.parentElement && cur.parentElement.tagName !== 'BODY'; d++) {
                  var p = cur.parentElement;
                  var pt = getText(p);
                  if (hasBothMethods(pt) || pt.length > 420) break;
                  best = p;
                  cur = p;
                }
                return best;
              };
              var isRadioChecked = function(r, row) {
                if (!r) return false;
                if (r.checked === true || r.getAttribute('aria-checked') === 'true' || r.getAttribute('aria-selected') === 'true') return true;
                if (row && (row.getAttribute('aria-checked') === 'true' || row.getAttribute('aria-selected') === 'true')) return true;
                if (row && row.querySelector('input[type="radio"]:checked, [aria-checked="true"]')) return true;
                return false;
              };
              var radios = queryDeep('input[type="radio"], [role="radio"]');
              for (var i = 0; i < radios.length; i++) {
                var r = radios[i];
                var row = getOptionRow(r);
                if (!isRowVisible(row)) continue;
                var t = (getText(row) + ' ' + (r.getAttribute('aria-label') || '')).replace(/\s+/g, ' ').trim().toLowerCase();
                if ((t.includes('text message') || t.includes('sms') || t.includes('whatsapp')) && !t.includes('authentication app')) {
                  if (isRadioChecked(r, row)) return JSON.stringify({ selected: true });
                }
              }
              return JSON.stringify({ selected: false });
            })();
            """.trimIndent()
        )
        return res?.optBoolean("selected") == true
    }

    private suspend fun selectSms2FaOption(): JSONObject? {
        return evalJsJson(
            """
            (function() {
              var queryDeep = function(sel) {
                var out = [];
                var visit = function(root) {
                  if (!root || typeof root.querySelectorAll !== 'function') return;
                  try { out.push.apply(out, Array.from(root.querySelectorAll(sel))); } catch(e) {}
                  var all = root.querySelectorAll('*');
                  for (var i = 0; i < all.length; i++) if (all[i] && all[i].shadowRoot) visit(all[i].shadowRoot);
                };
                visit(document);
                return out;
              };
              var getText = function(n) {
                return ((n && (n.innerText || n.textContent)) || '').replace(/\s+/g, ' ').trim().toLowerCase();
              };
              var hasBothMethods = function(t) {
                return t.includes('authentication app') && (t.includes('text message') || t.includes('sms') || t.includes('whatsapp'));
              };
              var isVisibleBox = function(n) {
                if (!n || !n.isConnected) return false;
                if (n.closest && n.closest('[aria-hidden="true"], [inert]')) return false;
                var cur = n;
                while (cur && cur.nodeType === 1) {
                  var st = window.getComputedStyle(cur);
                  if (st.display === 'none' || st.visibility === 'hidden' || st.opacity === '0') return false;
                  cur = cur.parentElement;
                }
                var r = n.getBoundingClientRect();
                return r && r.width > 12 && r.height > 8;
              };
              var getOptionRow = function(el) {
                var cur = el;
                var best = el;
                for (var d = 0; d < 7 && cur && cur.parentElement && cur.parentElement.tagName !== 'BODY'; d++) {
                  var p = cur.parentElement;
                  var pt = getText(p);
                  if (hasBothMethods(pt) || pt.length > 420) break;
                  best = p;
                  cur = p;
                }
                return best;
              };
              var getCenter = function(el) {
                if (!el) return { cx: -1, cy: -1 };
                var r = el.getBoundingClientRect();
                if (!r || r.width < 2 || r.height < 2) return { cx: -1, cy: -1 };
                var vv = window.visualViewport;
                var ox = vv ? (vv.offsetLeft || 0) : 0;
                var oy = vv ? (vv.offsetTop || 0) : 0;
                return { cx: r.left + r.width / 2 - ox, cy: r.top + r.height / 2 - oy };
              };
              var fireClick = function(el) {
                if (!el) return { cx: -1, cy: -1 };
                var r = el.getBoundingClientRect();
                var vv = window.visualViewport;
                var ox = vv ? (vv.offsetLeft || 0) : 0;
                var oy = vv ? (vv.offsetTop || 0) : 0;
                var clientX = r.left + r.width / 2;
                var clientY = r.top + r.height / 2;
                var opts = { bubbles: true, cancelable: true, composed: true, view: window, clientX: clientX, clientY: clientY, button: 0 };
                try { el.dispatchEvent(new PointerEvent('pointerdown', Object.assign({ pointerId: 1, pointerType: 'touch', isPrimary: true }, opts))); } catch(e) {}
                el.dispatchEvent(new MouseEvent('mousedown', opts));
                try { el.dispatchEvent(new PointerEvent('pointerup', Object.assign({ pointerId: 1, pointerType: 'touch', isPrimary: true }, opts))); } catch(e) {}
                el.dispatchEvent(new MouseEvent('mouseup', opts));
                try { el.click(); } catch(e) {}
                return { cx: clientX - ox, cy: clientY - oy };
              };

              $JS_SCROLL_IF_NEEDED
              var vvRoot = window.visualViewport;
              var vpW = (vvRoot && vvRoot.width > 0) ? vvRoot.width : window.innerWidth;
              var vpH = (vvRoot && vvRoot.height > 0) ? vvRoot.height : window.innerHeight;
              var vpOx = vvRoot ? (vvRoot.offsetLeft || 0) : 0;
              var vpOy = vvRoot ? (vvRoot.offsetTop || 0) : 0;

              var allRadios = queryDeep('input[type="radio"], [role="radio"]');
              var visibleRadios = allRadios.filter(function(r) { return isVisibleBox(getOptionRow(r)); });
              var anyRadioOnPage = visibleRadios.length > 0;

              var smsRadios = visibleRadios.filter(function(r) {
                var row = getOptionRow(r);
                var t = (getText(row) + ' ' + (r.getAttribute('aria-label') || '')).replace(/\s+/g, ' ').trim().toLowerCase();
                return (t.includes('text message') || t.includes('sms') || t.includes('whatsapp')) && !t.includes('authentication app');
              });

              if (smsRadios.length > 0) {
                var targetRadio = smsRadios.find(function(r) { return r.tagName === 'INPUT'; }) || smsRadios[0];
                var row = getOptionRow(targetRadio);
                scrollIfOffscreen(row);
                var lbl = targetRadio.closest && targetRadio.closest('label');
                var rowPt = fireClick(row);
                if (lbl && lbl !== row) fireClick(lbl);
                var radioPt = { cx: -1, cy: -1 };
                for (var idx = 0; idx < smsRadios.length; idx++) {
                  var sr = smsRadios[idx];
                  var p = getCenter(sr);
                  if (p.cx > 0 && p.cy > 0) {
                    radioPt = p;
                    fireClick(sr);
                  } else {
                    try { sr.click(); } catch(e) {}
                  }
                }
                if (rowPt.cx <= 0 || rowPt.cy <= 0) {
                  var rr = row.getBoundingClientRect();
                  rowPt = { cx: rr.left + rr.width / 2 - vpOx, cy: rr.top + rr.height / 2 - vpOy };
                }
                var isChecked = smsRadios.some(function(r) {
                  return r.checked === true || r.getAttribute('aria-checked') === 'true' || r.getAttribute('aria-selected') === 'true';
                }) || row.getAttribute('aria-checked') === 'true' || !!row.querySelector('input[type="radio"]:checked, [aria-checked="true"]');
                return JSON.stringify({
                  clicked: true,
                  hasRadio: true,
                  anyRadioOnPage: true,
                  selected: isChecked,
                  cx: rowPt.cx,
                  cy: rowPt.cy,
                  rcx: radioPt.cx,
                  rcy: radioPt.cy,
                  iw: vpW,
                  ih: vpH
                });
              }

              var nodes = queryDeep('label, [role="button"], [role="listitem"], [role="radio"], [tabindex="0"], a, span, div').filter(isVisibleBox);
              var matches = nodes.filter(function(n) {
                var t = getText(n);
                return (t.includes('text message (sms)') || t.includes('sms or whatsapp') || t.includes('text message')) && !t.includes('authentication app');
              }).sort(function(a, b) {
                return getText(a).length - getText(b).length;
              });
              if (matches.length > 0) {
                var target = matches[0].closest('label, [role="radio"], [role="button"], [role="listitem"], [tabindex="0"], a') || getOptionRow(matches[0]);
                var pt2 = fireClick(target);
                return JSON.stringify({
                  clicked: true,
                  hasRadio: false,
                  anyRadioOnPage: anyRadioOnPage,
                  selected: false,
                  cx: pt2.cx,
                  cy: pt2.cy,
                  rcx: pt2.cx,
                  rcy: pt2.cy,
                  iw: vpW,
                  ih: vpH
                });
              }
              return JSON.stringify({ clicked: false, hasRadio: false, anyRadioOnPage: anyRadioOnPage, selected: false });
            })();
            """.trimIndent()
        )
    }

    private suspend fun isAuthApp2FaSelected(): Boolean {
        val res = evalJsJson(
            """
            (function() {
              var queryDeep = function(sel) {
                var out = [];
                var visit = function(root) {
                  if (!root || typeof root.querySelectorAll !== 'function') return;
                  try { out.push.apply(out, Array.from(root.querySelectorAll(sel))); } catch(e) {}
                  var all = root.querySelectorAll('*');
                  for (var i = 0; i < all.length; i++) if (all[i] && all[i].shadowRoot) visit(all[i].shadowRoot);
                };
                visit(document);
                return out;
              };
              var getText = function(n) {
                return ((n && (n.innerText || n.textContent)) || '').replace(/\s+/g, ' ').trim().toLowerCase();
              };
              var hasBothMethods = function(t) {
                return t.includes('authentication app') && (t.includes('text message') || t.includes('sms') || t.includes('whatsapp'));
              };
              var isRowVisible = function(n) {
                if (!n || !n.isConnected) return false;
                if (n.closest && n.closest('[aria-hidden="true"], [inert]')) return false;
                var cur = n;
                while (cur && cur.nodeType === 1) {
                  var st = window.getComputedStyle(cur);
                  if (st.display === 'none' || st.visibility === 'hidden' || st.opacity === '0') return false;
                  cur = cur.parentElement;
                }
                var r = n.getBoundingClientRect();
                return r && r.width > 12 && r.height > 8;
              };
              var getOptionRow = function(radio) {
                var cur = radio;
                var best = radio;
                for (var d = 0; d < 7 && cur && cur.parentElement && cur.parentElement.tagName !== 'BODY'; d++) {
                  var p = cur.parentElement;
                  var pt = getText(p);
                  if (hasBothMethods(pt) || pt.length > 420) break;
                  best = p;
                  cur = p;
                }
                return best;
              };
              var radios = queryDeep('input[type="radio"], [role="radio"]');
              for (var i = 0; i < radios.length; i++) {
                var r = radios[i];
                var row = getOptionRow(r);
                if (!isRowVisible(row)) continue;
                var t = (getText(row) + ' ' + (r.getAttribute('aria-label') || '')).replace(/\s+/g, ' ').trim().toLowerCase();
                if (t.includes('authentication app') && !t.includes('text message') && !t.includes('sms') && !t.includes('whatsapp')) {
                  if (r.checked === true || r.getAttribute('aria-checked') === 'true' || r.getAttribute('aria-selected') === 'true' ||
                      row.getAttribute('aria-checked') === 'true' || !!row.querySelector('input[type="radio"]:checked, [aria-checked="true"]')) {
                    return JSON.stringify({ selected: true });
                  }
                }
              }
              return JSON.stringify({ selected: false });
            })();
            """.trimIndent()
        )
        return res?.optBoolean("selected") == true
    }

    private suspend fun selectAuthApp2FaOption(): Boolean {
        val res = evalJsJson(
            """
            (function() {
              var queryDeep = function(sel) {
                var out = [];
                var visit = function(root) {
                  if (!root || typeof root.querySelectorAll !== 'function') return;
                  try { out.push.apply(out, Array.from(root.querySelectorAll(sel))); } catch(e) {}
                  var all = root.querySelectorAll('*');
                  for (var i = 0; i < all.length; i++) if (all[i] && all[i].shadowRoot) visit(all[i].shadowRoot);
                };
                visit(document);
                return out;
              };
              var getText = function(n) {
                return ((n && (n.innerText || n.textContent)) || '').replace(/\s+/g, ' ').trim().toLowerCase();
              };
              var hasBothMethods = function(t) {
                return t.includes('authentication app') && (t.includes('text message') || t.includes('sms') || t.includes('whatsapp'));
              };
              var isVisibleBox = function(n) {
                if (!n || !n.isConnected) return false;
                if (n.closest && n.closest('[aria-hidden="true"], [inert]')) return false;
                var cur = n;
                while (cur && cur.nodeType === 1) {
                  var st = window.getComputedStyle(cur);
                  if (st.display === 'none' || st.visibility === 'hidden' || st.opacity === '0') return false;
                  cur = cur.parentElement;
                }
                var r = n.getBoundingClientRect();
                return r && r.width > 12 && r.height > 8;
              };
              var getOptionRow = function(el) {
                var cur = el;
                var best = el;
                for (var d = 0; d < 7 && cur && cur.parentElement && cur.parentElement.tagName !== 'BODY'; d++) {
                  var p = cur.parentElement;
                  var pt = getText(p);
                  if (hasBothMethods(pt) || pt.length > 420) break;
                  best = p;
                  cur = p;
                }
                return best;
              };
              var fireClick = function(el) {
                if (!el) return { cx: -1, cy: -1 };
                var r = el.getBoundingClientRect();
                var vv = window.visualViewport;
                var ox = vv ? (vv.offsetLeft || 0) : 0;
                var oy = vv ? (vv.offsetTop || 0) : 0;
                var clientX = r.left + r.width / 2;
                var clientY = r.top + r.height / 2;
                var opts = { bubbles: true, cancelable: true, composed: true, view: window, clientX: clientX, clientY: clientY, button: 0 };
                try { el.dispatchEvent(new PointerEvent('pointerdown', Object.assign({ pointerId: 1, pointerType: 'touch', isPrimary: true }, opts))); } catch(e) {}
                el.dispatchEvent(new MouseEvent('mousedown', opts));
                try { el.dispatchEvent(new PointerEvent('pointerup', Object.assign({ pointerId: 1, pointerType: 'touch', isPrimary: true }, opts))); } catch(e) {}
                el.dispatchEvent(new MouseEvent('mouseup', opts));
                try { el.click(); } catch(e) {}
                return { cx: clientX - ox, cy: clientY - oy };
              };

              $JS_SCROLL_IF_NEEDED
              var vvRoot = window.visualViewport;
              var vpW = (vvRoot && vvRoot.width > 0) ? vvRoot.width : window.innerWidth;
              var vpH = (vvRoot && vvRoot.height > 0) ? vvRoot.height : window.innerHeight;

              var radios = queryDeep('input[type="radio"], [role="radio"]').filter(function(r) { return isVisibleBox(getOptionRow(r)); });
              var authRadios = radios.filter(function(r) {
                var row = getOptionRow(r);
                var t = (getText(row) + ' ' + (r.getAttribute('aria-label') || '')).replace(/\s+/g, ' ').trim().toLowerCase();
                return t.includes('authentication app') && !t.includes('text message') && !t.includes('sms') && !t.includes('whatsapp');
              });

              if (authRadios.length > 0) {
                var targetRadio = authRadios.find(function(r) { return r.tagName === 'INPUT'; }) || authRadios[0];
                var row = getOptionRow(targetRadio);
                scrollIfOffscreen(row);
                var pt = fireClick(row);
                for (var idx = 0; idx < authRadios.length; idx++) {
                  fireClick(authRadios[idx]);
                }
                var selected = authRadios.some(function(r) {
                  return r.checked === true || r.getAttribute('aria-checked') === 'true' || r.getAttribute('aria-selected') === 'true';
                }) || row.getAttribute('aria-checked') === 'true';
                return JSON.stringify({ clicked: true, selected: selected, cx: pt.cx, cy: pt.cy, iw: vpW, ih: vpH });
              }

              var nodes = queryDeep('label, [role="button"], [role="listitem"], [tabindex="0"], a, span, div').filter(isVisibleBox);
              var matches = nodes.filter(function(n) {
                var t = getText(n);
                return t.includes('authentication app') && !t.includes('text message') && !t.includes('sms') && !t.includes('whatsapp');
              }).sort(function(a, b) {
                return getText(a).length - getText(b).length;
              });
              if (matches.length > 0) {
                var target = matches[0].closest('label, [role="radio"], [role="button"], [role="listitem"], [tabindex="0"], a') || getOptionRow(matches[0]);
                scrollIfOffscreen(target);
                var pt2 = fireClick(target);
                return JSON.stringify({ clicked: true, selected: true, cx: pt2.cx, cy: pt2.cy, iw: vpW, ih: vpH });
              }
              return JSON.stringify({ clicked: false, selected: false });
            })();
            """.trimIndent()
        )
        if (res?.optBoolean("clicked") == true) {
            val cx = res.optDouble("cx", -1.0)
            val cy = res.optDouble("cy", -1.0)
            val iw = res.optDouble("iw", 0.0)
            val ih = res.optDouble("ih", 0.0)
            waitTick(90L)
            if (!isAuthApp2FaSelected() && cx > 0 && cy > 0 && iw > 0 && ih > 0) {
                tapWebViewAtCssPoint(cx, cy, iw, ih)
                waitTick(110L)
            }
            return true
        }
        return false
    }

    private suspend fun goBackFromAuthAppQrScreen(onLog: (String, Boolean) -> Unit): Boolean {
        val qrTargets = listOf(
            "Scan this barcode/QR code",
            "barcode/QR code",
            "Scan this QR code",
            "Copy key",
            "We recommend downloading Duo Mobile",
            "Set up via third-party app",
            "Instructions for setup",
            "Connect device",
            "Get your code from your authentication app"
        )
        val methodOrNextTargets = listOf(
            "Text message (SMS) or WhatsApp",
            "Text message (SMS)",
            "SMS or WhatsApp",
            "Choose how you want to receive your notification",
            "Get started",
            "input[type=\"tel\"]"
        )

        suspend fun leftQrScreen(): Boolean {
            if (waitForElement(methodOrNextTargets, 180L) != null) return true
            return waitForElement(qrTargets, 160L) == null
        }

        // Stage 1: Labeled Back button (JS click + native tap if still on QR screen)
        val labeledBack = runCatching {
            clickElement(
                listOf(
                    "[aria-label*=\"Back\" i]",
                    "[aria-label*=\"Previous\" i]",
                    "[title*=\"Back\" i]",
                    "Back"
                ),
                900L
            )
        }.getOrNull()
        if (labeledBack != null) {
            waitTick(450L)
            if (leftQrScreen()) return true
            val cx = labeledBack.optDouble("cx", -1.0)
            val cy = labeledBack.optDouble("cy", -1.0)
            val iw = labeledBack.optDouble("iw", 0.0)
            val ih = labeledBack.optDouble("ih", 0.0)
            if (cx > 0 && cy > 0 && iw > 0 && ih > 0) {
                tapWebViewAtCssPoint(cx, cy, iw, ih)
                waitTick(550L)
                if (leftQrScreen()) return true
            }
        }

        // Stage 2: Unlabeled top-left '<' icon inside modal dialog or page header
        val topLeftBtn = evalJsJson(
            """
            (function() {
              var queryDeep = function(sel) {
                var out = [];
                var visit = function(root) {
                  if (!root || typeof root.querySelectorAll !== 'function') return;
                  try { out.push.apply(out, Array.from(root.querySelectorAll(sel))); } catch(e) {}
                  var all = root.querySelectorAll('*');
                  for (var i = 0; i < all.length; i++) if (all[i] && all[i].shadowRoot) visit(all[i].shadowRoot);
                };
                visit(document);
                return out;
              };
              var isVisible = function(n) {
                if (!n || !n.isConnected) return false;
                if (n.closest && n.closest('[aria-hidden="true"], [inert]')) return false;
                var cur = n;
                while (cur && cur.nodeType === 1) {
                  var st = window.getComputedStyle(cur);
                  if (st.display === 'none' || st.visibility === 'hidden' || st.opacity === '0') return false;
                  cur = cur.parentElement;
                }
                var r = n.getBoundingClientRect();
                return r && r.width >= 14 && r.width <= 96 && r.height >= 14 && r.height <= 96;
              };
              var dialogs = queryDeep('[role="dialog"]').filter(function(d) {
                var r = d.getBoundingClientRect();
                return r && r.width > 120 && r.height > 120;
              });
              var dlgRect = dialogs.length > 0 ? dialogs[dialogs.length - 1].getBoundingClientRect() : null;
              var btns = queryDeep('button, [role="button"], a, [tabindex="0"]').filter(isVisible);
              var cands = btns.filter(function(b) {
                if (b.disabled || b.getAttribute('aria-disabled') === 'true') return false;
                var lbl = ((b.getAttribute('aria-label') || '') + ' ' + (b.innerText || b.textContent || '')).trim().toLowerCase();
                if (lbl.includes('close') || lbl.includes('dismiss') || lbl === 'x' || lbl === '×' || lbl === '✕') return false;
                if (lbl.includes('copy') || lbl.includes('enter code')) return false;
                var r = b.getBoundingClientRect();
                if (dlgRect) {
                  return r.left >= dlgRect.left - 8 &&
                         r.left <= dlgRect.left + dlgRect.width * 0.30 &&
                         r.top >= dlgRect.top - 8 &&
                         r.top <= dlgRect.top + 120;
                }
                return r.left >= 0 && r.left <= window.innerWidth * 0.30 && r.top >= 0 && r.top <= 240;
              }).sort(function(a, b) {
                var ra = a.getBoundingClientRect();
                var rb = b.getBoundingClientRect();
                return (ra.top + ra.left) - (rb.top + rb.left);
              });
              if (cands.length === 0) return JSON.stringify({ found: false });
              var target = cands[0];
              var r = target.getBoundingClientRect();
              var vv = window.visualViewport;
              var ox = vv ? (vv.offsetLeft || 0) : 0;
              var oy = vv ? (vv.offsetTop || 0) : 0;
              var iw = (vv && vv.width > 0) ? vv.width : window.innerWidth;
              var ih = (vv && vv.height > 0) ? vv.height : window.innerHeight;
              var clientX = r.left + r.width / 2;
              var clientY = r.top + r.height / 2;
              var opts = { bubbles: true, cancelable: true, composed: true, view: window, clientX: clientX, clientY: clientY, button: 0 };
              try { target.dispatchEvent(new PointerEvent('pointerdown', Object.assign({ pointerId: 1, pointerType: 'touch', isPrimary: true }, opts))); } catch(e) {}
              target.dispatchEvent(new MouseEvent('mousedown', opts));
              try { target.dispatchEvent(new PointerEvent('pointerup', Object.assign({ pointerId: 1, pointerType: 'touch', isPrimary: true }, opts))); } catch(e) {}
              target.dispatchEvent(new MouseEvent('mouseup', opts));
              try { target.click(); } catch(e) {}
              return JSON.stringify({ found: true, cx: clientX - ox, cy: clientY - oy, iw: iw, ih: ih });
            })();
            """.trimIndent()
        )
        if (topLeftBtn?.optBoolean("found") == true) {
            val cx = topLeftBtn.optDouble("cx", -1.0)
            val cy = topLeftBtn.optDouble("cy", -1.0)
            val iw = topLeftBtn.optDouble("iw", 0.0)
            val ih = topLeftBtn.optDouble("ih", 0.0)
            waitTick(350L)
            if (leftQrScreen()) return true
            if (cx > 0 && cy > 0 && iw > 0 && ih > 0) {
                tapWebViewAtCssPoint(cx, cy, iw, ih)
                waitTick(600L)
                if (leftQrScreen()) return true
            }
        }

        // Stage 3: WebView / browser history back
        var didWebBack = false
        withContext(Dispatchers.Main) {
            val wv = webView
            if (wv != null && wv.canGoBack()) {
                wv.goBack()
                didWebBack = true
            }
        }
        if (!didWebBack) {
            evalJs("(function(){ try { window.history.back(); } catch(e) {} return true; })();")
        }
        waitTick(750L)
        if (leftQrScreen()) return true

        // Stage 4: Direct reload of 2FA Accounts Center page
        onLog("Reloading 2FA page to exit Authenticator QR screen...", false)
        navigateAndWait("https://accountscenter.meta.com/password_and_security/two_factor", 650L)
        return leftQrScreen()
    }

    private suspend fun extract2FaSecretKeyFromDom(): String? {
        val rawCandidate = evalJsString(
            """
            (function() {
              var queryDeep = function(sel) {
                var out = [];
                var visit = function(root) {
                  if (!root || typeof root.querySelectorAll !== 'function') return;
                  try { out.push.apply(out, Array.from(root.querySelectorAll(sel))); } catch(e) {}
                  var all = root.querySelectorAll('*');
                  for (var i = 0; i < all.length; i++) {
                    if (all[i] && all[i].shadowRoot) visit(all[i].shadowRoot);
                    if (all[i] && all[i].tagName === 'IFRAME') {
                      try { if (all[i].contentDocument) visit(all[i].contentDocument); } catch(e) {}
                    }
                  }
                };
                visit(document);
                return out;
              };
              var isVisible = function(n) {
                if (!n) return false;
                var cur = n;
                while (cur && cur.nodeType === 1) {
                  var st = window.getComputedStyle(cur);
                  if (st.display === 'none' || st.visibility === 'hidden' || st.opacity === '0') return false;
                  cur = cur.parentElement;
                }
                return true;
              };
              var isButtonLike = function(n) {
                return !!(n && n.closest && n.closest('button, a, [role="button"]'));
              };
              var extractFromStr = function(str, strictToken) {
                if (!str) return null;
                var raw = String(str).replace(/\u00A0/g, ' ');
                var otpMatch = raw.match(/[?&]secret=([A-Za-z2-7=]{16,128})/i);
                if (otpMatch && otpMatch[1]) return otpMatch[1].toUpperCase();

                var best = null;
                var consider = function(cand) {
                  if (!cand) return;
                  var up = String(cand).replace(/[^A-Za-z2-7]/g, '').toUpperCase();
                  if (up.length < 16) return;
                  if (!best || up.length > best.length) best = up;
                };

                // Collapse wrapped lines near setup key (e.g. 32-char key split across 2 rows)
                var collapsed = raw.replace(/copy\s*(?:setup\s*)?key/gi, ' ').replace(/\r?\n+/g, ' ');
                var upperGrouped = collapsed.match(/[A-Z2-7]{4}(?:[ \t-]+[A-Z2-7]{4}){3,15}/g);
                if (upperGrouped) {
                  for (var gi = 0; gi < upperGrouped.length; gi++) {
                    var gUp = upperGrouped[gi].replace(/[^A-Z2-7]/g, '');
                    if (!strictToken || /[2-7]/.test(gUp) || gUp.length >= 24) {
                      consider(upperGrouped[gi]);
                    }
                  }
                }
                if (!strictToken) {
                  var anyGrouped = collapsed.match(/[A-Za-z2-7]{4}(?:[ \t-]+[A-Za-z2-7]{4}){3,15}/g);
                  if (anyGrouped) {
                    for (var ai = 0; ai < anyGrouped.length; ai++) {
                      var aUp = anyGrouped[ai].replace(/[^A-Za-z2-7]/g, '').toUpperCase();
                      if (/[2-7]/.test(aUp) || anyGrouped[ai] === anyGrouped[ai].toUpperCase()) {
                        consider(anyGrouped[ai]);
                      }
                    }
                  }
                }
                if (best) return best;

                var lines = raw.split(/\r?\n/);
                for (var li = 0; li < lines.length; li++) {
                  var line = lines[li].trim();
                  if (!line) continue;
                  var low = line.toLowerCase();
                  if (low === 'copy' || low === 'copy key' || low.includes('copy key')) {
                    line = line.replace(/copy\s*(?:setup\s*)?key/gi, '').trim();
                  }
                  if (!line) continue;
                  var grouped = line.match(/\b([A-Z2-7]{4}(?:[ \t-]+[A-Z2-7]{4}){3,15})\b/);
                  if (grouped && grouped[1]) consider(grouped[1]);
                  var compact = line.match(/\b([A-Z2-7]{16,64})\b/);
                  if (compact && compact[1]) {
                    if (!strictToken || /[2-7]/.test(compact[1]) || compact[1].length >= 24) {
                      consider(compact[1]);
                    }
                  } else if (!strictToken) {
                    var lowerCompact = line.match(/\b([A-Za-z2-7]{16,64})\b/);
                    if (lowerCompact && lowerCompact[1] && /[2-7]/.test(lowerCompact[1])) {
                      consider(lowerCompact[1]);
                    }
                  }
                }
                return best;
              };

              var bestCandidate = null;
              var keepBest = function(cand) {
                if (!cand) return;
                var up = String(cand).replace(/[^A-Za-z2-7]/g, '').toUpperCase();
                if (up.length < 16) return;
                if (!bestCandidate || up.length > bestCandidate.length) bestCandidate = up;
              };

              // 1) otpauth links or attributes
              var otpNodes = queryDeep('a[href*="otpauth://"], [data-otpauth]');
              for (var i = 0; i < otpNodes.length; i++) {
                var raw = otpNodes[i].getAttribute('href') || otpNodes[i].getAttribute('data-otpauth') || '';
                keepBest(extractFromStr(raw, false));
              }
              if (bestCandidate) return bestCandidate;

              // 2) Inspect container around "Copy key" button AND capture clipboard write on Copy key tap
              var btns = queryDeep('button, [role="button"], a').filter(function(b) {
                if (!isVisible(b)) return false;
                var t = (b.innerText || b.textContent || b.getAttribute('aria-label') || '').replace(/\s+/g, ' ').trim().toLowerCase();
                return t === 'copy key' || t.includes('copy key') || t === 'copy setup key' || t === 'copy';
              });
              for (var b = 0; b < btns.length; b++) {
                var p = btns[b].parentElement;
                for (var d = 0; d < 5 && p; d++) {
                  var ins = p.querySelectorAll ? Array.from(p.querySelectorAll('input, textarea')) : [];
                  for (var k = 0; k < ins.length; k++) {
                    keepBest(extractFromStr(ins[k].value || '', false));
                  }
                  var leaves = p.querySelectorAll ? Array.from(p.querySelectorAll('code, pre, strong, b, span, div, p')) : [];
                  for (var l = 0; l < leaves.length; l++) {
                    if (isButtonLike(leaves[l])) continue;
                    var ltxt = (leaves[l].innerText || leaves[l].textContent || '').trim();
                    if (!ltxt || ltxt.length > 220) continue;
                    keepBest(extractFromStr(ltxt, false));
                  }
                  p = p.parentElement;
                }
              }

              // Intercept Copy key clipboard payload (gives exact full key Meta holds in state)
              if (btns.length > 0 && (!bestCandidate || bestCandidate.length < 24)) {
                var clipCaptured = null;
                var origWrite = null;
                var origExec = null;
                try {
                  if (navigator.clipboard && typeof navigator.clipboard.writeText === 'function') {
                    origWrite = navigator.clipboard.writeText;
                    try {
                      navigator.clipboard.writeText = function(txt) {
                        clipCaptured = String(txt || '');
                        return Promise.resolve();
                      };
                    } catch(e) {
                      try {
                        Object.defineProperty(navigator.clipboard, 'writeText', {
                          configurable: true,
                          value: function(txt) { clipCaptured = String(txt || ''); return Promise.resolve(); }
                        });
                      } catch(e2) {}
                    }
                  }
                  if (typeof document.execCommand === 'function') {
                    origExec = document.execCommand;
                    document.execCommand = function(cmd) {
                      if (String(cmd || '').toLowerCase() === 'copy') {
                        try {
                          var sel = window.getSelection ? String(window.getSelection() || '') : '';
                          if (sel) clipCaptured = sel;
                          var act = document.activeElement;
                          if (!clipCaptured && act && typeof act.value === 'string' && act.value) clipCaptured = act.value;
                        } catch(e) {}
                        return true;
                      }
                      return origExec.apply(document, arguments);
                    };
                  }
                  try { btns[0].click(); } catch(e) {}
                } finally {
                  try { if (navigator.clipboard && origWrite) navigator.clipboard.writeText = origWrite; } catch(e) {}
                  try { if (origExec) document.execCommand = origExec; } catch(e) {}
                }
                if (clipCaptured) {
                  keepBest(extractFromStr(clipCaptured, false));
                }
              }
              if (bestCandidate) return bestCandidate;

              // 3) All inputs, code/pre, and leaf text nodes (using raw textContent & skipping buttons)
              var fields = queryDeep('input, textarea, code, pre, strong, b, span, div, p').filter(function(n) {
                return isVisible(n) && !isButtonLike(n);
              });
              for (var f = 0; f < fields.length; f++) {
                var el = fields[f];
                if (el.tagName === 'INPUT' || el.tagName === 'TEXTAREA') {
                  keepBest(extractFromStr(el.value || '', true));
                  continue;
                }
                if (el.children && el.children.length > 10) continue;
                var txt = (el.innerText || el.textContent || '').trim();
                if (!txt || txt.length > 220) continue;
                keepBest(extractFromStr(txt, true));
              }
              if (bestCandidate) return bestCandidate;

              // 4) Full body text fallback
              var bodyTxt = (document.body && document.body.innerText) || '';
              keepBest(extractFromStr(bodyTxt, true));
              return bestCandidate;
            })();
            """.trimIndent()
        )?.takeIf { it.isNotBlank() && it != "null" } ?: return null

        val sanitized = TotpGenerator.sanitizeSecret(rawCandidate)
        return sanitized.takeIf { TotpGenerator.isValidBase32Secret(it) }
    }

    private suspend fun isConnectDeviceScreen(): Boolean {
        val res = evalJsJson(
            """
            (function() {
              var body = ((document.body && document.body.innerText) || '').replace(/\s+/g, ' ').trim().toLowerCase();
              var isConnect = body.includes('connect device') || body.includes('name this device') || body.includes('identify each device');
              var isOtp = body.includes('get your code') || body.includes('6-digit code generated');
              return JSON.stringify({ isConnect: isConnect && !isOtp });
            })();
            """.trimIndent()
        )
        return res?.optBoolean("isConnect") == true
    }

    private suspend fun handleConnectDeviceIfPresent(onLog: (String, Boolean) -> Unit): Boolean {
        if (!isConnectDeviceScreen()) return false
        val nameSelectors = listOf(
            "input[aria-label*=\"Name\" i]",
            "input[placeholder*=\"Name\" i]",
            "input[name*=\"name\" i]",
            "input[type=\"text\"]",
            "input:not([type])"
        )
        fillInput(nameSelectors, "Rs marketing")
        onLog("Entered Connect device name: Rs marketing", false)
        runCatching {
            clickElement(listOf("Next", "Continue", "Save", "button[type=\"submit\"]"), 1800L)
        }
        waitTick(450L)
        return true
    }

    private suspend fun ensureCountryCodeSelectedIfPresent(country: Country2Fa): Boolean {
        val dial = country.dialCode
        val searchTerm = country.searchTerm
        val code = country.code
        val state = evalJsJson(
            """
            (function() {
              var dial = ${JSONObject.quote(dial.lowercase())};
              var code = ${JSONObject.quote(code.lowercase())};
              var searchTerm = ${JSONObject.quote(searchTerm.lowercase())};
              var btns = Array.from(document.querySelectorAll('button, [role="button"], [role="combobox"], select, [aria-haspopup]'));
              var picker = btns.find(function(b) {
                var r = b.getBoundingClientRect();
                if (r.width <= 12 || r.height <= 8) return false;
                var txt = ((b.innerText || b.textContent || '') + ' ' + (b.getAttribute('aria-label') || '')).replace(/\s+/g, ' ').trim();
                return /\+\d{1,3}/.test(txt) || txt.toLowerCase().includes('country');
              });
              if (!picker) return JSON.stringify({ hasPicker: false, alreadyMatched: false });
              var pTxt = ((picker.innerText || picker.textContent || '') + ' ' + (picker.getAttribute('aria-label') || '')).toLowerCase();
              var matched = pTxt.includes(searchTerm) || (pTxt.includes(dial) && (dial !== '+1' && dial !== '+7' && dial !== '+44' && dial !== '+61' || pTxt.includes(code) || pTxt.includes(searchTerm)));
              if (!matched) {
                $JS_SCROLL_IF_NEEDED
                scrollIfOffscreen(picker);
                picker.click();
              }
              return JSON.stringify({ hasPicker: true, alreadyMatched: matched });
            })();
            """.trimIndent()
        ) ?: return false

        if (!state.optBoolean("hasPicker")) return false
        if (state.optBoolean("alreadyMatched")) return true

        waitTick(110L)
        // Type in country search box if present
        runCatching {
            val searchExists = waitForElement(listOf("input[type=\"search\"]", "input[placeholder*=\"Search\" i]", "input[aria-label*=\"Search\" i]"), 350L)
            if (searchExists != null) {
                fillInput(listOf("input[type=\"search\"]", "input[placeholder*=\"Search\" i]", "input[aria-label*=\"Search\" i]"), searchTerm)
                waitTick(90L)
            }
        }
        val picked = evalJsJson(
            """
            (function() {
              var term = ${JSONObject.quote(searchTerm.lowercase())};
              var dial = ${JSONObject.quote(dial.lowercase())};
              var items = Array.from(document.querySelectorAll('[role="option"], [role="menuitem"], [role="radio"], [role="button"], li, div, span'));
              var candidates = items.filter(function(el) {
                var r = el.getBoundingClientRect();
                if (r.width <= 16 || r.height <= 10 || r.height > 120) return false;
                var t = (el.innerText || el.textContent || '').replace(/\s+/g, ' ').trim().toLowerCase();
                return t.includes(term) && (t.includes(dial) || t.length < 48);
              }).sort(function(a, b) {
                var ta = (a.innerText || a.textContent || '').replace(/\s+/g, ' ').trim().toLowerCase();
                var tb = (b.innerText || b.textContent || '').replace(/\s+/g, ' ').trim().toLowerCase();
                var aExact = ta.startsWith(term) || ta.includes(term + ' (' + dial) ? 0 : 1;
                var bExact = tb.startsWith(term) || tb.includes(term + ' (' + dial) ? 0 : 1;
                if (aExact !== bExact) return aExact - bExact;
                return ta.length - tb.length;
              });
              var hit = candidates[0];
              if (!hit) return JSON.stringify({ ok: false });
              var target = hit.closest('[role="option"], [role="menuitem"], [role="radio"], [role="button"], li') || hit;
              $JS_SCROLL_IF_NEEDED
              scrollIfOffscreen(target);
              target.click();
              return JSON.stringify({ ok: true });
            })();
            """.trimIndent()
        )
        waitTick(90L)
        return picked?.optBoolean("ok") == true
    }

    private var currentPasswordCache = ""

    suspend fun runAutomationLoop(
        password: String,
        country: Country2Fa,
        onStepChanged: (AutomationStep) -> Unit,
        onLog: (String, Boolean) -> Unit,
        onAccountCompleted: suspend (SavedAccountRecord) -> Unit
    ) {
        isStopped = false
        currentPasswordCache = password
        webView?.let { wv ->
            withContext(Dispatchers.Main) {
                applyRendererPriority(wv, important = true)
            }
        }
        val ctx = CycleContext(password = password, country = country)

        val steps = listOf(
            AutomationStep.OPEN_META,
            AutomationStep.CLICK_LOGIN,
            AutomationStep.CLICK_MOBILE_OPTION,
            AutomationStep.FILL_EMAIL,
            AutomationStep.CLICK_CONTINUE_META,
            AutomationStep.FILL_DOB_PASSWORD,
            AutomationStep.CLICK_CONTINUE_META2,
            AutomationStep.FILL_USERNAME,
            AutomationStep.CLICK_CONTINUE_META3,
            AutomationStep.CONFIRM_ACCOUNT_CHECK,
            AutomationStep.VERIFY_META_OTP,
            AutomationStep.OPEN_2FA_URL,
            AutomationStep.CLICK_GET_STARTED,
            AutomationStep.CLICK_SMS_WHATSAPP,
            AutomationStep.CLICK_CONTINUE_2FA,
            AutomationStep.FILL_PHONE_2FA,
            AutomationStep.CLICK_NEXT_2FA,
            AutomationStep.OPEN_CONTACT_POINTS,
            AutomationStep.CLICK_ADD_CONTACT,
            AutomationStep.CLICK_ADD_MOBILE,
            AutomationStep.FILL_PHONE_CONTACT,
            AutomationStep.SETUP_AUTH_APP_2FA,
            AutomationStep.VERIFY_AUTH_APP_2FA,
            AutomationStep.CLICK_EMAIL_CONTACT,
            AutomationStep.CLICK_DELETE_EMAIL_OPTION,
            AutomationStep.CONFIRM_DELETE_EMAIL,
            AutomationStep.RELOGIN_AFTER_DELETE,
            AutomationStep.SAVE_CREDENTIALS,
            AutomationStep.CLEAR_AND_NEXT
        )

        var consecutiveRateLimits = 0

        try {
            while (!isStopped) {
                ctx.email = ""
                ctx.initialHotmail = ""
                ctx.swappedToTempMail = false
                ctx.token = ""
                ctx.emailGeneratedInCycle = false
                ctx.emailDeleted = false
                ctx.username = ""
                ctx.displayName = ""
                ctx.metaOtpCode = ""
                ctx.preOtpMailIds = emptySet()
                ctx.preOtpSnapshotTaken = false
                ctx.phone2fa = ""
                ctx.phone2faNational = ""
                ctx.twoFactorKey = ""
                ctx.twoFactorEnabled = false
                ctx.isStandaloneDobPage = false
                ctx.dobYear = Random.nextInt(1996, 2005)
                ctx.dobMonth = 6
                ctx.dobDay = 15

                stateDetector.reset()
                watchdogForceResetReason = null

                try {
                    coroutineScope {
                        val monitorJob = stateDetector.startMonitorLoop(
                            scope = this,
                            dispatcher = tabDispatcher,
                            isTabActive = { !isStopped },
                            probeState = { probeCurrentWebViewHealth() },
                            onRecoveryAction = { action ->
                                handleMonitorRecoveryAction(action, onLog)
                            }
                        )
                        try {
                            for (step in steps) {
                                checkNotStopped()
                                stateDetector.markStepProgress(step.key)
                                onStepChanged(step)
                                executeStepWithRetry(step, ctx, onStepChanged, onLog, onAccountCompleted)
                                waitTick(10L)
                            }
                        } finally {
                            monitorJob.cancel()
                        }
                    }
                    consecutiveRateLimits = 0
                    consecutiveAccessDenied = 0
                    useSoftwareLayerFallback = false
                    cycleAlreadyWiped = false
                } catch (e: CancellationException) {
                    onStepChanged(AutomationStep.IDLE)
                    onLog("Automation stopped.", false)
                    return
                } catch (e: WatchdogTimeoutResetException) {
                    onLog("Tab $tabNumber recovered from freeze/timeout (${e.message}) — restarting clean cycle...", true)
                    wipeSessionAndCookies(loadStandbyAfterWipe = false, forceCookieWipe = false) { msg -> onLog(msg, false) }
                    cycleAlreadyWiped = true
                    waitTick(350L)
                } catch (e: RendererRecoveredException) {
                    onLog("WebView renderer recovered; restarting clean cycle...", false)
                    wipeSessionAndCookies(loadStandbyAfterWipe = false, forceCookieWipe = false) { msg -> onLog(msg, false) }
                    cycleAlreadyWiped = true
                    waitTick(220L)
                } catch (e: PasswordHideResetException) {
                    onLog("Password hidden on DOB page; cookies wiped, restarting with fresh Hotmail...", false)
                    cycleAlreadyWiped = true
                    waitTick(250L)
                } catch (e: AccessDeniedResetException) {
                    consecutiveAccessDenied++
                    lastGlobalAccessDeniedAtMs = System.currentTimeMillis()
                    runCatching { clickElement(listOf("OK", "Ok"), 220L) }
                    val cooldownMs = 140L + (tabNumber - 1) * 75L + Random.nextLong(25L, 90L)
                    onLog(
                        "Access Denied (#$consecutiveAccessDenied on ${activeDeviceProfile.id}) — clearing cookies, switching device & restarting Home...",
                        true
                    )
                    wipeSessionAndCookies(loadStandbyAfterWipe = false, forceCookieWipe = true) { msg -> onLog(msg, false) }
                    rotateDeviceInPlace(onLog)
                    WebViewLifecycleManager.refreshRenderLayer(webView, useSoftwareFallback = false)
                    useSoftwareLayerFallback = false
                    cycleAlreadyWiped = true
                    waitTick(cooldownMs)
                } catch (e: Throwable) {
                    val msg = e.message ?: "Unexpected automation error"
                    onLog("Failed after $MAX_STEP_RETRIES retries [${ctx.country.code}]: $msg — wiping cookies & restarting...", true)
                    waitForNetworkIfOffline(onLog)
                    val isRateLimit = msg.contains("rate limit", ignoreCase = true) ||
                        msg.contains("429", ignoreCase = true) ||
                        msg.contains("blocked", ignoreCase = true)
                    if (isRateLimit) {
                        consecutiveRateLimits++
                        val waitMs = (20_000L * consecutiveRateLimits).coerceAtMost(90_000L)
                        onLog("Rate limit backoff: waiting ${waitMs / 1000}s after wiping cookies...", true)
                        wipeSessionAndCookies(loadStandbyAfterWipe = false, forceCookieWipe = true) { m -> onLog(m, false) }
                        cycleAlreadyWiped = true
                        waitTick(waitMs)
                    } else {
                        wipeSessionAndCookies(loadStandbyAfterWipe = false, forceCookieWipe = false) { m -> onLog(m, false) }
                        cycleAlreadyWiped = true
                        waitTick(1100L)
                    }
                }
            }
        } finally {
            webView?.let { wv ->
                TabThreadPool.runOnUiThread {
                    runCatching { applyRendererPriority(wv, important = false) }
                }
            }
        }
        onStepChanged(AutomationStep.IDLE)
    }

    private suspend fun probeCurrentWebViewHealth(): WebViewHealthState {
        val wv = webView
        if (intentionalRebuildInProgress || rendererGone || wv == null) {
            return WebViewHealthState.Loading("Rebuilding WebView", 0)
        }
        val online = isDeviceNetworkOnline(wv.context)
        val rawProbe = withTimeoutOrNull(3_200L) {
            evalJs(WebViewStateDetector.DOM_PROBE_JS, timeoutMs = 3_000L)
        }
        val currentUrl = currentLoadedUrl.ifBlank { lastTargetUrl }
        val state = WebViewStateDetector.interpretProbe(
            rawProbeJson = rawProbe,
            fallbackUrl = currentUrl,
            mainFrameError = lastMainFrameError,
            mainFrameHttpStatus = lastMainFrameHttpStatus,
            isDeviceOnline = online,
            loadProgress = lastLoadProgress,
            isNativeLoading = isPageLoading,
            lastHeartbeatMs = stateDetector.lastHeartbeatMs
        )
        if (state is WebViewHealthState.Ready || state is WebViewHealthState.Loading) {
            stateDetector.markHeartbeat(rawProbe?.take(64).orEmpty())
        }
        return state
    }

    private suspend fun handleMonitorRecoveryAction(
        action: RecoveryAction,
        onLog: (String, Boolean) -> Unit
    ) {
        if (isStopped || intentionalRebuildInProgress) return
        when (action) {
            is RecoveryAction.ReloadWithBackoff -> {
                onLog(
                    "State Monitor: ${action.reason} — auto-retry (${action.attempt}/${action.maxAttempts}) in ${action.backoffMs / 1000.0}s...",
                    true
                )
                delay(action.backoffMs)
                if (isStopped) return
                if (action.isNetworkIssue) {
                    waitForNetworkIfOffline(onLog, maxWaitMs = 35_000L)
                } else if (action.attempt >= 4) {
                    useSoftwareLayerFallback = true
                    WebViewLifecycleManager.refreshRenderLayer(webView, useSoftwareFallback = true)
                }
                val livePageUrl = currentLoadedUrl.takeIf {
                    it.startsWith("http") && !it.startsWith("https://localhost/") && !it.startsWith("chrome-error://")
                }
                val fallbackUrl = lastTargetUrl.takeIf { it.startsWith("http") }
                withContext(Dispatchers.Main) {
                    val wv = webView ?: return@withContext
                    isPageLoading = true
                    lastMainFrameError = null
                    lastMainFrameHttpStatus = 0
                    wv.onResume()
                    val wvLiveUrl = wv.url?.takeIf {
                        it.startsWith("http") && !it.startsWith("https://localhost/") && !it.startsWith("chrome-error://")
                    }
                    when {
                        wvLiveUrl != null -> wv.reload()
                        livePageUrl != null -> wv.loadUrl(livePageUrl)
                        fallbackUrl != null -> wv.loadUrl(fallbackUrl)
                    }
                }
            }
            is RecoveryAction.RebuildStalledWebView -> {
                val resumeUrl = currentLoadedUrl.takeIf {
                    it.startsWith("http") && !it.startsWith("https://localhost/") && !it.startsWith("chrome-error://")
                } ?: lastTargetUrl.takeIf { it.startsWith("http") }

                if (!action.timedOut) {
                    onLog("State Monitor: ${action.reason} — refreshing renderer layer & reloading page...", true)
                    WebViewLifecycleManager.refreshRenderLayer(webView, useSoftwareFallback = false)
                    withContext(Dispatchers.Main) {
                        val wv = webView ?: return@withContext
                        isPageLoading = true
                        lastMainFrameError = null
                        lastMainFrameHttpStatus = 0
                        wv.onResume()
                        val wvLive = wv.url?.takeIf {
                            it.startsWith("http") && !it.startsWith("https://localhost/") && !it.startsWith("chrome-error://")
                        }
                        when {
                            wvLive != null -> wv.reload()
                            resumeUrl != null -> wv.loadUrl(resumeUrl)
                        }
                    }
                    return
                }

                onLog("State Monitor: ${action.reason} — rebuilding unresponsive WebView...", true)
                val rebuildCb = onRequestWebViewRebuild
                if (rebuildCb != null) {
                    intentionalRebuildInProgress = true
                    try {
                        withContext(Dispatchers.Main) {
                            rebuildCb.invoke()
                        }
                        val deadline = System.currentTimeMillis() + 5_000L
                        while (System.currentTimeMillis() < deadline && !isStopped) {
                            if (webView != null && !rendererGone) break
                            delay(60L)
                        }
                    } finally {
                        intentionalRebuildInProgress = false
                    }
                }
                watchdogForceResetReason = action.reason
            }
        }
    }

    private suspend fun executeStepWithRetry(
        step: AutomationStep,
        ctx: CycleContext,
        onStepChanged: (AutomationStep) -> Unit,
        onLog: (String, Boolean) -> Unit,
        onAccountCompleted: suspend (SavedAccountRecord) -> Unit
    ) {
        var lastError: Throwable? = null
        val totalAttempts = MAX_STEP_RETRIES + 1
        for (attempt in 0..MAX_STEP_RETRIES) {
            checkNotStopped()
            onStepChanged(step)
            stateDetector.markHeartbeat("step:${step.key}:try:$attempt")
            try {
                if (attempt > 0) {
                    val backoff = (550L * attempt).coerceAtMost(2_600L) + Random.nextLong(80L, 220L)
                    onLog("Retrying ${step.key} ($attempt/$MAX_STEP_RETRIES)...", false)
                    waitTick(backoff)
                    recoverFromNetworkErrorIfNeeded(onLog)
                    if (isPageLoading) {
                        waitForLoadingToFinish(5_500L)
                    }
                    stateDetector.markHeartbeat("step:${step.key}:after_wait:$attempt")
                }
                if (step != AutomationStep.OPEN_META && step != AutomationStep.CLEAR_AND_NEXT) {
                    val (limited, reason) = detectRateLimitOrBlock()
                    if (limited) throw IllegalStateException("Rate limit detected ($reason)")
                }
                runStep(step, ctx, onStepChanged, onLog, onAccountCompleted)
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: WatchdogTimeoutResetException) {
                throw e
            } catch (e: RendererRecoveredException) {
                throw e
            } catch (e: AccessDeniedResetException) {
                throw e
            } catch (e: PasswordHideResetException) {
                throw e
            } catch (e: Throwable) {
                lastError = e
                onLog("Step ${step.key} attempt ${attempt + 1}/$totalAttempts failed: ${e.message}", true)
                recoverFromNetworkErrorIfNeeded(onLog)
            }
        }
        throw lastError ?: IllegalStateException("Step ${step.key} failed after $MAX_STEP_RETRIES retries")
    }

    private suspend fun runStep(
        step: AutomationStep,
        ctx: CycleContext,
        onStepChanged: (AutomationStep) -> Unit,
        onLog: (String, Boolean) -> Unit,
        onAccountCompleted: suspend (SavedAccountRecord) -> Unit
    ) {
        when (step) {
            AutomationStep.IDLE,
            AutomationStep.STARTING,
            AutomationStep.RELOGIN_CHECKPOINT,
            AutomationStep.MANUAL_CAPTCHA,
            AutomationStep.UPLOAD_SELFIE -> Unit

            AutomationStep.OPEN_META,
            AutomationStep.CLICK_LOGIN,
            AutomationStep.CLICK_MOBILE_OPTION,
            AutomationStep.FILL_EMAIL,
            AutomationStep.CLICK_CONTINUE_META,
            AutomationStep.FILL_DOB_PASSWORD,
            AutomationStep.CLICK_CONTINUE_META2,
            AutomationStep.FILL_USERNAME,
            AutomationStep.CLICK_CONTINUE_META3,
            AutomationStep.CONFIRM_ACCOUNT_CHECK -> runMetaSignupStep(step, ctx, onLog)

            AutomationStep.VERIFY_META_OTP -> runMetaOtpStep(ctx, onStepChanged, onLog)

            AutomationStep.OPEN_2FA_URL,
            AutomationStep.CLICK_GET_STARTED,
            AutomationStep.CLICK_SMS_WHATSAPP,
            AutomationStep.CLICK_CONTINUE_2FA,
            AutomationStep.FILL_PHONE_2FA,
            AutomationStep.CLICK_NEXT_2FA -> runSms2FaStep(step, ctx, onStepChanged, onLog)

            AutomationStep.OPEN_CONTACT_POINTS,
            AutomationStep.CLICK_ADD_CONTACT,
            AutomationStep.CLICK_ADD_MOBILE,
            AutomationStep.FILL_PHONE_CONTACT -> runContactMobileStep(step, ctx, onLog)

            AutomationStep.SETUP_AUTH_APP_2FA,
            AutomationStep.VERIFY_AUTH_APP_2FA -> runAuthApp2FaStep(step, ctx, onLog)

            AutomationStep.CLICK_EMAIL_CONTACT,
            AutomationStep.CLICK_DELETE_EMAIL_OPTION,
            AutomationStep.CONFIRM_DELETE_EMAIL,
            AutomationStep.RELOGIN_AFTER_DELETE,
            AutomationStep.SAVE_CREDENTIALS,
            AutomationStep.CLEAR_AND_NEXT -> runEmailDeleteAndSaveStep(step, ctx, onLog, onAccountCompleted)
        }
    }

    private suspend fun runMetaSignupStep(
        step: AutomationStep,
        ctx: CycleContext,
        onLog: (String, Boolean) -> Unit
    ) {
        when (step) {
            AutomationStep.OPEN_META -> {
                if (!cycleAlreadyWiped) {
                    wipeSessionAndCookies(loadStandbyAfterWipe = false)
                }
                cycleAlreadyWiped = false
                acquireMetaEntrySlot(afterAccessDenied = consecutiveAccessDenied > 0)

                val entryUrl = if (consecutiveAccessDenied % 2 == 1) "https://meta.ai/" else "https://www.meta.ai/"
                onLog("[${activeDeviceProfile.id}] Opening $entryUrl...", false)
                navigateAndWait(
                    entryUrl,
                    70L,
                    extraHeaders = mapOf("Referer" to "https://www.meta.com/")
                )
                val (limited, reason) = detectRateLimitOrBlock()
                if (limited) throw IllegalStateException("Rate limit detected ($reason)")
                val ready = waitForElement(
                    listOf(
                        "Log in", "Login", "Sign in", "লগ ইন", "সাইন ইন",
                        "a[href*=\"auth.meta.com\"]", "a[href*=\"/login\"]",
                        "[aria-label*=\"Log in\" i]", "[aria-label*=\"Sign in\" i]",
                        "[data-testid*=\"login\" i]",
                        "Sign up",
                        "button[aria-label*=\"Menu\" i]", "[role=\"button\"][aria-label*=\"Menu\" i]",
                        "button[aria-label*=\"sidebar\" i]", "[role=\"button\"][aria-label*=\"sidebar\" i]",
                        "Decline optional cookies", "Only allow essential cookies", "Allow all cookies",
                        "Use mobile number or email address", "Use mobile number or email",
                        "Log in or sign up"
                    ),
                    LONG_POLL_MS
                ) ?: throw IllegalStateException("meta.ai Log in controls did not render")
                waitTick(Random.nextLong(55L, 115L))
                onLog("Loaded meta.ai ($ready ready).", false)
            }

            AutomationStep.CLICK_LOGIN -> {
                val strictAuthEmailInputs = listOf(
                    "input[aria-label*=\"mobile number or email\" i]",
                    "input[placeholder*=\"mobile number or email\" i]",
                    "input[type=\"email\"]",
                    "input[inputmode=\"email\"]",
                    "input[name=\"email\"]",
                    "input[aria-label*=\"email\" i]",
                    "input[placeholder*=\"email\" i]",
                    "input[autocomplete=\"email\"]"
                )
                val nextTargets = listOf(
                    "Use mobile number or email address",
                    "Use mobile number or email",
                    "Use phone number or email",
                    "Use phone or email",
                    "Continue with mobile number or email",
                    "Continue with phone or email",
                    "Continue with email or phone",
                    "Continue with email",
                    "Log in or sign up",
                    "Sign up with email",
                    "Use email address",
                    "Continue with Facebook",
                    "Continue with Instagram",
                    "Create a Meta account",
                    "Create Meta account",
                    "Log in to Meta",
                    "Sign up for Meta",
                    "মোবাইল নম্বর বা ইমেল",
                    "লগ ইন বা সাইন আপ"
                ) + strictAuthEmailInputs
                if (waitForElement(nextTargets, 220L) != null) return

                val overlayDismissTargets = listOf(
                    "Decline optional cookies",
                    "Only allow essential cookies",
                    "Allow all cookies",
                    "Not now",
                    "Continue on web",
                    "Stay on web",
                    "Dismiss"
                )
                val loginTargets = listOf(
                    "a[href*=\"auth.meta.com\"]",
                    "a[href*=\"/login\"]",
                    "[data-testid*=\"login\" i]",
                    "[aria-label*=\"Log in\" i]",
                    "[aria-label*=\"Sign in\" i]",
                    "Log in or sign up",
                    "Log in",
                    "Login",
                    "Sign in",
                    "Sign up",
                    "লগ ইন",
                    "সাইন ইন"
                )
                val menuTargets = listOf(
                    "button[aria-label*=\"menu\" i]",
                    "[role=\"button\"][aria-label*=\"menu\" i]",
                    "button[aria-label*=\"sidebar\" i]",
                    "[role=\"button\"][aria-label*=\"sidebar\" i]",
                    "[aria-label*=\"open navigation\" i]",
                    "button[aria-label*=\"navigation\" i]",
                    "button[aria-label*=\"account\" i]"
                )

                var opened = false
                for (tapAttempt in 1..6) {
                    checkNotStopped()
                    if (waitForElement(nextTargets, 220L) != null) {
                        opened = true
                        break
                    }

                    val curUrlBefore = getWebViewUrl()
                    if (curUrlBefore.contains("auth.meta.com", ignoreCase = true) ||
                        curUrlBefore.contains("accountscenter.meta.com", ignoreCase = true)
                    ) {
                        val overlayOnAuth = waitForElement(overlayDismissTargets, 140L)
                        if (overlayOnAuth != null) {
                            runCatching { clickElement(listOf(overlayOnAuth), 900L) }
                            waitTick(250L)
                        }
                        if (waitForElement(nextTargets, 4500L) != null) {
                            opened = true
                            break
                        }
                    }

                    // Dismiss cookie / app banners that swallow taps or shift layout on different phones
                    val overlayBtn = waitForElement(overlayDismissTargets, 160L)
                    if (overlayBtn != null) {
                        runCatching { clickElement(listOf(overlayBtn), 900L) }
                        waitTick(240L)
                        if (waitForElement(nextTargets, 200L) != null) {
                            opened = true
                            break
                        }
                    }

                    if (tapAttempt >= 2) {
                        runCatching {
                            evalJs(
                                """
                                (function() {
                                  var btns = Array.from(document.querySelectorAll('button, [role="button"], a'));
                                  for (var i = 0; i < btns.length; i++) {
                                    var b = btns[i];
                                    var r = b.getBoundingClientRect();
                                    if (!r || r.top < 0 || r.top > 180 || r.width > 64 || r.height > 64) continue;
                                    var aria = (b.getAttribute('aria-label') || '').toLowerCase();
                                    var txt = (b.innerText || b.textContent || '').trim();
                                    var looksClose = aria.includes('close') || aria.includes('dismiss') || txt === '×' || txt === '✕' || txt === 'X';
                                    if (!looksClose) continue;
                                    var box = b.parentElement;
                                    for (var d = 0; d < 4 && box; d++) {
                                      var bt = (box.innerText || '').toLowerCase();
                                      if (bt.includes('meta ai') && bt.includes('get')) {
                                        b.click();
                                        return true;
                                      }
                                      box = box.parentElement;
                                    }
                                  }
                                  return false;
                                })();
                                """.trimIndent()
                            )
                        }
                        waitTick(140L)
                    }

                    var resolvedHref = ""
                    var usedText = "Log in"

                    if (tapAttempt % 2 == 1) {
                        // Odd attempts (starting with 1): pure native finger touch FIRST (preserves user activation + Referer)
                        var targetBox = measureElementCenter(loginTargets)
                        if (targetBox == null || !targetBox.optBoolean("ok")) {
                            val menuBtn = runCatching { clickElement(menuTargets, 900L) }.getOrNull()
                            if (menuBtn != null) {
                                val freshMenu = measureElementCenter(menuTargets)?.takeIf { it.optBoolean("ok") } ?: menuBtn
                                val mcx = freshMenu.optDouble("cx", -1.0)
                                val mcy = freshMenu.optDouble("cy", -1.0)
                                val miw = freshMenu.optDouble("iw", 0.0)
                                val mih = freshMenu.optDouble("ih", 0.0)
                                if (mcx > 0 && mcy > 0 && miw > 0 && mih > 0 && waitForElement(loginTargets, 200L) == null) {
                                    tapWebViewAtCssPoint(mcx, mcy, miw, mih)
                                }
                                waitTick(350L)
                                targetBox = measureElementCenter(loginTargets)
                            }
                        }
                        if (targetBox != null && targetBox.optBoolean("ok")) {
                            resolvedHref = targetBox.optString("href")
                            usedText = targetBox.optString("text").ifBlank { "Log in" }
                            val cx = targetBox.optDouble("cx", -1.0)
                            val cy = targetBox.optDouble("cy", -1.0)
                            val iw = targetBox.optDouble("iw", 0.0)
                            val ih = targetBox.optDouble("ih", 0.0)
                            if (cx > 0 && cy > 0 && iw > 0 && ih > 0) {
                                tapWebViewAtCssPoint(cx, cy, iw, ih)
                                onLog("Tapped Login ($usedText) [try $tapAttempt/6].", false)
                                waitTick(480L)
                                if (waitForElement(nextTargets, 950L) != null) {
                                    opened = true
                                    break
                                }
                            }
                            if (!getWebViewUrl().contains("auth.meta.com", ignoreCase = true) &&
                                waitForElement(loginTargets, 140L) != null
                            ) {
                                runCatching { clickElement(loginTargets, 1400L) }
                                waitTick(380L)
                                if (waitForElement(nextTargets, 850L) != null) {
                                    opened = true
                                    break
                                }
                            }
                        } else {
                            waitTick(350L)
                        }
                    } else {
                        // Even attempts: DOM/React clickElement first, then fresh-coordinate finger tap + Enter if still on meta.ai
                        var clickRes = runCatching { clickElement(loginTargets, 1800L) }.getOrNull()
                        if (clickRes == null) {
                            val menuBtn = runCatching { clickElement(menuTargets, 900L) }.getOrNull()
                            if (menuBtn != null) {
                                val freshMenu = measureElementCenter(menuTargets)?.takeIf { it.optBoolean("ok") } ?: menuBtn
                                val mcx = freshMenu.optDouble("cx", -1.0)
                                val mcy = freshMenu.optDouble("cy", -1.0)
                                val miw = freshMenu.optDouble("iw", 0.0)
                                val mih = freshMenu.optDouble("ih", 0.0)
                                if (mcx > 0 && mcy > 0 && miw > 0 && mih > 0 && waitForElement(loginTargets, 200L) == null) {
                                    tapWebViewAtCssPoint(mcx, mcy, miw, mih)
                                }
                                waitTick(350L)
                                clickRes = runCatching { clickElement(loginTargets, 1600L) }.getOrNull()
                            }
                        }
                        if (clickRes != null) {
                            resolvedHref = clickRes.optString("href")
                            usedText = clickRes.optString("text").ifBlank { "Log in" }
                            onLog("Clicked Login ($usedText) [try $tapAttempt/6].", false)
                            waitTick(320L)
                            if (waitForElement(nextTargets, 850L) != null) {
                                opened = true
                                break
                            }
                            val midUrl = getWebViewUrl()
                            if (!midUrl.contains("auth.meta.com", ignoreCase = true) &&
                                waitForElement(loginTargets, 140L) != null
                            ) {
                                val freshBox = measureElementCenter(loginTargets)?.takeIf { it.optBoolean("ok") } ?: clickRes
                                if (resolvedHref.isBlank()) resolvedHref = freshBox.optString("href")
                                val cx = freshBox.optDouble("cx", -1.0)
                                val cy = freshBox.optDouble("cy", -1.0)
                                val iw = freshBox.optDouble("iw", 0.0)
                                val ih = freshBox.optDouble("ih", 0.0)
                                if (cx > 0 && cy > 0 && iw > 0 && ih > 0) {
                                    tapWebViewAtCssPoint(cx, cy, iw, ih)
                                    waitTick(600L)
                                }
                                if (waitForElement(nextTargets, 950L) != null) {
                                    opened = true
                                    break
                                }
                                if (!getWebViewUrl().contains("auth.meta.com", ignoreCase = true)) {
                                    pressEnterOnWebView()
                                    waitTick(450L)
                                }
                            }
                        } else {
                            waitTick(400L)
                        }
                    }

                    if (waitForElement(nextTargets, 950L) != null) {
                        opened = true
                        break
                    }
                    val curUrlAfter = getWebViewUrl()
                    // Only perform explicit href redirect as a late fallback (attempts 5-6) and preserve Referer!
                    if (tapAttempt >= 5 &&
                        (resolvedHref.contains("auth.meta.com") || resolvedHref.contains("/login")) &&
                        !curUrlAfter.contains("auth.meta.com", ignoreCase = true)
                    ) {
                        val targetNav = if (resolvedHref.startsWith("/")) "https://www.meta.ai$resolvedHref" else resolvedHref
                        val refUrl = curUrlAfter.takeIf { it.startsWith("http") } ?: "https://www.meta.ai/"
                        navigateAndWait(targetNav, 500L, extraHeaders = mapOf("Referer" to refUrl))
                        if (waitForElement(nextTargets, 3200L) != null) {
                            opened = true
                            break
                        }
                    }
                    if (curUrlAfter.contains("auth.meta.com", ignoreCase = true) ||
                        curUrlAfter.contains("accountscenter.meta.com", ignoreCase = true)
                    ) {
                        if (waitForElement(nextTargets, 4500L) != null) {
                            opened = true
                            break
                        }
                    }
                }
                if (!opened) {
                    waitForElement(nextTargets, LONG_POLL_MS)
                        ?: throw IllegalStateException("Auth login screen did not open")
                }
            }

            AutomationStep.CLICK_MOBILE_OPTION -> {
                val strictEmailInputs = listOf(
                    "input[aria-label*=\"mobile number or email\" i]",
                    "input[placeholder*=\"mobile number or email\" i]",
                    "input[type=\"email\"]",
                    "input[inputmode=\"email\"]",
                    "input[name=\"email\"]",
                    "input[aria-label*=\"email\" i]",
                    "input[placeholder*=\"email\" i]",
                    "input[autocomplete=\"email\"]"
                )
                val switchToEmailTargets = listOf(
                    "Use email instead",
                    "Sign up with email",
                    "Continue with email",
                    "Use email address",
                    "Use email",
                    "ইমেল ব্যবহার করুন"
                )
                val optionTargets = listOf(
                    "Use mobile number or email address",
                    "Use mobile number or email",
                    "Use phone number or email",
                    "Use phone or email",
                    "Continue with mobile number or email address",
                    "Continue with mobile number or email",
                    "Continue with phone number or email",
                    "Continue with phone or email",
                    "Continue with email or phone",
                    "Sign up with email or mobile number",
                    "Sign up with mobile number or email",
                    "Log in or sign up with email",
                    "Sign up with email",
                    "Continue with email",
                    "Use email address",
                    "Use email instead",
                    "Use email",
                    "Log in with mobile number or email",
                    "Create new account",
                    "Create an account",
                    "মোবাইল নম্বর বা ইমেল",
                    "ইমেল ব্যবহার করুন"
                )
                val cookieDismissTargets = listOf(
                    "Decline optional cookies",
                    "Only allow essential cookies",
                    "Allow all cookies"
                )

                val deadline = System.currentTimeMillis() + LONG_POLL_MS
                var structuralTries = 0
                while (System.currentTimeMillis() < deadline) {
                    checkNotStopped()
                    val curUrl = getWebViewUrl()
                    val onAuthHost = curUrl.contains("auth.meta.com", ignoreCase = true) ||
                        curUrl.contains("accountscenter.meta.com", ignoreCase = true) ||
                        waitForElement(listOf("Log in or sign up", "Continue with Facebook", "Continue with Instagram"), 80L) != null

                    if (waitForElement(strictEmailInputs, 120L) != null) return
                    val switchBtn = waitForElement(switchToEmailTargets, 90L)
                    if (onAuthHost && switchBtn == null && waitForElement(EMAIL_INPUT_SELECTORS, 90L) != null) return

                    val cookieBtn = waitForElement(cookieDismissTargets, 90L)
                    if (cookieBtn != null) {
                        runCatching { clickElement(listOf(cookieBtn), 900L) }
                        waitTick(250L)
                        continue
                    }

                    val matched = waitForElement(optionTargets, 140L)
                    if (matched != null) {
                        val ordered = listOf(matched) + optionTargets.filter { it != matched }
                        val clicked = runCatching { clickElement(ordered, 1800L) }.getOrNull()
                        waitTick(250L)
                        if (waitForElement(strictEmailInputs, 900L) != null) return
                        val nowAuth = getWebViewUrl().contains("auth.meta.com", ignoreCase = true)
                        if (nowAuth && waitForElement(EMAIL_INPUT_SELECTORS, 120L) != null && waitForElement(switchToEmailTargets, 90L) == null) return
                        if (clicked != null && waitForElement(listOf(matched), 100L) != null) {
                            val freshOpt = measureElementCenter(listOf(matched))?.takeIf { it.optBoolean("ok") } ?: clicked
                            val cx = freshOpt.optDouble("cx", -1.0)
                            val cy = freshOpt.optDouble("cy", -1.0)
                            val iw = freshOpt.optDouble("iw", 0.0)
                            val ih = freshOpt.optDouble("ih", 0.0)
                            if (cx > 0 && cy > 0 && iw > 0 && ih > 0) {
                                tapWebViewAtCssPoint(cx, cy, iw, ih)
                                waitTick(350L)
                                if (waitForElement(strictEmailInputs, 1800L) != null) return
                                if (getWebViewUrl().contains("auth.meta.com", ignoreCase = true) &&
                                    waitForElement(EMAIL_INPUT_SELECTORS, 120L) != null &&
                                    waitForElement(switchToEmailTargets, 90L) == null
                                ) return
                            }
                        }
                    } else if (onAuthHost && structuralTries < 4) {
                        structuralTries++
                        // Universal language-independent fallback for auth.meta.com option button (non-Facebook/Instagram)
                        val fbHit = evalJsJson(
                            """
                            (function() {
                              var vv0 = window.visualViewport;
                              var vw0 = (vv0 && vv0.width > 0) ? vv0.width : (window.innerWidth || 1080);
                              var isVis = function(el) {
                                if (!el || !el.isConnected) return false;
                                if (el.closest && el.closest('[aria-hidden="true"], [inert]')) return false;
                                var cur = el;
                                while (cur && cur.nodeType === 1) {
                                  try {
                                    var st = window.getComputedStyle(cur);
                                    if (st.display === 'none' || st.visibility === 'hidden' || st.opacity === '0') return false;
                                  } catch(e) {}
                                  cur = cur.parentElement;
                                }
                                var br = el.getBoundingClientRect();
                                var minOptionW = Math.min(120, Math.max(60, vw0 * 0.45));
                                return br && br.width >= minOptionW && br.height >= 24 && br.height <= 120 && br.right > 2 && br.left < vw0 - 2;
                              };
                              var btns = Array.from(document.querySelectorAll('button, a, [role="button"], [tabindex="0"]')).filter(isVis);
                              var cands = btns.filter(function(b) {
                                if (b.disabled || b.getAttribute('aria-disabled') === 'true') return false;
                                var t = (b.innerText || b.textContent || b.getAttribute('aria-label') || '').replace(/[\u200B-\u200D\uFEFF]/g, '').replace(/\s+/g, ' ').trim().toLowerCase();
                                if (!t || t.length > 80) return false;
                                if (t.includes('facebook') || t.includes('instagram') || t.includes('google') || t.includes('apple') ||
                                    t.includes('privacy') || t.includes('terms') || t.includes('learn more') || t.includes('help') ||
                                    t.includes('cookie') || t === 'back' || t === 'close') return false;
                                return t.includes('email') || t.includes('mobile') || t.includes('phone') || t.includes('ইমেল') || t.includes('মোবাইল') || btns.some(function(o) {
                                  var ot = (o.innerText || o.textContent || '').toLowerCase();
                                  return ot.includes('facebook') || ot.includes('instagram');
                                });
                              }).sort(function(a, b) {
                                var ta = (a.innerText || a.textContent || '').toLowerCase();
                                var tb = (b.innerText || b.textContent || '').toLowerCase();
                                var aScore = (ta.includes('email') || ta.includes('mobile') || ta.includes('phone')) ? 0 : 1;
                                var bScore = (tb.includes('email') || tb.includes('mobile') || tb.includes('phone')) ? 0 : 1;
                                return aScore - bScore;
                              });
                              $JS_SCROLL_IF_NEEDED
                              var hit = cands[0];
                              if (!hit) return JSON.stringify({ ok: false });
                              scrollIfOffscreen(hit);
                              var r = hit.getBoundingClientRect();
                              var vv = window.visualViewport;
                              var ox = vv ? (vv.offsetLeft || 0) : 0;
                              var oy = vv ? (vv.offsetTop || 0) : 0;
                              var iw = (vv && vv.width > 0) ? vv.width : window.innerWidth;
                              var ih = (vv && vv.height > 0) ? vv.height : window.innerHeight;
                              try { hit.click(); } catch(e) {}
                              return JSON.stringify({ ok: true, cx: r.left + r.width / 2 - ox, cy: r.top + r.height / 2 - oy, iw: iw, ih: ih });
                            })();
                            """.trimIndent()
                        )
                        if (fbHit?.optBoolean("ok") == true) {
                            waitTick(300L)
                            if (waitForElement(strictEmailInputs, 900L) != null) return
                            val cx = fbHit.optDouble("cx", -1.0)
                            val cy = fbHit.optDouble("cy", -1.0)
                            val iw = fbHit.optDouble("iw", 0.0)
                            val ih = fbHit.optDouble("ih", 0.0)
                            if (cx > 0 && cy > 0 && iw > 0 && ih > 0) {
                                tapWebViewAtCssPoint(cx, cy, iw, ih)
                                waitTick(400L)
                                if (waitForElement(strictEmailInputs, 1200L) != null) return
                            }
                        } else {
                            waitTick(180L)
                        }
                    } else {
                        waitTick(140L)
                    }
                }
                if (waitForElement(strictEmailInputs, 400L) != null) return
                if (getWebViewUrl().contains("auth.meta.com", ignoreCase = true) &&
                    waitForElement(EMAIL_INPUT_SELECTORS, 400L) != null &&
                    waitForElement(switchToEmailTargets, 100L) == null
                ) return
                throw IllegalStateException("Mobile/email option not found")
            }

            AutomationStep.FILL_EMAIL -> {
                val strictAuthEmailInputs = listOf(
                    "input[aria-label*=\"mobile number or email\" i]",
                    "input[placeholder*=\"mobile number or email\" i]",
                    "input[type=\"email\"]",
                    "input[inputmode=\"email\"]",
                    "input[name=\"email\"]",
                    "input[aria-label*=\"email\" i]",
                    "input[placeholder*=\"email\" i]",
                    "input[autocomplete=\"email\"]"
                )
                val switchToEmailTargets = listOf(
                    "Use email instead",
                    "Sign up with email",
                    "Continue with email",
                    "Use email address",
                    "Use email"
                )
                val authChooserSignals = listOf(
                    "Use mobile number or email address",
                    "Use mobile number or email",
                    "Use phone or email",
                    "Log in or sign up",
                    "Continue with Facebook",
                    "Continue with Instagram"
                )

                fun hasReachedAuthEmailInput(url: String, hasStrict: Boolean, hasChooser: Boolean, hasSwitch: Boolean): Boolean {
                    val onAuthDomain = url.contains("auth.meta.com", ignoreCase = true) ||
                        url.contains("accountscenter.meta.com", ignoreCase = true)
                    return hasStrict || (onAuthDomain && !hasChooser && !hasSwitch)
                }

                if (isPageLoading) waitForLoadingToFinish(4_000L)
                waitForElement(strictAuthEmailInputs + authChooserSignals + switchToEmailTargets, 2_500L)

                var curUrl = getWebViewUrl()
                var hasStrict = waitForElement(strictAuthEmailInputs, 250L) != null
                var hasChooser = waitForElement(authChooserSignals, 100L) != null
                var hasSwitch = waitForElement(switchToEmailTargets, 90L) != null

                if (!hasReachedAuthEmailInput(curUrl, hasStrict, hasChooser, hasSwitch)) {
                    // Self-recover cleanly instead of failing or generating TempMail on meta.ai homepage
                    if (!curUrl.contains("auth.meta.com", ignoreCase = true) && !hasChooser) {
                        onLog("Auth screen not open yet; clicking Log in first...", false)
                        runMetaSignupStep(AutomationStep.CLICK_LOGIN, ctx, onLog)
                    }
                    onLog("Selecting mobile number or email option...", false)
                    runMetaSignupStep(AutomationStep.CLICK_MOBILE_OPTION, ctx, onLog)

                    curUrl = getWebViewUrl()
                    hasStrict = waitForElement(strictAuthEmailInputs, 3000L) != null
                    hasChooser = waitForElement(authChooserSignals, 120L) != null
                    hasSwitch = waitForElement(switchToEmailTargets, 100L) != null
                    if (!hasReachedAuthEmailInput(curUrl, hasStrict, hasChooser, hasSwitch)) {
                        throw IllegalStateException("Auth email input did not appear after Login & Mobile/Email step")
                    }
                }

                consecutiveAccessDenied = 0
                if (ctx.initialHotmail.isBlank()) {
                    ctx.initialHotmail = generateRandomHotmail()
                }
                ctx.email = ctx.initialHotmail
                ctx.token = ""
                ctx.emailGeneratedInCycle = false
                ctx.swappedToTempMail = false
                fillInput(EMAIL_INPUT_SELECTORS, ctx.initialHotmail)
                waitTick(100L)
                onLog("Filled random Hotmail: ${ctx.initialHotmail}", false)
            }

            AutomationStep.CLICK_CONTINUE_META -> {
                val nextTargets = listOf(
                    "Get started on Meta AI",
                    "We'll create your Meta account",
                    "What's your birthday?",
                    "input[type=\"password\"]",
                    "select[aria-label*=\"Year\" i]",
                    "[role=\"combobox\"][aria-label*=\"Year\" i]"
                )
                clickUntilNextScreen(
                    clickTargets = listOf("Continue", "Next", "button[type=\"submit\"]"),
                    nextTargets = nextTargets,
                    maxClicks = 5,
                    perClickWaitMs = 2200L,
                    finalPollMs = LONG_POLL_MS
                )
            }

            AutomationStep.FILL_DOB_PASSWORD -> {
                if (waitForElement(META_DETAILS_OR_CONFIRM_TARGETS, 220L) != null) return
                onLog("Setting DOB Year (${ctx.dobYear}) & password...", false)
                fillDobFields(ctx.dobYear, ctx.dobMonth, ctx.dobDay)
                waitTick(120L)
                val pwdFilled = fillPasswordFieldIfVisible()
                if (pwdFilled) {
                    onLog("Filled DOB and account password.", false)
                    return
                }
                val isStandaloneBirthday = waitForElement(listOf("What's your birthday?"), 220L) != null
                if (isStandaloneBirthday) {
                    ctx.isStandaloneDobPage = true
                    onLog("Standalone birthday page; continuing to password screen...", false)
                    return
                }
                ctx.passwordHideResets += 1
                wipeSessionAndCookies(loadStandbyAfterWipe = false)
                if (ctx.passwordHideResets <= MAX_PASSWORD_HIDE_RESETS) {
                    throw PasswordHideResetException(ctx.passwordHideResets)
                }
                throw IllegalStateException("Password field stayed hidden after session resets")
            }

            AutomationStep.CLICK_CONTINUE_META2 -> {
                if (waitForElement(META_DETAILS_OR_CONFIRM_TARGETS, 250L) != null) return
                val nextTargets = META_DETAILS_OR_CONFIRM_TARGETS + PASSWORD_SELECTORS + listOf("Create a password")
                clickUntilNextScreen(
                    clickTargets = listOf("Continue", "Next", "button[type=\"submit\"]"),
                    nextTargets = nextTargets,
                    maxClicks = 5,
                    perClickWaitMs = 2200L,
                    finalPollMs = LONG_POLL_MS
                )
                if (waitForElement(META_DETAILS_OR_CONFIRM_TARGETS, 160L) == null && fillPasswordFieldIfVisible()) {
                    clickUntilNextScreen(
                        clickTargets = listOf("Continue", "Next", "button[type=\"submit\"]"),
                        nextTargets = META_DETAILS_OR_CONFIRM_TARGETS,
                        maxClicks = 5,
                        perClickWaitMs = 2200L,
                        finalPollMs = LONG_POLL_MS
                    )
                }
            }

            AutomationStep.FILL_USERNAME -> {
                val alreadyConfirmed = waitForElement(
                    listOf("Confirm Your account", "Confirm your account", "Confirmation"),
                    220L
                ) != null && waitForElement(listOf("Edit your Meta AI details", "Name (Optional)"), 150L) == null
                if (alreadyConfirmed) return

                waitForElement(
                    listOf("Edit your Meta AI details", "Name (Optional)", "Username", "input"),
                    POLL_ELEMENT_MS
                ) ?: throw IllegalStateException("Edit your Meta AI details form did not appear")
                waitTick(160L)

                val randomName = "${FIRST_NAMES.random()} ${LAST_NAMES.random()}"
                ctx.displayName = randomName
                ctx.username = fillDetailsNameAndReadUsername(randomName)
                onLog("Profile ready: ${ctx.username} (Name: $randomName)", false)
            }

            AutomationStep.CLICK_CONTINUE_META3 -> {
                val confirmOrNextTargets = META_CONFIRM_SCREEN_TARGETS +
                    CODE_SCREEN_TARGETS +
                    listOf("Continue as") +
                    META_LOGGED_IN_TARGETS
                if (isConfirmHumanScreen() || isCaptchaChallengeActive() || isVerificationSelfieScreen()) return
                if (waitForElement(confirmOrNextTargets, 220L) != null) return

                if (isDetailsNameInputEmpty()) {
                    val fallbackName = ctx.displayName.ifBlank { "${FIRST_NAMES.random()} ${LAST_NAMES.random()}" }
                    ctx.displayName = fallbackName
                    ctx.username = fillDetailsNameAndReadUsername(fallbackName)
                    onLog("Filled Name (Optional) before Continue: $fallbackName", false)
                    waitTick(140L)
                }

                for (clickTry in 1..6) {
                    checkNotStopped()
                    if (isPageLoading) waitForLoadingToFinish(2_200L)
                    if (isConfirmHumanScreen() || isCaptchaChallengeActive() || isVerificationSelfieScreen()) return
                    if (waitForElement(confirmOrNextTargets, 200L) != null) return
                    if (waitForElement(listOf("Edit your Meta AI details", "Name (Optional)"), 140L) != null &&
                        isDetailsNameInputEmpty()
                    ) {
                        val fallbackName = ctx.displayName.ifBlank { "${FIRST_NAMES.random()} ${LAST_NAMES.random()}" }
                        ctx.displayName = fallbackName
                        ctx.username = fillDetailsNameAndReadUsername(fallbackName)
                        waitTick(140L)
                    }
                    val clickTargets = listOf("Continue", "Confirm", "Next", "Finish", "Create account", "button[type=\"submit\"]")
                    val clickRes = runCatching {
                        clickElement(clickTargets, 1800L)
                    }.getOrNull()
                    if (isConfirmHumanScreen() || isCaptchaChallengeActive() || isVerificationSelfieScreen()) return
                    if (waitForElement(confirmOrNextTargets, 750L) != null) return
                    if (clickRes != null) {
                        val fresh = measureElementCenter(clickTargets)?.takeIf { it.optBoolean("ok") } ?: clickRes
                        val cx = fresh.optDouble("cx", -1.0)
                        val cy = fresh.optDouble("cy", -1.0)
                        val iw = fresh.optDouble("iw", 0.0)
                        val ih = fresh.optDouble("ih", 0.0)
                        if (cx > 0 && cy > 0 && iw > 0 && ih > 0) {
                            tapWebViewAtCssPoint(cx, cy, iw, ih)
                        }
                        if (clickTry >= 2) pressEnterOnWebView()
                    }
                    if (isConfirmHumanScreen() || isCaptchaChallengeActive() || isVerificationSelfieScreen()) return
                    if (waitForElement(confirmOrNextTargets, 2000L) != null) return
                }
                if (isConfirmHumanScreen() || isCaptchaChallengeActive() || isVerificationSelfieScreen()) return
                waitForElement(confirmOrNextTargets, LONG_POLL_MS)
                    ?: throw IllegalStateException("Timed out waiting for Confirm Your account")
            }

            AutomationStep.CONFIRM_ACCOUNT_CHECK -> {
                val confirmOrOtpTargets = META_CONFIRM_SCREEN_TARGETS +
                    CODE_SCREEN_TARGETS +
                    listOf("Continue as") +
                    META_LOGGED_IN_TARGETS
                val checkDeadline = System.currentTimeMillis() + POLL_ELEMENT_MS
                var confirmOrOtpFound = false
                while (System.currentTimeMillis() < checkDeadline) {
                    checkNotStopped()
                    if (isConfirmHumanScreen() || isCaptchaChallengeActive() || isVerificationSelfieScreen()) return
                    if (waitForElement(confirmOrOtpTargets, 140L) != null) {
                        confirmOrOtpFound = true
                        break
                    }
                    waitTick(140L)
                }
                if (!confirmOrOtpFound) {
                    throw IllegalStateException("Confirm Your account or OTP screen not found")
                }

                if (waitForElement(META_CONFIRM_SCREEN_TARGETS, 130L) != null &&
                    waitForElement(META_OTP_ONLY_TARGETS, 110L) == null
                ) {
                    val confirmBtns = listOf("Confirm", "Continue", "Send code", "Get code", "Next", "button[type=\"submit\"]")
                    for (tapTry in 1..4) {
                        checkNotStopped()
                        if (isConfirmHumanScreen() || isCaptchaChallengeActive() || isVerificationSelfieScreen()) return
                        if (waitForElement(META_OTP_ONLY_TARGETS + META_LOGGED_IN_TARGETS, 140L) != null) break
                        val btn = waitForElement(confirmBtns, 160L) ?: break
                        val res = runCatching { clickElement(listOf(btn) + confirmBtns, 1200L) }.getOrNull()
                        waitTick(220L)
                        if (isConfirmHumanScreen() || isCaptchaChallengeActive() || isVerificationSelfieScreen()) return
                        if (waitForElement(META_OTP_ONLY_TARGETS + META_LOGGED_IN_TARGETS, 400L) != null) break
                        val fresh = measureElementCenter(listOf(btn) + confirmBtns)?.takeIf { it.optBoolean("ok") } ?: res
                        if (fresh != null) {
                            val cx = fresh.optDouble("cx", -1.0)
                            val cy = fresh.optDouble("cy", -1.0)
                            val iw = fresh.optDouble("iw", 0.0)
                            val ih = fresh.optDouble("ih", 0.0)
                            if (cx > 0 && cy > 0 && iw > 0 && ih > 0) {
                                tapWebViewAtCssPoint(cx, cy, iw, ih)
                                waitTick(250L)
                            }
                        }
                        if (tapTry >= 2) pressEnterOnWebView()
                    }
                }
                onLog("Meta account created; ready for Meta AI OTP confirmation.", false)
            }

            else -> Unit
        }
    }

    private suspend fun isMetaOtpInputPresent(): Boolean {
        val res = evalJsJson(
            """
            (function() {
              var u = (window.location.href || '').toLowerCase();
              var body = ((document.body && document.body.innerText) || '').replace(/[\u2018\u2019]/g, "'").replace(/\s+/g, ' ').toLowerCase();
              var queryDeep = function(sel) {
                var out = [];
                var visit = function(root) {
                  if (!root || typeof root.querySelectorAll !== 'function') return;
                  try { out.push.apply(out, Array.from(root.querySelectorAll(sel))); } catch(e) {}
                  var all = root.querySelectorAll('*');
                  for (var i = 0; i < all.length; i++) {
                    if (all[i] && all[i].shadowRoot) visit(all[i].shadowRoot);
                    if (all[i] && all[i].tagName === 'IFRAME') {
                      try { if (all[i].contentDocument) visit(all[i].contentDocument); } catch(e) {}
                    }
                  }
                };
                visit(document);
                return out;
              };
              var isVis = function(el) {
                if (!el || !el.isConnected) return false;
                if (el.closest && el.closest('[aria-hidden="true"], [inert]')) return false;
                var cur = el;
                while (cur && cur.nodeType === 1) {
                  var st = window.getComputedStyle(cur);
                  if (st.display === 'none' || st.visibility === 'hidden' || parseFloat(st.opacity || '1') < 0.05) return false;
                  cur = cur.parentElement;
                }
                var r = el.getBoundingClientRect();
                return r && r.width > 4 && r.height > 4;
              };
              var isLoginContactInput = function(el) {
                var tag = (el.tagName || '').toUpperCase();
                if (tag === 'TEXTAREA' || el.isContentEditable) return true;
                var t = (el.type || '').toLowerCase();
                if (t === 'file') return true;
                var ac = (el.getAttribute('autocomplete') || '').toLowerCase();
                var im = (el.getAttribute('inputmode') || '').toLowerCase();
                var role = (el.getAttribute('role') || '').toLowerCase();
                var meta = ((el.name || '') + ' ' + (el.id || '') + ' ' + (el.getAttribute('aria-label') || '') + ' ' + (el.placeholder || '')).toLowerCase();
                if (ac === 'one-time-code' || el.maxLength === 1 || el.maxLength === 6) return false;
                if (meta.includes('code') || meta.includes('otp') || meta.includes('verification') || meta.includes('digit')) return false;
                if (role === 'searchbox' || role === 'combobox' || role === 'textbox') return true;
                if (meta.includes('ask') || meta.includes('anything') || meta.includes('message') || meta.includes('prompt') || meta.includes('chat') || meta.includes('search') || meta.includes('imagine')) return true;
                if (t === 'email' || t === 'tel' || ac === 'email' || ac === 'username' || ac === 'tel' || im === 'email') return true;
                return meta.includes('mobile number') || meta.includes('phone') || meta.includes('email') || meta.includes('username') || meta.includes('contact');
              };
              var inputs = queryDeep('input:not([type="hidden"]):not([type="password"]):not([type="checkbox"]):not([type="radio"]):not([type="submit"]):not([type="button"]):not([type="search"]):not([type="file"])')
                .filter(function(el) { return isVis(el) && !el.disabled && !el.readOnly && !isLoginContactInput(el); });
              var otpNamed = inputs.filter(function(el) {
                var ac = (el.getAttribute('autocomplete') || '').toLowerCase();
                var im = (el.getAttribute('inputmode') || '').toLowerCase();
                var meta = ((el.name || '') + ' ' + (el.id || '') + ' ' + (el.getAttribute('aria-label') || '') + ' ' + (el.placeholder || '')).toLowerCase();
                return ac === 'one-time-code' || im === 'numeric' || el.maxLength === 1 || el.maxLength === 6 ||
                  meta.includes('code') || meta.includes('otp') || meta.includes('verification') || meta.includes('digit');
              });
              var hasPostOtpPrompt = body.includes('where should we start') ||
                body.includes('what can i do for you') ||
                body.includes('where do we start');
              var hasChipRow = body.includes('create images') && (body.includes('learn and grow') || body.includes('analyze this'));
              var hasComposer = queryDeep('textarea, [contenteditable="true"], [role="textbox"]').some(isVis);
              var isMetaAiHome = u.includes('meta.ai') && !u.includes('auth.meta.com') && !u.includes('checkpoint') &&
                (hasPostOtpPrompt || hasChipRow || hasComposer ||
                  body.includes('ask meta ai') || body.includes('ask anything') || body.includes('message meta ai') ||
                  Array.from(document.querySelectorAll('a, button, [role="button"]')).some(function(b) {
                    if (!isVis(b)) return false;
                    var t = (b.innerText || b.textContent || '').trim().toLowerCase();
                    return t === 'log in' || t === 'sign in';
                  }));
              var otpPhrases = ['enter your code', 'enter confirmation code', 'enter the confirmation code', 'enter the 6-digit code', 'enter 6-digit code', 'check your email', 'we sent a code', 'verify your email', 'security code'];
              var hasPhrase = otpPhrases.some(function(p) { return body.includes(p); });
              if (isMetaAiHome && !hasPhrase && otpNamed.length === 0) {
                return JSON.stringify({ hasInput: false, hasPhrase: false });
              }
              return JSON.stringify({
                hasInput: otpNamed.length > 0 || (inputs.length > 0 && !isMetaAiHome && !u.includes('/checkpoints')),
                hasPhrase: hasPhrase
              });
            })();
            """.trimIndent()
        )
        return res?.optBoolean("hasInput") == true || res?.optBoolean("hasPhrase") == true
    }

    private suspend fun isEditEmailInputVisible(): Boolean {
        val res = evalJsJson(
            """
            (function() {
              var body = ((document.body && document.body.innerText) || '').replace(/\s+/g, ' ').toLowerCase();
              var queryDeep = function(sel) {
                var out = [];
                var visit = function(root) {
                  if (!root || typeof root.querySelectorAll !== 'function') return;
                  try { out.push.apply(out, Array.from(root.querySelectorAll(sel))); } catch(e) {}
                  var all = root.querySelectorAll('*');
                  for (var i = 0; i < all.length; i++) {
                    if (all[i] && all[i].shadowRoot) visit(all[i].shadowRoot);
                    if (all[i] && all[i].tagName === 'IFRAME') {
                      try { if (all[i].contentDocument) visit(all[i].contentDocument); } catch(e) {}
                    }
                  }
                };
                visit(document);
                return out;
              };
              var isVis = function(el) {
                if (!el || !el.isConnected) return false;
                if (el.closest && el.closest('[aria-hidden="true"], [inert]')) return false;
                var cur = el;
                while (cur && cur.nodeType === 1) {
                  var st = window.getComputedStyle(cur);
                  if (st.display === 'none' || st.visibility === 'hidden' || parseFloat(st.opacity || '1') < 0.05) return false;
                  cur = cur.parentElement;
                }
                var r = el.getBoundingClientRect();
                return r && r.width > 20 && r.height > 10;
              };
              var isOtpField = function(el) {
                var ac = (el.getAttribute('autocomplete') || '').toLowerCase();
                var im = (el.getAttribute('inputmode') || '').toLowerCase();
                var meta = ((el.name || '') + ' ' + (el.id || '') + ' ' + (el.getAttribute('aria-label') || '') + ' ' + (el.placeholder || '')).toLowerCase();
                return ac === 'one-time-code' || el.maxLength === 1 || el.maxLength === 6 || im === 'numeric' ||
                  meta.includes('code') || meta.includes('otp') || meta.includes('digit');
              };
              var inputs = queryDeep('input:not([type="hidden"]):not([type="password"]):not([type="checkbox"]):not([type="radio"]):not([type="submit"]):not([type="button"]):not([type="search"]):not([type="file"])')
                .filter(function(el) {
                  if (!isVis(el) || el.disabled || el.readOnly || isOtpField(el)) return false;
                  var role = (el.getAttribute('role') || '').toLowerCase();
                  if (role === 'textbox' || role === 'searchbox' || role === 'combobox') return false;
                  var meta = ((el.name || '') + ' ' + (el.id || '') + ' ' + (el.getAttribute('aria-label') || '') + ' ' + (el.placeholder || '')).toLowerCase();
                  if (meta.includes('ask') || meta.includes('message') || meta.includes('prompt') || meta.includes('chat')) return false;
                  return true;
                });
              if (inputs.length === 0) return JSON.stringify({ visible: false });
              var editContext = body.includes('edit mobile number') ||
                body.includes('edit email') ||
                body.includes('change email') ||
                body.includes('update email') ||
                body.includes('use a different email') ||
                body.includes('new email') ||
                body.includes('mobile number or email');
              var hasContactInput = inputs.some(function(el) {
                var t = (el.type || '').toLowerCase();
                var ac = (el.getAttribute('autocomplete') || '').toLowerCase();
                var im = (el.getAttribute('inputmode') || '').toLowerCase();
                var meta = ((el.name || '') + ' ' + (el.id || '') + ' ' + (el.getAttribute('aria-label') || '') + ' ' + (el.placeholder || '')).toLowerCase();
                return t === 'email' || t === 'tel' || ac === 'email' || ac === 'username' || im === 'email' ||
                  meta.includes('email') || meta.includes('mobile') || meta.includes('phone') || meta.includes('contact');
              });
              return JSON.stringify({ visible: hasContactInput || (editContext && inputs.length === 1) });
            })();
            """.trimIndent()
        )
        return res?.optBoolean("visible") == true
    }

    private suspend fun isMetaLoggedInWithoutOtp(allowPostOtpChatPhrases: Boolean = false): Boolean {
        val allowPostOtp = if (allowPostOtpChatPhrases) "true" else "false"
        val res = evalJsJson(
            """
            (function() {
              var allowPostOtp = $allowPostOtp;
              var u = (window.location.href || '').toLowerCase();
              var body = ((document.body && document.body.innerText) || '').replace(/[\u2018\u2019]/g, "'").replace(/\s+/g, ' ').toLowerCase();
              var isVis = function(el) {
                if (!el || !el.isConnected) return false;
                if (el.closest && el.closest('[aria-hidden="true"], [inert]')) return false;
                var cur = el;
                while (cur && cur.nodeType === 1) {
                  var st = window.getComputedStyle(cur);
                  if (st.display === 'none' || st.visibility === 'hidden' || parseFloat(st.opacity || '1') < 0.05) return false;
                  cur = cur.parentElement;
                }
                var r = el.getBoundingClientRect();
                return r && r.width > 4 && r.height > 4;
              };
              var queryDeep = function(sel) {
                var out = [];
                try { out = Array.from(document.querySelectorAll(sel)); } catch(e) {}
                if (out.length > 0) return out;
                var visit = function(root) {
                  if (!root || typeof root.querySelectorAll !== 'function') return;
                  if (root !== document) {
                    try { out.push.apply(out, Array.from(root.querySelectorAll(sel))); } catch(e) {}
                  }
                  var all = root.querySelectorAll('*');
                  var cap = Math.min(all.length, 280);
                  for (var i = 0; i < cap; i++) {
                    if (all[i] && all[i].shadowRoot) visit(all[i].shadowRoot);
                  }
                };
                visit(document);
                return out;
              };
              if (queryDeep('input[type="password"]').some(isVis)) {
                return JSON.stringify({ loggedIn: false });
              }
              var otpInputs = queryDeep('input:not([type="hidden"]):not([type="password"]):not([type="checkbox"]):not([type="radio"]):not([type="submit"]):not([type="button"]):not([type="search"]):not([type="file"])')
                .some(function(el) {
                  if (!isVis(el) || el.disabled || el.readOnly) return false;
                  var ac = (el.getAttribute('autocomplete') || '').toLowerCase();
                  var im = (el.getAttribute('inputmode') || '').toLowerCase();
                  var role = (el.getAttribute('role') || '').toLowerCase();
                  if (role === 'textbox' || role === 'searchbox' || role === 'combobox') return false;
                  var meta = ((el.name || '') + ' ' + (el.id || '') + ' ' + (el.getAttribute('aria-label') || '') + ' ' + (el.placeholder || '')).toLowerCase();
                  if (meta.includes('ask') || meta.includes('message') || meta.includes('prompt') || meta.includes('chat')) return false;
                  return ac === 'one-time-code' || im === 'numeric' || el.maxLength === 1 || el.maxLength === 6 ||
                    meta.includes('code') || meta.includes('otp') || meta.includes('digit');
                });
              if (otpInputs) return JSON.stringify({ loggedIn: false });

              var hardBlocks = [
                'confirm your account', 'enter your code', 'enter confirmation code', 'enter the confirmation code',
                'enter the 6-digit code', 'enter 6-digit code', 'check your email', 'we sent a code',
                'log in or create an account', 'use mobile number or email', 'log in with your meta account',
                'choose an account', "confirm that you're human", "confirm you're human", 'edit mobile number',
                'upload verification selfie', 'upload a selfie', 'take a selfie', 'upload your selfie'
              ];
              if (hardBlocks.some(function(p) { return body.includes(p); })) return JSON.stringify({ loggedIn: false });

              var isMetaHost = u.includes('meta.com') || u.includes('meta.ai') || u.includes('facebook.com');
              var hasQuestBrand = body.includes('meta quest') ||
                !!document.querySelector('[aria-label*="meta quest" i], [alt*="meta quest" i], [title*="meta quest" i]');
              var isQuest = isMetaHost && body.includes('log out') && (hasQuestBrand || body.includes('language'));
              if (isQuest) return JSON.stringify({ loggedIn: true });
              if (u.includes('accountscenter.meta.com')) return JSON.stringify({ loggedIn: true });
              if (u.includes('auth.meta.com') || u.includes('checkpoint')) return JSON.stringify({ loggedIn: false });

              var hasPostOtpPrompt = body.includes('where should we start') ||
                body.includes('what can i do for you') ||
                body.includes('where do we start');
              var hasChipRow = body.includes('create images') && (body.includes('learn and grow') || body.includes('analyze this'));
              var hasComposer = queryDeep('textarea, [contenteditable="true"], [role="textbox"]').some(isVis);
              var hasChatUi = hasComposer ||
                body.includes('ask meta ai') ||
                body.includes('message meta ai') ||
                body.includes('ask anything') ||
                hasPostOtpPrompt ||
                hasChipRow ||
                body.includes('new chat') ||
                body.includes('discover');
              var hasLoginBtn = Array.from(document.querySelectorAll('a, button, [role="button"]')).some(function(b) {
                if (!isVis(b)) return false;
                var t = (b.innerText || b.textContent || b.getAttribute('aria-label') || '').trim().toLowerCase();
                return t === 'log in' || t === 'login' || t === 'sign in' || t === 'log in or sign up';
              });
              var isMetaAiHost = u.includes('meta.ai');
              if (allowPostOtp && isMetaAiHost && !hasLoginBtn && (hasPostOtpPrompt || hasChipRow || hasComposer)) {
                return JSON.stringify({ loggedIn: true });
              }
              var softBlocks = ['continue as', 'upload image', 'security check'];
              if (!hasPostOtpPrompt && !hasChipRow && softBlocks.some(function(p) { return body.includes(p); })) {
                return JSON.stringify({ loggedIn: false });
              }
              return JSON.stringify({ loggedIn: isMetaAiHost && hasChatUi && !hasLoginBtn });
            })();
            """.trimIndent()
        )
        return res?.optBoolean("loggedIn") == true
    }

    private suspend fun isMetaAccountChooserPage(): Boolean {
        val res = evalJsJson(
            """
            (function() {
              var u = (window.location.href || '').toLowerCase();
              var body = ((document.body && document.body.innerText) || '').replace(/[\u2018\u2019]/g, "'").replace(/\s+/g, ' ').toLowerCase();
              var hasChooserText = body.includes('log in with your meta account') ||
                body.includes('choose an account') ||
                body.includes('log in to another account') ||
                body.includes('use another account');
              var hasMaskedAccount = /\*+@\*+/.test(body) || (u.includes('auth.meta.com') && !!document.querySelector('[aria-label*="settings" i], [aria-label*="Settings" i], svg'));
              var onAuth = u.includes('auth.meta.com') || u.includes('meta.com');
              return JSON.stringify({ matched: onAuth && (hasChooserText || (body.includes('log in with your meta') && hasMaskedAccount)) });
            })();
            """.trimIndent()
        )
        return res?.optBoolean("matched") == true
    }

    private suspend fun isUnauthenticatedMetaAiHome(): Boolean {
        val res = evalJsJson(
            """
            (function() {
              var u = (window.location.href || '').toLowerCase();
              if (!u.includes('meta.ai') || u.includes('auth.meta.com')) return JSON.stringify({ matched: false });
              var body = ((document.body && document.body.innerText) || '').replace(/[\u2018\u2019]/g, "'").replace(/\s+/g, ' ').toLowerCase();
              var blockers = ['enter your code', 'enter confirmation code', 'check your email', 'we sent a code', 'confirm your account', 'edit mobile number', 'confirm that you', 'where should we start', 'what can i do for you'];
              if (blockers.some(function(p) { return body.includes(p); })) return JSON.stringify({ matched: false });
              var isVis = function(el) {
                if (!el || !el.isConnected) return false;
                if (el.closest && el.closest('[aria-hidden="true"], [inert]')) return false;
                var cur = el;
                while (cur && cur.nodeType === 1) {
                  var st = window.getComputedStyle(cur);
                  if (st.display === 'none' || st.visibility === 'hidden' || parseFloat(st.opacity || '1') < 0.05) return false;
                  cur = cur.parentElement;
                }
                var r = el.getBoundingClientRect();
                return r && r.width >= 20 && r.height >= 14;
              };
              var hasLoginBtn = Array.from(document.querySelectorAll('a, button, [role="button"]')).some(function(b) {
                if (!isVis(b)) return false;
                var t = (b.innerText || b.textContent || b.getAttribute('aria-label') || '').trim().toLowerCase();
                return t === 'log in' || t === 'login' || t === 'sign in' || t === 'log in or sign up';
              });
              return JSON.stringify({ matched: hasLoginBtn });
            })();
            """.trimIndent()
        )
        return res?.optBoolean("matched") == true
    }

    private suspend fun isConfirmHumanScreen(): Boolean {
        val res = evalJsJson(
            """
            (function() {
              var body = ((document.body && document.body.innerText) || '').replace(/[\u2018\u2019]/g, "'").replace(/\s+/g, ' ').toLowerCase();
              var hasHumanText = body.includes("confirm that you're human") ||
                body.includes("confirm you're human") ||
                body.includes('confirm that you are human') ||
                body.includes('confirm you are human') ||
                body.includes('confirm human');
              if (!hasHumanText) return JSON.stringify({ matched: false });
              var hasActionBtn = Array.from(document.querySelectorAll('button, [role="button"], input[type="submit"], input[type="button"]')).some(function(b) {
                var r = b.getBoundingClientRect();
                if (!r || r.width < 30 || r.height < 20) return false;
                if (b.disabled || b.getAttribute('aria-disabled') === 'true') return false;
                var t = (b.innerText || b.textContent || b.value || '').trim().toLowerCase();
                return t === 'continue' || t === 'confirm' || t === 'confirm human';
              });
              return JSON.stringify({ matched: hasActionBtn });
            })();
            """.trimIndent()
        )
        return res?.optBoolean("matched") == true
    }

    private suspend fun isCaptchaChallengeActive(): Boolean {
        val res = evalJsJson(
            """
            (function() {
              var u = (window.location.href || '').toLowerCase();
              var body = ((document.body && document.body.innerText) || '').replace(/[\u2018\u2019]/g, "'").replace(/\s+/g, ' ').toLowerCase();
              var isVis = function(el) {
                if (!el || !el.isConnected) return false;
                var cur = el;
                while (cur && cur.nodeType === 1) {
                  var st = window.getComputedStyle(cur);
                  if (st.display === 'none' || st.visibility === 'hidden' || st.opacity === '0') return false;
                  cur = cur.parentElement;
                }
                var r = el.getBoundingClientRect();
                return r && r.width > 12 && r.height > 12;
              };
              var hasContinueHumanBtn = (body.includes("confirm that you're human") || body.includes("confirm you're human")) &&
                Array.from(document.querySelectorAll('button, [role="button"]')).some(function(b) {
                  var r = b.getBoundingClientRect();
                  var t = (b.innerText || b.textContent || '').trim().toLowerCase();
                  return r && r.width > 30 && r.height > 20 && !b.disabled && (t === 'continue' || t === 'confirm');
                });
              if (hasContinueHumanBtn) return JSON.stringify({ active: false });

              var iframes = Array.from(document.querySelectorAll('iframe')).filter(isVis);
              var hasLargeCaptchaFrame = iframes.some(function(fr) {
                var r = fr.getBoundingClientRect();
                var meta = ((fr.src || '') + ' ' + (fr.title || '') + ' ' + (fr.getAttribute('aria-label') || '')).toLowerCase();
                var isCaptchaSrc = meta.includes('captcha') || meta.includes('recaptcha') || meta.includes('hcaptcha') ||
                  meta.includes('turnstile') || meta.includes('arkose') || meta.includes('funcaptcha') ||
                  meta.includes('bframe') || meta.includes('challenge');
                return isCaptchaSrc && r.width >= 150 && r.height >= 165;
              });

              var hasImageGrid = !!document.querySelector('table.rc-imageselect-table, [class*="imageselect" i], [class*="captcha-grid" i], [id*="captcha" i] img, [class*="captcha" i] canvas') ||
                Array.from(document.querySelectorAll('canvas')).some(function(c) {
                  var r = c.getBoundingClientRect();
                  return isVis(c) && r.width >= 120 && r.height >= 100 && (u.includes('checkpoint') || u.includes('captcha') || body.includes('human') || body.includes('puzzle'));
                });

              var challengePhrases = [
                'select all images',
                'select all squares',
                'click verify once there are none left',
                'type the characters',
                'enter the characters you see',
                'enter the text you see',
                'solve this puzzle',
                'visual challenge',
                'audio challenge',
                'pick the image'
              ];
              var hasChallengeText = challengePhrases.some(function(p) { return body.includes(p); });

              var hasUncheckedAnchor = !!document.querySelector('input[type="checkbox"]:not(:checked), [role="checkbox"][aria-checked="false"], .recaptcha-checkbox-border');
              if (hasChallengeText || hasImageGrid || hasLargeCaptchaFrame) {
                return JSON.stringify({ active: true });
              }
              if ((u.includes('checkpoint') || body.includes('security check')) && !hasUncheckedAnchor &&
                  (body.includes('captcha') || body.includes("help us confirm it's you"))) {
                return JSON.stringify({ active: true });
              }
              return JSON.stringify({ active: false });
            })();
            """.trimIndent()
        )
        return res?.optBoolean("active") == true
    }

    private suspend fun findAndClickEmptyCheckbox(): Boolean {
        val hit = evalJsJson(
            """
            (function() {
              var u = (window.location.href || '').toLowerCase();
              var body = ((document.body && document.body.innerText) || '').replace(/[\u2018\u2019]/g, "'").replace(/\s+/g, ' ').toLowerCase();
              var queryDeep = function(sel) {
                var out = [];
                var visit = function(root) {
                  if (!root || typeof root.querySelectorAll !== 'function') return;
                  try { out.push.apply(out, Array.from(root.querySelectorAll(sel))); } catch(e) {}
                  var all = root.querySelectorAll('*');
                  for (var i = 0; i < all.length; i++) {
                    if (all[i] && all[i].shadowRoot) visit(all[i].shadowRoot);
                    if (all[i] && all[i].tagName === 'IFRAME') {
                      try { if (all[i].contentDocument) visit(all[i].contentDocument); } catch(e) {}
                    }
                  }
                };
                visit(document);
                return out;
              };
              var isVis = function(el) {
                if (!el || !el.isConnected) return false;
                var cur = el;
                while (cur && cur.nodeType === 1) {
                  var st = window.getComputedStyle(cur);
                  if (st.display === 'none' || st.visibility === 'hidden' || st.opacity === '0') return false;
                  cur = cur.parentElement;
                }
                var r = el.getBoundingClientRect();
                return r && r.width > 8 && r.height > 8;
              };
              var vv = window.visualViewport;
              var ox = vv ? (vv.offsetLeft || 0) : 0;
              var oy = vv ? (vv.offsetTop || 0) : 0;
              var iw = (vv && vv.width > 0) ? vv.width : window.innerWidth;
              var ih = (vv && vv.height > 0) ? vv.height : window.innerHeight;

              $JS_SCROLL_IF_NEEDED
              var checkboxes = queryDeep('input[type="checkbox"], [role="checkbox"], .recaptcha-checkbox-border, #recaptcha-anchor')
                .filter(function(el) {
                  if (!isVis(el) || el.disabled) return false;
                  if (el.tagName === 'INPUT' && el.checked) return false;
                  if (el.getAttribute('aria-checked') === 'true') return false;
                  return true;
                });
              if (checkboxes.length > 0) {
                var cb = checkboxes[0];
                scrollIfOffscreen(cb);
                var r = cb.getBoundingClientRect();
                try { cb.click(); } catch(e) {}
                return JSON.stringify({
                  found: true,
                  mode: 'dom',
                  cx: r.left + r.width / 2 - ox,
                  cy: r.top + r.height / 2 - oy,
                  iw: iw,
                  ih: ih
                });
              }

              var frames = Array.from(document.querySelectorAll('iframe')).filter(isVis);
              var anchorFrame = frames.find(function(fr) {
                var r = fr.getBoundingClientRect();
                if (r.width < 160 || r.height < 38 || r.height > 155) return false;
                var meta = ((fr.src || '') + ' ' + (fr.title || '') + ' ' + (fr.getAttribute('aria-label') || '')).toLowerCase();
                return meta.includes('recaptcha') || meta.includes('turnstile') || meta.includes('hcaptcha') ||
                  meta.includes('captcha') || meta.includes('challenge') || meta.includes('verify') ||
                  meta.includes('human') || u.includes('checkpoint') || body.includes('human') || body.includes('robot');
              });
              if (anchorFrame) {
                scrollIfOffscreen(anchorFrame);
                var fr = anchorFrame.getBoundingClientRect();
                return JSON.stringify({
                  found: true,
                  mode: 'iframe',
                  cx: fr.left + Math.min(30, fr.width * 0.14) - ox,
                  cy: fr.top + fr.height / 2 - oy,
                  iw: iw,
                  ih: ih
                });
              }
              return JSON.stringify({ found: false });
            })();
            """.trimIndent()
        )
        if (hit?.optBoolean("found") != true) return false
        val cx = hit.optDouble("cx", -1.0)
        val cy = hit.optDouble("cy", -1.0)
        val iw = hit.optDouble("iw", 0.0)
        val ih = hit.optDouble("ih", 0.0)
        if (cx > 0 && cy > 0 && iw > 0 && ih > 0) {
            tapWebViewAtCssPoint(cx, cy, iw, ih)
        }
        return true
    }

    private suspend fun isVerificationSelfieScreen(): Boolean {
        val res = evalJsJson(
            """
            (function() {
              var u = (window.location.href || '').toLowerCase();
              var body = ((document.body && document.body.innerText) || '').replace(/[\u2018\u2019]/g, "'").replace(/\s+/g, ' ').toLowerCase();
              var isTerminalThanks = body.includes('thanks for submitting') || body.includes("we're reviewing") || body.includes("you're all set");
              var isVis = function(el) {
                if (!el || !el.isConnected) return false;
                if (el.closest && el.closest('[aria-hidden="true"], [inert]')) return false;
                var cur = el;
                while (cur && cur.nodeType === 1) {
                  var st = window.getComputedStyle(cur);
                  if (st.display === 'none' || st.visibility === 'hidden' || parseFloat(st.opacity || '1') < 0.05) return false;
                  cur = cur.parentElement;
                }
                var r = el.getBoundingClientRect();
                return r && r.width > 12 && r.height > 12;
              };
              var queryDeep = function(sel) {
                var out = [];
                try { out = Array.from(document.querySelectorAll(sel)); } catch(e) {}
                if (out.length > 0) return out;
                var visit = function(root) {
                  if (!root || typeof root.querySelectorAll !== 'function') return;
                  if (root !== document) {
                    try { out.push.apply(out, Array.from(root.querySelectorAll(sel))); } catch(e) {}
                  }
                  var all = root.querySelectorAll('*');
                  for (var i = 0; i < all.length; i++) {
                    if (all[i] && all[i].shadowRoot) visit(all[i].shadowRoot);
                    if (all[i] && all[i].tagName === 'IFRAME') {
                      try { if (all[i].contentDocument) visit(all[i].contentDocument); } catch(e) {}
                    }
                  }
                };
                visit(document);
                return out;
              };
              var hasFileInput = queryDeep('input[type="file"]').length > 0;
              var hasUploadBox = Array.from(document.querySelectorAll('button, [role="button"], label, a, div, span')).some(function(el) {
                if (!isVis(el)) return false;
                var t = (el.innerText || el.textContent || el.getAttribute('aria-label') || '').replace(/\s+/g, ' ').trim().toLowerCase();
                if (!t || t.length > 60) return false;
                return t === 'upload image' || t === 'upload photo' || t === 'choose image' || t === 'choose photo' ||
                  t === 'select image' || t === 'select photo' || t === 'change image' || t === 'replace image';
              });
              var hasSelfieText = body.includes('upload verification selfie') ||
                body.includes('upload a selfie') ||
                body.includes('verification selfie') ||
                body.includes('upload your selfie') ||
                body.includes('take a selfie') ||
                body.includes('upload an image of yourself');
              var isMetaAiChatUi = u.includes('meta.ai') && !u.includes('auth.meta.com') && !u.includes('checkpoint') &&
                (body.includes('where should we start') || body.includes('what can i do for you') || body.includes('ask meta ai') ||
                  body.includes('message meta ai') || (body.includes('create images') && body.includes('learn and grow')));
              if (isMetaAiChatUi && !hasSelfieText) {
                return JSON.stringify({ matched: false });
              }
              var isMetaDomain = u.includes('meta.com') || u.includes('meta.ai') || u.includes('checkpoint');
              if (isTerminalThanks && !hasUploadBox && !hasFileInput) {
                return JSON.stringify({ matched: false });
              }
              return JSON.stringify({
                matched: isMetaDomain && (hasSelfieText || hasUploadBox || (hasFileInput && (body.includes('selfie') || body.includes('upload') || body.includes('continue'))))
              });
            })();
            """.trimIndent()
        )
        return res?.optBoolean("matched") == true
    }

    private suspend fun attachSelfieFileViaJsDataTransfer(context: Context): Boolean {
        val b64 = runCatching { getVerificationSelfieBase64(context) }.getOrNull().orEmpty()
        if (b64.isBlank()) return false
        val b64Quoted = JSONObject.quote(b64)
        val res = evalJsJson(
            """
            (function() {
              var b64 = $b64Quoted;
              var queryDeep = function(sel) {
                var out = [];
                try { out = Array.from(document.querySelectorAll(sel)); } catch(e) {}
                if (out.length > 0) return out;
                var visit = function(root) {
                  if (!root || typeof root.querySelectorAll !== 'function') return;
                  if (root !== document) {
                    try { out.push.apply(out, Array.from(root.querySelectorAll(sel))); } catch(e) {}
                  }
                  var all = root.querySelectorAll('*');
                  for (var i = 0; i < all.length; i++) {
                    if (all[i] && all[i].shadowRoot) visit(all[i].shadowRoot);
                    if (all[i] && all[i].tagName === 'IFRAME') {
                      try { if (all[i].contentDocument) visit(all[i].contentDocument); } catch(e) {}
                    }
                  }
                };
                visit(document);
                return out;
              };
              var inputs = queryDeep('input[type="file"]');
              if (inputs.length === 0) return JSON.stringify({ ok: false, count: 0 });
              var bin = atob(b64);
              var arr = new Uint8Array(bin.length);
              for (var i = 0; i < bin.length; i++) arr[i] = bin.charCodeAt(i);
              var blob = new Blob([arr], { type: 'image/jpeg' });
              var file = new File([blob], 'verification_selfie.jpg', { type: 'image/jpeg', lastModified: Date.now() });
              var attached = 0;
              inputs.forEach(function(inp) {
                try {
                  var dt = new DataTransfer();
                  dt.items.add(file);
                  var desc = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'files');
                  if (desc && desc.set) {
                    desc.set.call(inp, dt.files);
                  } else {
                    inp.files = dt.files;
                  }
                  if (inp._valueTracker && inp._valueTracker.setValue) {
                    inp._valueTracker.setValue('');
                  }
                  inp.dispatchEvent(new Event('input', { bubbles: true, composed: true }));
                  inp.dispatchEvent(new Event('change', { bubbles: true, composed: true }));
                  attached++;
                } catch(e) {}
              });
              return JSON.stringify({ ok: attached > 0, count: attached });
            })();
            """.trimIndent()
        )
        return res?.optBoolean("ok") == true
    }

    private suspend fun handleVerificationSelfieScreen(
        onStepChanged: (AutomationStep) -> Unit,
        onLog: (String, Boolean) -> Unit
    ): Boolean {
        val wv = webView ?: return false
        onStepChanged(AutomationStep.UPLOAD_SELFIE)
        onLog("Upload Verification Selfie detected — uploading photo...", false)

        val baselineChosen = selfieFileChosenCount
        runCatching { materializeVerificationSelfieFile(wv.context) }
        autoUploadSelfieArmed = true

        try {
            val probe = evalJsJson(
                """
                (function() {
                  var isVis = function(el) {
                    if (!el || !el.isConnected) return false;
                    var cur = el;
                    while (cur && cur.nodeType === 1) {
                      var st = window.getComputedStyle(cur);
                      if (st.display === 'none' || st.visibility === 'hidden' || st.opacity === '0') return false;
                      cur = cur.parentElement;
                    }
                    var r = el.getBoundingClientRect();
                    return r && r.width > 12 && r.height > 12;
                  };
                  var fileInputs = Array.from(document.querySelectorAll('input[type="file"]'));
                  var hasFileAlready = fileInputs.some(function(inp) { return inp.files && inp.files.length > 0; });
                  var cands = Array.from(document.querySelectorAll('button, [role="button"], label, a, div, span')).filter(function(el) {
                    if (!isVis(el)) return false;
                    var t = (el.innerText || el.textContent || el.getAttribute('aria-label') || '').replace(/\s+/g, ' ').trim().toLowerCase();
                    if (!t || t.length > 60) return false;
                    return t === 'upload image' || t === 'upload photo' || t === 'choose image' || t === 'choose photo' ||
                      t === 'select image' || t === 'select photo';
                  }).sort(function(a, b) {
                    var ta = (a.innerText || a.textContent || '').trim().length;
                    var tb = (b.innerText || b.textContent || '').trim().length;
                    return ta - tb;
                  });
                  var target = cands[0];
                  if (target) {
                    $JS_SCROLL_IF_NEEDED
                    var box = (target.closest && target.closest('button, [role="button"], label, [tabindex="0"]')) || target;
                    scrollIfOffscreen(box);
                    var r = box.getBoundingClientRect();
                    var vv = window.visualViewport;
                    var ox = vv ? (vv.offsetLeft || 0) : 0;
                    var oy = vv ? (vv.offsetTop || 0) : 0;
                    var iw = (vv && vv.width > 0) ? vv.width : window.innerWidth;
                    var ih = (vv && vv.height > 0) ? vv.height : window.innerHeight;
                    return JSON.stringify({
                      ok: true,
                      hasFileAlready: hasFileAlready,
                      hasFileInput: fileInputs.length > 0,
                      cx: r.left + r.width / 2 - ox,
                      cy: r.top + r.height / 2 - oy,
                      iw: iw,
                      ih: ih
                    });
                  }
                  return JSON.stringify({ ok: false, hasFileAlready: hasFileAlready, hasFileInput: fileInputs.length > 0 });
                })();
                """.trimIndent()
            )

            val alreadyHasFile = probe?.optBoolean("hasFileAlready") == true
            if (!alreadyHasFile) {
                if (probe?.optBoolean("ok") == true) {
                    val cx = probe.optDouble("cx", -1.0)
                    val cy = probe.optDouble("cy", -1.0)
                    val iw = probe.optDouble("iw", 0.0)
                    val ih = probe.optDouble("ih", 0.0)
                    if (cx > 0 && cy > 0 && iw > 0 && ih > 0) {
                        tapWebViewAtCssPoint(cx, cy, iw, ih)
                        val pickDeadline = System.currentTimeMillis() + 650L
                        while (selfieFileChosenCount == baselineChosen && System.currentTimeMillis() < pickDeadline) {
                            waitTick(65L)
                        }
                    }
                }
                if (selfieFileChosenCount == baselineChosen) {
                    runCatching {
                        clickElement(
                            listOf("Upload Image", "Upload Photo", "Choose Image", "Choose Photo", "Select Image", "input[type=\"file\"]"),
                            900L
                        )
                    }
                    val pickDeadline = System.currentTimeMillis() + 550L
                    while (selfieFileChosenCount == baselineChosen && System.currentTimeMillis() < pickDeadline) {
                        waitTick(65L)
                    }
                }
                if (selfieFileChosenCount == baselineChosen && probe?.optBoolean("ok") == true) {
                    val cx = probe.optDouble("cx", -1.0)
                    val cy = probe.optDouble("cy", -1.0)
                    val iw = probe.optDouble("iw", 0.0)
                    val ih = probe.optDouble("ih", 0.0)
                    if (cx > 0 && cy > 0 && iw > 0 && ih > 0) {
                        tapWebViewAtCssPoint(cx, cy, iw, ih)
                        waitTick(250L)
                    }
                }
                if (selfieFileChosenCount == baselineChosen) {
                    val injected = attachSelfieFileViaJsDataTransfer(wv.context)
                    if (injected) {
                        onLog("Attached verification selfie via DOM file input fallback.", false)
                        waitTick(180L)
                    }
                }
            }
        } finally {
            autoUploadSelfieArmed = false
        }

        // Wait up to 9s for Continue/Submit button to enable after image preview uploads (tight 90ms polling)
        val continueTargets = listOf("Continue", "Submit", "Next", "Confirm", "button[type=\"submit\"]")
        val enableDeadline = System.currentTimeMillis() + 9_000L
        var continueReady = false
        while (System.currentTimeMillis() < enableDeadline) {
            checkNotStopped()
            if (!isVerificationSelfieScreen()) {
                onLog("Verification selfie submitted automatically; continuing...", false)
                return true
            }
            val enabledCheck = evalJsJson(
                """
                (function() {
                  var isVis = function(el) {
                    if (!el || !el.isConnected) return false;
                    var cur = el;
                    while (cur && cur.nodeType === 1) {
                      var st = window.getComputedStyle(cur);
                      if (st.display === 'none' || st.visibility === 'hidden' || st.opacity === '0') return false;
                      cur = cur.parentElement;
                    }
                    var r = el.getBoundingClientRect();
                    return r && r.width > 30 && r.height > 20;
                  };
                  var btns = Array.from(document.querySelectorAll('button, [role="button"], input[type="submit"]')).filter(isVis);
                  var cont = btns.find(function(b) {
                    var t = (b.innerText || b.textContent || b.value || '').replace(/\s+/g, ' ').trim().toLowerCase();
                    if (t !== 'continue' && t !== 'submit' && t !== 'next' && t !== 'confirm') return false;
                    var disabled = b.disabled || b.getAttribute('aria-disabled') === 'true' || b.hasAttribute('disabled');
                    return !disabled;
                  });
                  return JSON.stringify({ ready: !!cont });
                })();
                """.trimIndent()
            )
            if (enabledCheck?.optBoolean("ready") == true) {
                continueReady = true
                break
            }
            waitTick(90L)
        }

        if (!continueReady) {
            attachSelfieFileViaJsDataTransfer(wv.context)
            waitTick(220L)
        }

        for (contTry in 1..4) {
            checkNotStopped()
            if (!isVerificationSelfieScreen()) break
            val clickRes = runCatching { clickElement(continueTargets, 1100L) }.getOrNull()
            waitTick(180L)
            if (!isVerificationSelfieScreen()) break
            val fresh = measureElementCenter(continueTargets)?.takeIf { it.optBoolean("ok") } ?: clickRes
            if (fresh != null) {
                val cx = fresh.optDouble("cx", -1.0)
                val cy = fresh.optDouble("cy", -1.0)
                val iw = fresh.optDouble("iw", 0.0)
                val ih = fresh.optDouble("ih", 0.0)
                if (cx > 0 && cy > 0 && iw > 0 && ih > 0) {
                    tapWebViewAtCssPoint(cx, cy, iw, ih)
                    waitTick(220L)
                }
            }
            if (!isVerificationSelfieScreen()) break
        }

        val doneWaitDeadline = System.currentTimeMillis() + 5_500L
        while (System.currentTimeMillis() < doneWaitDeadline) {
            checkNotStopped()
            if (isPageLoading) waitForLoadingToFinish(1_500L)
            val finishBtn = waitForElement(
                listOf("Back to Meta AI", "Continue to Meta AI", "Done", "OK", "Close"),
                85L
            )
            if (finishBtn != null) {
                runCatching { clickElement(listOf(finishBtn), 800L) }
                waitTick(120L)
                break
            }
            if (!isVerificationSelfieScreen()) break
            waitTick(110L)
        }
        onLog("Verification selfie uploaded and continued; advancing to next step...", false)
        return true
    }

    private suspend fun clearAuthSessionAndOpenWaterfall(
        logOutFromChooserFirst: Boolean,
        onLog: (String, Boolean) -> Unit
    ) {
        if (logOutFromChooserFirst && isMetaAccountChooserPage()) {
            val gearRes = evalJsJson(
                """
                (function() {
                  var isVis = function(el) {
                    if (!el || !el.isConnected) return false;
                    var r = el.getBoundingClientRect();
                    return r && r.width > 12 && r.height > 12;
                  };
                  var btns = Array.from(document.querySelectorAll('a, button, [role="button"]')).filter(isVis);
                  var gear = btns.find(function(b) {
                    var al = ((b.getAttribute('aria-label') || '') + ' ' + (b.title || '') + ' ' + (b.innerText || '')).toLowerCase();
                    if (al.includes('setting') || al.includes('manage') || al.includes('menu') || al.includes('options')) return true;
                    var r = b.getBoundingClientRect();
                    return !!b.querySelector('svg') && r.top < window.innerHeight * 0.45 && r.left > window.innerWidth * 0.65;
                  });
                  if (!gear) return JSON.stringify({ ok: false });
                  var r = gear.getBoundingClientRect();
                  var vv = window.visualViewport;
                  var iw = (vv && vv.width > 0) ? vv.width : window.innerWidth;
                  var ih = (vv && vv.height > 0) ? vv.height : window.innerHeight;
                  try { gear.click(); } catch(e) {}
                  return JSON.stringify({ ok: true, cx: r.left + r.width / 2, cy: r.top + r.height / 2, iw: iw, ih: ih });
                })();
                """.trimIndent()
            )
            if (gearRes?.optBoolean("ok") == true) {
                waitTick(70L)
                val logoutClicked = runCatching {
                    clickElement(listOf("Log out", "Remove account", "Log out of all accounts", "Sign out"), 450L)
                }.isSuccess
                if (logoutClicked) {
                    waitTick(85L)
                    runCatching { clickElement(listOf("Log out", "Remove", "Confirm"), 350L) }
                    waitTick(70L)
                }
            }
        }

        onLog("Opening https://auth.meta.com/?waterfall_id...", false)
        wipeSessionAndCookies(loadStandbyAfterWipe = false, forceCookieWipe = multiProfileActive || allowSharedCookieWipe())
        navigateAndWait("https://auth.meta.com/?waterfall_id", 20L)
    }

    private suspend fun classifyReloginState(): JSONObject? {
        if (lastMainFrameHttpStatus == 403) {
            throw AccessDeniedResetException("HTTP 403 Access Denied")
        }
        if (lastMainFrameHttpStatus == 429) {
            throw IllegalStateException("Rate limit detected (http 429)")
        }
        return evalJsJson(
            """
            (function() {
              var u = (window.location.href || '').toLowerCase();
              var body = ((document.body && document.body.innerText) || '').replace(/[\u2018\u2019]/g, "'").replace(/\s+/g, ' ').toLowerCase();
              var isChromeErr = u.startsWith('chrome-error://') ||
                body.includes('webpage not available') ||
                body.includes("this site can't be reached") ||
                body.includes('net::err_') ||
                body.includes('err_internet_disconnected') ||
                body.includes('err_name_not_resolved') ||
                body.includes('err_connection_timed_out') ||
                body.includes('err_connection_reset') ||
                body.includes('err_connection_closed') ||
                body.includes('err_ssl_protocol_error');
              var isBlank = !u.startsWith('https://localhost/') && u !== 'about:blank' &&
                document.readyState === 'complete' && body.trim().length === 0 &&
                !document.querySelector('button, input, a, textarea, [role="button"]');
              if (isChromeErr || isBlank) {
                return JSON.stringify({ isChromeErr: isChromeErr, isBlank: isBlank, url: u });
              }

              var denied = ['you are not allowed to access this page at this time', 'not allowed to access this page', "you don't have permission to access", 'access denied'];
              for (var di = 0; di < denied.length; di++) {
                if (body.includes(denied[di]) && (di < 2 || body.length < 360)) {
                  return JSON.stringify({ accessDenied: true, deniedReason: denied[di] });
                }
              }

              var isVis = function(el) {
                if (!el || !el.isConnected) return false;
                if (el.closest && el.closest('[aria-hidden="true"], [inert]')) return false;
                var cur = el;
                while (cur && cur.nodeType === 1) {
                  var st = window.getComputedStyle(cur);
                  if (st.display === 'none' || st.visibility === 'hidden' || parseFloat(st.opacity || '1') < 0.05) return false;
                  cur = cur.parentElement;
                }
                var r = el.getBoundingClientRect();
                return r && r.width > 8 && r.height > 8;
              };

              var queryDeep = function(sel) {
                var out = [];
                try { out = Array.from(document.querySelectorAll(sel)); } catch(e) {}
                if (out.length > 0) return out;
                var visit = function(root) {
                  if (!root || typeof root.querySelectorAll !== 'function') return;
                  if (root !== document) {
                    try { out.push.apply(out, Array.from(root.querySelectorAll(sel))); } catch(e) {}
                  }
                  var all = root.querySelectorAll('*');
                  var cap = Math.min(all.length, 280);
                  for (var i = 0; i < cap; i++) {
                    if (all[i] && all[i].shadowRoot) visit(all[i].shadowRoot);
                  }
                };
                visit(document);
                return out;
              };

              var btns = Array.from(document.querySelectorAll('a, button, [role="button"], input[type="submit"], input[type="button"]')).filter(isVis);
              var btnTexts = btns.map(function(b) {
                return (b.innerText || b.textContent || b.value || b.getAttribute('aria-label') || '').replace(/\s+/g, ' ').trim().toLowerCase();
              });
              var hasBtnExact = function(arr) {
                return btnTexts.some(function(t) { return arr.indexOf(t) >= 0; });
              };

              var inputs = queryDeep('input:not([type="hidden"]):not([type="checkbox"]):not([type="radio"]):not([type="submit"]):not([type="button"]):not([type="search"]):not([type="file"])')
                .filter(function(el) { return isVis(el) && !el.disabled && !el.readOnly; });
              var hasPasswordInput = inputs.some(function(el) { return (el.type || '').toLowerCase() === 'password'; });
              var isOtpEl = function(el) {
                var ac = (el.getAttribute('autocomplete') || '').toLowerCase();
                var im = (el.getAttribute('inputmode') || '').toLowerCase();
                var meta = ((el.name || '') + ' ' + (el.id || '') + ' ' + (el.getAttribute('aria-label') || '') + ' ' + (el.placeholder || '')).toLowerCase();
                return ac === 'one-time-code' || el.maxLength === 1 || el.maxLength === 6 || im === 'numeric' ||
                  meta.includes('code') || meta.includes('otp') || meta.includes('digit');
              };
              var hasOtpInput = inputs.some(isOtpEl);
              var hasEmailInput = inputs.some(function(el) { return (el.type || '').toLowerCase() !== 'password' && !isOtpEl(el); });
              var hasFileInput = queryDeep('input[type="file"]').length > 0;

              var hasUploadBox = Array.from(document.querySelectorAll('button, [role="button"], label, a, div, span')).some(function(el) {
                if (!isVis(el)) return false;
                var t = (el.innerText || el.textContent || el.getAttribute('aria-label') || '').replace(/\s+/g, ' ').trim().toLowerCase();
                if (!t || t.length > 60) return false;
                return t === 'upload image' || t === 'upload photo' || t === 'choose image' || t === 'choose photo' ||
                  t === 'select image' || t === 'select photo';
              });
              var hasSelfieText = body.includes('upload verification selfie') || body.includes('upload a selfie') ||
                body.includes('verification selfie') || body.includes('upload your selfie') ||
                body.includes('take a selfie') || body.includes('upload an image of yourself');
              var isMetaAiChatUi = u.includes('meta.ai') && !u.includes('auth.meta.com') && !u.includes('checkpoint') &&
                (body.includes('where should we start') || body.includes('what can i do for you') || body.includes('ask meta ai') ||
                  body.includes('message meta ai') || (body.includes('create images') && body.includes('learn and grow')));
              var isTerminalThanks = body.includes('thanks for submitting') || body.includes("we're reviewing") || body.includes("you're all set");
              var isMetaDomain = u.includes('meta.com') || u.includes('meta.ai') || u.includes('checkpoint');
              var isSelfie = !(isMetaAiChatUi && !hasSelfieText) &&
                isMetaDomain && !(isTerminalThanks && !hasUploadBox && !hasFileInput) &&
                (hasSelfieText || hasUploadBox || (hasFileInput && (body.includes('selfie') || body.includes('upload') || body.includes('continue'))));

              var isPostSelfieDone = isTerminalThanks &&
                (hasBtnExact(['back to meta ai', 'continue to meta ai', 'done', 'ok']));

              var hasHumanText = body.includes("confirm that you're human") || body.includes("confirm you're human") ||
                body.includes('confirm that you are human') || body.includes('confirm you are human') || body.includes('confirm human');
              var hasHumanBtn = btns.some(function(b) {
                if (b.disabled || b.getAttribute('aria-disabled') === 'true') return false;
                var t = (b.innerText || b.textContent || b.value || '').replace(/\s+/g, ' ').trim().toLowerCase();
                return t === 'continue' || t === 'confirm' || t === 'confirm human';
              });
              var isConfirmHuman = hasHumanText && hasHumanBtn;

              var iframes = Array.from(document.querySelectorAll('iframe')).filter(isVis);
              var hasLargeCaptchaFrame = iframes.some(function(fr) {
                var r = fr.getBoundingClientRect();
                var meta = ((fr.src || '') + ' ' + (fr.title || '') + ' ' + (fr.getAttribute('aria-label') || '')).toLowerCase();
                var isCap = meta.includes('captcha') || meta.includes('recaptcha') || meta.includes('hcaptcha') ||
                  meta.includes('turnstile') || meta.includes('arkose') || meta.includes('funcaptcha') ||
                  meta.includes('bframe') || meta.includes('challenge');
                return isCap && r.width >= 150 && r.height >= 165;
              });
              var hasImageGrid = !!document.querySelector('table.rc-imageselect-table, [class*="imageselect" i], [class*="captcha-grid" i], [id*="captcha" i] img, [class*="captcha" i] canvas') ||
                Array.from(document.querySelectorAll('canvas')).some(function(c) {
                  var r = c.getBoundingClientRect();
                  return isVis(c) && r.width >= 120 && r.height >= 100 && (u.includes('checkpoint') || u.includes('captcha') || body.includes('human') || body.includes('puzzle'));
                });
              var challengePhrases = ['select all images', 'select all squares', 'click verify once there are none left', 'type the characters', 'enter the characters you see', 'solve this puzzle', 'visual challenge', 'audio challenge', 'pick the image'];
              var hasChallengeText = challengePhrases.some(function(p) { return body.includes(p); });
              var isCaptchaActive = !isConfirmHuman && (hasLargeCaptchaFrame || hasImageGrid || hasChallengeText);

              var hasCheckboxAnchor = queryDeep('input[type="checkbox"]:not(:checked), [role="checkbox"][aria-checked="false"], .recaptcha-checkbox-border').some(isVis) ||
                iframes.some(function(fr) {
                  var r = fr.getBoundingClientRect();
                  var meta = ((fr.src || '') + ' ' + (fr.title || '') + ' ' + (fr.getAttribute('aria-label') || '')).toLowerCase();
                  return r.width >= 160 && r.height >= 38 && r.height <= 155 &&
                    (meta.includes('recaptcha') || meta.includes('turnstile') || meta.includes('hcaptcha') || meta.includes('captcha') || meta.includes('challenge') || meta.includes('verify') || u.includes('checkpoint') || body.includes('human'));
                });

              var hasCookieBanner = hasBtnExact(['decline optional cookies', 'only allow essential cookies', 'allow all cookies']);
              var hasSaveInfo = body.includes('save your login info') || (body.includes('save info') && hasBtnExact(['save', 'not now'])) || body.includes('save login');
              var hasContinueAs = body.includes('continue as ');
              var hasEnterPwdInstead = body.includes('enter password instead') || body.includes('use password instead') || body.includes('log in with password');
              var hasMobileOrEmail = body.includes('use mobile number or email') || body.includes('use phone number or email') || body.includes('use email address') || body.includes('continue with email');
              var isChooser = (u.includes('auth.meta.com') || u.includes('meta.com')) &&
                (body.includes('log in with your meta account') || body.includes('choose an account') || body.includes('log in to another account') || body.includes('use another account'));
              var isMetaAiUnauth = u.includes('meta.ai') && !u.includes('auth.meta.com') && hasBtnExact(['log in', 'login', 'sign in', 'log in or sign up']);

              var hasOtpOrLoginBlocker = [
                'confirm your account', 'enter your code', 'enter confirmation code', 'check your email', 'we sent a code',
                'log in or create an account', 'use mobile number or email', 'log in with your meta account',
                'upload verification selfie', 'upload a selfie', 'take a selfie',
                "confirm that you're human", "confirm you're human", 'edit mobile number'
              ].some(function(p) { return body.includes(p); });

              var isMetaHost = u.includes('meta.com') || u.includes('meta.ai') || u.includes('facebook.com');
              var hasQuestBrand = body.includes('meta quest') ||
                !!document.querySelector('[aria-label*="meta quest" i], [alt*="meta quest" i], [title*="meta quest" i]');
              var hasLogOutAction = hasBtnExact(['log out', 'logout', 'sign out']) || body.includes('log out');
              var isQuest = isMetaHost && hasLogOutAction && (hasQuestBrand || body.includes('language')) &&
                !isSelfie && !isConfirmHuman && !isCaptchaActive && !hasPasswordInput && !hasOtpInput &&
                !hasEmailInput && !isChooser && !hasSaveInfo && !hasContinueAs && !hasEnterPwdInstead &&
                !hasMobileOrEmail && !hasOtpOrLoginBlocker;

              var isAccountsCenter = u.includes('accountscenter.meta.com') && !u.includes('auth.meta.com') && !isSelfie && !isConfirmHuman && !isCaptchaActive && !hasPasswordInput;
              var hasChatUi = queryDeep('textarea, [contenteditable="true"], [role="textbox"]').some(isVis) ||
                body.includes('ask meta ai') || body.includes('message meta ai') || body.includes('ask anything') ||
                body.includes('where should we start') || body.includes('what can i do for you') ||
                body.includes('create images') || body.includes('learn and grow') || body.includes('analyze this') ||
                body.includes('new chat') || body.includes('discover');
              var isMetaAiLoggedIn = u.includes('meta.ai') && !u.includes('auth.meta.com') && !isMetaAiUnauth &&
                !isSelfie && !isConfirmHuman && !isCaptchaActive && !hasPasswordInput && !hasOtpInput && !hasEmailInput &&
                !hasSaveInfo && !hasContinueAs && !hasMobileOrEmail && !hasEnterPwdInstead && !hasOtpOrLoginBlocker && hasChatUi;

              var limits = ['too many requests', "you're temporarily blocked", 'temporarily blocked', 'temporarily restricted', 'rate limit', 'http 429', 'action blocked', 'try again later'];
              var rateReason = '';
              for (var li = 0; li < limits.length; li++) {
                if (body.includes(limits[li])) { rateReason = limits[li]; break; }
              }

              return JSON.stringify({
                isChromeErr: false,
                isBlank: false,
                accessDenied: false,
                rateReason: rateReason,
                url: u,
                isQuest: isQuest,
                isAccountsCenter: isAccountsCenter,
                isMetaAiLoggedIn: isMetaAiLoggedIn,
                isSelfie: isSelfie,
                isPostSelfieDone: isPostSelfieDone,
                isConfirmHuman: isConfirmHuman,
                isCaptchaActive: isCaptchaActive,
                hasCheckboxAnchor: hasCheckboxAnchor,
                hasCookieBanner: hasCookieBanner,
                hasSaveInfo: hasSaveInfo,
                hasContinueAs: hasContinueAs,
                isMetaAiUnauth: isMetaAiUnauth,
                isChooser: isChooser,
                hasPasswordInput: hasPasswordInput,
                hasEnterPwdInstead: hasEnterPwdInstead,
                hasEmailInput: hasEmailInput,
                hasMobileOrEmail: hasMobileOrEmail,
                hasOtpInput: hasOtpInput
              });
            })();
            """.trimIndent()
        )
    }

    private suspend fun openAccountsCenterFromMetaQuestIfNeeded(
        targetUrl: String,
        onLog: (String, Boolean) -> Unit
    ) {
        withContext(Dispatchers.Main) {
            runCatching { CookieManager.getInstance().flush() }
        }
        navigateAndWait(targetUrl, 25L)
        if (getWebViewUrl().contains("accountscenter.meta.com", ignoreCase = true)) {
            return
        }

        // If accountscenter.meta.com bounced back to Meta Quest (auth.meta.com), try Meta Quest's drawer Accounts Center link or root Accounts Center
        val clickedDrawerLink = evalJsJson(
            """
            (function() {
              var isVis = function(el) {
                if (!el || !el.isConnected) return false;
                var st = window.getComputedStyle(el);
                if (st.display === 'none' || st.visibility === 'hidden' || parseFloat(st.opacity || '1') < 0.05) return false;
                var r = el.getBoundingClientRect();
                return r && r.width > 12 && r.height > 12;
              };
              var ac = Array.from(document.querySelectorAll('a, button, [role="button"]')).find(function(el) {
                if (!isVis(el)) return false;
                var t = (el.innerText || el.textContent || el.getAttribute('aria-label') || '').replace(/\s+/g, ' ').trim().toLowerCase();
                var h = (el.getAttribute('href') || '').toLowerCase();
                return h.includes('accountscenter.meta.com') || t === 'accounts center' || t === 'account center';
              });
              if (ac) { ac.click(); return JSON.stringify({ clickedAc: true, clickedMenu: false }); }
              var menu = Array.from(document.querySelectorAll('button, [role="button"]')).find(function(el) {
                if (!isVis(el)) return false;
                var al = ((el.getAttribute('aria-label') || '') + ' ' + (el.title || '')).toLowerCase();
                var r = el.getBoundingClientRect();
                return al.includes('menu') || al.includes('navigation') || (!!el.querySelector('svg') && r.left < window.innerWidth * 0.25 && r.top < window.innerHeight * 0.25);
              });
              if (menu) { menu.click(); return JSON.stringify({ clickedAc: false, clickedMenu: true }); }
              return JSON.stringify({ clickedAc: false, clickedMenu: false });
            })();
            """.trimIndent()
        )
        if (clickedDrawerLink?.optBoolean("clickedMenu") == true) {
            waitTick(180L)
            runCatching { clickElement(listOf("Accounts Center", "Account Center", "a[href*=\"accountscenter.meta.com\"]"), 650L) }
            waitTick(350L)
        } else if (clickedDrawerLink?.optBoolean("clickedAc") == true) {
            waitTick(350L)
        }

        if (!getWebViewUrl().contains("accountscenter.meta.com", ignoreCase = true)) {
            onLog("Syncing Accounts Center session before opening setup...", false)
            navigateAndWait("https://accountscenter.meta.com/", 25L)
        }
        if (!getWebViewUrl().contains(targetUrl.substringAfter("accountscenter.meta.com"), ignoreCase = true)) {
            navigateAndWait(targetUrl, 25L)
        }
    }

    private suspend fun runReloginAndCheckpointFlow(
        ctx: CycleContext,
        logOutFirst: Boolean,
        targetUrlAfter: String?,
        onStepChanged: (AutomationStep) -> Unit,
        onLog: (String, Boolean) -> Unit
    ) {
        val loginEmail = ctx.email.ifBlank { ctx.initialHotmail }
        if (loginEmail.isBlank()) {
            throw IllegalStateException("No account email stored for Meta re-login flow")
        }

        onStepChanged(AutomationStep.RELOGIN_CHECKPOINT)
        if (logOutFirst) {
            clearAuthSessionAndOpenWaterfall(logOutFromChooserFirst = true, onLog = onLog)
        }

        var deadline = System.currentTimeMillis() + 90_000L
        var lastCheckboxTapMs = 0L
        var chooserClearCount = 0
        var saveFailCount = 0
        val submitBtnTargets = listOf("Continue", "Log in", "Login", "Next", "Submit", "button[type=\"submit\"]")

        while (System.currentTimeMillis() < deadline) {
            checkNotStopped()
            if (lastMainFrameError != null || lastMainFrameHttpStatus >= 500) {
                recoverFromNetworkErrorIfNeeded(onLog)
            }

            val st = classifyReloginState()
            if (st == null) {
                waitTick(30L)
                continue
            }
            if (st.optBoolean("isChromeErr") || st.optBoolean("isBlank")) {
                recoverFromNetworkErrorIfNeeded(onLog)
                waitTick(35L)
                continue
            }
            if (st.optBoolean("accessDenied")) {
                throw AccessDeniedResetException(st.optString("deniedReason", "access denied"))
            }
            val rateReason = st.optString("rateReason", "")
            if (rateReason.isNotBlank()) {
                throw IllegalStateException("Rate limit detected ($rateReason)")
            }

            val curUrl = st.optString("url", "")
            val isQuest = st.optBoolean("isQuest")
            val isAccountsCenter = st.optBoolean("isAccountsCenter")
            val isMetaAiLoggedIn = st.optBoolean("isMetaAiLoggedIn")

            // Zero-delay exit when logged in (Accounts Center, Meta Quest | LOG OUT, or Meta AI home)
            if (targetUrlAfter != null && (isAccountsCenter || isQuest || isMetaAiLoggedIn)) {
                if (!curUrl.contains("two_factor")) {
                    onLog(
                        if (isQuest) "Meta Quest | LOG OUT active — opening 2FA & phone setup immediately..."
                        else "Meta session verified — opening 2FA & phone setup immediately...",
                        false
                    )
                    openAccountsCenterFromMetaQuestIfNeeded(targetUrlAfter, onLog)
                } else {
                    onLog("Accounts Center 2FA ready — continuing immediately...", false)
                }
                return
            }

            if (targetUrlAfter == null && (isQuest || isAccountsCenter || isMetaAiLoggedIn)) {
                onLog("Meta session verified — continuing immediately...", false)
                return
            }

            // If checkpoint finished and landed on email OTP / edit-email before TempMail swap, return to runMetaOtpStep
            if (targetUrlAfter == null &&
                ctx.token.isBlank() &&
                !st.optBoolean("isConfirmHuman") &&
                !st.optBoolean("isCaptchaActive") &&
                !st.optBoolean("isSelfie") &&
                (st.optBoolean("hasOtpInput") || isEditEmailInputVisible())
            ) {
                onLog("Checkpoint cleared; continuing email OTP verification...", false)
                return
            }

            // Cookie banners
            if (st.optBoolean("hasCookieBanner")) {
                runCatching {
                    clickElement(listOf("Decline optional cookies", "Only allow essential cookies", "Allow all cookies"), 600L)
                }
                waitTick(45L)
                continue
            }

            // "Save your login info?" -> Save
            if (st.optBoolean("hasSaveInfo")) {
                val saveTarget = if (saveFailCount < 2) listOf("Save") else listOf("Not now", "Save")
                val res = runCatching { clickElement(saveTarget, 650L) }.getOrNull()
                waitTick(65L)
                if (res != null && waitForElement(listOf("Save your login info"), 35L) != null) {
                    val cx = res.optDouble("cx", -1.0)
                    val cy = res.optDouble("cy", -1.0)
                    val iw = res.optDouble("iw", 0.0)
                    val ih = res.optDouble("ih", 0.0)
                    if (cx > 0 && cy > 0 && iw > 0 && ih > 0) {
                        tapWebViewAtCssPoint(cx, cy, iw, ih)
                    }
                }
                saveFailCount++
                onLog("Handled Save your login info prompt.", false)
                waitTick(65L)
                continue
            }

            // "Continue as ..."
            if (st.optBoolean("hasContinueAs")) {
                val res = runCatching { clickElement(listOf("Continue as", "Continue"), 650L) }.getOrNull()
                waitTick(65L)
                if (res != null && waitForElement(listOf("Continue as"), 35L) != null) {
                    val cx = res.optDouble("cx", -1.0)
                    val cy = res.optDouble("cy", -1.0)
                    val iw = res.optDouble("iw", 0.0)
                    val ih = res.optDouble("ih", 0.0)
                    if (cx > 0 && cy > 0 && iw > 0 && ih > 0) tapWebViewAtCssPoint(cx, cy, iw, ih)
                }
                waitTick(65L)
                continue
            }

            // Post-Captcha Stage: "Upload Verification Selfie" -> immediate auto-upload & Continue
            if (st.optBoolean("isSelfie")) {
                handleVerificationSelfieScreen(onStepChanged = onStepChanged, onLog = onLog)
                onStepChanged(AutomationStep.RELOGIN_CHECKPOINT)
                deadline = System.currentTimeMillis() + 90_000L
                continue
            }

            // Post-selfie confirmation prompts ("Thanks for submitting", "Done", "Back to Meta AI")
            if (st.optBoolean("isPostSelfieDone")) {
                runCatching { clickElement(listOf("Back to Meta AI", "Continue to Meta AI", "Done", "OK"), 650L) }
                waitTick(65L)
                continue
            }

            // Checkpoint Stage 1: "Confirm that you're human" -> Continue / Confirm
            if (st.optBoolean("isConfirmHuman")) {
                onLog("Confirm Human screen detected — clicking Continue...", false)
                val btnTargets = listOf("Continue", "Confirm", "Confirm human", "button[type=\"submit\"]")
                val res = runCatching { clickElement(btnTargets, 700L) }.getOrNull()
                waitTick(70L)
                if (isConfirmHumanScreen() && res != null) {
                    val fresh = measureElementCenter(btnTargets)?.takeIf { it.optBoolean("ok") } ?: res
                    val cx = fresh.optDouble("cx", -1.0)
                    val cy = fresh.optDouble("cy", -1.0)
                    val iw = fresh.optDouble("iw", 0.0)
                    val ih = fresh.optDouble("ih", 0.0)
                    if (cx > 0 && cy > 0 && iw > 0 && ih > 0) {
                        tapWebViewAtCssPoint(cx, cy, iw, ih)
                    }
                }
                waitTick(90L)
                continue
            }

            // Checkpoint Stage 3: Captcha challenge -> PAUSE for manual/extension solve, immediately catch selfie after!
            if (st.optBoolean("isCaptchaActive")) {
                onStepChanged(AutomationStep.MANUAL_CAPTCHA)
                onLog("Captcha appeared on Tab $tabNumber — waiting for manual or extension solve...", false)
                val captchaDeadline = System.currentTimeMillis() + 300_000L
                while (System.currentTimeMillis() < captchaDeadline) {
                    checkNotStopped()
                    stateDetector.markHeartbeat("manual_captcha")
                    delay(260L)
                    if (!isCaptchaChallengeActive()) {
                        waitTick(90L)
                        if (!isCaptchaChallengeActive()) break
                    }
                }
                if (isCaptchaChallengeActive()) {
                    throw IllegalStateException("Timed out waiting for manual Captcha solve")
                }
                if (isVerificationSelfieScreen()) {
                    handleVerificationSelfieScreen(onStepChanged = onStepChanged, onLog = onLog)
                }
                onStepChanged(AutomationStep.RELOGIN_CHECKPOINT)
                onLog("Captcha solved! Advancing immediately...", false)
                deadline = System.currentTimeMillis() + 90_000L
                continue
            }

            // Checkpoint Stage 2: Empty checkbox
            val nowMs = System.currentTimeMillis()
            if (st.optBoolean("hasCheckboxAnchor") && (nowMs - lastCheckboxTapMs) > 1_600L && findAndClickEmptyCheckbox()) {
                lastCheckboxTapMs = System.currentTimeMillis()
                onLog("Clicked human verification checkbox...", false)
                waitTick(280L)
                continue
            }

            // Unauthenticated dark meta.ai home with "Log in" button
            if (st.optBoolean("isMetaAiUnauth")) {
                onLog("Meta AI shows Log in button — tapping Log in...", false)
                val loginTargets = listOf("a[href*=\"auth.meta.com\"]", "Log in", "Login", "Sign in", "Log in or sign up")
                val res = runCatching { clickElement(loginTargets, 700L) }.getOrNull()
                waitTick(75L)
                if (isUnauthenticatedMetaAiHome() && res != null) {
                    val cx = res.optDouble("cx", -1.0)
                    val cy = res.optDouble("cy", -1.0)
                    val iw = res.optDouble("iw", 0.0)
                    val ih = res.optDouble("ih", 0.0)
                    if (cx > 0 && cy > 0 && iw > 0 && ih > 0) tapWebViewAtCssPoint(cx, cy, iw, ih)
                }
                waitTick(90L)
                continue
            }

            // Account chooser
            if (st.optBoolean("isChooser")) {
                val altAccountBtn = waitForElement(
                    listOf("Log in to another account", "Use another account", "Switch account", "Create new account"),
                    60L
                )
                if (altAccountBtn != null) {
                    runCatching { clickElement(listOf(altAccountBtn), 650L) }
                    waitTick(85L)
                    continue
                }
                if (chooserClearCount < 2) {
                    chooserClearCount++
                    clearAuthSessionAndOpenWaterfall(logOutFromChooserFirst = true, onLog = onLog)
                    waitTick(85L)
                    continue
                }
            }

            // Password input screen
            if (st.optBoolean("hasPasswordInput")) {
                if (fillPasswordFieldIfVisible()) {
                    onLog("Filled password — logging in...", false)
                    waitTick(35L)
                    val clickRes = runCatching { clickElement(submitBtnTargets, 700L) }.getOrNull()
                    waitTick(85L)
                    if (waitForElement(listOf("input[type=\"password\"]"), 40L) != null && clickRes != null) {
                        val fresh = measureElementCenter(submitBtnTargets)?.takeIf { it.optBoolean("ok") } ?: clickRes
                        val cx = fresh.optDouble("cx", -1.0)
                        val cy = fresh.optDouble("cy", -1.0)
                        val iw = fresh.optDouble("iw", 0.0)
                        val ih = fresh.optDouble("ih", 0.0)
                        if (cx > 0 && cy > 0 && iw > 0 && ih > 0) {
                            tapWebViewAtCssPoint(cx, cy, iw, ih)
                        }
                    }
                    waitTick(110L)
                    continue
                }
            }

            // "Check your emails" -> "Enter password instead"
            if (st.optBoolean("hasEnterPwdInstead")) {
                onLog("Clicking Enter password instead...", false)
                val pwdInsteadTargets = listOf("Enter password instead", "Use password instead", "Log in with password")
                val res = runCatching { clickElement(pwdInsteadTargets, 700L) }.getOrNull()
                waitTick(80L)
                if (waitForElement(pwdInsteadTargets, 40L) != null && res != null) {
                    val fresh = measureElementCenter(pwdInsteadTargets)?.takeIf { it.optBoolean("ok") } ?: res
                    val cx = fresh.optDouble("cx", -1.0)
                    val cy = fresh.optDouble("cy", -1.0)
                    val iw = fresh.optDouble("iw", 0.0)
                    val ih = fresh.optDouble("ih", 0.0)
                    if (cx > 0 && cy > 0 && iw > 0 && ih > 0) {
                        tapWebViewAtCssPoint(cx, cy, iw, ih)
                    }
                }
                waitTick(85L)
                continue
            }

            // "What's your mobile number or email address?" -> fill email + Continue
            if (st.optBoolean("hasEmailInput")) {
                onLog("Entering email ($loginEmail)...", false)
                fillInput(EMAIL_INPUT_SELECTORS, loginEmail)
                waitTick(35L)
                val clickRes = runCatching { clickElement(submitBtnTargets, 700L) }.getOrNull()
                waitTick(85L)
                if (waitForElement(EMAIL_INPUT_SELECTORS, 40L) != null && clickRes != null) {
                    val fresh = measureElementCenter(submitBtnTargets)?.takeIf { it.optBoolean("ok") } ?: clickRes
                    val cx = fresh.optDouble("cx", -1.0)
                    val cy = fresh.optDouble("cy", -1.0)
                    val iw = fresh.optDouble("iw", 0.0)
                    val ih = fresh.optDouble("ih", 0.0)
                    if (cx > 0 && cy > 0 && iw > 0 && ih > 0) {
                        tapWebViewAtCssPoint(cx, cy, iw, ih)
                    }
                }
                waitTick(100L)
                continue
            }

            // "Log in or create an account" -> "Use mobile number or email address"
            if (st.optBoolean("hasMobileOrEmail")) {
                onLog("Selecting Use mobile number or email address...", false)
                val mobileOpts = listOf(
                    "Use mobile number or email address",
                    "Use mobile number or email",
                    "Use phone number or email",
                    "Use email address",
                    "Continue with mobile number or email",
                    "Continue with email"
                )
                val res = runCatching { clickElement(mobileOpts, 700L) }.getOrNull()
                waitTick(75L)
                if (waitForElement(EMAIL_INPUT_SELECTORS, 45L) == null && res != null) {
                    val fresh = measureElementCenter(mobileOpts)?.takeIf { it.optBoolean("ok") } ?: res
                    val cx = fresh.optDouble("cx", -1.0)
                    val cy = fresh.optDouble("cy", -1.0)
                    val iw = fresh.optDouble("iw", 0.0)
                    val ih = fresh.optDouble("ih", 0.0)
                    if (cx > 0 && cy > 0 && iw > 0 && ih > 0) {
                        tapWebViewAtCssPoint(cx, cy, iw, ih)
                    }
                }
                waitTick(85L)
                continue
            }

            // Fallback: OTP requested during relogin
            if (st.optBoolean("hasOtpInput") && ctx.token.isNotBlank() && ctx.email.isNotBlank()) {
                val otpCode = tempMailClient.waitForCode(
                    email = ctx.email,
                    token = ctx.token,
                    timeoutMs = 35_000L,
                    excludeIds = ctx.preOtpMailIds,
                    isAborted = { isStopped }
                )
                if (otpCode != null) {
                    onLog("Received relogin OTP: $otpCode — filling...", false)
                    fillOtpCode(otpCode)
                    runCatching { clickElement(listOf("Confirm", "Continue", "Next", "Submit"), 750L) }
                    waitTick(110L)
                    continue
                }
            }

            waitTick(30L)
        }

        if (targetUrlAfter != null) {
            navigateAndWait(targetUrlAfter, 30L)
            if (!getWebViewUrl().contains("accountscenter.meta.com", ignoreCase = true) || isMetaAccountChooserPage()) {
                throw IllegalStateException("Meta re-login flow did not reach Accounts Center")
            }
            return
        }
        if (!isMetaLoggedInWithoutOtp() && !isEditEmailInputVisible() && !isMetaOtpInputPresent()) {
            throw IllegalStateException("Meta re-login flow timed out")
        }
    }

    private suspend fun runMetaOtpStep(
        ctx: CycleContext,
        onStepChanged: (AutomationStep) -> Unit,
        onLog: (String, Boolean) -> Unit
    ) {
        // Phase 1: Ensure we reach Meta AI's OTP screen or edit-email dialog (or detect clean direct login / recovery screen)
        val waitInputDeadline = System.currentTimeMillis() + POLL_ELEMENT_MS
        var otpScreenReady = false
        var editScreenAlreadyOpen = false
        while (System.currentTimeMillis() < waitInputDeadline) {
            checkNotStopped()
            if (isMetaLoggedInWithoutOtp(allowPostOtpChatPhrases = true)) {
                onLog("Meta AI logged in directly; opening auth.meta.com/?waterfall_id...", false)
                return
            }
            if (isEditEmailInputVisible()) {
                editScreenAlreadyOpen = true
                otpScreenReady = true
                break
            }
            if (isMetaOtpInputPresent()) {
                otpScreenReady = true
                break
            }
            if (lastMainFrameError != null || lastMainFrameHttpStatus >= 500) {
                recoverFromNetworkErrorIfNeeded(onLog)
            }
            val (limited, reason) = detectRateLimitOrBlock()
            if (limited) throw IllegalStateException("Rate limit detected ($reason)")

            if (isVerificationSelfieScreen() ||
                isConfirmHumanScreen() || isCaptchaChallengeActive() ||
                isMetaAccountChooserPage() || isUnauthenticatedMetaAiHome() ||
                waitForElement(listOf("Enter password instead", "Save your login info?"), 45L) != null
            ) {
                onLog("Auth/checkpoint screen detected before OTP — completing with account email...", false)
                runReloginAndCheckpointFlow(
                    ctx = ctx,
                    logOutFirst = isMetaAccountChooserPage(),
                    targetUrlAfter = null,
                    onStepChanged = onStepChanged,
                    onLog = onLog
                )
                onStepChanged(AutomationStep.VERIFY_META_OTP)
                if (isMetaLoggedInWithoutOtp(allowPostOtpChatPhrases = true)) return
                if (isEditEmailInputVisible()) {
                    editScreenAlreadyOpen = true
                    otpScreenReady = true
                    break
                }
                if (isMetaOtpInputPresent()) {
                    otpScreenReady = true
                    break
                }
                continue
            }

            if (waitForElement(listOf("Continue as"), 45L) != null) {
                val contAs = runCatching { clickElement(listOf("Continue as", "Continue"), 750L) }.getOrNull()
                waitTick(85L)
                val fresh = measureElementCenter(listOf("Continue as", "Continue"))?.takeIf { it.optBoolean("ok") } ?: contAs
                if (fresh != null && waitForElement(listOf("Continue as"), 45L) != null) {
                    val cx = fresh.optDouble("cx", -1.0)
                    val cy = fresh.optDouble("cy", -1.0)
                    val iw = fresh.optDouble("iw", 0.0)
                    val ih = fresh.optDouble("ih", 0.0)
                    if (cx > 0 && cy > 0 && iw > 0 && ih > 0) {
                        tapWebViewAtCssPoint(cx, cy, iw, ih)
                    }
                }
                waitTick(90L)
                continue
            }
            if (waitForElement(META_CONFIRM_SCREEN_TARGETS, 45L) != null) {
                val btnTargets = listOf("Confirm", "Continue", "Send code", "Get code", "Next", "button[type=\"submit\"]")
                val res = runCatching { clickElement(btnTargets, 750L) }.getOrNull()
                waitTick(85L)
                if (!isMetaOtpInputPresent() && res != null) {
                    val fresh = measureElementCenter(btnTargets)?.takeIf { it.optBoolean("ok") } ?: res
                    val cx = fresh.optDouble("cx", -1.0)
                    val cy = fresh.optDouble("cy", -1.0)
                    val iw = fresh.optDouble("iw", 0.0)
                    val ih = fresh.optDouble("ih", 0.0)
                    if (cx > 0 && cy > 0 && iw > 0 && ih > 0) {
                        tapWebViewAtCssPoint(cx, cy, iw, ih)
                    }
                }
                waitTick(90L)
                continue
            }
            waitTick(50L)
        }

        if (!otpScreenReady) {
            if (isMetaLoggedInWithoutOtp(allowPostOtpChatPhrases = true)) {
                onLog("Meta AI session active; opening auth.meta.com/?waterfall_id...", false)
                return
            }
            if (isVerificationSelfieScreen() ||
                isConfirmHumanScreen() || isCaptchaChallengeActive() ||
                isMetaAccountChooserPage() || isUnauthenticatedMetaAiHome()
            ) {
                runReloginAndCheckpointFlow(
                    ctx = ctx,
                    logOutFirst = isMetaAccountChooserPage(),
                    targetUrlAfter = null,
                    onStepChanged = onStepChanged,
                    onLog = onLog
                )
                onStepChanged(AutomationStep.VERIFY_META_OTP)
                if (isMetaLoggedInWithoutOtp(allowPostOtpChatPhrases = true)) return
                if (isEditEmailInputVisible()) {
                    editScreenAlreadyOpen = true
                    otpScreenReady = true
                } else if (isMetaOtpInputPresent()) {
                    otpScreenReady = true
                } else {
                    return
                }
            } else {
                throw IllegalStateException("Meta AI OTP input screen did not appear")
            }
        }

        val editSubmitTargets = listOf(
            "Continue", "Next", "Save", "Update", "Send code", "Get code", "Confirm", "Submit", "button[type=\"submit\"]"
        )

        // Phase 1B: Tap "Edit mobile number or email address", generate fresh TempMail, fill & submit so OTP arrives on TempMail
        if (!ctx.swappedToTempMail || !ctx.emailGeneratedInCycle || ctx.email.isBlank()) {
            if (!editScreenAlreadyOpen && !isEditEmailInputVisible()) {
                onLog("OTP requested — clicking Edit mobile number or email address...", false)
                val editTargets = listOf(
                    "Edit mobile number or email address",
                    "Edit mobile number or email",
                    "Edit email address",
                    "Edit email",
                    "Change email address",
                    "Change email",
                    "Update email address",
                    "Update email",
                    "Edit contact info",
                    "Use a different email"
                )
                val openEditDeadline = System.currentTimeMillis() + 20_000L
                while (System.currentTimeMillis() < openEditDeadline && !isEditEmailInputVisible()) {
                    checkNotStopped()
                    if (isPageLoading) waitForLoadingToFinish(1_800L)
                    recoverFromNetworkErrorIfNeeded(onLog)
                    if (waitForElement(listOf("input[type=\"password\"]", "re-enter your password"), 80L) != null) {
                        fillPasswordFieldIfVisible()
                        runCatching { clickElement(editSubmitTargets, 1100L) }
                        waitTick(220L)
                        continue
                    }
                    val matched = waitForElement(editTargets, 160L)
                    if (matched != null) {
                        val ordered = listOf(matched) + editTargets.filter { it != matched }
                        val res = runCatching { clickElement(ordered, 1100L) }.getOrNull()
                        waitTick(180L)
                        if (isEditEmailInputVisible()) break
                        val fresh = measureElementCenter(ordered)?.takeIf { it.optBoolean("ok") } ?: res
                        if (fresh != null) {
                            val cx = fresh.optDouble("cx", -1.0)
                            val cy = fresh.optDouble("cy", -1.0)
                            val iw = fresh.optDouble("iw", 0.0)
                            val ih = fresh.optDouble("ih", 0.0)
                            if (cx > 0 && cy > 0 && iw > 0 && ih > 0) {
                                tapWebViewAtCssPoint(cx, cy, iw, ih)
                                waitTick(200L)
                            }
                        }
                    } else {
                        val hotmailLocalQuoted = JSONObject.quote(ctx.initialHotmail.substringBefore("@").lowercase())
                        val fallbackHit = evalJsJson(
                            """
                            (function() {
                              var hmLocal = $hotmailLocalQuoted;
                              var isVis = function(el) {
                                if (!el || !el.isConnected) return false;
                                var cur = el;
                                while (cur && cur.nodeType === 1) {
                                  var st = window.getComputedStyle(cur);
                                  if (st.display === 'none' || st.visibility === 'hidden' || st.opacity === '0') return false;
                                  cur = cur.parentElement;
                                }
                                var r = el.getBoundingClientRect();
                                return r && r.width > 20 && r.height > 12;
                              };
                              var cands = Array.from(document.querySelectorAll('a, button, [role="button"], [role="link"], [tabindex="0"], span, div'))
                                .filter(function(el) {
                                  if (!isVis(el)) return false;
                                  var t = (el.innerText || el.textContent || el.getAttribute('aria-label') || '').replace(/\s+/g, ' ').trim().toLowerCase();
                                  if (!t || t.length > 90) return false;
                                  var hasAction = t.includes('edit') || t.includes('change') || t.includes('update') || t.includes('different');
                                  var hasTarget = t.includes('email') || t.includes('mobile') || t.includes('number') || t.includes('contact');
                                  return (hasAction && hasTarget) || (hmLocal && t.includes(hmLocal) && hasAction);
                                })
                                .sort(function(a, b) {
                                  return ((a.innerText || '').length) - ((b.innerText || '').length);
                                });
                              $JS_SCROLL_IF_NEEDED
                              var hit = cands[0];
                              if (!hit) return JSON.stringify({ ok: false });
                              scrollIfOffscreen(hit);
                              var r = hit.getBoundingClientRect();
                              var vv = window.visualViewport;
                              var ox = vv ? (vv.offsetLeft || 0) : 0;
                              var oy = vv ? (vv.offsetTop || 0) : 0;
                              var iw = (vv && vv.width > 0) ? vv.width : window.innerWidth;
                              var ih = (vv && vv.height > 0) ? vv.height : window.innerHeight;
                              try { hit.click(); } catch(e) {}
                              return JSON.stringify({ ok: true, cx: r.left + r.width / 2 - ox, cy: r.top + r.height / 2 - oy, iw: iw, ih: ih });
                            })();
                            """.trimIndent()
                        )
                        if (fallbackHit?.optBoolean("ok") == true) {
                            waitTick(85L)
                            if (isEditEmailInputVisible()) break
                            val cx = fallbackHit.optDouble("cx", -1.0)
                            val cy = fallbackHit.optDouble("cy", -1.0)
                            val iw = fallbackHit.optDouble("iw", 0.0)
                            val ih = fallbackHit.optDouble("ih", 0.0)
                            if (cx > 0 && cy > 0 && iw > 0 && ih > 0) {
                                tapWebViewAtCssPoint(cx, cy, iw, ih)
                                waitTick(95L)
                            }
                        } else {
                            waitTick(60L)
                        }
                    }
                }
                if (!isEditEmailInputVisible()) {
                    throw IllegalStateException("Edit mobile number or email address input did not open")
                }
            }

            onLog("Generating TempMail Plus inbox to replace Hotmail...", false)
            val session = tempMailClient.generateRandomEmail { isStopped }
            ctx.email = session.email
            ctx.token = session.token
            ctx.emailGeneratedInCycle = true
            ctx.swappedToTempMail = true
            ctx.metaOtpCode = ""
            ctx.preOtpMailIds = emptySet()
            onLog("TempMail ready: ${ctx.email} — filling into edit form...", false)

            fillInput(EMAIL_INPUT_SELECTORS, ctx.email)
            waitTick(45L)

            val submitEditDeadline = System.currentTimeMillis() + 25_000L
            var submitClicks = 0
            while (System.currentTimeMillis() < submitEditDeadline) {
                checkNotStopped()
                if (!isEditEmailInputVisible() && isMetaOtpInputPresent()) {
                    onLog("TempMail submitted; waiting for OTP on ${ctx.email}...", false)
                    break
                }
                if (isMetaLoggedInWithoutOtp(allowPostOtpChatPhrases = true)) {
                    onLog("Meta AI logged in after email update; opening auth.meta.com/?waterfall_id...", false)
                    return
                }
                if (lastMainFrameError != null || lastMainFrameHttpStatus >= 500) {
                    recoverFromNetworkErrorIfNeeded(onLog)
                }
                val (limited, reason) = detectRateLimitOrBlock()
                if (limited) throw IllegalStateException("Rate limit detected ($reason)")

                if (waitForElement(listOf("Continue as"), 45L) != null) {
                    runCatching { clickElement(listOf("Continue as", "Continue"), 700L) }
                    waitTick(85L)
                    continue
                }
                if (waitForElement(META_CONFIRM_SCREEN_TARGETS, 45L) != null) {
                    runCatching { clickElement(editSubmitTargets, 700L) }
                    waitTick(85L)
                    continue
                }
                if (isEditEmailInputVisible()) {
                    val curVal = getInputValueBySelectors(EMAIL_INPUT_SELECTORS).orEmpty().trim()
                    if (!curVal.equals(ctx.email, ignoreCase = true)) {
                        fillInput(EMAIL_INPUT_SELECTORS, ctx.email)
                        waitTick(45L)
                    }
                    val clickRes = runCatching { clickElement(editSubmitTargets, 750L) }.getOrNull()
                    submitClicks++
                    waitTick(80L)
                    if (!isEditEmailInputVisible() && isMetaOtpInputPresent()) {
                        onLog("TempMail submitted; waiting for OTP on ${ctx.email}...", false)
                        break
                    }
                    if (clickRes != null && isEditEmailInputVisible()) {
                        val fresh = measureElementCenter(editSubmitTargets)?.takeIf { it.optBoolean("ok") } ?: clickRes
                        val cx = fresh.optDouble("cx", -1.0)
                        val cy = fresh.optDouble("cy", -1.0)
                        val iw = fresh.optDouble("iw", 0.0)
                        val ih = fresh.optDouble("ih", 0.0)
                        if (cx > 0 && cy > 0 && iw > 0 && ih > 0) {
                            tapWebViewAtCssPoint(cx, cy, iw, ih)
                            waitTick(80L)
                        }
                        if (submitClicks % 2 == 0 && isEditEmailInputVisible()) {
                            pressEnterOnWebView()
                            waitTick(75L)
                        }
                    }
                }
                waitTick(60L)
            }
            if (isEditEmailInputVisible()) {
                throw IllegalStateException("Edit email screen stayed open after submitting TempMail")
            }
        } else if (isEditEmailInputVisible()) {
            val curVal = getInputValueBySelectors(EMAIL_INPUT_SELECTORS).orEmpty().trim()
            if (!curVal.equals(ctx.email, ignoreCase = true)) {
                fillInput(EMAIL_INPUT_SELECTORS, ctx.email)
                waitTick(45L)
            }
            val submitDeadline = System.currentTimeMillis() + 20_000L
            while (System.currentTimeMillis() < submitDeadline && isEditEmailInputVisible()) {
                checkNotStopped()
                val res = runCatching { clickElement(editSubmitTargets, 750L) }.getOrNull()
                waitTick(85L)
                if (isEditEmailInputVisible() && res != null) {
                    val fresh = measureElementCenter(editSubmitTargets)?.takeIf { it.optBoolean("ok") } ?: res
                    val cx = fresh.optDouble("cx", -1.0)
                    val cy = fresh.optDouble("cy", -1.0)
                    val iw = fresh.optDouble("iw", 0.0)
                    val ih = fresh.optDouble("ih", 0.0)
                    if (cx > 0 && cy > 0 && iw > 0 && ih > 0) tapWebViewAtCssPoint(cx, cy, iw, ih)
                }
                waitTick(85L)
            }
        }

        // Phase 2: Poll TempMail Plus and fill + confirm OTP directly inside Meta AI
        onLog("Polling TempMail Plus for Meta AI 6-digit OTP (${ctx.email})...", false)
        var currentCode = ctx.metaOtpCode.ifBlank {
            tempMailClient.waitForCode(
                email = ctx.email,
                token = ctx.token,
                timeoutMs = CODE_TIMEOUT_MS,
                excludeIds = ctx.preOtpMailIds,
                isAborted = { isStopped }
            ) ?: throw IllegalStateException("Meta AI OTP code not received within timeout")
        }
        ctx.metaOtpCode = currentCode
        onLog("Meta AI OTP received: $currentCode — entering directly on Meta AI...", false)
        fillOtpCode(currentCode)

        val submitTargets = listOf("Confirm", "Verify", "Continue", "Next", "Done", "Submit", "button[type=\"submit\"]")
        val confirmDeadline = System.currentTimeMillis() + 45_000L
        var lastOtpRefillAt = System.currentTimeMillis()
        var lastResendAt = 0L
        var clickCount = 0

        while (System.currentTimeMillis() < confirmDeadline) {
            checkNotStopped()
            if (isMetaLoggedInWithoutOtp(allowPostOtpChatPhrases = true)) {
                onLog("Meta AI OTP confirmed — opening auth.meta.com/?waterfall_id immediately!", false)
                return
            }
            if (lastMainFrameError != null || lastMainFrameHttpStatus >= 500) {
                recoverFromNetworkErrorIfNeeded(onLog)
            }
            val (limited, reason) = detectRateLimitOrBlock()
            if (limited) throw IllegalStateException("Rate limit detected ($reason)")

            // Post-OTP redirect to auth/checkpoint screens -> jump right into relogin handler
            if (!isMetaOtpInputPresent() &&
                (isVerificationSelfieScreen() || isConfirmHumanScreen() || isCaptchaChallengeActive() ||
                    isMetaAccountChooserPage() || isUnauthenticatedMetaAiHome() ||
                    waitForElement(
                        listOf("Enter password instead", "Save your login info?", "Use mobile number or email address", "Log in or create an account"),
                        45L
                    ) != null)
            ) {
                if (!isMetaLoggedInWithoutOtp(allowPostOtpChatPhrases = true) && !isMetaOtpInputPresent()) {
                    onLog("Post-OTP login/checkpoint detected on Tab $tabNumber — continuing with ${ctx.email}...", false)
                    runReloginAndCheckpointFlow(
                        ctx = ctx,
                        logOutFirst = isMetaAccountChooserPage(),
                        targetUrlAfter = null,
                        onStepChanged = onStepChanged,
                        onLog = onLog
                    )
                    onStepChanged(AutomationStep.VERIFY_META_OTP)
                    if (!isMetaLoggedInWithoutOtp(allowPostOtpChatPhrases = true) && (isEditEmailInputVisible() || isMetaOtpInputPresent())) {
                        runMetaOtpStep(ctx, onStepChanged, onLog)
                    }
                    return
                }
            }

            if (waitForElement(listOf("Continue as"), 45L) != null) {
                val contAs = runCatching { clickElement(listOf("Continue as", "Continue"), 750L) }.getOrNull()
                waitTick(80L)
                if (waitForElement(listOf("Continue as"), 45L) != null && contAs != null) {
                    val fresh = measureElementCenter(listOf("Continue as", "Continue"))?.takeIf { it.optBoolean("ok") } ?: contAs
                    val cx = fresh.optDouble("cx", -1.0)
                    val cy = fresh.optDouble("cy", -1.0)
                    val iw = fresh.optDouble("iw", 0.0)
                    val ih = fresh.optDouble("ih", 0.0)
                    if (cx > 0 && cy > 0 && iw > 0 && ih > 0) {
                        tapWebViewAtCssPoint(cx, cy, iw, ih)
                    }
                }
                waitTick(85L)
                continue
            }

            // Check if Meta reported an expired/incorrect code and resend cleanly
            val invalidCodeHint = waitForElement(
                listOf("invalid code", "incorrect code", "code isn't valid", "expired", "check your code", "try another code"),
                45L
            )
            val now = System.currentTimeMillis()
            if (invalidCodeHint != null && now - lastResendAt > 12_000L) {
                val prevIds = runCatching {
                    tempMailClient.getInboxMailIds(ctx.email, ctx.token) { isStopped }.toSet()
                }.getOrDefault(ctx.preOtpMailIds)
                ctx.preOtpMailIds = ctx.preOtpMailIds + prevIds
                val resendBtn = waitForElement(listOf("Resend code", "Send code again", "Send new code", "Request new code"), 80L)
                if (resendBtn != null) {
                    runCatching { clickElement(listOf(resendBtn), 750L) }
                    lastResendAt = now
                    onLog("Requested fresh Meta AI OTP...", false)
                    val freshCode = tempMailClient.waitForCode(
                        email = ctx.email,
                        token = ctx.token,
                        timeoutMs = 30_000L,
                        excludeIds = ctx.preOtpMailIds,
                        isAborted = { isStopped }
                    )
                    if (freshCode != null && freshCode != currentCode) {
                        currentCode = freshCode
                        ctx.metaOtpCode = freshCode
                        onLog("New Meta AI OTP received: $freshCode", false)
                        fillOtpCode(freshCode)
                        lastOtpRefillAt = System.currentTimeMillis()
                    }
                }
            }

            if (isMetaOtpInputPresent()) {
                val clickRes = runCatching { clickElement(submitTargets, 750L) }.getOrNull()
                clickCount++
                if (isMetaLoggedInWithoutOtp(allowPostOtpChatPhrases = true)) {
                    onLog("Meta AI OTP confirmed — opening auth.meta.com/?waterfall_id immediately!", false)
                    return
                }
                waitTick(60L)
                if (isMetaLoggedInWithoutOtp(allowPostOtpChatPhrases = true)) {
                    onLog("Meta AI OTP confirmed — opening auth.meta.com/?waterfall_id immediately!", false)
                    return
                }

                if (clickRes != null && isMetaOtpInputPresent()) {
                    val fresh = measureElementCenter(submitTargets)?.takeIf { it.optBoolean("ok") } ?: clickRes
                    val cx = fresh.optDouble("cx", -1.0)
                    val cy = fresh.optDouble("cy", -1.0)
                    val iw = fresh.optDouble("iw", 0.0)
                    val ih = fresh.optDouble("ih", 0.0)
                    if (cx > 0 && cy > 0 && iw > 0 && ih > 0) {
                        tapWebViewAtCssPoint(cx, cy, iw, ih)
                        if (isMetaLoggedInWithoutOtp(allowPostOtpChatPhrases = true)) {
                            onLog("Meta AI OTP confirmed — opening auth.meta.com/?waterfall_id immediately!", false)
                            return
                        }
                        waitTick(55L)
                    }
                    if (clickCount % 2 == 0 && !isMetaLoggedInWithoutOtp(allowPostOtpChatPhrases = true) && isMetaOtpInputPresent()) {
                        pressEnterOnWebView()
                    }
                }
                if (System.currentTimeMillis() - lastOtpRefillAt > 4500L && !isMetaLoggedInWithoutOtp(allowPostOtpChatPhrases = true) && isMetaOtpInputPresent()) {
                    fillOtpCode(currentCode)
                    lastOtpRefillAt = System.currentTimeMillis()
                }
            }
            waitTick(25L)
        }

        if (isVerificationSelfieScreen() ||
            isConfirmHumanScreen() || isCaptchaChallengeActive() ||
            isMetaAccountChooserPage() || isUnauthenticatedMetaAiHome()
        ) {
            runReloginAndCheckpointFlow(
                ctx = ctx,
                logOutFirst = isMetaAccountChooserPage(),
                targetUrlAfter = null,
                onStepChanged = onStepChanged,
                onLog = onLog
            )
            onStepChanged(AutomationStep.VERIFY_META_OTP)
            if (!isMetaLoggedInWithoutOtp(allowPostOtpChatPhrases = true) && (isEditEmailInputVisible() || isMetaOtpInputPresent())) {
                runMetaOtpStep(ctx, onStepChanged, onLog)
            }
            return
        }

        if (isMetaLoggedInWithoutOtp(allowPostOtpChatPhrases = true) || !isMetaOtpInputPresent()) {
            onLog("Meta AI OTP step completed.", false)
            return
        }
        throw IllegalStateException("Timed out waiting for Meta AI OTP confirmation")
    }

    private suspend fun runSms2FaStep(
        step: AutomationStep,
        ctx: CycleContext,
        onStepChanged: (AutomationStep) -> Unit,
        onLog: (String, Boolean) -> Unit
    ) {
        when (step) {
            AutomationStep.OPEN_2FA_URL -> {
                val twoFaUrl = "https://accountscenter.meta.com/password_and_security/two_factor"
                val curUrl = getWebViewUrl().lowercase()
                val alreadyIn2Fa = curUrl.contains("accountscenter.meta.com") &&
                    waitForElement(
                        listOf("Get started", "Add additional method", "Additional methods", "Add a method", "Text message (SMS) or WhatsApp", "Text message (SMS)", "SMS or WhatsApp"),
                        85L
                    ) != null
                if (!alreadyIn2Fa) {
                    val reloginSt = if (curUrl.contains("auth.meta.com") || curUrl.contains("accountscenter.meta.com") || curUrl.contains("checkpoint")) {
                        classifyReloginState()
                    } else null
                    val alreadyQuestOrAc = reloginSt?.optBoolean("isQuest") == true ||
                        reloginSt?.optBoolean("isAccountsCenter") == true ||
                        curUrl.contains("accountscenter.meta.com")
                    if (alreadyQuestOrAc) {
                        onLog("Meta Quest / Accounts Center session active — opening 2FA & phone setup immediately...", false)
                        openAccountsCenterFromMetaQuestIfNeeded(twoFaUrl, onLog)
                    } else {
                        val onAuthMidFlow = (curUrl.contains("auth.meta.com") || curUrl.contains("checkpoint")) &&
                            reloginSt?.optBoolean("isChooser") != true
                        onLog("Opening https://auth.meta.com/?waterfall_id immediately for account login & verification...", false)
                        runReloginAndCheckpointFlow(
                            ctx = ctx,
                            logOutFirst = !onAuthMidFlow,
                            targetUrlAfter = twoFaUrl,
                            onStepChanged = onStepChanged,
                            onLog = onLog
                        )
                        onStepChanged(AutomationStep.OPEN_2FA_URL)
                    }
                }
            }

            AutomationStep.CLICK_GET_STARTED -> {
                val smsMethodTargets = listOf(
                    "Text message (SMS) or WhatsApp",
                    "Text message (SMS)",
                    "SMS or WhatsApp"
                )
                val qrScreenTargets = listOf(
                    "Scan this barcode/QR code",
                    "barcode/QR code",
                    "Scan this QR code",
                    "Copy key",
                    "We recommend downloading Duo Mobile",
                    "Set up via third-party app",
                    "Instructions for setup",
                    "Connect device",
                    "Get your code from your authentication app"
                )
                val phoneTargets = listOf(
                    "input[type=\"tel\"]",
                    "input[name*=\"phone\" i]",
                    "input[name*=\"mobile\" i]",
                    "Enter your phone number",
                    "Add a phone number"
                )
                var deadline = System.currentTimeMillis() + LONG_POLL_MS
                while (System.currentTimeMillis() < deadline) {
                    checkNotStopped()
                    if (waitForElement(smsMethodTargets + phoneTargets, 110L) != null) {
                        return
                    }
                    val uNow = getWebViewUrl().lowercase()
                    if (uNow.contains("auth.meta.com") || uNow.contains("checkpoint")) {
                        val reloginSt = classifyReloginState()
                        if (reloginSt?.optBoolean("isQuest") == true) {
                            onLog("Meta Quest | LOG OUT active — opening 2FA setup...", false)
                            openAccountsCenterFromMetaQuestIfNeeded("https://accountscenter.meta.com/password_and_security/two_factor", onLog)
                            waitTick(60L)
                            continue
                        }
                        onLog("2FA session requires Meta re-login — continuing on auth.meta.com...", false)
                        runReloginAndCheckpointFlow(
                            ctx = ctx,
                            logOutFirst = reloginSt?.optBoolean("isChooser") == true,
                            targetUrlAfter = "https://accountscenter.meta.com/password_and_security/two_factor",
                            onStepChanged = onStepChanged,
                            onLog = onLog
                        )
                        onStepChanged(AutomationStep.CLICK_GET_STARTED)
                        deadline = System.currentTimeMillis() + LONG_POLL_MS
                        continue
                    }
                    if (isMetaAccountChooserPage() ||
                        isVerificationSelfieScreen() ||
                        isConfirmHumanScreen() ||
                        isCaptchaChallengeActive() ||
                        waitForElement(
                            listOf("Log in with your Meta Account", "Log in or create an account", "Use mobile number or email address"),
                            55L
                        ) != null
                    ) {
                        onLog("2FA session requires Meta re-login — opening https://auth.meta.com/?waterfall_id...", false)
                        runReloginAndCheckpointFlow(
                            ctx = ctx,
                            logOutFirst = isMetaAccountChooserPage(),
                            targetUrlAfter = "https://accountscenter.meta.com/password_and_security/two_factor",
                            onStepChanged = onStepChanged,
                            onLog = onLog
                        )
                        onStepChanged(AutomationStep.CLICK_GET_STARTED)
                        deadline = System.currentTimeMillis() + LONG_POLL_MS
                        continue
                    }
                    if (waitForElement(qrScreenTargets, 55L) != null) {
                        onLog("Detected Authenticator QR screen during Get Started; returning to 2FA methods...", false)
                        goBackFromAuthAppQrScreen(onLog)
                        waitTick(85L)
                        continue
                    }
                    if (waitForElement(listOf("input[type=\"password\"]", "Enter your password", "Re-enter your password"), 55L) != null) {
                        if (fillPasswordFieldIfVisible()) {
                            runCatching { clickElement(listOf("Continue", "Next", "Submit", "button[type=\"submit\"]"), 800L) }
                            waitTick(100L)
                            continue
                        }
                    }
                    val startBtn = waitForElement(listOf("Get started", "Add additional method", "Additional methods", "Add a method", "Set up two-factor authentication"), 60L)
                    if (startBtn != null) {
                        val startClick = runCatching { clickElement(listOf(startBtn, "Get started"), 850L) }.getOrNull()
                        waitTick(100L)
                        if (waitForElement(smsMethodTargets + phoneTargets, 70L) == null && startClick != null) {
                            val cx = startClick.optDouble("cx", -1.0)
                            val cy = startClick.optDouble("cy", -1.0)
                            val iw = startClick.optDouble("iw", 0.0)
                            val ih = startClick.optDouble("ih", 0.0)
                            if (cx > 0 && cy > 0 && iw > 0 && ih > 0) {
                                tapWebViewAtCssPoint(cx, cy, iw, ih)
                                waitTick(100L)
                            }
                        }
                        continue
                    }
                    val accountCardTargets = listOfNotNull(
                        ctx.username.takeIf { it.isNotBlank() },
                        ctx.username.takeIf { it.isNotBlank() }?.let { "@$it" },
                        ctx.displayName.takeIf { it.isNotBlank() },
                        ctx.email.takeIf { it.isNotBlank() },
                        "Meta account",
                        "Meta Horizon"
                    )
                    val card = if (accountCardTargets.isNotEmpty()) waitForElement(accountCardTargets, 60L) else null
                    if (card != null) {
                        val cardClick = runCatching { clickElement(listOf(card), 800L) }.getOrNull()
                        waitTick(100L)
                        if (waitForElement(smsMethodTargets + phoneTargets + listOf("Get started"), 70L) == null && cardClick != null) {
                            val cx = cardClick.optDouble("cx", -1.0)
                            val cy = cardClick.optDouble("cy", -1.0)
                            val iw = cardClick.optDouble("iw", 0.0)
                            val ih = cardClick.optDouble("ih", 0.0)
                            if (cx > 0 && cy > 0 && iw > 0 && ih > 0) {
                                tapWebViewAtCssPoint(cx, cy, iw, ih)
                                waitTick(100L)
                            }
                        }
                        continue
                    }
                    val navTargets = waitForElement(listOf("Two-factor authentication", "Password and security"), 55L)
                    if (navTargets != null) {
                        runCatching { clickElement(listOf(navTargets), 750L) }
                        waitTick(110L)
                        continue
                    }
                    waitTick(45L)
                }
                throw IllegalStateException("Get started button not found on 2FA")
            }

            AutomationStep.CLICK_SMS_WHATSAPP -> {
                val phoneTargets = listOf(
                    "input[type=\"tel\"]",
                    "input[name*=\"phone\" i]",
                    "input[name*=\"mobile\" i]",
                    "Enter your phone number",
                    "Add a phone number"
                )
                val smsMethodTargets = listOf(
                    "Text message (SMS) or WhatsApp",
                    "Text message (SMS)",
                    "SMS or WhatsApp"
                )
                val qrScreenTargets = listOf(
                    "Scan this barcode/QR code",
                    "barcode/QR code",
                    "Scan this QR code",
                    "Copy key",
                    "We recommend downloading Duo Mobile",
                    "Set up via third-party app",
                    "Instructions for setup",
                    "Connect device",
                    "Get your code from your authentication app"
                )
                val deadline = System.currentTimeMillis() + LONG_POLL_MS
                var selected = false
                while (System.currentTimeMillis() < deadline) {
                    checkNotStopped()
                    if (waitForElement(phoneTargets, 60L) != null) {
                        selected = true
                        break
                    }
                    val onMethodPicker = waitForElement(smsMethodTargets, 55L) != null
                    if (!onMethodPicker && waitForElement(qrScreenTargets, 55L) != null) {
                        onLog("Detected Authenticator App screen; going back to select SMS / WhatsApp...", false)
                        goBackFromAuthAppQrScreen(onLog)
                        waitTick(85L)
                        continue
                    }
                    if (!onMethodPicker && waitForElement(listOf("Get started"), 55L) != null) {
                        runCatching { clickElement(listOf("Get started"), 800L) }
                        waitTick(95L)
                        continue
                    }
                    if (isSms2FaSelected() && !isAuthApp2FaSelected()) {
                        selected = true
                        break
                    }
                    val res = selectSms2FaOption()
                    if (res?.optBoolean("clicked") == true) {
                        waitTick(55L)
                        if (waitForElement(phoneTargets, 55L) != null || (isSms2FaSelected() && !isAuthApp2FaSelected())) {
                            selected = true
                            break
                        }
                        val cx = res.optDouble("cx", -1.0)
                        val cy = res.optDouble("cy", -1.0)
                        val rcx = res.optDouble("rcx", -1.0)
                        val rcy = res.optDouble("rcy", -1.0)
                        val iw = res.optDouble("iw", 0.0)
                        val ih = res.optDouble("ih", 0.0)
                        if (cx > 0 && cy > 0 && iw > 0 && ih > 0) {
                            tapWebViewAtCssPoint(cx, cy, iw, ih)
                            waitTick(75L)
                            if (waitForElement(phoneTargets, 55L) != null || (isSms2FaSelected() && !isAuthApp2FaSelected())) {
                                selected = true
                                break
                            }
                        }
                        if (rcx > 0 && rcy > 0 && iw > 0 && ih > 0 && (rcx != cx || rcy != cy)) {
                            tapWebViewAtCssPoint(rcx, rcy, iw, ih)
                            waitTick(75L)
                            if (waitForElement(phoneTargets, 55L) != null || (isSms2FaSelected() && !isAuthApp2FaSelected())) {
                                selected = true
                                break
                            }
                        }
                        if (!res.optBoolean("hasRadio") && !res.optBoolean("anyRadioOnPage") && !isAuthApp2FaSelected()) {
                            selected = true
                            break
                        }
                    }
                    waitTick(45L)
                }
                if (!selected) {
                    throw IllegalStateException("Could not select Text message (SMS) or WhatsApp option")
                }
                onLog("Selected 2FA method: Text message (SMS) / WhatsApp.", false)
            }

            AutomationStep.CLICK_CONTINUE_2FA -> {
                val phoneTargets = listOf("input[type=\"tel\"]", "input[name*=\"phone\" i]", "input[name*=\"mobile\" i]", "Enter your phone number", "Add a phone number")
                val smsMethodTargets = listOf(
                    "Text message (SMS) or WhatsApp",
                    "Text message (SMS)",
                    "SMS or WhatsApp"
                )
                val authAppTargets = listOf(
                    "Scan this barcode/QR code",
                    "barcode/QR code",
                    "Scan this QR code",
                    "Copy key",
                    "We recommend downloading Duo Mobile",
                    "Set up via third-party app",
                    "Instructions for setup",
                    "Connect device",
                    "Get your code from your authentication app"
                )
                val deadline = System.currentTimeMillis() + LONG_POLL_MS
                while (System.currentTimeMillis() < deadline) {
                    checkNotStopped()
                    if (waitForElement(phoneTargets, 60L) != null) return
                    val onMethodPicker = waitForElement(smsMethodTargets, 55L) != null
                    if (!onMethodPicker && waitForElement(authAppTargets, 55L) != null) {
                        onLog("Detected Authenticator App screen; going back to select SMS/WhatsApp...", false)
                        goBackFromAuthAppQrScreen(onLog)
                        waitTick(85L)
                        continue
                    }
                    if (waitForElement(listOf("input[type=\"password\"]"), 55L) != null && fillPasswordFieldIfVisible()) {
                        runCatching { clickElement(listOf("Continue", "Next", "button[type=\"submit\"]"), 800L) }
                        waitTick(100L)
                        continue
                    }
                    if (onMethodPicker) {
                        if (!isSms2FaSelected() || isAuthApp2FaSelected()) {
                            val selRes = selectSms2FaOption()
                            waitTick(55L)
                            if ((!isSms2FaSelected() || isAuthApp2FaSelected()) && selRes != null) {
                                val cx = selRes.optDouble("cx", -1.0)
                                val cy = selRes.optDouble("cy", -1.0)
                                val rcx = selRes.optDouble("rcx", -1.0)
                                val rcy = selRes.optDouble("rcy", -1.0)
                                val iw = selRes.optDouble("iw", 0.0)
                                val ih = selRes.optDouble("ih", 0.0)
                                if (cx > 0 && cy > 0 && iw > 0 && ih > 0) {
                                    tapWebViewAtCssPoint(cx, cy, iw, ih)
                                    waitTick(65L)
                                }
                                if ((!isSms2FaSelected() || isAuthApp2FaSelected()) && rcx > 0 && rcy > 0 && iw > 0 && ih > 0) {
                                    tapWebViewAtCssPoint(rcx, rcy, iw, ih)
                                    waitTick(65L)
                                }
                            }
                            if (waitForElement(phoneTargets, 55L) != null) return
                            if (isAuthApp2FaSelected() || (selRes?.optBoolean("anyRadioOnPage") == true && !isSms2FaSelected())) {
                                continue
                            }
                        }
                    }
                    val nextBtn = runCatching { clickElement(listOf("Next", "Continue", "button[type=\"submit\"]"), 800L) }.getOrNull()
                    waitTick(85L)
                    if (waitForElement(phoneTargets, 60L) != null) return
                    if (nextBtn != null) {
                        val cx = nextBtn.optDouble("cx", -1.0)
                        val cy = nextBtn.optDouble("cy", -1.0)
                        val iw = nextBtn.optDouble("iw", 0.0)
                        val ih = nextBtn.optDouble("ih", 0.0)
                        if (cx > 0 && cy > 0 && iw > 0 && ih > 0 && waitForElement(authAppTargets, 50L) == null) {
                            tapWebViewAtCssPoint(cx, cy, iw, ih)
                        }
                    }
                    waitTick(75L)
                }
                throw IllegalStateException("2FA phone screen did not load")
            }

            AutomationStep.FILL_PHONE_2FA -> {
                val national = ctx.phone2faNational.ifBlank { ctx.country.generatePhone() }
                val countryPicked = ensureCountryCodeSelectedIfPresent(ctx.country)
                val phoneToFill = if (ctx.country == Country2Fa.BD || countryPicked) {
                    national
                } else {
                    "${ctx.country.dialCode}$national"
                }
                ctx.phone2faNational = national
                ctx.phone2fa = if (ctx.country == Country2Fa.BD) national else "${ctx.country.dialCode}$national"
                onLog("Generated 2FA phone (${ctx.country.code}): ${ctx.phone2fa}", false)
                fillInput(
                    listOf("input[type=\"tel\"]", "input[name*=\"phone\" i]", "input[name*=\"mobile\" i]", "input[type=\"text\"]", "input:not([type])"),
                    phoneToFill,
                    matchDigitsOnly = true
                )
                runCatching { clickElement(listOf("Next", "Continue", "button[type=\"submit\"]"), 900L) }
                waitTick(95L)
            }

            AutomationStep.CLICK_NEXT_2FA -> {
                val smsSentTargets = listOf(
                    "Enter confirmation code",
                    "Enter code",
                    "Enter the 6-digit code",
                    "Check your messages",
                    "We sent a code",
                    "Resend code",
                    "input[autocomplete=\"one-time-code\"]",
                    "input[maxlength=\"6\"]"
                )
                if (waitForElement(smsSentTargets, 80L) != null) return
                for (tapTry in 1..5) {
                    checkNotStopped()
                    if (waitForElement(smsSentTargets, 65L) != null) return
                    val telStillPresent = getInputValueBySelectors(
                        listOf("input[type=\"tel\"]", "input[name*=\"phone\" i]", "input[name*=\"mobile\" i]")
                    ) != null
                    val btn = waitForElement(listOf("Next", "Continue", "Done", "button[type=\"submit\"]"), 140L)
                    if (btn != null && telStillPresent) {
                        val nextClick = runCatching { clickElement(listOf(btn, "Next", "Continue", "Done"), 850L) }.getOrNull()
                        waitTick(140L)
                        if (waitForElement(smsSentTargets, 220L) != null) return
                        if (nextClick != null) {
                            val cx = nextClick.optDouble("cx", -1.0)
                            val cy = nextClick.optDouble("cy", -1.0)
                            val iw = nextClick.optDouble("iw", 0.0)
                            val ih = nextClick.optDouble("ih", 0.0)
                            if (cx > 0 && cy > 0 && iw > 0 && ih > 0) {
                                tapWebViewAtCssPoint(cx, cy, iw, ih)
                                waitTick(150L)
                            }
                            if (tapTry >= 2 && waitForElement(smsSentTargets, 140L) == null) {
                                pressEnterOnWebView()
                                waitTick(120L)
                            }
                        }
                        if (waitForElement(smsSentTargets, 420L) != null) return
                    } else if (!telStillPresent) {
                        return
                    } else {
                        waitTick(95L)
                    }
                }
            }

            else -> Unit
        }
    }

    private suspend fun runContactMobileStep(
        step: AutomationStep,
        ctx: CycleContext,
        onLog: (String, Boolean) -> Unit
    ) {
        when (step) {
            AutomationStep.OPEN_CONTACT_POINTS -> {
                onLog("Opening Contact Info...", false)
                openAccountsCenterFromMetaQuestIfNeeded("https://accountscenter.meta.com/personal_info/contact_points", onLog)
            }

            AutomationStep.CLICK_ADD_CONTACT -> {
                val addMobileTargets = listOf("Add mobile number", "Add a mobile number", "Add phone number", "Add a phone number")
                val addContactTargets = listOf("Add new contact info", "Add new contact", "Add a new contact", "Add contact info", "Add contact", "Personal details")
                val deadline = System.currentTimeMillis() + LONG_POLL_MS
                while (System.currentTimeMillis() < deadline) {
                    checkNotStopped()
                    if (waitForElement(addMobileTargets, 55L) != null) return
                    val matched = waitForElement(addContactTargets, 65L)
                    if (matched != null) {
                        val res = runCatching { clickElement(listOf(matched), 850L) }.getOrNull()
                        if (waitForElement(addMobileTargets, 160L) != null) return
                        val pt = res?.takeIf { it.optDouble("cx", -1.0) > 0 } ?: evalJsJson(
                            """
                            (function() {
                              $JS_SCROLL_IF_NEEDED
                              var nodes = Array.from(document.querySelectorAll('a, button, [role="button"], [tabindex="0"], span, div'));
                              var hits = nodes.filter(function(n) {
                                var r = n.getBoundingClientRect();
                                if (!r || r.width < 20 || r.height < 14) return false;
                                var t = (n.innerText || n.textContent || '').replace(/\s+/g, ' ').trim().toLowerCase();
                                return t === 'add new contact info' || t === 'add new contact' || t === 'add a new contact';
                              }).sort(function(a, b) {
                                var ra = a.getBoundingClientRect();
                                var rb = b.getBoundingClientRect();
                                return (ra.width * ra.height) - (rb.width * rb.height);
                              });
                              var el = hits[0];
                              if (!el) return JSON.stringify({ ok: false });
                              scrollIfOffscreen(el);
                              var r = el.getBoundingClientRect();
                              var vv = window.visualViewport;
                              var ox = vv ? (vv.offsetLeft || 0) : 0;
                              var oy = vv ? (vv.offsetTop || 0) : 0;
                              var iw = (vv && vv.width > 0) ? vv.width : window.innerWidth;
                              var ih = (vv && vv.height > 0) ? vv.height : window.innerHeight;
                              return JSON.stringify({ ok: true, cx: r.left + r.width / 2 - ox, cy: r.top + r.height / 2 - oy, iw: iw, ih: ih });
                            })();
                            """.trimIndent()
                        )
                        if (pt != null) {
                            val cx = pt.optDouble("cx", -1.0)
                            val cy = pt.optDouble("cy", -1.0)
                            val iw = pt.optDouble("iw", 0.0)
                            val ih = pt.optDouble("ih", 0.0)
                            if (cx > 0 && cy > 0 && iw > 0 && ih > 0) {
                                tapWebViewAtCssPoint(cx, cy, iw, ih)
                                if (waitForElement(addMobileTargets, 520L) != null) return
                            }
                        }
                        waitTick(65L)
                        continue
                    }
                    val contactInfoRow = waitForElement(listOf("Contact info"), 55L)
                    if (contactInfoRow != null &&
                        waitForElement(listOf("Add new contact info", "Add new contact"), 45L) == null
                    ) {
                        runCatching { clickElement(listOf("Contact info"), 750L) }
                        waitTick(90L)
                        continue
                    }
                    waitTick(45L)
                }
                throw IllegalStateException("Add new contact info not found")
            }

            AutomationStep.CLICK_ADD_MOBILE -> {
                val addMobileTargets = listOf("Add mobile number", "Add a mobile number", "Add phone number", "Add a phone number")
                val phoneInputTargets = listOf(
                    "input[type=\"tel\"]",
                    "input[name*=\"phone\" i]",
                    "input[name*=\"mobile\" i]",
                    "input[placeholder*=\"mobile\" i]",
                    "input[placeholder*=\"phone\" i]",
                    "input[aria-label*=\"mobile\" i]",
                    "input[aria-label*=\"phone\" i]",
                    "Enter mobile number",
                    "Enter your mobile number",
                    "Enter your phone number"
                )
                if (waitForElement(phoneInputTargets, 60L) != null) return
                val matched = waitForElement(addMobileTargets, POLL_ELEMENT_MS)
                    ?: throw IllegalStateException("Add mobile number option not found")
                for (clickTry in 1..5) {
                    checkNotStopped()
                    if (waitForElement(phoneInputTargets, 55L) != null) return
                    val clicked = runCatching { clickElement(listOf(matched) + addMobileTargets, 850L) }.getOrNull()
                    if (waitForElement(phoneInputTargets, 160L) != null) return
                    if (clicked != null) {
                        val cx = clicked.optDouble("cx", -1.0)
                        val cy = clicked.optDouble("cy", -1.0)
                        val iw = clicked.optDouble("iw", 0.0)
                        val ih = clicked.optDouble("ih", 0.0)
                        if (cx > 0 && cy > 0 && iw > 0 && ih > 0) {
                            tapWebViewAtCssPoint(cx, cy, iw, ih)
                            if (waitForElement(phoneInputTargets, 550L) != null) return
                        }
                    }
                }
                waitForElement(phoneInputTargets, LONG_POLL_MS)
                    ?: throw IllegalStateException("Mobile number input screen did not open")
            }

            AutomationStep.FILL_PHONE_CONTACT -> {
                val phoneSelectors = listOf(
                    "input[type=\"tel\"]",
                    "input[name*=\"phone\" i]",
                    "input[name*=\"mobile\" i]",
                    "input[placeholder*=\"mobile\" i]",
                    "input[placeholder*=\"phone\" i]",
                    "input[aria-label*=\"mobile\" i]",
                    "input[aria-label*=\"phone\" i]",
                    "input[type=\"text\"]",
                    "input:not([type])"
                )
                waitForElement(phoneSelectors, POLL_ELEMENT_MS)
                    ?: throw IllegalStateException("Phone input not visible on Contact Info")

                val national = ctx.phone2faNational.ifBlank { ctx.country.generatePhone() }
                val countryPicked = ensureCountryCodeSelectedIfPresent(ctx.country)
                val phone = if (ctx.country == Country2Fa.BD || countryPicked) {
                    national
                } else {
                    "${ctx.country.dialCode}$national"
                }
                ctx.phone2faNational = national
                ctx.phone2fa = if (ctx.country == Country2Fa.BD) national else "${ctx.country.dialCode}$national"
                onLog("Generated contact phone (${ctx.country.code}): ${ctx.phone2fa}", false)
                fillInput(phoneSelectors, phone, matchDigitsOnly = true)

                // Ensure at least one account checkbox is selected if Meta displays account checkboxes on Add mobile number
                val boxRes = evalJsJson(
                    """
                    (function() {
                      $JS_SCROLL_IF_NEEDED
                      var queryDeep = function(sel) {
                        var out = [];
                        var visit = function(root) {
                          if (!root || typeof root.querySelectorAll !== 'function') return;
                          try { out.push.apply(out, Array.from(root.querySelectorAll(sel))); } catch(e) {}
                          var all = root.querySelectorAll('*');
                          for (var i = 0; i < all.length; i++) if (all[i] && all[i].shadowRoot) visit(all[i].shadowRoot);
                        };
                        visit(document);
                        return out;
                      };
                      var boxes = queryDeep('input[type="checkbox"], [role="checkbox"]');
                      if (boxes.length === 0) return JSON.stringify({ hasBoxes: false, checked: true });
                      var isChecked = function(b) {
                        return b.checked === true || b.getAttribute('aria-checked') === 'true';
                      };
                      if (boxes.some(isChecked)) return JSON.stringify({ hasBoxes: true, checked: true });
                      var first = boxes[0];
                      var row = (first.closest && first.closest('label, [role="checkbox"], [role="listitem"], [role="button"]')) || first;
                      scrollIfOffscreen(row);
                      var r = row.getBoundingClientRect();
                      if (!r || r.width < 2 || r.height < 2) r = first.getBoundingClientRect();
                      var vv = window.visualViewport;
                      var ox = vv ? (vv.offsetLeft || 0) : 0;
                      var oy = vv ? (vv.offsetTop || 0) : 0;
                      var iw = (vv && vv.width > 0) ? vv.width : window.innerWidth;
                      var ih = (vv && vv.height > 0) ? vv.height : window.innerHeight;
                      var cx = r.left + r.width / 2;
                      var cy = r.top + r.height / 2;
                      var opts = { bubbles: true, cancelable: true, composed: true, view: window, clientX: cx, clientY: cy, button: 0 };
                      try { row.dispatchEvent(new PointerEvent('pointerdown', Object.assign({ pointerId: 1, pointerType: 'touch', isPrimary: true }, opts))); } catch(e) {}
                      row.dispatchEvent(new MouseEvent('mousedown', opts));
                      try { row.dispatchEvent(new PointerEvent('pointerup', Object.assign({ pointerId: 1, pointerType: 'touch', isPrimary: true }, opts))); } catch(e) {}
                      row.dispatchEvent(new MouseEvent('mouseup', opts));
                      try { row.click(); } catch(e) {}
                      if (!isChecked(first)) { try { first.click(); } catch(e) {} }
                      return JSON.stringify({
                        hasBoxes: true,
                        checked: boxes.some(isChecked),
                        cx: cx - ox,
                        cy: cy - oy,
                        iw: iw,
                        ih: ih
                      });
                    })();
                    """.trimIndent()
                )
                if (boxRes?.optBoolean("hasBoxes") == true && boxRes.optBoolean("checked") != true) {
                    val cx = boxRes.optDouble("cx", -1.0)
                    val cy = boxRes.optDouble("cy", -1.0)
                    val iw = boxRes.optDouble("iw", 0.0)
                    val ih = boxRes.optDouble("ih", 0.0)
                    if (cx > 0 && cy > 0 && iw > 0 && ih > 0) {
                        tapWebViewAtCssPoint(cx, cy, iw, ih)
                    }
                }
                waitTick(45L)

                var done = false
                for (clickTry in 1..5) {
                    checkNotStopped()
                    val res = runCatching { clickElement(listOf("Next", "Continue", "Save", "button[type=\"submit\"]"), 850L) }.getOrNull()
                    waitTick(95L)
                    if (res != null) {
                        val quickState = evalJsJson(
                            """
                            (function() {
                              var b = ((document.body && document.body.innerText) || '').replace(/\s+/g, ' ').toLowerCase();
                              var onForm = b.includes('add mobile number') || b.includes('add a mobile number') || b.includes('you can use this mobile number') || b.includes('choose accounts for this number');
                              return JSON.stringify({ onForm: onForm });
                            })();
                            """.trimIndent()
                        )
                        if (quickState?.optBoolean("onForm") == true) {
                            val cx = res.optDouble("cx", -1.0)
                            val cy = res.optDouble("cy", -1.0)
                            val iw = res.optDouble("iw", 0.0)
                            val ih = res.optDouble("ih", 0.0)
                            if (cx > 0 && cy > 0 && iw > 0 && ih > 0) {
                                tapWebViewAtCssPoint(cx, cy, iw, ih)
                            }
                        }
                    }
                    val confirmDeadline = System.currentTimeMillis() + 3400L
                    while (System.currentTimeMillis() < confirmDeadline) {
                        checkNotStopped()
                        val st = evalJsJson(
                            """
                            (function() {
                              var b = ((document.body && document.body.innerText) || '').replace(/\s+/g, ' ').toLowerCase();
                              var onForm = b.includes('add mobile number') || b.includes('add a mobile number') || b.includes('you can use this mobile number') || b.includes('choose accounts for this number');
                              var addedMsg = b.includes("you've added your number") || b.includes('you added your mobile number') || b.includes('your mobile number has been added') || b.includes('phone number added') || b.includes('added your number');
                              var backOnList = b.includes('add new contact info') || b.includes('add new contact') || b.includes('add a new contact');
                              var stayVisible = b.includes('stay on this page');
                              var pwdInput = !!document.querySelector('input[type="password"]');
                              var phoneInputs = Array.from(document.querySelectorAll('input[type="tel"], input[type="text"], input:not([type])')).filter(function(el) {
                                if (el.disabled || el.readOnly) return false;
                                var t = (el.type || '').toLowerCase();
                                if (t === 'hidden' || t === 'password' || t === 'checkbox' || t === 'radio' || t === 'submit' || t === 'button' || t === 'search') return false;
                                var r = el.getBoundingClientRect();
                                return r && r.width > 12 && r.height > 8;
                              });
                              var btns = Array.from(document.querySelectorAll('button, [role="button"], a[role="button"]')).filter(function(el) {
                                var r = el.getBoundingClientRect();
                                return r && r.width > 12 && r.height > 8 && !el.disabled && el.getAttribute('aria-disabled') !== 'true';
                              });
                              var doneBtn = btns.find(function(el) {
                                var l = (el.innerText || el.textContent || '').replace(/\s+/g, ' ').trim().toLowerCase();
                                return l === 'done' || l === 'close' || l === 'confirm';
                              });
                              return JSON.stringify({
                                onForm: onForm,
                                addedMsg: addedMsg,
                                backOnList: backOnList,
                                stayVisible: stayVisible,
                                pwdInput: pwdInput,
                                hasPhoneInput: phoneInputs.length > 0,
                                hasDoneBtn: !!doneBtn,
                                doneText: doneBtn ? (doneBtn.innerText || doneBtn.textContent || '').trim() : ''
                              });
                            })();
                            """.trimIndent()
                        )
                        if (st != null) {
                            if (st.optBoolean("stayVisible")) {
                                runCatching { clickElement(listOf("Stay on this page"), 550L) }
                                waitTick(75L)
                            }
                            if (st.optBoolean("pwdInput") && fillPasswordFieldIfVisible()) {
                                runCatching { clickElement(listOf("Continue", "Next", "button[type=\"submit\"]"), 850L) }
                                waitTick(100L)
                                continue
                            }
                            val onForm = st.optBoolean("onForm")
                            val addedMsg = st.optBoolean("addedMsg")
                            val backOnList = st.optBoolean("backOnList")
                            val hasPhoneInput = st.optBoolean("hasPhoneInput")
                            val hasDoneBtn = st.optBoolean("hasDoneBtn")
                            if (hasDoneBtn && (!onForm || addedMsg)) {
                                val label = st.optString("doneText").ifBlank { "Done" }
                                runCatching { clickElement(listOf(label, "Done", "Close", "Confirm"), 700L) }
                                waitTick(80L)
                                done = true
                                break
                            }
                            if ((addedMsg || backOnList) && !onForm) {
                                done = true
                                break
                            }
                            if (!hasPhoneInput && !onForm) {
                                waitTick(65L)
                                done = true
                                break
                            }
                        }
                        waitTick(45L)
                    }
                    if (done) break
                }
                if (!done) {
                    throw IllegalStateException("Mobile number submission did not complete on Contact Info")
                }
                onLog("Added mobile number to Contact Info.", false)
            }

            else -> Unit
        }
    }

    private suspend fun runAuthApp2FaStep(
        step: AutomationStep,
        ctx: CycleContext,
        onLog: (String, Boolean) -> Unit
    ) {
        when (step) {
            AutomationStep.SETUP_AUTH_APP_2FA -> {
                if (ctx.twoFactorEnabled && ctx.twoFactorKey.isNotBlank()) return
                if (!getWebViewUrl().contains("two_factor", ignoreCase = true)) {
                    onLog("Opening Accounts Center 2FA for Authentication app...", false)
                    navigateAndWait("https://accountscenter.meta.com/password_and_security/two_factor", 35L)
                }

                val otpScreenTargets = listOf(
                    "Get your code from your authentication app",
                    "Enter the 6-digit code generated by your authentication app",
                    "input[aria-label*=\"Enter code\" i]",
                    "input[placeholder*=\"Enter code\" i]"
                )
                val qrTargets = listOf(
                    "Scan this QR code",
                    "Copy key",
                    "Copy and enter 6-digit code",
                    "Set up via third-party app",
                    "Instructions for setup",
                    "Use an authentication app",
                    "Enter this key"
                )
                val deadline = System.currentTimeMillis() + 45_000L
                while (System.currentTimeMillis() < deadline) {
                    checkNotStopped()
                    if (handleConnectDeviceIfPresent(onLog)) {
                        if (ctx.twoFactorKey.isNotBlank()) return
                        continue
                    }
                    if (ctx.twoFactorKey.isNotBlank() && waitForElement(otpScreenTargets, 55L) != null) {
                        return
                    }

                    val extracted = extract2FaSecretKeyFromDom()
                    if (extracted != null) {
                        ctx.twoFactorKey = extracted
                        onLog("Extracted 2FA Secret Key: $extracted", false)
                        runCatching {
                            clickElement(listOf("Enter code", "Next", "Continue", "button[type=\"submit\"]"), 900L)
                        }
                        waitTick(95L)
                        if (isConnectDeviceScreen()) {
                            handleConnectDeviceIfPresent(onLog)
                            return
                        }
                        if (waitForElement(otpScreenTargets, 700L) != null) return
                        continue
                    }

                    // If Meta resumed a pending SMS/WhatsApp verification prompt before key extraction, go back to method selection
                    if (ctx.twoFactorKey.isBlank() &&
                        waitForElement(listOf("Check your messages", "sent a code to", "Resend code", "SMS", "WhatsApp"), 55L) != null &&
                        waitForElement(listOf("input[autocomplete=\"one-time-code\"]", "input[maxlength=\"6\"]", "input[name*=\"code\" i]", "Enter confirmation code"), 55L) != null &&
                        waitForElement(listOf("Authentication app"), 50L) == null
                    ) {
                        onLog("Detected pending SMS verification; returning to select Authentication app...", false)
                        val switched = runCatching {
                            clickElement(listOf("Choose a different method", "Use another method", "Try another way", "Back", "[aria-label*=\"Back\" i]"), 750L)
                        }.isSuccess
                        if (!switched) {
                            navigateAndWait("https://accountscenter.meta.com/password_and_security/two_factor", 35L)
                        }
                        waitTick(85L)
                        continue
                    }

                    if (waitForElement(qrTargets, 55L) != null) {
                        val showKeyBtn = waitForElement(
                            listOf("Can't scan", "Enter key manually", "Setup key", "Manual"),
                            55L
                        )
                        if (showKeyBtn != null) {
                            runCatching { clickElement(listOf(showKeyBtn), 700L) }
                            waitTick(80L)
                            continue
                        }
                    }

                    if (waitForElement(listOf("input[type=\"password\"]", "Enter your password", "Re-enter your password"), 55L) != null &&
                        fillPasswordFieldIfVisible()
                    ) {
                        runCatching { clickElement(listOf("Continue", "Next", "Submit", "button[type=\"submit\"]"), 850L) }
                        waitTick(95L)
                        continue
                    }

                    if (waitForElement(listOf("Authentication app"), 55L) != null) {
                        if (!isAuthApp2FaSelected()) {
                            selectAuthApp2FaOption()
                            waitTick(55L)
                        }
                        if (isAuthApp2FaSelected()) {
                            onLog("Selected 2FA method: Authentication app.", false)
                            val nxt = runCatching { clickElement(listOf("Next", "Continue", "button[type=\"submit\"]"), 850L) }.getOrNull()
                            waitTick(100L)
                            if (nxt != null && waitForElement(qrTargets + otpScreenTargets, 75L) == null) {
                                val cx = nxt.optDouble("cx", -1.0)
                                val cy = nxt.optDouble("cy", -1.0)
                                val iw = nxt.optDouble("iw", 0.0)
                                val ih = nxt.optDouble("ih", 0.0)
                                if (cx > 0 && cy > 0 && iw > 0 && ih > 0) {
                                    tapWebViewAtCssPoint(cx, cy, iw, ih)
                                    waitTick(100L)
                                }
                            }
                            continue
                        }
                        val optClick = runCatching { clickElement(listOf("Authentication app", "Set up authentication app"), 800L) }.getOrNull()
                        if (optClick != null && !isAuthApp2FaSelected()) {
                            val cx = optClick.optDouble("cx", -1.0)
                            val cy = optClick.optDouble("cy", -1.0)
                            val iw = optClick.optDouble("iw", 0.0)
                            val ih = optClick.optDouble("ih", 0.0)
                            if (cx > 0 && cy > 0 && iw > 0 && ih > 0) {
                                tapWebViewAtCssPoint(cx, cy, iw, ih)
                            }
                        }
                        waitTick(90L)
                        continue
                    }

                    val addMethodBtn = waitForElement(
                        listOf(
                            "Add additional method",
                            "Additional methods",
                            "Add a method",
                            "Add method",
                            "Get started",
                            "Set up two-factor authentication"
                        ),
                        55L
                    )
                    if (addMethodBtn != null) {
                        val addClick = runCatching { clickElement(listOf(addMethodBtn), 850L) }.getOrNull()
                        waitTick(95L)
                        if (addClick != null && waitForElement(listOf("Authentication app"), 75L) == null) {
                            val cx = addClick.optDouble("cx", -1.0)
                            val cy = addClick.optDouble("cy", -1.0)
                            val iw = addClick.optDouble("iw", 0.0)
                            val ih = addClick.optDouble("ih", 0.0)
                            if (cx > 0 && cy > 0 && iw > 0 && ih > 0) {
                                tapWebViewAtCssPoint(cx, cy, iw, ih)
                                waitTick(90L)
                            }
                        }
                        continue
                    }

                    val accountCardTargets = listOfNotNull(
                        ctx.username.takeIf { it.isNotBlank() },
                        ctx.username.takeIf { it.isNotBlank() }?.let { "@$it" },
                        ctx.displayName.takeIf { it.isNotBlank() },
                        ctx.email.takeIf { it.isNotBlank() },
                        "Meta account",
                        "Meta Horizon"
                    )
                    val card = if (accountCardTargets.isNotEmpty()) waitForElement(accountCardTargets, 55L) else null
                    if (card != null) {
                        val cardClick = runCatching { clickElement(listOf(card), 800L) }.getOrNull()
                        waitTick(95L)
                        if (cardClick != null && waitForElement(listOf("Authentication app", "Add additional method", "Add a method"), 75L) == null) {
                            val cx = cardClick.optDouble("cx", -1.0)
                            val cy = cardClick.optDouble("cy", -1.0)
                            val iw = cardClick.optDouble("iw", 0.0)
                            val ih = cardClick.optDouble("ih", 0.0)
                            if (cx > 0 && cy > 0 && iw > 0 && ih > 0) {
                                tapWebViewAtCssPoint(cx, cy, iw, ih)
                                waitTick(90L)
                            }
                        }
                        continue
                    }
                    waitTick(45L)
                }
                if (ctx.twoFactorKey.isBlank()) {
                    throw IllegalStateException("Could not extract Authentication app 2FA secret key")
                }
            }

            AutomationStep.VERIFY_AUTH_APP_2FA -> {
                if (ctx.twoFactorEnabled) return
                var activeSecret = ctx.twoFactorKey
                if (activeSecret.isBlank()) {
                    throw IllegalStateException("Missing 2FA secret key before verification")
                }
                val doneTargets = listOf(
                    "The authentication app security method is ON",
                    "authentication app security method is on",
                    "security method is on",
                    "Two-factor authentication is on",
                    "Two-factor authentication is now on",
                    "You're all set",
                    "is turned on",
                    "Recovery codes",
                    "Backup codes"
                )
                val rejectTargets = listOf(
                    "not able to authenticate",
                    "can't proceed",
                    "Check the code",
                    "Invalid code",
                    "didn't match",
                    "doesn't match",
                    "incorrect",
                    "Please try again"
                )
                val codeInputSelectors = listOf(
                    "input[aria-label*=\"Enter code\" i]",
                    "input[placeholder*=\"Enter code\" i]",
                    "input[autocomplete=\"one-time-code\"]",
                    "input[maxlength=\"6\"]",
                    "input[maxlength=\"1\"]",
                    "input[inputmode=\"numeric\"]",
                    "input[name*=\"code\" i]",
                    "input[aria-label*=\"code\" i]",
                    "input[placeholder*=\"code\" i]",
                    "input[type=\"tel\"]",
                    "input[type=\"number\"]",
                    "input[type=\"text\"]"
                )
                val submitBtnTargets = listOf("Next", "Continue", "Confirm", "Verify", "Submit", "Done", "button[type=\"submit\"]")
                val deadline = System.currentTimeMillis() + 55_000L
                var lastSubmittedTotp = ""
                var lastSubmitAtMs = 0L
                var rejectedTotp = ""
                var rejectCount = 0
                var submittedOnce = false
                while (System.currentTimeMillis() < deadline) {
                    checkNotStopped()
                    if (waitForElement(doneTargets, 55L) != null) {
                        ctx.twoFactorEnabled = true
                        val finishBtn = waitForElement(listOf("Done", "Finish"), 70L)
                        if (finishBtn != null) {
                            runCatching { clickElement(listOf(finishBtn), 700L) }
                            waitTick(75L)
                        }
                        onLog("Authentication app 2FA turned ON (Key: $activeSecret).", false)
                        return
                    }

                    // Handle Connect device ("Name this device" -> "Rs marketing" -> Next) BEFORE OTP screen
                    if (handleConnectDeviceIfPresent(onLog)) {
                        continue
                    }

                    // If on QR/Key screen, re-verify key (prefer longer key if DOM updated) and tap "Enter code" / "Next"
                    if (waitForElement(listOf("Copy key", "Copy and enter 6-digit code", "Scan this QR code"), 50L) != null) {
                        val refreshed = extract2FaSecretKeyFromDom()
                        if (refreshed != null && (refreshed != activeSecret && refreshed.length >= activeSecret.length)) {
                            activeSecret = refreshed
                            ctx.twoFactorKey = refreshed
                            onLog("Refreshed 2FA Secret Key: $refreshed", false)
                        }
                        runCatching { clickElement(listOf("Enter code", "Next", "Continue", "button[type=\"submit\"]"), 850L) }
                        waitTick(140L)
                        continue
                    }

                    val rejectedHit = waitForElement(rejectTargets, 45L)
                    if (rejectedHit != null) {
                        rejectCount++
                        onLog("Meta rejected 2FA code ($rejectedHit) — preparing fresh TOTP retry #$rejectCount...", true)
                        rejectedTotp = lastSubmittedTotp
                        lastSubmittedTotp = ""
                        lastSubmitAtMs = 0L
                        if (rejectCount >= 2 || rejectedHit.contains("not able", ignoreCase = true) || rejectedHit.contains("proceed", ignoreCase = true)) {
                            // Navigate back to QR/Setup key screen so Meta resets failed attempt counter and re-verify key
                            val backed = runCatching {
                                clickElement(listOf("[aria-label*=\"Back\" i]", "button[aria-label*=\"Back\" i]", "Back"), 550L)
                            }.isSuccess
                            if (!backed) {
                                withContext(Dispatchers.Main) {
                                    if (webView?.canGoBack() == true) webView?.goBack()
                                }
                            }
                            waitTick(450L)
                            val refreshed = extract2FaSecretKeyFromDom()
                            if (refreshed != null && refreshed != activeSecret) {
                                activeSecret = refreshed
                                ctx.twoFactorKey = refreshed
                                onLog("Re-extracted 2FA Secret Key: $refreshed", false)
                            }
                        } else {
                            waitTick(250L)
                        }
                        continue
                    }

                    if (waitForElement(listOf("input[type=\"password\"]"), 50L) != null && fillPasswordFieldIfVisible()) {
                        runCatching { clickElement(listOf("Continue", "Next", "Submit", "button[type=\"submit\"]"), 800L) }
                        waitTick(120L)
                        continue
                    }

                    val isGetYourCodeScreen = waitForElement(
                        listOf("Get your code from your authentication app", "Enter the 6-digit code generated by your authentication app"),
                        55L
                    ) != null
                    val hasCodeInput = !isConnectDeviceScreen() &&
                        (isGetYourCodeScreen || waitForElement(codeInputSelectors, 55L) != null)

                    if (!hasCodeInput) {
                        val curUrl = getWebViewUrl()
                        if (submittedOnce &&
                            (curUrl.contains("password_and_security", ignoreCase = true) || curUrl.contains("two_factor", ignoreCase = true)) &&
                            waitForElement(listOf("Login and security", "Contact info", "Two-factor authentication", "Authentication app", "Text message"), 55L) != null &&
                            waitForElement(listOf("Get your code", "Connect device", "Copy key"), 50L) == null
                        ) {
                            ctx.twoFactorEnabled = true
                            onLog("Authentication app 2FA verified and active (Key: $activeSecret).", false)
                            return
                        }
                        runCatching { clickElement(listOf("Enter code", "Next", "Continue", "Done", "Finish", "button[type=\"submit\"]"), 700L) }
                        waitTick(120L)
                        continue
                    }

                    var remSec = TotpGenerator.secondsRemainingInWindow()
                    if (remSec <= 5L) {
                        val waitMs = (remSec + 1L) * 1000L
                        onLog("Waiting ${remSec + 1}s for fresh 2FA TOTP window...", false)
                        waitTick(waitMs)
                        remSec = TotpGenerator.secondsRemainingInWindow()
                    }
                    var totp = TotpGenerator.generateTotp(activeSecret)
                    if (totp == rejectedTotp && totp.isNotBlank()) {
                        val waitMs = ((remSec + 1L).coerceAtLeast(1L)) * 1000L
                        onLog("Waiting ${waitMs / 1000L}s for next TOTP window after rejection...", false)
                        waitTick(waitMs)
                        totp = TotpGenerator.generateTotp(activeSecret)
                    }

                    val nowMs = System.currentTimeMillis()
                    if (totp != lastSubmittedTotp) {
                        val entered = fillOtpCode(totp)
                        if (!entered) {
                            waitTick(140L)
                            continue
                        }
                        lastSubmittedTotp = totp
                        submittedOnce = true
                        onLog("Entered 2FA TOTP code: $totp", false)
                        val verifyClick = runCatching { clickElement(submitBtnTargets, 900L) }.getOrNull()
                        lastSubmitAtMs = System.currentTimeMillis()

                        // Wait calmly for Meta GraphQL response without spamming Next clicks
                        val waitResponseDeadline = lastSubmitAtMs + 2_600L
                        var sawOutcome = false
                        while (System.currentTimeMillis() < waitResponseDeadline) {
                            checkNotStopped()
                            if (waitForElement(doneTargets, 45L) != null || waitForElement(rejectTargets, 45L) != null) {
                                sawOutcome = true
                                break
                            }
                            if (waitForElement(codeInputSelectors, 45L) == null) {
                                sawOutcome = true
                                break
                            }
                            waitTick(85L)
                        }
                        if (!sawOutcome && verifyClick != null && waitForElement(doneTargets, 45L) == null && waitForElement(rejectTargets, 45L) == null) {
                            val fresh = measureElementCenter(submitBtnTargets)?.takeIf { it.optBoolean("ok") } ?: verifyClick
                            val cx = fresh.optDouble("cx", -1.0)
                            val cy = fresh.optDouble("cy", -1.0)
                            val iw = fresh.optDouble("iw", 0.0)
                            val ih = fresh.optDouble("ih", 0.0)
                            if (cx > 0 && cy > 0 && iw > 0 && ih > 0) {
                                tapWebViewAtCssPoint(cx, cy, iw, ih)
                                lastSubmitAtMs = System.currentTimeMillis()
                                waitTick(180L)
                            }
                        }
                    } else if (nowMs - lastSubmitAtMs >= 2_400L) {
                        // Verify the input still holds totp; if cleared by React re-render, re-enter immediately
                        val stillHolds = evalJsString(
                            """
                            (function() {
                              var ins = Array.from(document.querySelectorAll('input:not([type="hidden"]):not([type="password"]):not([type="checkbox"]):not([type="radio"]):not([type="submit"]):not([type="button"]):not([type="search"])'));
                              var joined = ins.map(function(i) { return (i.value || '').replace(/\s+/g, '').trim(); }).join('');
                              return joined.includes(${JSONObject.quote(totp)}) ? 'yes' : 'no';
                            })();
                            """.trimIndent()
                        )
                        if (stillHolds == "no") {
                            lastSubmittedTotp = ""
                            continue
                        }
                        val verifyClick = runCatching { clickElement(submitBtnTargets, 650L) }.getOrNull()
                        lastSubmitAtMs = System.currentTimeMillis()
                        if (verifyClick != null && waitForElement(doneTargets, 65L) == null && waitForElement(codeInputSelectors, 55L) != null) {
                            val cx = verifyClick.optDouble("cx", -1.0)
                            val cy = verifyClick.optDouble("cy", -1.0)
                            val iw = verifyClick.optDouble("iw", 0.0)
                            val ih = verifyClick.optDouble("ih", 0.0)
                            if (cx > 0 && cy > 0 && iw > 0 && ih > 0) {
                                tapWebViewAtCssPoint(cx, cy, iw, ih)
                            }
                        }
                        waitTick(240L)
                    } else {
                        waitTick(90L)
                    }
                }
                throw IllegalStateException("Timed out waiting for Authentication app 2FA confirmation")
            }

            else -> Unit
        }
    }

    private suspend fun runEmailDeleteAndSaveStep(
        step: AutomationStep,
        ctx: CycleContext,
        onLog: (String, Boolean) -> Unit,
        onAccountCompleted: suspend (SavedAccountRecord) -> Unit
    ) {
        when (step) {
            AutomationStep.CLICK_EMAIL_CONTACT -> {
                if (ctx.email.isBlank()) return
                if (ctx.phone2fa.isBlank()) {
                    onLog("Safety guard: ensuring phone number is added before deleting email...", false)
                    runContactMobileStep(AutomationStep.OPEN_CONTACT_POINTS, ctx, onLog)
                    runContactMobileStep(AutomationStep.CLICK_ADD_CONTACT, ctx, onLog)
                    runContactMobileStep(AutomationStep.CLICK_ADD_MOBILE, ctx, onLog)
                    runContactMobileStep(AutomationStep.FILL_PHONE_CONTACT, ctx, onLog)
                }
                val url = getWebViewUrl()
                if (!url.contains("contact_points", ignoreCase = true) ||
                    waitForElement(listOf(ctx.email, ctx.email.lowercase()), 120L) == null
                ) {
                    navigateAndWait("https://accountscenter.meta.com/personal_info/contact_points", 35L)
                }
                val emailTargets = listOf(ctx.email, ctx.email.lowercase(), "${ctx.email.substringBefore("@")}@", "@")
                val deleteTargets = listOf("Delete email", "Delete email address", "Remove email", "Remove email address")
                val deadline = System.currentTimeMillis() + POLL_ELEMENT_MS
                var tapTries = 0
                while (System.currentTimeMillis() < deadline) {
                    checkNotStopped()
                    if (waitForElement(deleteTargets, 55L) != null) return
                    val matched = waitForElement(emailTargets, 75L)
                    if (matched != null) {
                        val res = runCatching { clickElement(listOf(matched), 850L) }.getOrNull()
                        waitTick(95L)
                        if (waitForElement(deleteTargets, 160L) != null) return
                        if (res != null) {
                            val cx = res.optDouble("cx", -1.0)
                            val cy = res.optDouble("cy", -1.0)
                            val iw = res.optDouble("iw", 0.0)
                            val ih = res.optDouble("ih", 0.0)
                            if (cx > 0 && cy > 0 && iw > 0 && ih > 0) {
                                tapWebViewAtCssPoint(cx, cy, iw, ih)
                            }
                        }
                        waitTick(85L)
                        if (waitForElement(deleteTargets, 350L) != null) return
                    } else {
                        waitTick(45L)
                    }
                }
                throw IllegalStateException("Email entry not found on Contact info")
            }

            AutomationStep.CLICK_DELETE_EMAIL_OPTION -> {
                if (ctx.email.isBlank()) return
                val deleteTargets = listOf("Delete email", "Delete email address", "Remove email", "Remove email address")
                val confirmModalTargets = listOf("Delete email address?", "You'll no longer be able to use this email", "input[type=\"password\"]")
                val deadline = System.currentTimeMillis() + POLL_ELEMENT_MS
                while (System.currentTimeMillis() < deadline) {
                    checkNotStopped()
                    if (waitForElement(confirmModalTargets, 55L) != null) return
                    val matched = waitForElement(deleteTargets, 75L)
                    if (matched != null) {
                        val res = runCatching { clickElement(listOf(matched), 850L) }.getOrNull()
                        waitTick(95L)
                        if (waitForElement(confirmModalTargets, 160L) != null) return
                        if (res != null) {
                            val cx = res.optDouble("cx", -1.0)
                            val cy = res.optDouble("cy", -1.0)
                            val iw = res.optDouble("iw", 0.0)
                            val ih = res.optDouble("ih", 0.0)
                            if (cx > 0 && cy > 0 && iw > 0 && ih > 0) {
                                tapWebViewAtCssPoint(cx, cy, iw, ih)
                            }
                        }
                        waitTick(85L)
                        if (waitForElement(confirmModalTargets, 350L) != null) return
                    } else {
                        waitTick(45L)
                    }
                }
                throw IllegalStateException("Delete email option not found")
            }

            AutomationStep.CONFIRM_DELETE_EMAIL -> {
                if (ctx.email.isBlank()) return
                val pageUnavailableTargets = listOf(
                    "This page isn't available",
                    "isn't available at the moment",
                    "try reloading this page",
                    "Reload page",
                    "Page isn't available"
                )
                val deletedConfirmTargets = listOf(
                    "Email address deleted",
                    "Email deleted",
                    "Your email address has been deleted",
                    "removed from your account",
                    "you've deleted"
                )
                val deadline = System.currentTimeMillis() + 38_000L
                var jsClickCount = 0
                var deleteSubmittedAtMs = 0L
                var disabledModalSinceMs = 0L
                var verifiedReloadCount = 0
                while (System.currentTimeMillis() < deadline) {
                    checkNotStopped()
                    if (waitForElement(deletedConfirmTargets, 70L) != null) {
                        ctx.emailDeleted = true
                        onLog("Deleted email from Meta account.", false)
                        return
                    }
                    if (waitForElement(pageUnavailableTargets, 65L) != null) {
                        ctx.emailDeleted = true
                        onLog("Email deleted (Meta showed Reload page); saving account & clearing session...", false)
                        return
                    }
                    val curUrl = getWebViewUrl()
                    if (curUrl.contains("contact_points", ignoreCase = true) &&
                        waitForElement(listOf("Add new contact", "Add a new contact"), 65L) != null &&
                        waitForElement(listOf(ctx.email, ctx.email.lowercase()), 65L) == null
                    ) {
                        ctx.emailDeleted = true
                        onLog("Deleted email from Meta account.", false)
                        return
                    }
                    if (jsClickCount > 0 &&
                        !curUrl.contains("contact_points", ignoreCase = true) &&
                        waitForElement(listOf("Enter your password", "Enter password instead", "Log in", "Authentication app"), 70L) != null
                    ) {
                        ctx.emailDeleted = true
                        onLog("Email deleted; Meta prompted re-authentication.", false)
                        return
                    }
                    if (waitForElement(listOf("input[type=\"password\"]", "re-enter your password"), 70L) != null) {
                        disabledModalSinceMs = 0L
                        deleteSubmittedAtMs = 0L
                        fillPasswordFieldIfVisible()
                        runCatching { clickElement(listOf("Continue", "Next", "Submit", "button[type=\"submit\"]"), 900L) }
                        waitTick(220L)
                        continue
                    }

                    // If we recently clicked Delete, wait cleanly in tight checks for Meta response instead of spam-clicking
                    val nowMs = System.currentTimeMillis()
                    if (deleteSubmittedAtMs > 0L && nowMs - deleteSubmittedAtMs < 2_800L) {
                        waitTick(110L)
                        continue
                    }

                    val deleteInfo = evalJsJson(
                        """
                        (function() {
                          $JS_SCROLL_IF_NEEDED
                          var queryDeep = function(sel) {
                            var out = [];
                            var visit = function(root) {
                              if (!root || typeof root.querySelectorAll !== 'function') return;
                              try { out.push.apply(out, Array.from(root.querySelectorAll(sel))); } catch(e) {}
                              var all = root.querySelectorAll('*');
                              for (var i = 0; i < all.length; i++) {
                                if (all[i] && all[i].shadowRoot) visit(all[i].shadowRoot);
                                if (all[i] && all[i].tagName === 'IFRAME') {
                                  try { if (all[i].contentDocument) visit(all[i].contentDocument); } catch(e) {}
                                }
                              }
                            };
                            visit(document);
                            return out;
                          };
                          var isVisible = function(n) {
                            if (!n || !n.isConnected) return false;
                            var cur = n;
                            while (cur && cur.nodeType === 1) {
                              var st = window.getComputedStyle(cur);
                              if (st.display === 'none' || st.visibility === 'hidden' || parseFloat(st.opacity || '1') < 0.05) return false;
                              cur = cur.parentElement;
                            }
                            var r = n.getBoundingClientRect();
                            return r.width >= 20 && r.height >= 16;
                          };
                          var isEnabled = function(n) {
                            if (!n || n.disabled || n.hasAttribute('disabled') || n.getAttribute('aria-disabled') === 'true') return false;
                            if (n.closest && n.closest('[aria-disabled="true"], [aria-busy="true"]')) return false;
                            var st = window.getComputedStyle(n);
                            if (st && (st.pointerEvents === 'none' || parseFloat(st.opacity || '1') < 0.72)) return false;
                            return !n.querySelector('[role="progressbar"], [aria-busy="true"]');
                          };
                          var getLabel = function(n) {
                            return (n.innerText || n.textContent || n.value || n.getAttribute('aria-label') || '').replace(/\s+/g, ' ').trim().toLowerCase();
                          };
                          var isOnTop = function(n) {
                            var r = n.getBoundingClientRect();
                            var cx = r.left + r.width / 2;
                            var cy = r.top + r.height / 2;
                            if (cx <= 0 || cy <= 0 || cx >= window.innerWidth || cy >= window.innerHeight) return false;
                            var doc = n.ownerDocument || document;
                            var topEl = doc.elementFromPoint(cx, cy);
                            if (!topEl) return true;
                            return n === topEl || n.contains(topEl) || topEl.contains(n);
                          };

                          var bodyLower = ((document.body && document.body.innerText) || '').replace(/\s+/g, ' ').toLowerCase();
                          var hasDeleteModal = bodyLower.includes('delete email address?') || bodyLower.includes('no longer be able to use this email');
                          var hasBusySpinner = !!document.querySelector('[role="dialog"] [role="progressbar"], [role="dialog"] [aria-busy="true"]');
                          var allBtns = queryDeep('button, [role="button"], input[type="submit"], input[type="button"], a[role="button"], [tabindex="0"]')
                            .filter(isVisible);
                          var hasDisabledDelete = allBtns.some(function(b) {
                            var l = getLabel(b);
                            return (l === 'delete' || l === 'delete email' || l === 'delete email address') && !isEnabled(b);
                          });

                          var primaryBtns = allBtns.filter(isEnabled);
                          var targets = ['delete', 'delete email', 'delete email address', 'remove', 'confirm'];
                          var hit = null;

                          for (var i = 0; i < targets.length && !hit; i++) {
                            var topExact = primaryBtns.filter(function(b) { return getLabel(b) === targets[i] && isOnTop(b); });
                            if (topExact.length > 0) { hit = topExact[topExact.length - 1]; break; }
                          }
                          if (!hit) {
                            var textHits = queryDeep('span, div, p, a, button').filter(function(n) {
                              return isVisible(n) && getLabel(n) === 'delete';
                            });
                            for (var j = textHits.length - 1; j >= 0 && !hit; j--) {
                              var t = textHits[j];
                              var cand = (t.closest && t.closest('button, [role="button"], a, [tabindex="0"], input[type="submit"]')) || t;
                              if (cand && isVisible(cand) && isEnabled(cand)) {
                                scrollIfOffscreen(cand);
                                if (isOnTop(cand)) hit = cand;
                              }
                            }
                          }
                          if (!hit) {
                            var fuzzy = primaryBtns.filter(function(b) {
                              var l = getLabel(b);
                              return (l.includes('delete') || l.includes('remove')) && !l.includes('cancel') && !l.includes('?') && isOnTop(b);
                            });
                            if (fuzzy.length > 0) hit = fuzzy[fuzzy.length - 1];
                          }
                          if (!hit) {
                            return JSON.stringify({
                              ok: false,
                              hasDeleteModal: hasDeleteModal,
                              hasDisabledDelete: hasDisabledDelete,
                              hasBusySpinner: hasBusySpinner
                            });
                          }

                          scrollIfOffscreen(hit);
                          safeFocusNoScroll(hit);
                          var r = hit.getBoundingClientRect();
                          var vv = window.visualViewport;
                          var ox = vv ? (vv.offsetLeft || 0) : 0;
                          var oy = vv ? (vv.offsetTop || 0) : 0;
                          var iw = (vv && vv.width > 0) ? vv.width : window.innerWidth;
                          var ih = (vv && vv.height > 0) ? vv.height : window.innerHeight;
                          var cx = r.left + r.width / 2;
                          var cy = r.top + r.height / 2;
                          var opts = { bubbles: true, cancelable: true, composed: true, view: window, clientX: cx, clientY: cy, button: 0 };
                          try { hit.dispatchEvent(new PointerEvent('pointerdown', Object.assign({ pointerId: 1, pointerType: 'touch', isPrimary: true }, opts))); } catch(e) {}
                          hit.dispatchEvent(new MouseEvent('mousedown', opts));
                          try { hit.dispatchEvent(new PointerEvent('pointerup', Object.assign({ pointerId: 1, pointerType: 'touch', isPrimary: true }, opts))); } catch(e) {}
                          hit.dispatchEvent(new MouseEvent('mouseup', opts));
                          hit.click();
                          return JSON.stringify({
                            ok: true,
                            label: getLabel(hit),
                            cx: cx - ox,
                            cy: cy - oy,
                            iw: iw,
                            ih: ih
                          });
                        })();
                        """.trimIndent()
                    )
                    if (deleteInfo?.optBoolean("ok") == true) {
                        disabledModalSinceMs = 0L
                        jsClickCount++
                        deleteSubmittedAtMs = System.currentTimeMillis()
                        val cx = deleteInfo.optDouble("cx", -1.0)
                        val cy = deleteInfo.optDouble("cy", -1.0)
                        val iw = deleteInfo.optDouble("iw", 0.0)
                        val ih = deleteInfo.optDouble("ih", 0.0)
                        if (jsClickCount >= 2 && cx > 0 && cy > 0 && iw > 0 && ih > 0) {
                            onLog("Tapping Delete button natively...", false)
                            tapWebViewAtCssPoint(cx, cy, iw, ih)
                        }
                        waitTick(280L)
                        continue
                    }

                    val modalStuckDisabled = deleteInfo?.optBoolean("hasDisabledDelete") == true ||
                        (deleteInfo?.optBoolean("hasDeleteModal") == true && deleteInfo.optBoolean("hasBusySpinner"))
                    if (modalStuckDisabled) {
                        if (disabledModalSinceMs == 0L) {
                            disabledModalSinceMs = nowMs
                        } else if (nowMs - disabledModalSinceMs >= 6_500L && verifiedReloadCount < 2) {
                            verifiedReloadCount++
                            disabledModalSinceMs = 0L
                            deleteSubmittedAtMs = 0L
                            jsClickCount = 0
                            onLog("Delete dialog stalled disabled — verifying email removal on Contact info...", false)
                            navigateAndWait("https://accountscenter.meta.com/personal_info/contact_points", 50L)
                            waitTick(180L)
                            val stillListed = waitForElement(listOf(ctx.email, ctx.email.lowercase()), 180L) != null
                            if (!stillListed) {
                                ctx.emailDeleted = true
                                onLog("Verified email deleted from Meta account.", false)
                                return
                            }
                            runContactMobileStep(AutomationStep.CLICK_EMAIL_CONTACT, ctx, onLog)
                            runContactMobileStep(AutomationStep.CLICK_DELETE_EMAIL_OPTION, ctx, onLog)
                            continue
                        }
                        waitTick(220L)
                        continue
                    }
                    disabledModalSinceMs = 0L

                    val closeBtn = waitForElement(listOf("Close", "Done"), 70L)
                    if (closeBtn != null) {
                        runCatching { clickElement(listOf(closeBtn), 750L) }
                        waitTick(140L)
                        continue
                    }
                    // Check if we're back on contact_points with email row still visible -> re-open delete option
                    if (curUrl.contains("contact_points", ignoreCase = true) &&
                        deleteInfo?.optBoolean("hasDeleteModal") != true &&
                        waitForElement(listOf(ctx.email, ctx.email.lowercase()), 65L) != null
                    ) {
                        val delOpt = waitForElement(listOf("Delete email", "Delete email address", "Remove email"), 70L)
                        if (delOpt != null) {
                            runCatching { clickElement(listOf(delOpt), 800L) }
                        } else {
                            runCatching { clickElement(listOf(ctx.email, ctx.email.lowercase()), 800L) }
                        }
                        waitTick(180L)
                        continue
                    }
                    delay(65L)
                }
                throw IllegalStateException("Timed out confirming email deletion")
            }

            AutomationStep.RELOGIN_AFTER_DELETE -> {
                if (ctx.email.isBlank() && !ctx.emailDeleted) return
                val pageUnavailableTargets = listOf(
                    "This page isn't available",
                    "isn't available at the moment",
                    "try reloading this page",
                    "Reload page",
                    "Page isn't available",
                    "Email address deleted",
                    "Email deleted"
                )
                if (ctx.emailDeleted && waitForElement(pageUnavailableTargets, 95L) != null) {
                    ctx.email = ""
                    return
                }
                val startMs = System.currentTimeMillis()
                val deadline = startMs + 30_000L
                while (System.currentTimeMillis() < deadline) {
                    checkNotStopped()
                    if (ctx.emailDeleted && waitForElement(pageUnavailableTargets, 65L) != null) {
                        ctx.email = ""
                        return
                    }
                    val url = getWebViewUrl()
                    if (url.contains("accountscenter.meta.com/home", ignoreCase = true)) {
                        ctx.email = ""
                        return
                    }
                    if (waitForElement(listOf("Enter your password", "input[type=\"password\"]"), 75L) != null) {
                        fillPasswordFieldIfVisible()
                        runCatching { clickElement(listOf("Log in", "Login", "Continue", "button[type=\"submit\"]"), 850L) }
                        waitTick(180L)
                        continue
                    }
                    if (waitForElement(listOf("Enter password instead"), 75L) != null) {
                        runCatching { clickElement(listOf("Enter password instead"), 800L) }
                        waitTick(100L)
                        continue
                    }
                    if (ctx.twoFactorKey.isNotBlank() &&
                        waitForElement(listOf("Authentication app", "Enter the 6-digit code", "Enter code", "input[autocomplete=\"one-time-code\"]"), 75L) != null
                    ) {
                        val rem = TotpGenerator.secondsRemainingInWindow()
                        if (rem <= 5L) waitTick((rem + 1L) * 1000L)
                        val totp = TotpGenerator.generateTotp(ctx.twoFactorKey)
                        fillOtpCode(totp)
                        runCatching { clickElement(listOf("Continue", "Confirm", "Verify", "Log in", "Next", "button[type=\"submit\"]"), 850L) }
                        waitTick(180L)
                        continue
                    }
                    if (System.currentTimeMillis() - startMs > 1500L &&
                        url.contains("accountscenter.meta.com", ignoreCase = true) &&
                        waitForElement(listOf("Add new contact", "Contact information", "Accounts Center"), 70L) != null
                    ) {
                        ctx.email = ""
                        return
                    }
                    delay(45L)
                }
                ctx.email = ""
            }

            AutomationStep.SAVE_CREDENTIALS -> {
                val isoFmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("UTC")
                }
                val savedPhone = if (ctx.country == Country2Fa.BD) {
                    ctx.phone2fa
                } else {
                    "${ctx.country.dialCode}${ctx.phone2faNational}"
                }
                val record = SavedAccountRecord(
                    phone = savedPhone,
                    password = ctx.password,
                    username = ctx.username.ifBlank { "meta_user" },
                    email = if (ctx.emailDeleted) "" else ctx.email,
                    twoFactorKey = ctx.twoFactorKey,
                    country = ctx.country.code,
                    dob = "${ctx.dobMonth.toString().padStart(2, '0')}/${ctx.dobDay.toString().padStart(2, '0')}/${ctx.dobYear}",
                    createdAtIso = isoFmt.format(Date())
                )
                onAccountCompleted(record)
                onLog("Saved account: ${record.phone} (${record.username})", false)
            }

            AutomationStep.CLEAR_AND_NEXT -> {
                wipeSessionAndCookies(
                    loadStandbyAfterWipe = false,
                    forceCookieWipe = multiProfileActive || allowSharedCookieWipe()
                ) { m -> onLog(m, false) }
                rotateDeviceInPlace(onLog)
                useSoftwareLayerFallback = false
                cycleAlreadyWiped = true
                val cooldown = Random.nextLong(180L, 320L)
                onLog("Cycle finished. Restarting from Home with fresh device & cookies...", false)
                waitTick(cooldown)
            }

            else -> Unit
        }
    }
}
