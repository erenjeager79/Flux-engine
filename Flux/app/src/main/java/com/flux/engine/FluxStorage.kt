package com.flux.engine

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.ReadableByteChannel
import java.nio.channels.WritableByteChannel

/**
 * Unfinished downloads of the app: private files, and pending items
 * in Downloads/Flux that are written directly. Both use the same
 * journal.
 */
class FluxStorage(context: Context) {

    private val app = context.applicationContext

    // PR #5 used the same directory, so its files can continue.
    private val directory = File(app.noBackupFilesDir, "transfer-stage")

    val partials = FluxPartialStore(
        directory,
        destinationLength = { length(Uri.parse(it)) },
        deleteDestination = { discard(Uri.parse(it)) }
    )

    fun freeBytes(): Long {
        directory.mkdirs()
        return directory.usableSpace
    }

    /** True or false for a known item, null if it cannot be found. */
    private fun pending(uri: Uri): Boolean? = try {
        app.contentResolver.query(
            uri,
            arrayOf(MediaStore.Downloads.IS_PENDING),
            null, null, null
        )?.use {
            if (it.moveToFirst()) it.getInt(0) == 1 else null
        }
    } catch (_: Exception) {
        null
    }

    // A published file is finished and must never be written again.
    private fun length(uri: Uri): Long? = try {
        if (pending(uri) == true) {
            app.contentResolver.openFileDescriptor(uri, "r")
                ?.use { it.statSize }
        } else {
            null
        }
    } catch (_: Exception) {
        null
    }

    /** Deletes an unfinished item, never a published file. */
    fun discard(uri: Uri) {
        if (pending(uri) == true) {
            app.contentResolver.delete(uri, null, null)
        }
    }

    /**
     * Call when the app starts. Finishes a publication that was cut
     * off, and protects paused downloads: Android deletes unpublished
     * items about 7 days after IS_PENDING was last set.
     */
    fun maintain(old: FluxTransferSession?) {

        // The older app's unfinished file is the user's to delete.
        partials.cleanOrphans(setOfNotNull(old?.stageFileName))

        runCatching { deleteLeftovers(old?.destinationUri) }

        for (entry in partials.recorded()) {

            val uri = Uri.parse(entry.place.destination ?: continue)

            if (!partials.acquire(entry.url)) continue

            try {
                when (pending(uri)) {
                    true -> keepAlive(uri)
                    false -> partials.forget(entry.url)
                    null -> Unit
                }
            } catch (_: Exception) {
                // Tried again at the next start.
            } finally {
                partials.release(entry.url)
            }
        }
    }

    /**
     * Hidden items without a journal can never be continued. They
     * remain if the app is ended before progress is first saved.
     * Call before any download of this process has started.
     */
    private fun deleteLeftovers(old: String?) {

        val known = partials.recorded()
            .mapNotNull { it.place.destination }
            .plus(listOfNotNull(old))
            .map { ContentUris.parseId(Uri.parse(it)) }
            .toSet()

        val selection =
            "${MediaStore.Downloads.IS_PENDING}=1 AND " +
                "${MediaStore.Downloads.OWNER_PACKAGE_NAME}=? AND " +
                "${MediaStore.Downloads.RELATIVE_PATH}=?"

        val arguments = arrayOf(
            app.packageName, Environment.DIRECTORY_DOWNLOADS + "/Flux/"
        )

        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val columns = arrayOf(MediaStore.Downloads._ID)

        val found = if (Build.VERSION.SDK_INT >= 30) {
            app.contentResolver.query(
                collection,
                columns,
                Bundle().apply {
                    putString(
                        ContentResolver.QUERY_ARG_SQL_SELECTION,
                        selection
                    )
                    putStringArray(
                        ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS,
                        arguments
                    )
                    putInt(
                        MediaStore.QUERY_ARG_MATCH_PENDING,
                        MediaStore.MATCH_ONLY
                    )
                },
                null
            )
        } else {
            @Suppress("DEPRECATION")
            app.contentResolver.query(
                MediaStore.setIncludePending(collection),
                columns,
                selection,
                arguments,
                null
            )
        }

        found?.use {
            while (it.moveToNext()) {
                val id = it.getLong(0)
                if (id !in known) {
                    discard(ContentUris.withAppendedId(collection, id))
                }
            }
        }
    }

    private fun keepAlive(uri: Uri) {

        runCatching {
            app.contentResolver.update(
                uri,
                ContentValues().apply {
                    put(MediaStore.Downloads.IS_PENDING, 1)
                },
                null,
                null
            )
        }
    }

    /** Creates a hidden, unpublished item in Downloads/Flux. */
    fun createDestination(name: String, mime: String): Uri {

        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(
                MediaStore.Downloads.RELATIVE_PATH,
                Environment.DIRECTORY_DOWNLOADS + "/Flux"
            )
            put(MediaStore.Downloads.IS_PENDING, 1)
        }

        fun insert() = app.contentResolver.insert(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            values
        )

        return try {
            insert()
        } catch (_: IllegalStateException) {
            values.put(MediaStore.Downloads.DISPLAY_NAME, unique(name))
            insert()
        } ?: throw IOException("Cannot create file in Downloads")
    }

    /** Opens a private file for a new or continued download. */
    fun openPrivate(url: String, fresh: Boolean): FileChannel {

        directory.mkdirs()

        val file = java.io.RandomAccessFile(partials.dataFile(url), "rw")

        if (fresh) file.setLength(0L)

        return file.channel
    }

    /** Opens a pending item for reading and writing. */
    fun openDestination(uri: Uri, fresh: Boolean): FileChannel {

        // First, because this can rename the file behind the item.
        keepAlive(uri)

        val descriptor =
            app.contentResolver.openFileDescriptor(uri, "rw")
                ?: throw IOException("Cannot open file in Downloads")

        val channel = FluxDualChannel(
            FileInputStream(descriptor.fileDescriptor).channel,
            ParcelFileDescriptor
                .AutoCloseOutputStream(descriptor)
                .channel
        )

        if (fresh) channel.truncate(0L)

        return channel
    }

    companion object {

        fun unique(name: String): String {

            val dot = name.lastIndexOf('.').takeIf { it > 0 }
                ?: name.length

            return FluxSafeName.sanitize(
                name.substring(0, dot).take(80) +
                    "_" + System.currentTimeMillis() % 1_000_000 +
                    name.substring(dot)
            )
        }
    }
}

/**
 * One file through two channels. Android only offers separate read
 * and write streams for an open item, while the engine reads saved
 * bytes back before it continues.
 */
class FluxDualChannel(
    private val reader: FileChannel,
    private val writer: FileChannel
) : FileChannel() {

    override fun read(target: ByteBuffer): Int = reader.read(target)

    override fun read(
        targets: Array<out ByteBuffer>,
        offset: Int,
        length: Int
    ): Long = reader.read(targets, offset, length)

    override fun read(target: ByteBuffer, position: Long): Int =
        reader.read(target, position)

    override fun write(source: ByteBuffer): Int = writer.write(source)

    override fun write(
        sources: Array<out ByteBuffer>,
        offset: Int,
        length: Int
    ): Long = writer.write(sources, offset, length)

    override fun write(source: ByteBuffer, position: Long): Int =
        writer.write(source, position)

    override fun position(): Long = writer.position()

    override fun position(newPosition: Long): FileChannel =
        apply { writer.position(newPosition) }

    override fun size(): Long = writer.size()

    override fun truncate(size: Long): FileChannel =
        apply { writer.truncate(size) }

    override fun force(metaData: Boolean) = writer.force(metaData)

    override fun transferTo(
        position: Long,
        count: Long,
        target: WritableByteChannel
    ): Long = reader.transferTo(position, count, target)

    override fun transferFrom(
        source: ReadableByteChannel,
        position: Long,
        count: Long
    ): Long = writer.transferFrom(source, position, count)

    override fun map(
        mode: MapMode,
        position: Long,
        size: Long
    ): MappedByteBuffer = reader.map(mode, position, size)

    override fun lock(
        position: Long,
        size: Long,
        shared: Boolean
    ): FileLock = writer.lock(position, size, shared)

    override fun tryLock(
        position: Long,
        size: Long,
        shared: Boolean
    ): FileLock? = writer.tryLock(position, size, shared)

    override fun implCloseChannel() {
        try {
            reader.close()
        } finally {
            writer.close()
        }
    }
}
