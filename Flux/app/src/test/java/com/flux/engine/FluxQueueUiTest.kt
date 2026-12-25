package com.flux.engine

import android.content.DialogInterface
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog
import java.io.File

/**
 * Phase 9 queue UI (Robolectric): a persisted queue
 * survives relaunch — the head item auto-starts, waiting
 * items are listed with DELETE, removing (after the
 * Round-11 confirmation dialog) drops exactly
 * that item, and completed-history rows render on
 * relaunch (owner round 6: background-completed files
 * previously left no in-app trace).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FluxQueueUiTest {

    private fun storeDir(): File {
        val app = RuntimeEnvironment.getApplication()
        return File(app.noBackupFilesDir, "transfer-session")
    }

    /**
     * Same isolation as FluxBugR4Test: the process-scoped
     * controller singleton can leak an active engine
     * between tests in one sandbox. Reset it, and clear
     * queue/history/session records for determinism.
     */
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

    private fun findButton(root: View, text: String): Button? {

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

    private fun findButtons(
        root: View,
        text: String,
        out: MutableList<Button> = mutableListOf()
    ): MutableList<Button> {

        if (root is Button && root.text.toString() == text) {
            out.add(root)
        }

        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findButtons(root.getChildAt(i), text, out)
            }
        }

        return out
    }

    private fun allTexts(root: View): String {

        val sb = StringBuilder()

        fun walk(v: View) {
            if (v is TextView) {
                sb.append(v.text.toString()).append(" | ")
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    walk(v.getChildAt(i))
                }
            }
        }

        walk(root)
        return sb.toString().take(600)
    }

    private fun hasTextContaining(root: View, needle: String): Boolean {

        if (root is TextView &&
            root.text?.toString()?.contains(needle) == true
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

    private fun launch(): Pair<
        org.robolectric.android.controller.ActivityController<MainActivity>,
        MainActivity
    > {

        val controller =
            Robolectric.buildActivity(MainActivity::class.java)
                .setup()
        return controller to controller.get()
    }

    @Test
    fun seededQueueAutoStartsHeadAndListsWaiting() {

        val first = "https://example.com/first.bin"
        val second = "https://example.com/second.bin"

        FluxTransferQueueStore.save(
            storeDir(),
            listOf(
                FluxQueuedItem(first),
                FluxQueuedItem(second)
            )
        )

        val (controller, activity) = launch()

        try {

            // Head item left the persisted queue (it is
            // the active transfer); second still waits.
            assertEquals(
                listOf(FluxQueuedItem(second)),
                FluxTransferQueueStore.load(storeDir())
            )

            val root = activity.window.decorView

            assertTrue(
                "waiting row must name the queued file",
                hasTextContaining(root, "second.bin")
            )

            assertNotNull(
                "DELETE button expected for waiting item",
                findButton(root, "DELETE")
            )

        } finally {
            controller.close()
        }
    }

    @Test
    fun removeButtonDropsWaitingItem() {

        val first = "https://example.com/first.bin"
        val second = "https://example.com/second.bin"

        FluxTransferQueueStore.save(
            storeDir(),
            listOf(
                FluxQueuedItem(first),
                FluxQueuedItem(second)
            )
        )

        val (controller, activity) = launch()

        try {

            // Let any posted finally/monitor work settle
            // so the row hierarchy is stable before clicking.
            org.robolectric.shadows.ShadowLooper
                .idleMainLooper()

            // Waiting rows come after the active row, so
            // the waiting item's DELETE is the last match.
            val removals = findButtons(
                activity.window.decorView, "DELETE"
            )
            assertTrue(
                "DELETE button expected",
                removals.isNotEmpty()
            )
            val remove = removals.last()

            remove!!.performClick()

            // Evidence from CI 50867919493: without this
            // idle the dialog button click is inert under
            // Robolectric (store unchanged, handler never
            // ran). Idle so show() attaches the dialog.
            org.robolectric.shadows.ShadowLooper
                .idleMainLooper()

            // Round 11: DELETE now asks first (1DM-style
            // confirmation). Confirm via the dialog's
            // positive button before asserting removal.
            val dialog = ShadowAlertDialog
                .getLatestAlertDialog()
            assertNotNull(
                "delete confirmation dialog expected",
                dialog
            )

            // Diagnostics (CI 50868768782: click inert):
            // locate the positive button in the dialog's
            // own window decor and click via callOnClick.
            val posBtn = dialog!!.getButton(
                DialogInterface.BUTTON_POSITIVE
            )
            assertNotNull("positive button expected", posBtn)

            val decorBtns = dialog!!.window?.decorView
                ?.let { findButtons(it, "DELETE") }
                .orEmpty()

            val target = decorBtns.lastOrNull() ?: posBtn

            assertTrue(
                "dialog diagnostics: showing=" +
                    dialog!!.isShowing +
                    " btnText=" + target.text +
                    " hasListeners=" +
                    target.hasOnClickListeners() +
                    " decorBtns=" + decorBtns.size,
                target.hasOnClickListeners()
            )

            target.callOnClick()

            // AlertController.ButtonHandler posts the
            // click as a Handler message; it only runs
            // when the looper drains AFTER the click
            // (CI evidence: listeners present, but the
            // removal handler never fired without this).
            //
            // Round-13 flake fix (CI 51008097202 and
            // 51011595987: same assertion failed twice on
            // identical code that passed at 600e8c4): the
            // removal handler sets the status text when
            // its posted message runs, but the background
            // download (real network thread against
            // example.com) posts failure UI that
            // overwrites it. One full idle lets both
            // tasks run before the assertion can observe
            // the handler's write. Drain posted tasks ONE
            // at a time and check between tasks, capturing
            // the handler's own window deterministically.
            // The persisted-store asserts remain the
            // durable proof and are unchanged.
            var sawRemovedStatus = false
            var drainAttempts = 0

            while (!sawRemovedStatus &&
                drainAttempts < 50
            ) {

                org.robolectric.shadows.ShadowLooper
                    .runMainLooperOneTask()

                drainAttempts++

                sawRemovedStatus =
                    hasTextContaining(
                        activity.window.decorView,
                        "Removed from queue"
                    )
            }

            // Evidence first: the handler persists the
            // queue synchronously, so an empty store right
            // now proves the confirm handler ran.
            val persistedNow = FluxTransferQueueStore
                .load(storeDir())

            assertTrue(
                "store must be empty after confirm click; " +
                    "was: $persistedNow; visible: " +
                    allTexts(activity.window.decorView),
                persistedNow.isEmpty()
            )

            assertTrue(
                "status must show the removal confirmation " +
                    "(drainAttempts=$drainAttempts); " +
                    "visible: " +
                    allTexts(activity.window.decorView),
                sawRemovedStatus
            )

            org.robolectric.shadows.ShadowLooper
                .idleMainLooper()

            val persisted = FluxTransferQueueStore
                .load(storeDir())

            assertTrue(
                "queue store must be empty after DELETE, " +
                    "but was: $persisted",
                persisted.isEmpty()
            )
            // The waiting ROW is gone. (The status line
            // reads "Removed from queue: second.bin" — that
            // confirmation text must not count as the row.)
            assertFalse(
                hasTextContaining(
                    activity.window.decorView,
                    "second.bin — Queued"
                )
            )
        } finally {
            controller.close()
        }
    }

    @Test
    fun completedHistoryShownOnRelaunch() {

        FluxDownloadHistoryStore.append(
            storeDir(),
            FluxHistoryEntry(
                url = "https://example.com/already-done.bin",
                displayName = "already-done.bin",
                bytes = 161980000L,
                sha256 = "a".repeat(64),
                completedAtMillis = 1700000000000L
            )
        )

        val (controller, activity) = launch()

        try {

            assertTrue(
                "Done row must appear after relaunch",
                hasTextContaining(
                    activity.window.decorView,
                    "already-done.bin"
                )
            )

        } finally {
            controller.close()
        }
    }
}
