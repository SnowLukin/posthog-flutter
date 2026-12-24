package com.posthog.flutter

import com.posthog.PostHog
import com.posthog.PostHogConfig
import com.posthog.internal.PostHogNetworkStatus
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Lets the SDK send events only right after its host has answered.
 *
 * The SDK sends events and writes them to disk on the same thread. While a request hangs because the
 * host is blocked, new events stay in memory and are lost if the app is killed. So the host is asked
 * on a separate thread, and until it answers the SDK is told that it is offline: it then only writes
 * events to disk.
 *
 * Must be set before the SDK starts: with events left on disk it starts sending at once.
 */
internal class ReachableNetworkStatus(
    private val system: PostHogNetworkStatus,
    private val config: PostHogConfig,
    private val hostAnswers: () -> Boolean = { answers(config.host) },
) : PostHogNetworkStatus {
    private val isAsking = AtomicBoolean()

    @Volatile
    private var answeredAt: Long? = null

    override fun isConnected(): Boolean {
        if (!system.isConnected()) return false
        // Feature flags are loaded on another thread, which does not hold up writes to disk.
        if (Thread.currentThread().name != QUEUE_THREAD) return true
        // The SDK timer gets here with an empty queue too.
        if (!hasQueuedEvents() || isAnswerFresh()) return true
        askHost()
        return false
    }

    override fun register(callback: () -> Unit) = system.register(callback)

    override fun unregister() = system.unregister()

    // The SDK fills storagePrefix in during setup, so it is read on every check.
    private fun hasQueuedEvents(): Boolean {
        val queue = File(config.storagePrefix ?: return false, config.projectToken)
        return !queue.list().isNullOrEmpty()
    }

    private fun isAnswerFresh(): Boolean = answeredAt?.let { System.nanoTime() - it < FRESH_NANOS } ?: false

    private fun askHost() {
        if (!isAsking.compareAndSet(false, true)) return
        thread(isDaemon = true) {
            val isAnswered = hostAnswers()
            if (isAnswered) answeredAt = System.nanoTime()
            isAsking.set(false)
            if (isAnswered) PostHog.flush()
        }
    }

    internal companion object {
        /** Name of the thread the SDK runs its event queue on. */
        const val QUEUE_THREAD = "PostHogQueueThread"
        private const val TIMEOUT_MS = 5_000
        private val FRESH_NANOS = TimeUnit.SECONDS.toNanos(5)

        /** Any response will do: the question is whether a connection to the host goes through. */
        private fun answers(host: String): Boolean =
            try {
                val connection = URL(host).openConnection() as HttpURLConnection
                connection.requestMethod = "HEAD"
                connection.instanceFollowRedirects = false
                connection.connectTimeout = TIMEOUT_MS
                connection.readTimeout = TIMEOUT_MS
                try {
                    connection.responseCode > 0
                } finally {
                    connection.disconnect()
                }
            } catch (_: Exception) {
                // Not only IOException: Android throws SecurityException when the system denies DNS.
                false
            }
    }
}
