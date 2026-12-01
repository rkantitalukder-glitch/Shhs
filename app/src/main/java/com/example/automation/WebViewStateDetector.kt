package com.example.automation

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject

sealed class WebViewHealthState {
    data object Ready : WebViewHealthState()
    data class Loading(val reason: String, val progress: Int = 0) : WebViewHealthState()
    data class NetworkError(val reason: String, val httpStatus: Int = 0) : WebViewHealthState()
    data class BlackScreen(val reason: String, val url: String) : WebViewHealthState()
    data class TimedOut(val stalledMs: Long, val lastUrl: String) : WebViewHealthState()
}

sealed class RecoveryAction {
    data class ReloadWithBackoff(
        val attempt: Int,
        val maxAttempts: Int,
        val backoffMs: Long,
        val reason: String,
        val isNetworkIssue: Boolean
    ) : RecoveryAction()

    data class RebuildStalledWebView(
        val reason: String,
        val timedOut: Boolean
    ) : RecoveryAction()
}

/**
 * Monitors WebView DOM & responsiveness every 2.4s to distinguish true interactive readiness
 * from loading spinners, network error screens, black/blank screens, and 35s hangs.
 */
class WebViewStateDetector(
    private val pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
    private val watchdogTimeoutMs: Long = DEFAULT_WATCHDOG_TIMEOUT_MS,
    private val maxAutoRetries: Int = DEFAULT_MAX_RETRIES
) {
    @Volatile
    var lastHeartbeatMs: Long = System.currentTimeMillis()
        private set

    @Volatile
    var lastProgressFingerprint: String = ""
        private set

    @Volatile
    var autoRetryCount: Int = 0
        private set

    @Volatile
    var consecutiveBlackScreens: Int = 0
        private set

    @Volatile
    var consecutiveNetErrors: Int = 0
        private set

    @Volatile
    var latestHealthState: WebViewHealthState = WebViewHealthState.Ready
        private set

    fun reset() {
        lastHeartbeatMs = System.currentTimeMillis()
        lastProgressFingerprint = ""
        autoRetryCount = 0
        consecutiveBlackScreens = 0
        consecutiveNetErrors = 0
        latestHealthState = WebViewHealthState.Ready
    }

    fun markHeartbeat(fingerprint: String = "") {
        lastHeartbeatMs = System.currentTimeMillis()
        if (fingerprint.isNotBlank() && fingerprint != lastProgressFingerprint) {
            lastProgressFingerprint = fingerprint
        }
    }

    fun markStepProgress(stepKey: String) {
        lastHeartbeatMs = System.currentTimeMillis()
        lastProgressFingerprint = "step:$stepKey"
        autoRetryCount = 0
        consecutiveBlackScreens = 0
        consecutiveNetErrors = 0
    }

    fun evaluateTimeout(currentUrl: String, nowMs: Long = System.currentTimeMillis()): WebViewHealthState.TimedOut? {
        val stalled = nowMs - lastHeartbeatMs
        return if (stalled >= watchdogTimeoutMs) {
            WebViewHealthState.TimedOut(stalledMs = stalled, lastUrl = currentUrl)
        } else {
            null
        }
    }

    fun nextRecoveryAction(state: WebViewHealthState): RecoveryAction? {
        latestHealthState = state
        return when (state) {
            is WebViewHealthState.Ready -> {
                autoRetryCount = 0
                consecutiveBlackScreens = 0
                consecutiveNetErrors = 0
                null
            }
            is WebViewHealthState.Loading -> {
                // Active spinner/load counts as forward motion; clear transient black-screen strikes
                consecutiveBlackScreens = 0
                null
            }
            is WebViewHealthState.NetworkError -> {
                consecutiveNetErrors++
                consecutiveBlackScreens = 0
                if (autoRetryCount < maxAutoRetries) {
                    autoRetryCount++
                    val backoff = (1_800L * autoRetryCount).coerceAtMost(7_500L)
                    RecoveryAction.ReloadWithBackoff(
                        attempt = autoRetryCount,
                        maxAttempts = maxAutoRetries,
                        backoffMs = backoff,
                        reason = state.reason,
                        isNetworkIssue = true
                    )
                } else {
                    autoRetryCount = 0
                    RecoveryAction.RebuildStalledWebView(
                        reason = "Network error persisted after $maxAutoRetries retries (${state.reason})",
                        timedOut = false
                    )
                }
            }
            is WebViewHealthState.BlackScreen -> {
                consecutiveBlackScreens++
                consecutiveNetErrors = 0
                // Require 4 consecutive blank-screen polls (~12s after grace) before reloading mid-flow
                if (consecutiveBlackScreens < 4) {
                    null
                } else if (autoRetryCount < maxAutoRetries) {
                    autoRetryCount++
                    val backoff = (1_500L * autoRetryCount).coerceAtMost(6_000L)
                    RecoveryAction.ReloadWithBackoff(
                        attempt = autoRetryCount,
                        maxAttempts = maxAutoRetries,
                        backoffMs = backoff,
                        reason = state.reason,
                        isNetworkIssue = false
                    )
                } else {
                    autoRetryCount = 0
                    consecutiveBlackScreens = 0
                    RecoveryAction.RebuildStalledWebView(
                        reason = "Black screen persisted after $maxAutoRetries retries (${state.reason})",
                        timedOut = false
                    )
                }
            }
            is WebViewHealthState.TimedOut -> {
                autoRetryCount = 0
                consecutiveBlackScreens = 0
                consecutiveNetErrors = 0
                RecoveryAction.RebuildStalledWebView(
                    reason = "Tab unresponsive for ${state.stalledMs / 1000}s (Time Out)",
                    timedOut = true
                )
            }
        }
    }

    fun startMonitorLoop(
        scope: CoroutineScope,
        dispatcher: CoroutineDispatcher,
        isTabActive: () -> Boolean,
        probeState: suspend () -> WebViewHealthState,
        onRecoveryAction: suspend (RecoveryAction) -> Unit
    ): Job = scope.launch(dispatcher) {
        reset()
        while (isActive && isTabActive()) {
            delay(pollIntervalMs)
            if (!isActive || !isTabActive()) break
            val state = runCatching { probeState() }.getOrElse {
                evaluateTimeout("") ?: WebViewHealthState.Loading("Waiting for JS bridge", 0)
            }
            val action = nextRecoveryAction(state)
            if (action != null) {
                onRecoveryAction(action)
                lastHeartbeatMs = System.currentTimeMillis()
            }
        }
    }

    companion object {
        const val DEFAULT_POLL_INTERVAL_MS = 3_000L
        const val DEFAULT_WATCHDOG_TIMEOUT_MS = 90_000L
        const val DEFAULT_MAX_RETRIES = 6

        val DOM_PROBE_JS: String = """
            (function() {
              try {
                var href = String(window.location.href || '');
                var lowerHref = href.toLowerCase();
                var rs = String(document.readyState || '');
                var body = document.body;
                var bodyText = ((body && body.innerText) || '').replace(/\s+/g, ' ').trim();
                var lowerBody = bodyText.toLowerCase();
                var pb = document.querySelectorAll('[role="progressbar"], [aria-busy="true"], [data-visualcompletion="loading-state"], svg[aria-label*="Loading" i]');
                var activeSpinner = false;
                for (var i = 0; i < pb.length; i++) {
                  var r = pb[i].getBoundingClientRect();
                  if (r && r.width >= 6 && r.height >= 6) { activeSpinner = true; break; }
                }
                var interactiveCount = document.querySelectorAll('button, input, a[href], select, textarea, [role="button"], [role="combobox"], [role="option"]').length;
                var bodyRect = body ? body.getBoundingClientRect() : null;
                var rootHeight = bodyRect ? Math.round(bodyRect.height) : 0;
                var mediaCount = document.querySelectorAll('svg, canvas, form, img, iframe').length;
                return JSON.stringify({
                  url: href,
                  readyState: rs,
                  textLen: bodyText.length,
                  lowerBodySample: lowerBody.slice(0, 420),
                  spinner: activeSpinner,
                  interactiveCount: interactiveCount,
                  mediaCount: mediaCount,
                  rootHeight: rootHeight
                });
              } catch (e) {
                return JSON.stringify({ error: String(e && e.message || e) });
              }
            })();
        """.trimIndent()

        fun interpretProbe(
            rawProbeJson: String?,
            fallbackUrl: String,
            mainFrameError: String?,
            mainFrameHttpStatus: Int,
            isDeviceOnline: Boolean,
            loadProgress: Int,
            isNativeLoading: Boolean,
            lastHeartbeatMs: Long,
            watchdogTimeoutMs: Long = DEFAULT_WATCHDOG_TIMEOUT_MS,
            nowMs: Long = System.currentTimeMillis()
        ): WebViewHealthState {
            if (!isDeviceOnline) {
                return WebViewHealthState.NetworkError("No Internet connection", mainFrameHttpStatus)
            }
            if (!mainFrameError.isNullOrBlank()) {
                return WebViewHealthState.NetworkError(mainFrameError, mainFrameHttpStatus)
            }
            if (mainFrameHttpStatus >= 500) {
                return WebViewHealthState.NetworkError("Server error HTTP $mainFrameHttpStatus", mainFrameHttpStatus)
            }

            val stalledMs = nowMs - lastHeartbeatMs
            if (rawProbeJson.isNullOrBlank() || rawProbeJson == "null") {
                return when {
                    stalledMs >= watchdogTimeoutMs -> WebViewHealthState.TimedOut(stalledMs, fallbackUrl)
                    isNativeLoading || loadProgress in 1..99 || stalledMs < 15_000L ->
                        WebViewHealthState.Loading("Waiting for page/JS bridge", loadProgress)
                    else -> WebViewHealthState.BlackScreen("JS bridge unresponsive / empty render", fallbackUrl)
                }
            }

            val json = runCatching {
                if (rawProbeJson.trim().startsWith("\"")) {
                    val unwrapped = org.json.JSONTokener(rawProbeJson.trim()).nextValue().toString()
                    JSONObject(unwrapped)
                } else {
                    JSONObject(rawProbeJson.trim())
                }
            }.getOrNull() ?: return WebViewHealthState.BlackScreen("Malformed DOM state", fallbackUrl)

            if (json.has("error")) {
                return WebViewHealthState.BlackScreen("DOM error: ${json.optString("error")}", fallbackUrl)
            }

            val url = json.optString("url", fallbackUrl).ifBlank { fallbackUrl }
            val lowerUrl = url.lowercase()
            val rs = json.optString("readyState", "").lowercase()
            val textLen = json.optInt("textLen", 0)
            val bodySample = json.optString("lowerBodySample", "")
            val spinner = json.optBoolean("spinner", false)
            val interactiveCount = json.optInt("interactiveCount", 0)
            val mediaCount = json.optInt("mediaCount", 0)
            val rootHeight = json.optInt("rootHeight", 0)

            val hasNetworkSignature = lowerUrl.startsWith("chrome-error://") ||
                bodySample.contains("no internet") ||
                bodySample.contains("connection lost") ||
                bodySample.contains("webpage not available") ||
                bodySample.contains("this site can't be reached") ||
                bodySample.contains("err_internet_disconnected") ||
                bodySample.contains("err_name_not_resolved") ||
                bodySample.contains("err_connection_timed_out") ||
                bodySample.contains("err_connection_reset") ||
                bodySample.contains("err_connection_closed") ||
                bodySample.contains("net::err_")

            if (hasNetworkSignature) {
                return WebViewHealthState.NetworkError("Network error page detected", mainFrameHttpStatus)
            }

            val isStandby = lowerUrl.startsWith("https://localhost/") || lowerUrl == "about:blank" || lowerUrl.isBlank()
            if (isStandby) {
                return WebViewHealthState.Ready
            }

            if (stalledMs >= watchdogTimeoutMs) {
                return WebViewHealthState.TimedOut(stalledMs, url)
            }

            if (spinner || (rs != "complete" && isNativeLoading)) {
                return WebViewHealthState.Loading(
                    reason = if (spinner) "Active page spinner/loader" else "Document $rs",
                    progress = loadProgress
                )
            }

            // Never rely on onPageFinished alone: require actual DOM elements or visible content height
            val hasRenderedDom = interactiveCount > 0 || textLen > 12 || (mediaCount > 0 && rootHeight > 24)
            if (!hasRenderedDom && (isNativeLoading || loadProgress in 1..99)) {
                return WebViewHealthState.Loading("Rendering DOM", loadProgress)
            }
            if (!hasRenderedDom && rs == "complete") {
                return if (stalledMs < 6_000L) {
                    WebViewHealthState.Loading("Hydrating page", loadProgress)
                } else {
                    WebViewHealthState.BlackScreen("Blank/unpainted DOM (0 interactive elements)", url)
                }
            }

            if (!hasRenderedDom && !isNativeLoading) {
                return if (stalledMs < 6_000L) {
                    WebViewHealthState.Loading("Waiting for DOM paint", loadProgress)
                } else {
                    WebViewHealthState.BlackScreen("Frozen/empty viewport ($rs)", url)
                }
            }

            return if (rs == "complete" || interactiveCount > 0) {
                WebViewHealthState.Ready
            } else {
                WebViewHealthState.Loading("Waiting for interactive DOM", loadProgress)
            }
        }
    }
}
