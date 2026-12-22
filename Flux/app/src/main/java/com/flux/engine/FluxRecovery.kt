package com.flux.engine

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.CRC32

/**
 * Durable description of an unfinished transfer.
 *
 * [missing] lists every byte range that is NOT known to be
 * on disk. Everything else was flushed before the snapshot
 * was recorded, so a stale snapshot can only cause bytes to
 * be downloaded again. It can never cause bytes to be skipped.
 */
data class FluxSnapshot(
    val size: Long,
    val validator: String,
    val missing: List<Segment>
) {

    val completed: Long
        get() = size - missing.sumOf { it.length }

    fun isValid(): Boolean {

        if (size <= 0L || validator.isEmpty()) return false

        var previous = 0L

        for (range in missing) {

            if (
                range.start < previous ||
                range.endExclusive <= range.start ||
                range.endExclusive > size
            ) return false

            previous = range.endExclusive
        }

        return true
    }

    /** Smallest file length that can contain every completed byte. */
    fun requiredLength(): Long {

        val last = missing.lastOrNull() ?: return size

        return if (last.endExclusive == size) last.start else size
    }
}

/** Storage hooks that let the engine resume one transfer. */
interface FluxRecovery {

    fun load(): FluxSnapshot?

    /** Opens the retained bytes without truncating them. */
    fun reopen(
        response: okhttp3.Response,
        size: Long
    ): FileChannel

    /** Call only after the file data has been forced to disk. */
    fun save(snapshot: FluxSnapshot)

    /** Forgets saved progress before the bytes are overwritten. */
    fun clear()
}

/**
 * Keeps unfinished downloads and their journals in one private
 * directory. Each URL owns one data file and one journal.
 */
class FluxPartialStore(
    private val directory: File
) {

    data class Entry(
        val url: String,
        val snapshot: FluxSnapshot,
        val file: File
    )

    companion object {

        private const val VERSION = "FLUX-JOURNAL-1"

        // One process may briefly host an old and a new Activity.
        private val busy: MutableSet<String> =
            ConcurrentHashMap.newKeySet()
    }

    private fun key(url: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(url.toByteArray())
            .joinToString("") {
                "%02x".format(it.toInt() and 255)
            }

    fun dataFile(url: String): File =
        File(directory, key(url) + ".partial")

    private fun journalFile(url: String): File =
        File(directory, key(url) + ".journal")

    private fun lockName(url: String): String =
        dataFile(url).absolutePath

    /** Returns false while another transfer still owns this URL. */
    fun acquire(url: String): Boolean = busy.add(lockName(url))

    fun release(url: String) {
        busy.remove(lockName(url))
    }

    fun save(url: String, snapshot: FluxSnapshot) {

        require(snapshot.isValid())
        require('\n' !in url && '\n' !in snapshot.validator)

        val body = buildString {

            append(VERSION).append('\n')
            append(url).append('\n')
            append(snapshot.size).append('\n')
            append(snapshot.validator).append('\n')

            snapshot.missing.joinTo(this, ",") {
                "${it.start}-${it.endExclusive}"
            }

            append('\n')
        }

        val target = journalFile(url)
        val temporary = File(directory, target.name + ".tmp")

        FileOutputStream(temporary).use { output ->

            output.write(
                (body + checksum(body) + "\n").toByteArray()
            )

            output.fd.sync()
        }

        Files.move(
            temporary.toPath(),
            target.toPath(),
            StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING
        )

        syncDirectory()
    }

    /** Returns null unless the journal and its data are usable. */
    fun load(url: String): FluxSnapshot? =
        read(journalFile(url))
            ?.takeIf { it.url == url }
            ?.snapshot

    /** Every resumable download, newest first. */
    fun entries(): List<Entry> =
        files()
            .filter { it.name.endsWith(".journal") }
            .sortedByDescending { it.lastModified() }
            .mapNotNull { read(it) }

    fun discard(url: String) {

        // The journal goes first: data without a journal is
        // garbage, but a journal must never outlive its data.
        deleteOrThrow(journalFile(url))
        deleteOrThrow(dataFile(url))
    }

    /** Forgets progress while the caller keeps the data file open. */
    fun forget(url: String) {

        deleteOrThrow(journalFile(url))

        // After a power loss the old journal must not reappear
        // beside data that has since been overwritten.
        syncDirectory()
    }

    private fun syncDirectory() {

        // Best effort: not every filesystem allows this.
        runCatching {

            FileChannel.open(
                directory.toPath(),
                StandardOpenOption.READ
            ).use { it.force(true) }
        }
    }

    /** Removes data that can never be resumed. */
    fun cleanOrphans() {

        val keep = entries()
            .flatMap {
                listOf(
                    journalFile(it.url).name,
                    it.file.name
                )
            }
            .toSet()

        for (file in files()) {

            val data = file.absolutePath
                .removeSuffix(".tmp")
                .removeSuffix(".journal")
                .removeSuffix(".partial") + ".partial"

            if (file.name !in keep && data !in busy) {
                file.delete()
            }
        }
    }

    private fun files(): List<File> =
        directory.listFiles()
            ?.filter { it.isFile }
            .orEmpty()

    private fun deleteOrThrow(file: File) {

        if (file.exists() && !file.delete()) {
            throw IOException("Cannot remove saved progress")
        }
    }

    private fun checksum(body: String): String {

        val crc = CRC32()

        crc.update(body.toByteArray())

        return crc.value.toString()
    }

    private fun read(journal: File): Entry? = runCatching {

        val text = journal.readText()

        val lines = text.split('\n')

        check(lines.size == 7 && lines[0] == VERSION)

        val body = lines.take(5).joinToString("\n") + "\n"

        check(lines[5] == checksum(body))

        val missing = lines[4]
            .split(',')
            .filter { it.isNotEmpty() }
            .map {

                val (start, end) = it.split('-')

                Segment(start.toLong(), end.toLong())
            }

        val snapshot = FluxSnapshot(
            lines[2].toLong(),
            lines[3],
            missing
        )

        val file = dataFile(lines[1])

        check(snapshot.isValid())
        check(file.isFile)
        check(file.length() in snapshot.requiredLength()..snapshot.size)

        Entry(lines[1], snapshot, file)

    }.getOrNull()
}
