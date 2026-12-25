package com.flux.engine

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Looper
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowPowerManager
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.util.concurrent.TimeUnit

/** The real service and a slow local download. Not a phone. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FluxTransferServiceTest {

    private val size = 24 * 1024 * 1024
    private val server = MockWebServer()

    private val app get() = RuntimeEnvironment.getApplication()
    private val runner get() = FluxTransferRunner.get(app)

    @Before
    fun setUp() {

        FluxTaskRegistry.controller.active?.let {
            it.cancel()
            FluxTaskRegistry.controller.finish(it)
        }

        FluxTransferRunner.forget()
        ShadowPowerManager.reset()

        // The simulated phone is online.
        val connectivity =
            app.getSystemService(ConnectivityManager::class.java)

        Shadows.shadowOf(connectivity).setNetworkCapabilities(
            connectivity.activeNetwork,
            ShadowNetworkCapabilities.newInstance().also {
                Shadows.shadowOf(it).addCapability(
                    NetworkCapabilities.NET_CAPABILITY_INTERNET
                )
            }
        )

        server.dispatcher = object : Dispatcher() {

            override fun dispatch(
                request: RecordedRequest
            ): MockResponse {

                val (start, last) = Regex("""bytes=(\d+)-(\d+)""")
                    .matchEntire(request.getHeader("Range")!!)!!
                    .destructured
                    .let { (a, b) -> a.toInt() to b.toInt() }

                val length = last - start + 1

                return MockResponse()
                    .setResponseCode(206)
                    .setHeader("ETag", "\"v1\"")
                    .setHeader(
                        "Content-Range", "bytes $start-$last/$size"
                    )
                    .setBody(Buffer().write(ByteArray(length) { 7 }))
                    .apply {
                        if (start > 0) {
                            throttleBody(
                                16_384, 100, TimeUnit.MILLISECONDS
                            )
                        }
                    }
            }
        }

        server.start()

        FluxTransferRunner.configure = { builder ->
            builder.addInterceptor { chain ->

                val asked = chain.request()

                chain.proceed(
                    asked.newBuilder().url(
                        asked.url.newBuilder()
                            .scheme("http")
                            .host(server.hostName)
                            .port(server.port)
                            .build()
                    ).build()
                ).newBuilder().request(asked).build()
            }
        }
    }

    @After
    fun tearDown() {

        FluxTaskRegistry.controller.cancelActive()

        runCatching {
            waitFor("end") {
                FluxTaskRegistry.controller.active == null
            }
        }

        FluxTransferRunner.configure = {}
        FluxTransferRunner.forget()
        server.shutdown()
    }

    private fun waitFor(what: String, condition: () -> Boolean) {

        val end = System.nanoTime() + 30_000_000_000L

        while (!condition()) {
            assertTrue("Timed out: $what", System.nanoTime() < end)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20L)
            // The simulated clock does not run by itself.
            ShadowSystemClock.advanceBy(Duration.ofMillis(20))
        }
    }

    private fun awake(): Boolean =
        ShadowPowerManager.getLatestWakeLock()?.isHeld == true

    private fun title(): String? = Shadows.shadowOf(
        app.getSystemService(NotificationManager::class.java)
    ).allNotifications.lastOrNull()
        ?.extras?.getCharSequence(Notification.EXTRA_TITLE)
        ?.toString()

    private fun text(): String? = Shadows.shadowOf(
        app.getSystemService(NotificationManager::class.java)
    ).allNotifications.lastOrNull()
        ?.extras?.getCharSequence(Notification.EXTRA_TEXT)
        ?.toString()

    private fun actions(): List<String> = Shadows.shadowOf(
        app.getSystemService(NotificationManager::class.java)
    ).allNotifications.lastOrNull()
        ?.actions.orEmpty().map { it.title.toString() }

    @Test
    fun thePhoneIsKeptAwakeOnlyWhileDataArrives() {

        assertNull(
            runner.start(FluxOrder("https://files.test/a.bin"))
        )

        val service = Robolectric.buildService(
            FluxTransferService::class.java,
            FluxTransferService.startIntent(app, "a.bin")
        ).create().startCommand(0, 1)

        assertNotNull(
            Shadows.shadowOf(service.get()).lastForegroundNotification
        )

        waitFor("lock") { awake() }
        waitFor("pause button") { "Pause" in actions() }

        // Without any progress there would be nothing to keep.
        waitFor("first progress") { runner.partials.entries().isNotEmpty() }

        runner.pause()

        waitFor("release during a pause") { !awake() }
        waitFor("resume button") { "Resume" in actions() }

        runner.resume()

        waitFor("lock after the pause") { awake() }

        // Android's time limit for background services.
        service.get().onTimeout(1, 1)

        waitFor("saved") {
            FluxTaskRegistry.controller.active == null &&
                runner.lastOutcome != null
        }

        assertFalse(awake())
        assertTrue(runner.lastOutcome!!.stopped)
        assertFalse(runner.lastOutcome!!.discarded)
        assertEquals(1, runner.unfinished().size)
        assertNotNull(title())

        service.destroy()
    }

    @Test
    fun progressIsStillShownAfterManyHours() {

        assertNull(
            runner.start(FluxOrder("https://files.test/a.bin"))
        )

        val service = Robolectric.buildService(
            FluxTransferService::class.java,
            FluxTransferService.startIntent(app, "a.bin")
        ).create().startCommand(0, 1)

        waitFor("lock") { awake() }

        // The app's clock jumps; the download itself does not.
        repeat(10) { hour ->

            val before = text()

            ShadowSystemClock.advanceBy(Duration.ofHours(1))

            waitFor("lock, hour $hour") { awake() }
            waitFor("news, hour $hour") { text() != before }
        }

        assertFalse(Shadows.shadowOf(service.get()).isStoppedBySelf)

        service.destroy()

        assertFalse(awake())
    }

    @Test
    fun aRestartWithoutADownloadEndsTheService() {

        val service = Robolectric.buildService(
            FluxTransferService::class.java, Intent()
        ).create().startCommand(0, 1)

        assertTrue(Shadows.shadowOf(service.get()).isStoppedBySelf)
        assertFalse(awake())

        service.destroy()
    }

    private fun alarms() = Shadows.shadowOf(
        app.getSystemService(AlarmManager::class.java)
    ).scheduledAlarms.size

    /** Without data the phone may sleep, but an alarm wakes it. */
    @Test
    fun aDownloadWithoutDataIsRepeatedByAnAlarm() {

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) =
                MockResponse().setSocketPolicy(
                    SocketPolicy.NO_RESPONSE
                )
        }

        assertNull(
            runner.start(FluxOrder("https://files.test/a.bin"))
        )

        val service = Robolectric.buildService(
            FluxTransferService::class.java,
            FluxTransferService.startIntent(app, "a.bin")
        ).create().startCommand(0, 1)

        waitFor("lock") { awake() }
        assertEquals(0, alarms())

        ShadowSystemClock.advanceBy(Duration.ofMinutes(6))
        waitFor("sleep") { !awake() }
        assertEquals(1, alarms())

        // The alarm of Android calls the receiver.
        FluxWakeReceiver().onReceive(app, Intent())
        assertTrue(awake())

        // It tries for a minute, then the phone sleeps again.
        var steps = 0
        while (awake() && steps++ < 12) {
            ShadowSystemClock.advanceBy(Duration.ofSeconds(20))
            repeat(40) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(20L)
                ShadowSystemClock.advanceBy(Duration.ofMillis(20))
            }
        }
        assertFalse(awake())
        assertTrue("$steps", steps >= 2)
        assertEquals(1, alarms())

        runner.stop(false)
        waitFor("end") { FluxTaskRegistry.controller.active == null }

        service.destroy()
        assertFalse(awake())
        assertEquals(0, alarms())
    }
}
