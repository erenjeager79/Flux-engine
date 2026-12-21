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

            val result = probe(context.applicationContext)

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

            val randomAccess =
                ParcelFileDescriptor
                    .AutoCloseOutputStream(descriptor)
                    .use { stream ->

                        val channel = stream.channel

                        channel.truncate(0L)

                        channel.write(
                            ByteBuffer.wrap(pattern), 0L
                        )

                        // Positional overwrite mid-buffer.
                        channel.write(
                            ByteBuffer.wrap(
                                byteArrayOf(42)
                            ),
                            2L
                        )

                        channel.force(false)

                        val back = ByteBuffer.allocate(4)

                        val read =
                            channel.read(back, 0L) == 4

                        read &&
                            back.array().contentEquals(
                                byteArrayOf(9, 8, 42, 6)
                            )
                    }

            if (!randomAccess) {
                return false
            }

            // Reopening: a fresh read handle sees the
            // bytes after close (durability + reopen).
            val reopened =
                resolver.openFileDescriptor(uri, "r")
                    ?.use { pfd ->

                        FileInputStream(pfd.fileDescriptor)
                            .use { input ->

                                val kept = ByteArray(4)

                                var off = 0

                                while (off < 4) {

                                    val n = input.read(
                                        kept, off, 4 - off
                                    )

                                    // Zero progress is
                                    // treated as EOF: a
                                    // provider/shadow that
                                    // spins on 0 must fail
                                    // the probe (stage
                                    // fallback), never hang.
                                    if (n <= 0) break

                                    off += n
                                }

                                off == 4 && kept
                                    .contentEquals(
                                        byteArrayOf(9, 8, 42, 6)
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
