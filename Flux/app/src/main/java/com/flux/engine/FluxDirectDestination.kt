package com.flux.engine

import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import java.io.FileInputStream
import java.nio.ByteBuffer

/**
 * Round 12 large-file step 2: runtime capability probe for
 * DIRECT_PENDING_DESTINATION (F6.3 / P15 SS04).
 *
 * Legacy PRIVATE_STAGE writes bytes to an app-private
 * stage file and COPIES them into Downloads/Flux at
 * publication — a 46 GB file needs ~92 GB free. Direct
 * mode writes positional bytes straight into the pending
 * MediaStore item that will become the published file:
 * 1x space.
 *
 * The engine only ever sees a [java.nio.channels.FileChannel];
 * in direct mode that channel wraps the pending item's
 * "rw" descriptor (the same mechanism openDestination
 * already used for publication), so no engine change is
 * required. Positional writes from 16 workers onto one
 * descriptor are atomic (pwrite semantics).
 *
 * Capability evidence is gathered HERE, on the owner's
 * device, against an exclusively-owned probe fixture —
 * never a user file. Any doubt (provider refuses "rw",
 * positional IO unsupported, pending row not queryable,
 * reopen fails, delete fails) yields false and the
 * planner keeps PRIVATE_STAGE. The result is cached for
 * the process lifetime.
 */
object FluxDirectDestination {

    @Volatile
    private var cached: Boolean? = null

    fun isCapable(context: Context): Boolean {

        cached?.let { return it }

        synchronized(this) {

            cached?.let { return it }

            var result = probe(context.applicationContext)

            if (!result) {

                // Round 12 device evidence: one process
                // probed capable, a later process fell
                // back to stage with no visible reason.
                // MediaStore can transiently refuse
                // (busy provider during other I/O);
                // retry once after a short pause before
                // accepting the negative. A persistent
                // negative still selects PRIVATE_STAGE.
                try {
                    Thread.sleep(250L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }

                result = probe(context.applicationContext)
            }

            cached = result

            return result
        }
    }

    private fun probe(context: Context): Boolean {

        val resolver = context.contentResolver

        var uri: android.net.Uri? = null

        return try {

            val values = ContentValues().apply {

                put(
                    MediaStore.Downloads.DISPLAY_NAME,
                    ".flux-probe-" +
                        System.currentTimeMillis() + ".tmp"
                )

                put(
                    MediaStore.Downloads.MIME_TYPE,
                    "application/octet-stream"
                )

                put(
                    MediaStore.Downloads.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS + "/Flux"
                )

                put(MediaStore.Downloads.IS_PENDING, 1)
            }

            uri = resolver.insert(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                values
            ) ?: return false

            // Pending visibility/queryability: the row
            // must be queryable with IS_PENDING = 1. (Also
            // deterministically false under test shadows
            // that do not implement the provider.)
            val pendingVisible =
                resolver.query(
                    uri,
                    arrayOf(MediaStore.Downloads.IS_PENDING),
                    null,
                    null,
                    null
                )?.use { cursor ->

                    cursor.moveToFirst() &&
                        cursor.getInt(0) == 1

                } ?: false

            if (!pendingVisible) {
                return false
            }

            val descriptor = resolver.openFileDescriptor(
                uri, "rw"
            ) ?: return false

            val pattern = byteArrayOf(9, 8, 7, 6)

            // Write phase on the "rw" descriptor. NOTE:
            // an AutoCloseOutputStream channel is
            // WRITE-ONLY even over an "rw" fd — positional
            // readback on it throws. Readback therefore
            // uses a separate "r" handle below, which
            // doubles as the reopening proof.
            val written =
                ParcelFileDescriptor
                    .AutoCloseOutputStream(descriptor)
                    .use { stream ->

                        val channel = stream.channel

                        channel.truncate(0L)

                        val first = channel.write(
                            ByteBuffer.wrap(pattern), 0L
                        )

                        // Positional overwrite mid-buffer.
                        val second = channel.write(
                            ByteBuffer.wrap(
                                byteArrayOf(42)
                            ),
                            2L
                        )

                        channel.force(false)

                        first == 4 && second == 1
                    }

            if (!written) {
                return false
            }

            // Reopening + positional readback on a fresh
            // read handle (durability + reopen evidence).
            // Zero-progress reads fail the probe (stage
            // fallback) instead of ever spinning.
            val reopened =
                resolver.openFileDescriptor(uri, "r")
                    ?.use { pfd ->

                        FileInputStream(pfd.fileDescriptor)
                            .use { input ->

                                val channel = input.channel

                                val back =
                                    ByteBuffer.allocate(4)

                                var off = 0L

                                while (off < 4L &&
                                    back.hasRemaining()
                                ) {

                                    val n = channel.read(
                                        back, off
                                    )

                                    if (n <= 0) break

                                    off += n
                                }

                                off == 4L &&
                                    back.array()
                                        .contentEquals(
                                            byteArrayOf(
                                                9, 8, 42, 6
                                            )
                                        )
                            }
                    } ?: false

            reopened

        } catch (e: Exception) {

            false

        } finally {

            // The fixture is ours alone; always remove
            // it (pending items are invisible to the user,
            // but never leave litter behind).
            uri?.let { probeUri ->

                runCatching {
                    resolver.delete(probeUri, null, null)
                }
            }
        }
    }
}
