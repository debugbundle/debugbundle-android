package com.debugbundle.android

import com.debugbundle.android.testkit.RecordingTransport
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DebugBundleClientSchedulingTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `idle client schedules zero periodic wakeups`() {
        val spy = SpyScheduledExecutorService()
        val client = DebugBundleClient.create(
            config = DebugBundleConfig(
                projectToken = "token",
                service = "checkout-android",
                flushInterval = 500.milliseconds,
                offlineQueuePath = tempDir.resolve("idle-queue.json"),
            ),
            transport = RecordingTransport(),
            remoteConfigClient = DebugBundleRemoteConfigClient {
                DebugBundleRemoteConfigResult.Loaded(DebugBundleRemoteConfigResponse())
            },
            clock = { Instant.parse("2026-05-28T10:15:30Z") },
            random = { 0.0 },
            executor = spy,
        )
        try {
            // Wait for startup worker initialization to finish.
            spy.submit {}.get(2, TimeUnit.SECONDS)
            Thread.sleep(50)

            assertEquals(0, spy.fixedRateCalls.get())
            assertEquals(0, spy.fixedDelayCalls.get())
            assertEquals(0, spy.oneShotScheduleCalls.get())
        } finally {
            client.close()
        }
    }

    @Test
    fun `enqueued event schedules one-shot flush and stays idle once drained`() {
        val spy = SpyScheduledExecutorService()
        val delivered = CountDownLatch(1)
        val transport = RecordingTransport {
            delivered.countDown()
            DebugBundleTransportResult(statusCode = 202)
        }
        val client = DebugBundleClient.create(
            config = DebugBundleConfig(
                projectToken = "token",
                service = "checkout-android",
                batchSize = 10,
                flushInterval = 500.milliseconds,
                offlineQueuePath = tempDir.resolve("ondemand-queue.json"),
            ),
            transport = transport,
            remoteConfigClient = DebugBundleRemoteConfigClient {
                DebugBundleRemoteConfigResult.Loaded(DebugBundleRemoteConfigResponse())
            },
            clock = { Instant.parse("2026-05-28T10:15:30Z") },
            random = { 0.0 },
            executor = spy,
        )
        try {
            client.captureMessage("on-demand-event", DebugBundleLogLevel.Error)
            assertTrue(delivered.await(3, TimeUnit.SECONDS))
            spy.submit {}.get(2, TimeUnit.SECONDS)
            Thread.sleep(50)

            assertEquals(0, spy.fixedRateCalls.get())
            assertEquals(1, spy.oneShotScheduleCalls.get())
            assertEquals(1, transport.events.size)
        } finally {
            client.close()
        }
    }

    @Test
    fun `explicit flush and close cancel pending delayed flush futures`() {
        val spy = SpyScheduledExecutorService()
        val transport = RecordingTransport()
        val client = DebugBundleClient.create(
            config = DebugBundleConfig(
                projectToken = "token",
                service = "checkout-android",
                batchSize = 10,
                flushInterval = 60.seconds,
                offlineQueuePath = tempDir.resolve("cancel-queue.json"),
            ),
            transport = transport,
            remoteConfigClient = DebugBundleRemoteConfigClient {
                DebugBundleRemoteConfigResult.Loaded(DebugBundleRemoteConfigResponse())
            },
            clock = { Instant.parse("2026-05-28T10:15:30Z") },
            random = { 0.0 },
            executor = spy,
        )

        client.captureMessage("first-cancel", DebugBundleLogLevel.Error)
        spy.submit {}.get(2, TimeUnit.SECONDS)
        assertEquals(1, spy.oneShotScheduleCalls.get())
        val firstFuture = spy.scheduledFutures.first()

        client.flush()
        assertTrue(firstFuture.isCancelled)
        assertEquals(1, transport.events.size)

        client.captureMessage("second-cancel", DebugBundleLogLevel.Error)
        spy.submit {}.get(2, TimeUnit.SECONDS)
        assertEquals(2, spy.oneShotScheduleCalls.get())
        val secondFuture = spy.scheduledFutures[1]

        client.close()
        assertTrue(secondFuture.isCancelled)
    }

    @Test
    fun `retryable flush failure reschedules delayed flush while queue remains non-empty`() {
        val spy = SpyScheduledExecutorService()
        val attempts = AtomicInteger(0)
        val transport = RecordingTransport {
            val attempt = attempts.incrementAndGet()
            DebugBundleTransportResult(statusCode = if (attempt == 1) 500 else 202)
        }
        var now = Instant.parse("2026-05-28T10:15:30Z")
        val client = DebugBundleClient.create(
            config = DebugBundleConfig(
                projectToken = "token",
                service = "checkout-android",
                batchSize = 10,
                flushInterval = 60.seconds,
                offlineQueuePath = tempDir.resolve("retry-reschedule-queue.json"),
            ),
            transport = transport,
            remoteConfigClient = DebugBundleRemoteConfigClient {
                DebugBundleRemoteConfigResult.Loaded(DebugBundleRemoteConfigResponse())
            },
            clock = { now },
            random = { 0.0 },
            executor = spy,
        )
        try {
            client.captureMessage("retry-me", DebugBundleLogLevel.Error)
            spy.submit {}.get(2, TimeUnit.SECONDS)
            assertEquals(1, spy.oneShotScheduleCalls.get())

            // Flush fails with 500 -> queue remains non-empty -> a new delayed flush is scheduled.
            client.flush()
            assertEquals(2, spy.oneShotScheduleCalls.get())

            // Advance past backoff and flush again -> succeeds and drains -> no additional schedule.
            now = now.plusSeconds(5)
            client.flush()
            assertEquals(2, spy.oneShotScheduleCalls.get())
            assertEquals(2, attempts.get())
        } finally {
            client.close()
        }
    }
}

private class SpyScheduledExecutorService(
    private val delegate: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "debugbundle-spy-worker").apply { isDaemon = true }
    },
) : ScheduledExecutorService by delegate {
    val fixedRateCalls = AtomicInteger()
    val fixedDelayCalls = AtomicInteger()
    val oneShotScheduleCalls = AtomicInteger()
    val scheduledFutures = CopyOnWriteArrayList<ScheduledFuture<*>>()

    override fun schedule(command: Runnable, delay: Long, unit: TimeUnit): ScheduledFuture<*> {
        oneShotScheduleCalls.incrementAndGet()
        return delegate.schedule(command, delay, unit).also(scheduledFutures::add)
    }

    override fun <V : Any?> schedule(callable: Callable<V>, delay: Long, unit: TimeUnit): ScheduledFuture<V> {
        oneShotScheduleCalls.incrementAndGet()
        return delegate.schedule(callable, delay, unit).also(scheduledFutures::add)
    }

    override fun scheduleAtFixedRate(
        command: Runnable,
        initialDelay: Long,
        period: Long,
        unit: TimeUnit,
    ): ScheduledFuture<*> {
        fixedRateCalls.incrementAndGet()
        return delegate.scheduleAtFixedRate(command, initialDelay, period, unit)
    }

    override fun scheduleWithFixedDelay(
        command: Runnable,
        initialDelay: Long,
        delay: Long,
        unit: TimeUnit,
    ): ScheduledFuture<*> {
        fixedDelayCalls.incrementAndGet()
        return delegate.scheduleWithFixedDelay(command, initialDelay, delay, unit)
    }
}
