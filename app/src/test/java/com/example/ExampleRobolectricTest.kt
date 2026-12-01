package com.example

import android.content.Context
import android.view.View
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.example.automation.RecoveryAction
import com.example.automation.TabThreadPool
import com.example.automation.TempMailClient
import com.example.automation.WebViewAutomationEngine
import com.example.automation.WebViewHealthState
import com.example.automation.WebViewLifecycleManager
import com.example.automation.WebViewStateDetector
import com.example.data.LocalAccountStore
import com.example.data.TelegramConfigRepository
import com.example.extensions.ExtensionManager
import com.example.model.AutomationStep
import com.example.model.Country2Fa
import com.example.viewmodel.MainViewModel
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ExampleRobolectricTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun `read app name from context`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val appName = context.getString(R.string.app_name)
        assertEquals("AutoTask", appName)
    }

    @Test
    fun `launches directly into runner, extensions, and vault without license or admin tabs`() {
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("nav_tab_runner").assertIsDisplayed()
        composeRule.onNodeWithTag("nav_tab_extensions").assertIsDisplayed()
        composeRule.onNodeWithTag("nav_tab_vault").assertIsDisplayed()
        assertEquals(0, composeRule.onAllNodesWithTag("nav_tab_license").fetchSemanticsNodes().size)
        assertEquals(0, composeRule.onAllNodesWithTag("nav_tab_admin").fetchSemanticsNodes().size)

        composeRule.onNodeWithTag("runner_tab_1").assertIsDisplayed()
        composeRule.onNodeWithTag("runner_tab_2").assertIsDisplayed()
        composeRule.onNodeWithTag("runner_tab_3").assertIsDisplayed()
        composeRule.onNodeWithTag("runner_tab_4").assertIsDisplayed()
        composeRule.onNodeWithTag("runner_start_all_button").assertIsDisplayed()
        composeRule.onNodeWithTag("runner_extensions_pill").assertIsDisplayed()

        // Switch to Extensions, Vault, and back to Runner smoothly
        composeRule.onNodeWithTag("nav_tab_extensions").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("add_extension_zip_button").assertIsDisplayed()

        composeRule.onNodeWithTag("nav_tab_vault").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("nav_tab_runner").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("runner_tab_1").assertIsDisplayed()
    }

    @Test
    fun `viewmodel starts and stops tabs without license gate`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val vm = MainViewModel(
            deviceId = "DEV-TEST-001",
            telegramConfigRepository = TelegramConfigRepository(context),
            localAccountStore = LocalAccountStore(context),
            extensionManager = ExtensionManager.getInstance(context)
        )

        assertEquals(4, vm.tabStates.value.size)
        assertFalse(vm.tabStates.value[0].isRunning)

        vm.startTab(0, "MetaPass123", Country2Fa.BD)
        assertTrue(vm.tabStates.value[0].isRunning)

        vm.stopTab(0)
        assertFalse(vm.tabStates.value[0].isRunning)
    }

    @Test
    fun `bundled halper extension installs, stores settings, and scopes KV per tab`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = ExtensionManager.getInstance(context)
        val res = manager.installBundledHalper()
        assertTrue(res.isSuccess)
        val ext = res.getOrThrow()
        assertEquals("Captcha GoG GOG", ext.name)
        assertEquals(2, ext.contentScripts.size)
        assertTrue(ext.dnrRules.isNotEmpty())
        assertEquals("popup.html", ext.defaultPopup)

        // Verify storage defaults and persistence
        assertTrue(manager.storageSet(ext.id, """{"recaptcha_click_delay_time":450}"""))
        val got = manager.storageGet(ext.id, """["recaptcha_click_delay_time","recaptcha_auto_solve"]""")
        assertTrue(got.contains("450"))
        assertTrue(got.contains("true"))

        // Verify tab-specific KV isolation across tabs 0 and 1
        manager.handleRuntimeMessage(0, ext.id, """{"type":"KV_SET","label":{"key":"recaptcha_image_visible","value":true,"tab_specific":true}}""")
        val tab0Kv = manager.handleRuntimeMessage(0, ext.id, """{"type":"KV_GET","label":{"key":"recaptcha_image_visible","tab_specific":true}}""")
        val tab1Kv = manager.handleRuntimeMessage(1, ext.id, """{"type":"KV_GET","label":{"key":"recaptcha_image_visible","tab_specific":true}}""")
        assertTrue(tab0Kv.contains("true"))
        assertFalse(tab1Kv.contains("true"))

        // Verify generated bootstrap script contains extension code and DNR rules
        val script = manager.buildDocumentStartScript()
        assertTrue(script.contains("__scheduleContentScript"))
        assertTrue(script.contains("en-US"))
    }

    @Test
    fun `state detector distinguishes ready, loading, network error, black screen, and timeout`() {
        val now = 100_000L

        val ready = WebViewStateDetector.interpretProbe(
            rawProbeJson = """{"url":"https://auth.meta.com/","readyState":"complete","textLen":48,"lowerBodySample":"log in","spinner":false,"interactiveCount":3,"mediaCount":1,"rootHeight":640}""",
            fallbackUrl = "https://auth.meta.com/",
            mainFrameError = null,
            mainFrameHttpStatus = 200,
            isDeviceOnline = true,
            loadProgress = 100,
            isNativeLoading = false,
            lastHeartbeatMs = now - 1_000L,
            nowMs = now
        )
        assertTrue(ready is WebViewHealthState.Ready)

        val loading = WebViewStateDetector.interpretProbe(
            rawProbeJson = """{"url":"https://www.meta.ai/","readyState":"interactive","textLen":10,"lowerBodySample":"","spinner":true,"interactiveCount":0,"mediaCount":0,"rootHeight":300}""",
            fallbackUrl = "https://www.meta.ai/",
            mainFrameError = null,
            mainFrameHttpStatus = 200,
            isDeviceOnline = true,
            loadProgress = 45,
            isNativeLoading = true,
            lastHeartbeatMs = now - 2_000L,
            nowMs = now
        )
        assertTrue(loading is WebViewHealthState.Loading)

        val netErr = WebViewStateDetector.interpretProbe(
            rawProbeJson = """{"url":"chrome-error://chromewebdata/","readyState":"complete","textLen":40,"lowerBodySample":"this site can't be reached","spinner":false,"interactiveCount":1,"mediaCount":0,"rootHeight":200}""",
            fallbackUrl = "https://www.meta.ai/",
            mainFrameError = null,
            mainFrameHttpStatus = 0,
            isDeviceOnline = true,
            loadProgress = 100,
            isNativeLoading = false,
            lastHeartbeatMs = now - 1_000L,
            nowMs = now
        )
        assertTrue(netErr is WebViewHealthState.NetworkError)

        val hydrating = WebViewStateDetector.interpretProbe(
            rawProbeJson = """{"url":"https://auth.meta.com/","readyState":"complete","textLen":0,"lowerBodySample":"","spinner":false,"interactiveCount":0,"mediaCount":0,"rootHeight":0}""",
            fallbackUrl = "https://auth.meta.com/",
            mainFrameError = null,
            mainFrameHttpStatus = 200,
            isDeviceOnline = true,
            loadProgress = 100,
            isNativeLoading = false,
            lastHeartbeatMs = now - 1_000L,
            nowMs = now
        )
        assertTrue(hydrating is WebViewHealthState.Loading)

        val black = WebViewStateDetector.interpretProbe(
            rawProbeJson = """{"url":"https://auth.meta.com/","readyState":"complete","textLen":0,"lowerBodySample":"","spinner":false,"interactiveCount":0,"mediaCount":0,"rootHeight":0}""",
            fallbackUrl = "https://auth.meta.com/",
            mainFrameError = null,
            mainFrameHttpStatus = 200,
            isDeviceOnline = true,
            loadProgress = 100,
            isNativeLoading = false,
            lastHeartbeatMs = now - 8_000L,
            nowMs = now
        )
        assertTrue(black is WebViewHealthState.BlackScreen)

        val bridgeLoading = WebViewStateDetector.interpretProbe(
            rawProbeJson = null,
            fallbackUrl = "https://auth.meta.com/",
            mainFrameError = null,
            mainFrameHttpStatus = 200,
            isDeviceOnline = true,
            loadProgress = 50,
            isNativeLoading = true,
            lastHeartbeatMs = now - 36_000L,
            nowMs = now
        )
        assertTrue(bridgeLoading is WebViewHealthState.Loading)

        val timedOut = WebViewStateDetector.interpretProbe(
            rawProbeJson = null,
            fallbackUrl = "https://auth.meta.com/",
            mainFrameError = null,
            mainFrameHttpStatus = 200,
            isDeviceOnline = true,
            loadProgress = 50,
            isNativeLoading = true,
            lastHeartbeatMs = now - 92_000L,
            nowMs = now
        )
        assertTrue(timedOut is WebViewHealthState.TimedOut)

        // Verify 6-attempt auto-retry before rebuild escalation & 4-strike black-screen debounce
        val detector = WebViewStateDetector()
        assertEquals(null, detector.nextRecoveryAction(WebViewHealthState.BlackScreen("blank", "https://auth.meta.com/")))
        assertEquals(null, detector.nextRecoveryAction(WebViewHealthState.BlackScreen("blank", "https://auth.meta.com/")))
        assertEquals(null, detector.nextRecoveryAction(WebViewHealthState.BlackScreen("blank", "https://auth.meta.com/")))
        val blackRetry = detector.nextRecoveryAction(WebViewHealthState.BlackScreen("blank", "https://auth.meta.com/"))
        assertTrue(blackRetry is RecoveryAction.ReloadWithBackoff && blackRetry.attempt == 1)

        detector.reset()
        for (i in 1..6) {
            val r = detector.nextRecoveryAction(WebViewHealthState.NetworkError("offline", 0))
            assertTrue(r is RecoveryAction.ReloadWithBackoff && r.attempt == i)
        }
        val escalated = detector.nextRecoveryAction(WebViewHealthState.NetworkError("offline", 0))
        assertTrue(escalated is RecoveryAction.RebuildStalledWebView)
    }

    @Test
    fun `tab thread pool executes off main thread and lifecycle manager optimizes webview`() = runTest {
        val pool = TabThreadPool(4)
        try {
            val workerName = withContext(pool.dispatcher) {
                Thread.currentThread().name
            }
            assertTrue(workerName.startsWith("AutoTask-TabPool-"))
            assertNotEquals("main", workerName)
        } finally {
            pool.shutdown()
        }

        val context = ApplicationProvider.getApplicationContext<Context>()
        val wv = WebView(context)
        WebViewLifecycleManager.configureWebView(wv, blockHeavyMedia = false, useHardwareLayer = true)
        assertEquals(View.LAYER_TYPE_NONE, wv.layerType)
        assertEquals(WebSettings.LOAD_DEFAULT, wv.settings.cacheMode)
        assertTrue(wv.settings.loadsImagesAutomatically)
        assertFalse(wv.settings.blockNetworkImage)
        assertTrue(wv.settings.mediaPlaybackRequiresUserGesture)
        WebViewLifecycleManager.destroyWebView(wv)
    }

    @Test
    fun `verification selfie asset materializes cleanly as valid jpeg and excludes selfie checkpoints from rate limit`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val rawAsset = context.assets.open("verification_selfie.jpg").use { it.readBytes() }
        assertTrue("Selfie asset should exceed 100KB", rawAsset.size > 100_000)
        assertEquals(0xFF.toByte(), rawAsset[0])
        assertEquals(0xD8.toByte(), rawAsset[1])

        val engine = WebViewAutomationEngine(
            tempMailClient = TempMailClient(),
            profileName = "AutoTaskTab1"
        )
        val cachedFile = engine.materializeVerificationSelfieFile(context)
        assertTrue(cachedFile.exists())
        assertEquals(rawAsset.size.toLong(), cachedFile.length())

        val selfieUri = engine.getVerificationSelfieUri(context)
        assertTrue("Expected non-empty URI", selfieUri.toString().isNotBlank())

        assertTrue(AutomationStep.entries.contains(AutomationStep.UPLOAD_SELFIE))
        assertTrue(
            WebViewAutomationEngine.isCheckpointExcludedFromRateLimit(
                url = "https://auth.meta.com/checkpoint/",
                lowerBody = "upload verification selfie upload image continue",
                hasVerificationInputs = true
            )
        )
        assertTrue(
            WebViewAutomationEngine.isCheckpointExcludedFromRateLimit(
                url = "https://www.meta.ai/",
                lowerBody = "upload image",
                hasVerificationInputs = true
            )
        )
        assertTrue(
            WebViewAutomationEngine.isCheckpointExcludedFromRateLimit(
                url = "https://auth.meta.com/",
                lowerBody = "meta quest log out language",
                hasVerificationInputs = false
            )
        )
    }

    @Test
    fun `meta quest log out page is recognized as logged in unless verification blockers are present`() {
        assertTrue(
            WebViewAutomationEngine.isMetaQuestLoggedInText(
                url = "https://auth.meta.com/?waterfall_id=abc",
                lowerBody = "meta quest log out language english",
                hasBlockingInputs = false
            )
        )
        assertTrue(
            WebViewAutomationEngine.isMetaQuestLoggedInText(
                url = "https://auth.meta.com/",
                lowerBody = "log out language",
                hasBlockingInputs = false
            )
        )
        assertFalse(
            WebViewAutomationEngine.isMetaQuestLoggedInText(
                url = "https://auth.meta.com/",
                lowerBody = "meta quest log out confirm that you're human",
                hasBlockingInputs = false
            )
        )
        assertFalse(
            WebViewAutomationEngine.isMetaQuestLoggedInText(
                url = "https://auth.meta.com/",
                lowerBody = "meta quest log out enter your password",
                hasBlockingInputs = false
            )
        )
        assertFalse(
            WebViewAutomationEngine.isMetaQuestLoggedInText(
                url = "https://auth.meta.com/",
                lowerBody = "meta quest log out language",
                hasBlockingInputs = true
            )
        )
        assertTrue(
            WebViewAutomationEngine.isMetaQuestLoggedInText(
                url = "https://www.meta.com/?utm_source=auth",
                lowerBody = "log out language english",
                hasBlockingInputs = false
            )
        )
        assertFalse(
            WebViewAutomationEngine.isMetaQuestLoggedInText(
                url = "https://example.com/",
                lowerBody = "meta quest log out language",
                hasBlockingInputs = false
            )
        )
    }

    @Test
    fun `post otp meta ai home detector recognizes where should we start and what can i do for you reliably`() {
        assertTrue(
            WebViewAutomationEngine.isPostOtpMetaAiHomeSnapshot(
                url = "https://www.meta.ai/",
                lowerBody = "where should we start? ask meta ai... instant create images learn and grow analyze this",
                hasVisiblePasswordOrOtpInput = false,
                hasVisibleComposer = true,
                hasVisibleLoginButton = false
            )
        )
        assertTrue(
            WebViewAutomationEngine.isPostOtpMetaAiHomeSnapshot(
                url = "https://meta.ai/",
                lowerBody = "what can i do for you? ask meta ai",
                hasVisiblePasswordOrOtpInput = false,
                hasVisibleComposer = true,
                hasVisibleLoginButton = false
            )
        )
        assertFalse(
            WebViewAutomationEngine.isPostOtpMetaAiHomeSnapshot(
                url = "https://www.meta.ai/",
                lowerBody = "where should we start? log in",
                hasVisiblePasswordOrOtpInput = false,
                hasVisibleComposer = true,
                hasVisibleLoginButton = true
            )
        )
        assertFalse(
            WebViewAutomationEngine.isPostOtpMetaAiHomeSnapshot(
                url = "https://www.meta.ai/",
                lowerBody = "enter confirmation code we sent a code",
                hasVisiblePasswordOrOtpInput = true,
                hasVisibleComposer = false,
                hasVisibleLoginButton = false
            )
        )
        assertFalse(
            WebViewAutomationEngine.isPostOtpMetaAiHomeSnapshot(
                url = "https://www.meta.ai/",
                lowerBody = "where should we start?",
                hasVisiblePasswordOrOtpInput = false,
                hasVisibleComposer = true,
                hasVisibleLoginButton = false,
                hasSelfieText = true
            )
        )
        assertFalse(
            WebViewAutomationEngine.isPostOtpMetaAiHomeSnapshot(
                url = "https://auth.meta.com/?waterfall_id=123",
                lowerBody = "where should we start?",
                hasVisiblePasswordOrOtpInput = false,
                hasVisibleComposer = false,
                hasVisibleLoginButton = false
            )
        )
    }

    @Test
    fun `totp generator matches RFC 6238 vectors and sanitizes wrapped 32-char secrets`() {
        // RFC 6238 SHA-1 test vector for ASCII "12345678901234567890" (Base32: GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ)
        val rfcSecret = "GEZD GNBV\u00A0GY3T QOJQ\nGEZD GNBV GY3T QOJQ"
        assertTrue(com.example.automation.TotpGenerator.isValidBase32Secret(rfcSecret))
        assertEquals("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", com.example.automation.TotpGenerator.sanitizeSecret(rfcSecret))
        assertEquals("287082", com.example.automation.TotpGenerator.generateTotp(rfcSecret, 59_000L))
        assertEquals("081804", com.example.automation.TotpGenerator.generateTotp(rfcSecret, 1_111_111_109_000L))
        assertEquals("050471", com.example.automation.TotpGenerator.generateTotp(rfcSecret, 1_111_111_111_000L))
        assertEquals("005924", com.example.automation.TotpGenerator.generateTotp(rfcSecret, 1_234_567_890_000L))
    }
}
