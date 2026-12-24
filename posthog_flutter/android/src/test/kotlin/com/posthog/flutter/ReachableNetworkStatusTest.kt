package com.posthog.flutter

import com.posthog.PostHog
import com.posthog.PostHogConfig
import com.posthog.internal.PostHogNetworkStatus
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/** Runs the real SDK queue against a host that may be blocked. */
internal class ReachableNetworkStatusTest {
    private val storage: File = Files.createTempDirectory("posthog-queue").toFile()
    private val system = FakeSystemStatus()
    private val questions = AtomicInteger()
    private val batches = AtomicInteger()
    private val hostOpened = CountDownLatch(1)

    @Volatile
    private var isHostOpen = false

    @AfterTest
    fun tearDown() {
        hostOpened.countDown()
        PostHog.close()
        storage.deleteRecursively()
    }

    @Test
    fun blockedHost_newEventsReachDiskOnLaunchWithLeftoverQueue() {
        leaveEventFromPreviousLaunch()

        PostHog.setup(config())
        PostHog.capture("while-blocked")

        waitUntil { queuedFiles().size == 2 }
        assertEquals(0, batches.get())
    }

    @Test
    fun openedHost_getsWholeQueue() {
        leaveEventFromPreviousLaunch()
        PostHog.setup(config())
        PostHog.capture("while-blocked")
        waitUntil { queuedFiles().size == 2 }

        isHostOpen = true
        hostOpened.countDown()

        // The SDK drops a flush that overlaps another one, so keep asking like its timer does.
        waitUntil {
            PostHog.flush()
            queuedFiles().isEmpty()
        }
        assertEquals(1, batches.get())
    }

    @Test
    fun hostIsNotAskedForFlagsWithoutEventsOrOffline() {
        val config = config().apply { storagePrefix = storage.absolutePath }
        val status = config.networkStatus!!

        assertTrue(isConnectedOnQueueThread(status), "empty queue")
        File(storage, API_KEY).mkdirs()
        File(storage, "$API_KEY/left.event").writeText("{}")
        assertTrue(status.isConnected(), "flags thread")
        system.hasNetwork = false
        assertFalse(isConnectedOnQueueThread(status), "offline")

        assertEquals(0, questions.get())
    }

    @Test
    fun close_removesSystemSubscription() {
        PostHog.setup(config())
        assertTrue(system.isSubscribed)

        PostHog.close()

        assertFalse(system.isSubscribed)
    }

    private fun leaveEventFromPreviousLaunch() {
        system.hasNetwork = false
        PostHog.setup(config())
        PostHog.capture("previous-launch")
        waitUntil { queuedFiles().size == 1 }
        PostHog.close()
        system.hasNetwork = true
    }

    private fun config() =
        PostHogConfig(apiKey = API_KEY, host = "https://host.example.invalid").apply {
            httpClient = hangingUntilOpened()
            storagePrefix = storage.absolutePath
            preloadFeatureFlags = false
            remoteConfig = false
            networkStatus =
                ReachableNetworkStatus(system, this) {
                    questions.incrementAndGet()
                    hostOpened.await(200, TimeUnit.MILLISECONDS)
                    isHostOpen
                }
        }

    /** A blocked host does not refuse the request, it keeps it hanging. */
    private fun hangingUntilOpened(): OkHttpClient =
        OkHttpClient
            .Builder()
            .addInterceptor { chain ->
                batches.incrementAndGet()
                hostOpened.await(30, TimeUnit.SECONDS)
                Response
                    .Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("")
                    .body("{}".toResponseBody())
                    .build()
            }.build()

    private fun queuedFiles(): List<File> = File(storage, API_KEY).listFiles()?.filter { it.isFile }.orEmpty()

    private fun isConnectedOnQueueThread(status: PostHogNetworkStatus): Boolean {
        var isConnected = false
        thread(name = ReachableNetworkStatus.QUEUE_THREAD) { isConnected = status.isConnected() }.join()
        return isConnected
    }

    private fun waitUntil(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) fail("Condition not met within 5 seconds")
            Thread.sleep(50)
        }
    }

    /** Like Android, reports the network as available right after the subscription. */
    private class FakeSystemStatus : PostHogNetworkStatus {
        @Volatile
        var hasNetwork = true

        @Volatile
        var isSubscribed = false

        override fun isConnected() = hasNetwork

        override fun register(callback: () -> Unit) {
            isSubscribed = true
            if (hasNetwork) callback()
        }

        override fun unregister() {
            isSubscribed = false
        }
    }

    private companion object {
        const val API_KEY = "reachable-test-key"
    }
}
