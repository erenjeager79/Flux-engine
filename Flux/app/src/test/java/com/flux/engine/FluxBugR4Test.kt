package com.flux.engine

import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
 * BUG-R4 regression (MASTER-PROMPT SS5): an invalid fresh
 * Start/Paste tap while a durable resume is merely OFFERED
 * must not destroy the persisted session or the offer.
 * The session is cleared only when a fresh transfer
 * actually starts (post-validation).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FluxBugR4Test {

    /**
     * The process-scoped controller singleton can leak an
     * active engine between tests in one sandbox (a
     * previous test's download thread). Reset it so each
     * activity relaunch deterministically takes the
     * offer path (active == null).
     */
    @Before
    fun resetController() {

        val controller = FluxTaskRegistry.controller
        val running = controller.active

        if (running != null) {

            running.cancel()
            controller.finish(running)
        }
    }

    private fun sessionDir(): File {
        val app = RuntimeEnvironment.getApplication()
        return File(app.noBackupFilesDir, "transfer-session")
    }

    private fun seedSession(): FluxTransferSession {

        val app = RuntimeEnvironment.getApplication()

        val dir = sessionDir()
        val stageDir =
            File(app.noBackupFilesDir, "transfer-stage")
        stageDir.mkdirs()
        File(
            stageDir,
            FluxTransferSessionStore.STAGE_FILE_NAME
        ).writeBytes(ByteArray(1024 * 1024))

        val session = FluxTransferSession(
            url = "https://example.com/file.bin",
            etag = "\"fixture-v1\"",
            totalBytes = 4L * 1024L * 1024L,
            stageFileName =
                FluxTransferSessionStore.STAGE_FILE_NAME,
            coverage = listOf(
                FluxCoverageInterval(0L, 1024L * 1024L)
            )
        )

        FluxTransferSessionStore.save(dir, session)
        return session
    }

    private fun findButton(
        root: View,
        text: String
    ): Button? {

        if (root is Button && root.text.toString() == text) {
            return root
        }

        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findButton(root.getChildAt(i), text)
                    ?.let { return it }
            }
        }

        return null
    }

    private fun findUrlInput(root: View): EditText? {

        if (root is EditText &&
            root.hint?.toString()?.contains("HTTPS") == true
        ) {
            return root
        }

        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findUrlInput(root.getChildAt(i))
                    ?.let { return it }
            }
        }

        return null
    }

    @Test
    fun invalidFreshTapPreservesResumeOffer() {

        val seeded = seedSession()
        assertNotNull(
            FluxTransferSessionStore.load(sessionDir())
        )

        val controller =
            Robolectric.buildActivity(MainActivity::class.java)
                .setup()
        val activity = controller.get()

        try {

            val root = activity.window.decorView
            val startButton =
                findButton(root, "Start Download")
            val resumeButton =
                findButton(root, "Resume Download")
            val input = findUrlInput(root)

            assertNotNull(startButton)
            assertNotNull(
                "resume offer button expected after relaunch",
                resumeButton
            )
            assertNotNull(input)
            assertTrue(resumeButton!!.isEnabled)

            // Offer prefills the link field (round-3 fix).
            assertEquals(seeded.url, input!!.text.toString())

            // Invalid fresh attempt must not destroy the
            // persisted session or the pending offer.
            input.setText("not a valid url")
            startButton!!.performClick()

            val stillThere =
                FluxTransferSessionStore.load(sessionDir())
            assertNotNull(
                "session destroyed by invalid tap (BUG-R4)",
                stillThere
            )
            assertEquals(seeded.url, stillThere!!.url)
            assertTrue(
                "resume offer must survive invalid tap",
                resumeButton.isEnabled &&
                    resumeButton.text.toString() ==
                    "Resume Download"
            )

        } finally {
            controller.close()
        }
    }

    @Test
    fun validFreshStartClearsSession() {

        seedSession()

        val controller =
            Robolectric.buildActivity(MainActivity::class.java)
                .setup()
        val activity = controller.get()

        try {

            val root = activity.window.decorView
            val startButton =
                findButton(root, "Start Download")
            val input = findUrlInput(root)

            assertNotNull(startButton)
            assertNotNull(input)

            // Valid URL: the fresh transfer actually starts,
            // so superseding the offered session is correct.
            // example.com/file.bin answers 404 before any
            // stage open, so no new session is saved by the
            // background thread racing this assertion.
            input!!.setText("https://example.com/file.bin")
            startButton!!.performClick()

            assertNull(
                "session should be cleared once a fresh " +
                    "transfer starts",
                FluxTransferSessionStore.load(sessionDir())
            )

        } finally {
            controller.close()
        }
    }
    @Test
    fun reattachPrefillsLinkFromPersistedSession() {

        // Round 13 (Task 6 gap): when the process survived
        // (running engine reattach branch), the link field
        // must be prefilled from the persisted session —
        // the offer branch always did this, the reattach
        // branch never did.
        val session = seedSession()

        val engine = FluxTaskRegistry.controller.start(
            FluxTaskConfig(
                client = okhttp3.OkHttpClient()
            )
        )

        var controller:
            org.robolectric.android.controller.ActivityController<MainActivity>? =
            null

        try {

            controller = Robolectric
                .buildActivity(MainActivity::class.java)
                .create()

            org.robolectric.shadows.ShadowLooper
                .idleMainLooper()

            val input = findUrlInput(
                controller.get().window.decorView
            )

            assertNotNull("url input expected", input)

            assertEquals(
                session.url,
                input!!.text.toString()
            )

        } finally {

            controller?.close()

            engine.cancel()
            FluxTaskRegistry.controller.finish(engine)
        }
    }
}
