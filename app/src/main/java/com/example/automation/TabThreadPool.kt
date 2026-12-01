package com.example.automation

import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger

/**
 * Dedicated multi-threaded execution pool for the 4 WebView automation tabs.
 * Keeps heavy automation loops, DOM JSON parsing, HTTP polling, and retry timers
 * completely off the Android Main/UI thread while marshaling all UI/WebView mutations
 * safely onto the Main looper.
 */
class TabThreadPool(
    tabCount: Int = DEFAULT_POOL_SIZE
) {
    private val threadSeq = AtomicInteger(1)
    private val executor: ExecutorService = Executors.newFixedThreadPool(
        tabCount.coerceAtLeast(1),
        ThreadFactory { runnable ->
            Thread(runnable, "AutoTask-TabPool-${threadSeq.getAndIncrement()}").apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY
            }
        }
    )

    private val coroutineDispatcher: ExecutorCoroutineDispatcher = executor.asCoroutineDispatcher()

    val dispatcher: CoroutineDispatcher
        get() = coroutineDispatcher

    @Volatile
    private var isShutdown = false

    fun isActive(): Boolean = !isShutdown && !executor.isShutdown

    fun executeBackground(task: Runnable) {
        if (!isActive()) return
        runCatching { executor.execute(task) }
    }

    fun shutdown() {
        if (isShutdown) return
        isShutdown = true
        runCatching { coroutineDispatcher.close() }
        runCatching { executor.shutdownNow() }
    }

    companion object {
        const val DEFAULT_POOL_SIZE = 4
        const val STAGGERED_TAB_LAUNCH_DELAY_MS = 350L

        private val mainHandler = Handler(Looper.getMainLooper())

        fun isMainThread(): Boolean = Looper.myLooper() == Looper.getMainLooper()

        fun runOnUiThread(block: () -> Unit) {
            if (isMainThread()) {
                block()
            } else {
                mainHandler.post(block)
            }
        }

        fun postOnUiThreadDelayed(delayMs: Long, block: () -> Unit) {
            mainHandler.postDelayed(block, delayMs.coerceAtLeast(0L))
        }
    }
}
