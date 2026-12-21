package com.flux.engine

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * P16 hosting smoke test (Robolectric): the Compose
 * downloads activity must launch and survive with empty
 * stores and with seeded queue/history content. Content
 * mapping itself is covered by FluxDownloadsModelsTest;
 * Compose semantics assertions are deliberately avoided
 * here (no compose-ui-test dependency in the lane).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FluxDownloadsActivityTest {

    private fun storeDir(): File {
        val app = RuntimeEnvironment.getApplication()
        return File(app.noBackupFilesDir, "transfer-session")
    }

    @Before
    fun resetState() {

        val controller = FluxTaskRegistry.controller
        val running = controller.active

        if (running != null) {

            running.cancel()
            controller.finish(running)
        }

        val dir = storeDir()
        FluxTransferQueueStore.clear(dir)
        FluxDownloadHistoryStore.clear(dir)
        FluxTransferSessionStore.clear(dir)
    }

    @Test
    fun launchesWithEmptyStores() {

        val controller = Robolectric
            .buildActivity(FluxDownloadsActivity::class.java)
            .setup()

        try {

            val activity = controller.get()

            assertNotNull(activity)
            assertFalse(
                "activity must not finish during launch",
                activity.isFinishing
            )
            assertNotNull(activity.window)

        } finally {
            controller.close()
        }
    }

    @Test
    fun launchesWithSeededQueueAndHistory() {

        val dir = storeDir()

        FluxTransferQueueStore.save(

            dir,

            listOf(
                FluxQueuedItem("https://example.com/waiting.bin")
            )
        )

        FluxDownloadHistoryStore.append(

            dir,

            FluxHistoryEntry(

                url = "https://example.com/done.bin",
                displayName = "done.bin",
                bytes = 4096L,
                sha256 = "b".repeat(64),
                completedAtMillis = 1700000000000L
            )
        )

        val controller = Robolectric
            .buildActivity(FluxDownloadsActivity::class.java)
            .setup()

        try {

            val activity = controller.get()

            assertFalse(activity.isFinishing)

            // Seeded content must remain intact: hosting
            // the screen reads stores, never rewrites them.
            assertEqualsSeeded(dir)

        } finally {
            controller.close()
        }
    }

    private fun assertEqualsSeeded(dir: File) {

        val queued = FluxTransferQueueStore.load(dir)
        val history = FluxDownloadHistoryStore.load(dir)

        org.junit.Assert.assertEquals(1, queued.size)
        org.junit.Assert.assertEquals(
            "https://example.com/waiting.bin",
            queued[0].url
        )
        org.junit.Assert.assertEquals(1, history.size)
        org.junit.Assert.assertEquals(
            "done.bin",
            history[0].displayName
        )
    }
}
