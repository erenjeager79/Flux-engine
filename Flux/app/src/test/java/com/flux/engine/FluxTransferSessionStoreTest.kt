package com.flux.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * F4.11 durable session persistence (clearing the app
 * from recents must leave a resumable record, never a
 * silent loss). Fail-closed parsing: malformed or unsafe
 * records load as null so the caller starts fresh.
 */
class FluxTransferSessionStoreTest {

    private fun tempDir(): File =
        Files.createTempDirectory("flux-session").toFile()

    private fun sample(
        etag: String? = "\"fixture-v1\"",
        coverage: List<FluxCoverageInterval> =
            listOf(
                FluxCoverageInterval(0L, 262144L),
                FluxCoverageInterval(524288L, 1048576L)
            )
    ) = FluxTransferSession(
        url = "https://cdn.example.com/a b/file.bin?x=1&y=2",
        etag = etag,
        totalBytes = 4194304L,
        stageFileName = FluxTransferSessionStore.STAGE_FILE_NAME,
        coverage = coverage
    )

    @Test
    fun roundTripPreservesAllFields() {

        val dir = tempDir()
        val session = sample()

        FluxTransferSessionStore.save(dir, session)
        val loaded = FluxTransferSessionStore.load(dir)

        assertNotNull(loaded)
        assertEquals(session.url, loaded!!.url)
        assertEquals(session.etag, loaded.etag)
        assertEquals(session.totalBytes, loaded.totalBytes)
        assertEquals(
            session.stageFileName,
            loaded.stageFileName
        )
        assertEquals(session.coverage, loaded.coverage)
        assertEquals(
            262144L + 524288L,
            loaded.coveredBytes
        )
    }

    @Test
    fun nullEtagAndEmptyCoverageRoundTrip() {

        val dir = tempDir()
        val session = sample(etag = null, coverage = emptyList())

        FluxTransferSessionStore.save(dir, session)
        val loaded = FluxTransferSessionStore.load(dir)

        assertNotNull(loaded)
        assertNull(loaded!!.etag)
        assertTrue(loaded.coverage.isEmpty())
        assertEquals(0L, loaded.coveredBytes)
    }

    @Test
    fun clearRemovesRecord() {

        val dir = tempDir()

        FluxTransferSessionStore.save(dir, sample())
        assertNotNull(FluxTransferSessionStore.load(dir))

        FluxTransferSessionStore.clear(dir)
        assertNull(FluxTransferSessionStore.load(dir))
    }

    @Test
    fun missingFileLoadsNull() {

        assertNull(
            FluxTransferSessionStore.load(tempDir())
        )
    }

    @Test
    fun malformedContentLoadsNull() {

        val dir = tempDir()
        File(
            dir,
            FluxTransferSessionStore.FILE_NAME
        ).writeText("not a session at all\nurl=garbage\n")

        assertNull(FluxTransferSessionStore.load(dir))
    }

    @Test
    fun traversalStageNameRejected() {

        val dir = tempDir()
        val session = sample().copy(
            stageFileName = "../escape.partial"
        )

        // Store writes verbatim; load must refuse unsafe
        // stage names rather than ever path-join them.
        FluxTransferSessionStore.save(dir, session)

        assertNull(FluxTransferSessionStore.load(dir))
    }

    @Test
    fun coverageBeyondTotalRejected() {

        val dir = tempDir()
        val session = sample(
            coverage = listOf(
                FluxCoverageInterval(0L, 999999999L)
            )
        )

        FluxTransferSessionStore.save(dir, session)

        assertNull(FluxTransferSessionStore.load(dir))
    }

    @Test
    fun httpUrlRejected() {

        val dir = tempDir()
        val session = sample().copy(
            url = "http://cdn.example.com/file.bin"
        )

        FluxTransferSessionStore.save(dir, session)

        assertNull(FluxTransferSessionStore.load(dir))
    }
    @Test
    fun lastModifiedRoundTripAndLegacyCompat() {

        val dir = tempDir()

        // New field round-trips.
        val session = sample().copy(
            lastModified = "Wed, 21 Oct 2026 07:28:00 GMT"
        )

        FluxTransferSessionStore.save(dir, session)
        val loaded = FluxTransferSessionStore.load(dir)

        assertNotNull(loaded)
        assertEquals(
            "Wed, 21 Oct 2026 07:28:00 GMT",
            loaded!!.lastModified
        )

        // Legacy v1 record (no modified line) still loads.
        val legacyDir = tempDir()
        File(
            legacyDir,
            FluxTransferSessionStore.FILE_NAME
        ).writeText(
            buildString {
                appendLine("flux-transfer-session-v1")
                appendLine(
                    "url=" + java.net.URLEncoder.encode(
                        session.url,
                        "UTF-8"
                    )
                )
                appendLine("etag=-")
                appendLine("total=${session.totalBytes}")
                appendLine(
                    "stage=${session.stageFileName}"
                )
                appendLine("coverage=")
            }
        )

        val legacy =
            FluxTransferSessionStore.load(legacyDir)

        assertNotNull(legacy)
        assertNullCompat(legacy!!.lastModified)
    }

    @Test
    fun destinationUriRoundTrip() {

        // Round 12 step 2: direct-mode destination URI
        // must survive save/load so resume-after-death
        // reopens the same pending MediaStore item.
        val dir = tempDir()

        val uri =
            "content://media/external_primary/downloads/12345"

        val session = sample().copy(
            destinationUri = uri
        )

        FluxTransferSessionStore.save(dir, session)
        val loaded = FluxTransferSessionStore.load(dir)

        assertNotNull(loaded)
        assertEquals(uri, loaded!!.destinationUri)
        assertEquals(session.coverage, loaded.coverage)
    }

    @Test
    fun destinationAbsentLoadsNull() {

        // Stage-mode / legacy records carry no
        // destination line and must load as null.
        val dir = tempDir()
        val session = sample()

        FluxTransferSessionStore.save(dir, session)
        val loaded = FluxTransferSessionStore.load(dir)

        assertNotNull(loaded)
        assertNull(loaded!!.destinationUri)
    }

    private fun assertNullCompat(value: Any?) {

        org.junit.Assert.assertNull(value)
    }
}
