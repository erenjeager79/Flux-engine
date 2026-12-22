package com.flux.engine

import java.nio.charset.StandardCharsets

/**
 * Round-12 (.bin recurrence, device-confirmed): the
 * header-only name resolver can only correct a generic
 * name when the server sends a truthful Content-Type.
 * Hosts that serve payloads as application/octet-stream
 * (the owner's R2 host among them) defeated it: resolver
 * output stayed ".bin" and the playable file needed a
 * manual rename — exactly the round-9 defect returning
 * through a different door.
 *
 * This sniffer inspects the first bytes of the payload
 * itself (magic numbers). It only ever *corrects* a
 * generic name (missing extension or ".bin"); a real
 * extension from Content-Disposition / URL is always
 * respected. Unknown content keeps the honest ".bin".
 *
 * Pure JVM (no Android APIs) so the contract is unit
 * testable. Callers pass a prefix of up to ~512 bytes;
 * every check is size-guarded so short prefixes simply
 * miss their signature instead of throwing.
 */
object FluxContentSniffer {

    data class SniffedType(
        val extension: String,
        val mimeType: String
    )

    /**
     * If [currentName] has a missing or generic (".bin")
     * extension and [prefix] sniffs to a known type,
     * returns the corrected display name paired with the
     * sniffed type. Otherwise null (keep the name as-is).
     */
    fun correctedName(
        currentName: String,
        prefix: ByteArray
    ): Pair<String, SniffedType>? {

        val dot = currentName.lastIndexOf('.')

        val ext = if (dot > 0) {
            currentName.substring(dot + 1).lowercase()
        } else {
            null
        }

        if (ext != null && ext != "bin") return null

        val type = sniff(prefix) ?: return null
        if (type.extension == "bin") return null

        val stem = if (ext == "bin") {
            currentName.substring(0, dot)
        } else {
            currentName
        }

        if (stem.isBlank()) return null

        return "$stem.${type.extension}" to type
    }

    /**
     * Round 13 (SS-A Dark file): confident offset-0 magic
     * contradicting a container extension, limited to the
     * archive/video families where the mislabel breaks the
     * file outright:
     *  - EBML/ISO-BMFF bytes named ".zip" -> video extension
     *    (a zip-named MKV can neither play nor extract)
     *  - ZIP bytes named ".mkv"/".webm"/".mp4"/".mov" -> ".zip"
     * Genuine containers never match: PK magic keeps ".zip",
     * EBML keeps ".mkv"/".webm", APK (zip family) untouched.
     * Only offset-0 signatures count, so media payload bytes
     * later in the file can never trigger this.
     */
    fun contradictionCorrection(
        currentName: String,
        prefix: ByteArray
    ): Pair<String, SniffedType>? {

        val dot = currentName.lastIndexOf('.')
        if (dot <= 0) return null

        val ext = currentName
            .substring(dot + 1).lowercase()
        val stem = currentName.substring(0, dot)

        if (stem.isBlank()) return null

        val type = sniff(prefix) ?: return null

        val videoExtensions = setOf(
            "mkv", "webm", "mp4", "mov"
        )

        val mislabeled = when {

            ext == "zip" &&
                type.extension in videoExtensions -> true

            ext in videoExtensions &&
                type.extension == "zip" -> true

            else -> false
        }

        if (!mislabeled) return null

        return "$stem.${type.extension}" to type
    }

    fun sniff(prefix: ByteArray): SniffedType? {

        if (prefix.size < 4) return null

        fun byteAt(i: Int): Int =
            prefix[i].toInt() and 0xFF

        fun asciiAt(
            offset: Int,
            length: Int
        ): String? {

            if (offset < 0 ||
                offset + length > prefix.size
            ) {
                return null
            }

            return String(
                prefix,
                offset,
                length,
                StandardCharsets.US_ASCII
            )
        }

        fun startsWith(
            vararg bytes: Int
        ): Boolean {

            if (prefix.size < bytes.size) return false

            for (i in bytes.indices) {
                if (byteAt(i) != bytes[i]) return false
            }

            return true
        }

        // MP4/MOV family: ISO-BMFF box type at offset 4.
        val boxType = asciiAt(4, 4)
        if (boxType == "ftyp") {

            val brand = asciiAt(8, 4)?.trimEnd()

            return if (brand == "qt") {
                SniffedType("mov", "video/quicktime")
            } else {
                SniffedType("mp4", "video/mp4")
            }
        }
        if (boxType in setOf(
                "styp", "moov", "mdat",
                "free", "skip", "wide", "pdin"
            )
        ) {
            return SniffedType("mp4", "video/mp4")
        }

        // EBML (MKV/WebM): DocType string decides.
        if (startsWith(0x1A, 0x45, 0xDF, 0xA3)) {

            val head = String(
                prefix, StandardCharsets.US_ASCII
            )

            return if (head.contains("webm", true)) {
                SniffedType("webm", "video/webm")
            } else {
                SniffedType("mkv", "video/x-matroska")
            }
        }

        if (asciiAt(0, 5) == "%PDF-") {
            return SniffedType("pdf", "application/pdf")
        }

        if (startsWith(
                0x89, 0x50, 0x4E, 0x47,
                0x0D, 0x0A, 0x1A, 0x0A
            )
        ) {
            return SniffedType("png", "image/png")
        }

        if (startsWith(0xFF, 0xD8, 0xFF)) {
            return SniffedType("jpg", "image/jpeg")
        }

        val gifTag = asciiAt(0, 6)
        if (gifTag == "GIF87a" || gifTag == "GIF89a") {
            return SniffedType("gif", "image/gif")
        }

        if (asciiAt(0, 4) == "RIFF" &&
            asciiAt(8, 4) == "WEBP"
        ) {
            return SniffedType("webp", "image/webp")
        }

        if (asciiAt(0, 4) == "RIFF" &&
            asciiAt(8, 4) == "WAVE"
        ) {
            return SniffedType("wav", "audio/x-wav")
        }

        if (asciiAt(0, 3) == "ID3" ||
            (byteAt(0) == 0xFF &&
                (byteAt(1) and 0xE0) == 0xE0 &&
                (byteAt(1) and 0x06) != 0)
        ) {
            return SniffedType("mp3", "audio/mpeg")
        }

        if (asciiAt(0, 4) == "fLaC") {
            return SniffedType("flac", "audio/flac")
        }

        if (asciiAt(0, 4) == "OggS") {
            return SniffedType("ogg", "audio/ogg")
        }

        if (startsWith(
                0x52, 0x61, 0x72, 0x21, 0x1A, 0x07
            ) ||
            startsWith(
                0x52, 0x61, 0x72, 0x21, 0x1A, 0x07,
                0x01, 0x00
            )
        ) {
            return SniffedType(
                "rar", "application/x-rar-compressed"
            )
        }

        if (startsWith(
                0x37, 0x7A, 0xBC, 0xAF, 0x27, 0x1C
            )
        ) {
            return SniffedType(
                "7z", "application/x-7z-compressed"
            )
        }

        if (startsWith(0x1F, 0x8B)) {
            return SniffedType("gz", "application/gzip")
        }

        // ZIP family — an APK is a zip whose first entry
        // is AndroidManifest.xml; call it by its real name.
        if (startsWith(0x50, 0x4B, 0x03, 0x04) ||
            startsWith(0x50, 0x4B, 0x05, 0x06) ||
            startsWith(0x50, 0x4B, 0x07, 0x08)
        ) {

            val nameLength = if (prefix.size >= 28) {
                byteAt(26) or (byteAt(27) shl 8)
            } else {
                0
            }

            val firstEntry = if (nameLength > 0 &&
                30 + nameLength <= prefix.size
            ) {
                asciiAt(30, nameLength)
            } else {
                null
            }

            return if (firstEntry == "AndroidManifest.xml") {
                SniffedType(
                    "apk",
                    "application/vnd.android.package-archive"
                )
            } else {
                SniffedType("zip", "application/zip")
            }
        }

        if (asciiAt(257, 5) == "ustar") {
            return SniffedType("tar", "application/x-tar")
        }

        return null
    }
}
