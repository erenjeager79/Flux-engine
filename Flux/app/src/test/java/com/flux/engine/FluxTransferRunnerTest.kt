package com.flux.engine

import android.content.ContentProvider
import android.content.ContentUris
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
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
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

/**
 * The app's real path from Start to the published file, with a local
 * server and a simple stand-in for Android's Downloads. Not a phone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FluxTransferRunnerTest {

    /** Stores Downloads items as ordinary files. */
    class Downloads : ContentProvider() {

        class Item(val file: File, val values: ContentValues)

        val items = LinkedHashMap<Long, Item>()

        // Changes a finished item just before it is read back.
        @Volatile
        var damage: ((File) -> Unit)? = null

        private var next = 1L

        private fun id(uri: Uri): Long? =
            uri.lastPathSegment?.toLongOrNull()

        fun pending(item: Item): Boolean =
            item.values.getAsInteger(MediaStore.Downloads.IS_PENDING) == 1

        fun hidden(): Int = synchronized(items) {
            items.values.count { pending(it) }
        }

        fun visible(): List<Item> = synchronized(items) {
            items.values.filter { !pending(it) }
        }

        override fun onCreate() = true

        override fun getType(uri: Uri): String? = null

        override fun insert(uri: Uri, values: ContentValues?): Uri =
            synchronized(items) {
                val id = next++
                items[id] = Item(
                    File.createTempFile("item", null),
                    ContentValues(values)
                )
                ContentUris.withAppendedId(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, id
                )
            }

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?
        ): Cursor = synchronized(items) {

            val columns = projection!!.map { it }.toTypedArray()
            val wanted = id(uri)

            MatrixCursor(columns).apply {
                for ((id, item) in items) {

                    if (
                        if (wanted != null) id != wanted
                        else !pending(item)
                    ) continue

                    addRow(
                        columns.map {
                            if (it == MediaStore.Downloads._ID) id
                            else item.values.get(it)
                        }.toTypedArray<Any?>()
                    )
                }
            }
        }

        override fun update(
            uri: Uri,
            values: ContentValues?,
            selection: String?,
            selectionArgs: Array<out String>?
        ): Int = synchronized(items) {
            val item = items[id(uri)] ?: return 0
            item.values.putAll(values)
            1
        }

        override fun delete(
            uri: Uri,
            selection: String?,
            selectionArgs: Array<out String>?
        ): Int = synchronized(items) {
            val item = items.remove(id(uri)) ?: return 0
            item.file.delete()
            1
        }

        override fun openFile(
            uri: Uri,
            mode: String
        ): ParcelFileDescriptor {

            val file = synchronized(items) {
                items.getValue(id(uri)!!).file
            }

            if (mode == "r" && file.length() > 1000L) {
                damage?.let { damage = null; it(file) }
            }

            return ParcelFileDescriptor.open(
                file, ParcelFileDescriptor.parseMode(mode)
            )
        }
    }

    private val data = ByteArray(24 * 1024 * 1024 + 333) {
        (1 + (it * 17L + it / 997) % 250).toByte()
    }

    private val url = "https://files.test/movie.bin"

    private val server = MockWebServer()
    private val ranges = AtomicInteger()

    // Ranges answered before the server stops sending.
    @Volatile
    private var limit = Int.MAX_VALUE

    // Size that the server claims.
    @Volatile
    private var claimed = data.size.toLong()

    @Volatile
    private var extraHeader: Pair<String, String>? = null

    private lateinit var downloads: Downloads

    private val app get() = RuntimeEnvironment.getApplication()

    private val runner get() = FluxTransferRunner.get(app)

    @Before
    fun setUp() {

        FluxTaskRegistry.controller.active?.let {
            it.cancel()
            FluxTaskRegistry.controller.finish(it)
        }

        FluxTransferRunner.forget()

        downloads = Robolectric.buildContentProvider(
            Downloads::class.java
        ).create(
            ProviderInfo().apply {
                authority = MediaStore.AUTHORITY
                grantUriPermissions = true
            }
        ).get()

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) =
                respond(request)
        }

        server.start()

        // The app accepts only HTTPS. The test server has none.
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
        FluxTransferRunner.configure = {}
        FluxTransferRunner.forget()
        capability(null)
        server.shutdown()
    }

    /** Chooses between saving directly and saving privately. */
    private fun capability(value: Boolean?) {
        FluxDirectDestination::class.java
            .getDeclaredField("cached")
            .apply { isAccessible = true }
            .set(FluxDirectDestination, value)
    }

    private fun respond(request: RecordedRequest): MockResponse {

        val (start, last) = Regex("""bytes=(\d+)-(\d+)""")
            .matchEntire(request.getHeader("Range")!!)!!
            .destructured
            .let { (a, b) -> a.toInt() to b.toInt() }

        if (start > 0 && ranges.incrementAndGet() > limit) {
            return MockResponse()
                .setSocketPolicy(SocketPolicy.NO_RESPONSE)
        }

        return MockResponse()
            .setResponseCode(206)
            .setHeader("ETag", "\"v1\"")
            .setHeader(
                "Content-Range", "bytes $start-$last/$claimed"
            )
            .also { response ->
                extraHeader?.let {
                    response.setHeader(it.first, it.second)
                }
            }
            .setBody(Buffer().write(data, start, last - start + 1))
    }

    private fun waitFor(what: String, condition: () -> Boolean) {

        val end = System.nanoTime() + 60_000_000_000L

        while (!condition()) {

            assertTrue("Timed out: $what", System.nanoTime() < end)

            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20L)
        }
    }

    private fun finish(): FluxTransferRunner.Outcome {
        waitFor("end") {
            FluxTaskRegistry.controller.active == null &&
                runner.lastOutcome != null
        }
        return runner.lastOutcome!!
    }

    /** Downloads some of the file and then stops. */
    private fun interrupt(): Long {

        limit = 3

        assertNull(runner.start(FluxOrder(url)))

        val task = FluxTaskRegistry.controller.active!!

        waitFor("partial data") {
            ranges.get() > limit && task.downloaded.get() > 8_000_000L
        }

        runner.stop(discard = false)

        val outcome = finish()

        assertTrue(outcome.message, outcome.stopped)
        assertFalse(outcome.published)

        limit = Int.MAX_VALUE

        val saved = runner.unfinished().single().snapshot

        assertEquals(data.size.toLong(), saved.size)
        assertTrue(saved.completed in 1L until saved.size)

        return saved.completed
    }

    private fun assertPublished(outcome: FluxTransferRunner.Outcome) {

        assertTrue(outcome.message, outcome.published)

        val item = downloads.visible().single()

        assertArrayEquals(data, item.file.readBytes())
        assertEquals(0, downloads.hidden())
        assertTrue(runner.unfinished().isEmpty())
        assertNull(runner.orders.load())

        assertEquals(
            data.size.toLong(),
            FluxDownloadHistoryStore.load(runner.records)
                .single().bytes
        )
    }

    @Test
    fun aDownloadIsSavedDirectlyAndPublished() {

        capability(true)

        assertNull(runner.start(FluxOrder(url)))

        assertPublished(finish())
    }

    @Test
    fun theSpeedLogOfADownloadHasAllSteps() {

        capability(true)

        assertNull(runner.start(FluxOrder(url)))
        assertPublished(finish())

        val log = runner.speedLog()!!

        for (part in listOf(
            "Flux ${FluxTransferRunner.VERSION}", "start: began with",
            "first answer", "last byte", "all received", "saved +",
            // The simulated clock stands still, so there are no rows.
            "checked +", "in Downloads +"
        )) assertTrue("$part is missing in\n$log", part in log)

        assertFalse(log, "NOT RECORDED" in log)
        assertFalse(log, "files.test" in log || "https://" in log)
        assertTrue("${log.length}", log.length < 5_100)

        // Copying again still brings the newest log completely.
        assertEquals(log, runner.speedLog())
        assertEquals(log, runner.speedLog(everything = true))
    }

    @Test
    fun aDownloadIsPublishedThroughPrivateStorage() {

        capability(false)

        assertNull(runner.start(FluxOrder(url)))

        assertPublished(finish())
        assertEquals(
            0,
            runner.partials.directory.listFiles().orEmpty().size
        )
    }

    @Test
    fun aStoppedDirectDownloadContinues() = continues(true)

    @Test
    fun aStoppedPrivateDownloadContinues() = continues(false)

    private fun continues(direct: Boolean) {

        capability(direct)

        val saved = interrupt()

        assertEquals(if (direct) 1 else 0, downloads.hidden())
        assertTrue(downloads.visible().isEmpty())

        // As if Android had ended the app in between.
        FluxTransferRunner.forget()

        val entry = runner.unfinished().single()

        assertNull(runner.start(runner.orderFor(entry)))

        val task = FluxTaskRegistry.controller.active!!

        assertPublished(finish())
        assertEquals(saved, task.resumedBytes)
    }

    @Test
    fun aRunningDownloadContinuesAfterTheAppWasEnded() {

        capability(true)

        val saved = interrupt()

        // The record that a sudden end would have left behind.
        runner.orders.save(FluxOrder(url), true)
        FluxTransferRunner.forget()

        assertTrue(runner.continueInterrupted())

        val task = FluxTaskRegistry.controller.active!!

        assertPublished(finish())
        assertEquals(saved, task.resumedBytes)
    }

    @Test
    fun aPausedDownloadIsNotRestartedByAndroid() {

        interrupt()

        FluxTransferRunner.forget()

        assertFalse(runner.continueInterrupted())
        assertNull(FluxTaskRegistry.controller.active)
    }

    @Test
    fun stopAndDeleteLeavesNothingBehind() {

        capability(true)
        limit = 3

        assertNull(runner.start(FluxOrder(url)))

        waitFor("partial data") { ranges.get() > limit }

        runner.stop(discard = true)

        assertTrue(finish().discarded)
        assertEquals(0, downloads.items.size)
        assertTrue(runner.unfinished().isEmpty())
        assertNull(runner.orders.load())
    }

    @Test
    fun aWrongChecksumFromTheUserIsNotPublished() {

        capability(true)

        assertNull(
            runner.start(FluxOrder(url, expectedHash = "0".repeat(64)))
        )

        val outcome = finish()

        assertFalse(outcome.published)
        assertTrue(downloads.visible().isEmpty())
    }

    @Test
    fun aWrongChecksumFromTheServerIsNotPublished() {

        capability(true)

        extraHeader = "Repr-Digest" to "sha-256=:" +
            java.util.Base64.getEncoder()
                .encodeToString(ByteArray(32)) + ":"

        assertNull(runner.start(FluxOrder(url)))

        val outcome = finish()

        assertFalse(outcome.message, outcome.published)
        assertTrue(downloads.visible().isEmpty())
    }

    @Test
    fun theCorrectChecksumIsConfirmed() {

        val hash = MessageDigest.getInstance("SHA-256").digest(data)
            .joinToString("") { "%02x".format(it) }

        assertNull(runner.start(FluxOrder(url, expectedHash = hash)))

        val outcome = finish()

        assertPublished(outcome)
        assertEquals(hash, outcome.sha256)
    }

    @Test
    fun aFileThatLostItsEndIsNotPublished() {

        capability(true)

        downloads.damage = { file ->
            java.io.RandomAccessFile(file, "rw").use {
                it.setLength(file.length() - 4096L)
            }
        }

        assertNull(runner.start(FluxOrder(url)))

        assertFalse(finish().published)
        assertTrue(downloads.visible().isEmpty())
    }

    @Test
    fun anUnfinishedFileOfTheOlderAppIsNotTrustedOrDeleted() {

        val directory = runner.partials.directory

        directory.mkdirs()

        val old = File(directory, "active.partial")

        old.writeBytes(ByteArray(data.size))

        // It claims to be complete, but holds only zeros.
        FluxTransferSessionStore.save(
            runner.records,
            FluxTransferSession(
                url = url,
                etag = "\"v1\"",
                totalBytes = data.size.toLong(),
                stageFileName = old.name,
                coverage = listOf(
                    FluxCoverageInterval(0L, data.size.toLong())
                )
            )
        )

        assertNull(runner.start(FluxOrder(url)))

        val task = FluxTaskRegistry.controller.active!!

        val outcome = finish()

        assertTrue(outcome.message, outcome.published)
        assertEquals(0L, task.resumedBytes)
        assertArrayEquals(
            data, downloads.visible().single().file.readBytes()
        )

        // Only the user deletes it.
        assertTrue(old.isFile)
        assertNotNull(runner.oldSession())

        runner.deleteOldSession()

        assertFalse(old.exists())
        assertNull(runner.oldSession())
    }

    @Test
    fun startCleaningRemovesOnlyUnknownItems() {

        capability(true)

        interrupt()

        app.contentResolver.insert(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, "lost")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
        )

        assertEquals(2, downloads.hidden())

        FluxTransferRunner.forget()
        runner.maintain()

        assertEquals(1, downloads.hidden())
        assertEquals(1, runner.unfinished().size)
    }

    @Test
    fun aFileThatDoesNotFitIsRefusedAtOnce() {

        claimed = 1_000_000_000_000_000L

        for (direct in listOf(true, false)) {

            capability(direct)

            assertNull(runner.start(FluxOrder(url)))

            val outcome = finish()

            assertFalse(outcome.published)
            assertTrue(
                outcome.message,
                outcome.message.contains("Not enough free space")
            )
            assertEquals(0, downloads.items.size)
        }

        assertTrue(ranges.get() <= 2)
    }

    @Test
    fun theNextQueuedDownloadStartsWithoutAScreen() {

        FluxTransferQueueStore.save(
            runner.records,
            listOf(FluxQueuedItem("https://files.test/second.bin"))
        )

        assertNull(runner.start(FluxOrder(url)))

        waitFor("both files") { downloads.visible().size == 2 }
        finish()

        assertTrue(
            FluxTransferQueueStore.load(runner.records).isEmpty()
        )
    }
}
