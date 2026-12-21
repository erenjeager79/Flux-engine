package com.flux.engine

import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * Round 12 (F5.5 shared links): ACTION_SEND text feeds
 * the same validated intake as Paste & Download. A
 * shared HTTPS link populates the link field (and
 * starts when idle); blank/non-SEND intents are ignored.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FluxShareIntentTest {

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

    private fun hasTextContaining(
        root: View,
        needle: String
    ): Boolean {

        if (root is TextView &&
            root.text.toString().contains(needle)
        ) {
            return true
        }

        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                if (hasTextContaining(
                    root.getChildAt(i), needle
                )
                ) {
                    return true
                }
            }
        }

        return false
    }

    private fun shareIntent(text: String): Intent =
        Intent(Intent.ACTION_SEND).apply {

            type = "text/plain"

            putExtra(Intent.EXTRA_TEXT, text)
        }

    @Test
    fun sharedHttpsLinkReachesInputField() {

        val controller = Robolectric
            .buildActivity(
                MainActivity::class.java,
                shareIntent(
                    "https://example.com/shared.bin"
                )
            )
            .create()

        try {

            org.robolectric.shadows.ShadowLooper
                .idleMainLooper()

            assertTrue(
                "shared URL must reach the link field",
                hasTextContaining(
                    controller.get()
                        .window.decorView,
                    "shared.bin"
                )
            )

        } finally {
            controller.close()
        }
    }

    @Test
    fun blankShareIsIgnored() {

        val controller = Robolectric
            .buildActivity(
                MainActivity::class.java,
                shareIntent("   ")
            )
            .create()

        try {

            org.robolectric.shadows.ShadowLooper
                .idleMainLooper()

            assertFalse(
                "blank share must not populate a link",
                hasTextContaining(
                    controller.get()
                        .window.decorView,
                    "https://"
                )
            )

        } finally {
            controller.close()
        }
    }
}
