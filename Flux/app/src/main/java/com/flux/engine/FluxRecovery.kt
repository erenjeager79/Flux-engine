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

    /**
     * True when the user supplied another link for saved bytes. The
     * engine then compares samples of the file before it continues.
     */
    val relinked: Boolean
        get() = false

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
    val directory: File,
    // Files outside [directory], for downloads that are written
    // straight to their final place. Length returns null if the
    // file cannot be opened.
    private val destinationLength: (String) -> Long? = { null },
    private val deleteDestination: (String) -> Unit = {}
) {

    /** Where a download comes from and goes to, if not the default. */
    data class Place(
        // Newer link for the same file.
        val link: String? = null,
        val destination: String? = null
    )

    data class Entry(
        val url: String,
        val snapshot: FluxSnapshot,
        val file: File,
        val place: Place = Place()
    ) {
        val link: String
            get() = place.link ?: url
    }

    companion object {

        private const val VERSION = "FLUX-JOURNAL-1"

        // Version 1 plus one line each for link and destination.
        private const val PLACED = "FLUX-JOURNAL-2"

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

    fun save(
        url: String,
        snapshot: FluxSnapshot,
        place: Place = Place()
    ) {

        require(snapshot.isValid())
        require(
            listOf(
                url, snapshot.validator, place.link, place.destination
            ).none { it != null && '\n' in it }
        )

        val placed = place != Place()

        val body = buildString {

            append(if (placed) PLACED else VERSION).append('\n')
            append(url).append('\n')
            append(snapshot.size).append('\n')
            append(snapshot.validator).append('\n')

            snapshot.missing.joinTo(this, ",") {
                "${it.start}-${it.endExclusive}"
            }

            append('\n')

            if (placed) {
                append(place.link.orEmpty()).append('\n')
                append(place.destination.orEmpty()).append('\n')
            }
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
    fun load(url: String): FluxSnapshot? = entry(url)?.snapshot

    fun entry(url: String): Entry? =
        read(journalFile(url))
            ?.takeIf { it.url == url }
            ?.takeIf { usable(it) }

    /** Every resumable download, newest first. */
    fun entries(): List<Entry> = recorded().filter { usable(it) }

    /** Every readable journal, even if its file cannot be opened. */
    fun recorded(): List<Entry> =
        files()
            .filter { it.name.endsWith(".journal") }
            .sortedByDescending { it.lastModified() }
            .mapNotNull { read(it) }

    fun discard(url: String) {

        val destination = read(journalFile(url))?.place?.destination

        // The journal goes first: data without a journal is
        // garbage, but a journal must never outlive its data.
        deleteOrThrow(journalFile(url))
        deleteOrThrow(dataFile(url))

        destination?.let { deleteDestination(it) }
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

    /** Removes data that can never be resumed, except [others]. */
    fun cleanOrphans(others: Set<String> = emptySet()) {

        // A readable journal stays even if its file cannot be
        // opened now: storage may be busy for a moment.
        val keep = recorded()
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

            if (
                file.name !in others &&
                file.name !in keep &&
                data !in busy
            ) {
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

        val fields = if (lines[0] == PLACED) 7 else 5

        check(lines[0] == VERSION || lines[0] == PLACED)
        check(lines.size == fields + 2)

        val body = lines.take(fields).joinToString("\n") + "\n"

        check(lines[fields] == checksum(body))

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

        check(snapshot.isValid())

        Entry(
            lines[1],
            snapshot,
            dataFile(lines[1]),
            if (fields == 7) {
                Place(
                    lines[5].ifEmpty { null },
                    lines[6].ifEmpty { null }
                )
            } else {
                Place()
            }
        )

    }.getOrNull()

    /** True if the stored file can hold every completed byte. */
    private fun usable(entry: Entry): Boolean {

        val length = entry.place.destination
            ?.let { destinationLength(it) ?: return false }
            ?: entry.file.takeIf { it.isFile }?.length()
            ?: return false

        return length in
            entry.snapshot.requiredLength()..entry.snapshot.size
    }
}
