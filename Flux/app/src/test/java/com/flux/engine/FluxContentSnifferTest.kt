package com.flux.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.charset.StandardCharsets

/**
 * Round-12 (.bin recurrence): octet-stream hosts defeat
 * header-only naming, so the payload's own magic bytes
 * must correct a generic ".bin"/extensionless name at
 * publication. Correction applies ONLY to generic
 * names — a real extension always wins.
 */
class FluxContentSnifferTest {

    private fun raw(vararg values: Int): ByteArray =
        ByteArray(values.size) { values[it].toByte() }

    private fun ascii(text: String): ByteArray =
        text.toByteArray(StandardCharsets.US_ASCII)

    private fun mp4(brand: String = "isom"): ByteArray =
        raw(0x00, 0x00, 0x00, 0x18) + ascii("ftyp") +
            ascii(brand) + raw(0x00, 0x00, 0x00, 0x00)

    private fun zipWithFirstEntry(name: String): ByteArray {

        val header = ByteArray(30)

        header[0] = 0x50
        header[1] = 0x4B
        header[2] = 0x03
        header[3] = 0x04

        val nameBytes = ascii(name)
        header[26] = nameBytes.size.toByte()
        header[27] = 0

        return header + nameBytes
    }

    @Test
    fun mp4FtypCorrectsBinAndExtensionless() {

        val corrected = FluxContentSniffer.correctedName(
            "7af3335b0303865dd0f7a82c5d61b966.bin",
            mp4()
        )

        assertEquals(
            "7af3335b0303865dd0f7a82c5d61b966.mp4",
            corrected?.first
        )
        assertEquals(
            "video/mp4",
            corrected?.second?.mimeType
        )

        assertEquals(
            "dl.mp4",
            FluxContentSniffer.correctedName(
                "dl", mp4()
            )?.first
        )

        // QuickTime brand stays .mov.
        val mov = FluxContentSniffer.correctedName(
            "clip.bin", mp4("qt  ")
        )
        assertEquals("clip.mov", mov?.first)
        assertEquals(
            "video/quicktime",
            mov?.second?.mimeType
        )

        // Fragmented files may open with an mdat box.
        val mdat = raw(0x00, 0x00, 0x00, 0x08) +
            ascii("mdat")
        assertEquals(
            "mp4",
            FluxContentSniffer.sniff(mdat)?.extension
        )
    }

    @Test
    fun ebmlWebmVersusMkv() {

        val webm = raw(0x1A, 0x45, 0xDF, 0xA3) +
            ascii("....webm....")
        val mkv = raw(0x1A, 0x45, 0xDF, 0xA3) +
            ascii("....matroska....")

        assertEquals(
            "webm",
            FluxContentSniffer.sniff(webm)?.extension
        )
        assertEquals(
            "mkv",
            FluxContentSniffer.sniff(mkv)?.extension
        )
        assertEquals(
            "video/x-matroska",
            FluxContentSniffer.sniff(mkv)?.mimeType
        )
    }

    @Test
    fun audioSignatures() {

        assertEquals(
            "mp3",
            FluxContentSniffer.sniff(
                ascii("ID3") + raw(0x04, 0x00)
            )?.extension
        )
        assertEquals(
            "mp3",
            FluxContentSniffer.sniff(
                raw(0xFF, 0xFB, 0x90, 0x00)
            )?.extension
        )
        assertEquals(
            "flac",
            FluxContentSniffer.sniff(
                ascii("fLaC") + raw(0x00)
            )?.extension
        )
        assertEquals(
            "ogg",
            FluxContentSniffer.sniff(
                ascii("OggS") + raw(0x00)
            )?.extension
        )
        assertEquals(
            "wav",
            FluxContentSniffer.sniff(
                ascii("RIFF") + raw(0x24, 0x00, 0x00, 0x00) +
                    ascii("WAVE")
            )?.extension
        )
    }

    @Test
    fun imageAndPdfSignatures() {

        assertEquals(
            "png",
            FluxContentSniffer.sniff(
                raw(
                    0x89, 0x50, 0x4E, 0x47,
                    0x0D, 0x0A, 0x1A, 0x0A
                )
            )?.extension
        )
        assertEquals(
            "jpg",
            FluxContentSniffer.sniff(
                raw(0xFF, 0xD8, 0xFF, 0xE0)
            )?.extension
        )
        assertEquals(
            "gif",
            FluxContentSniffer.sniff(
                ascii("GIF89a")
            )?.extension
        )
        assertEquals(
            "webp",
            FluxContentSniffer.sniff(
                ascii("RIFF") + raw(0x24, 0x00, 0x00, 0x00) +
                    ascii("WEBP")
            )?.extension
        )
        assertEquals(
            "pdf",
            FluxContentSniffer.sniff(
                ascii("%PDF-1.7")
            )?.extension
        )
    }

    @Test
    fun archiveSignatures() {

        assertEquals(
            "zip",
            FluxContentSniffer.sniff(
                zipWithFirstEntry("hello.txt")
            )?.extension
        )

        // An APK is a zip named by its first entry.
        val apk = FluxContentSniffer.sniff(
            zipWithFirstEntry("AndroidManifest.xml")
        )
        assertEquals("apk", apk?.extension)
        assertEquals(
            "application/vnd.android.package-archive",
            apk?.mimeType
        )

        assertEquals(
            "rar",
            FluxContentSniffer.sniff(
                raw(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x00)
            )?.extension
        )
        assertEquals(
            "7z",
            FluxContentSniffer.sniff(
                raw(0x37, 0x7A, 0xBC, 0xAF, 0x27, 0x1C)
            )?.extension
        )
        assertEquals(
            "gz",
            FluxContentSniffer.sniff(
                raw(0x1F, 0x8B, 0x08, 0x00)
            )?.extension
        )

        val tar = ByteArray(512)
        ascii("ustar").copyInto(tar, 257)
        assertEquals(
            "tar",
            FluxContentSniffer.sniff(tar)?.extension
        )
    }

    @Test
    fun correctionPolicyKeepsRealExtensionsAndUnknown() {

        // A real extension always wins over sniffing.
        assertNull(
            FluxContentSniffer.correctedName(
                "movie.mkv", mp4()
            )
        )
        assertNull(
            FluxContentSniffer.correctedName(
                "song.mp3", raw(0x89, 0x50, 0x4E, 0x47)
            )
        )

        // Unknown content keeps the honest .bin.
        assertNull(
            FluxContentSniffer.correctedName(
                "data.bin", raw(0x01, 0x02, 0x03, 0x04, 0x05)
            )
        )

        // Short/empty prefixes never throw or invent.
        assertNull(FluxContentSniffer.sniff(ByteArray(0)))
        assertNull(
            FluxContentSniffer.correctedName(
                "data.bin", ByteArray(0)
            )
        )

        // Uppercase .BIN is still generic.
        assertEquals(
            "Archive.zip",
            FluxContentSniffer.correctedName(
                "Archive.BIN",
                zipWithFirstEntry("hello.txt")
            )?.first
        )
    }

    @Test
    fun zipNamedVideoMagicIsCorrected() {

        // SS-A shape: MKV payload under a .zip name can
        // neither play nor extract — magic must win.
        val ebml = raw(0x1A, 0x45, 0xDF, 0xA3) +
            ascii("....matroska....")

        val corrected =
            FluxContentSniffer.contradictionCorrection(
                "Dark S01E01 x265.zip", ebml
            )

        assertEquals(
            "Dark S01E01 x265.mkv", corrected?.first
        )
        assertEquals(
            "video/x-matroska",
            corrected?.second?.mimeType
        )

        val webm = raw(0x1A, 0x45, 0xDF, 0xA3) +
            ascii("....webm....")

        assertEquals(
            "clip.webm",
            FluxContentSniffer.contradictionCorrection(
                "clip.zip", webm
            )?.first
        )

        assertEquals(
            "clip.mp4",
            FluxContentSniffer.contradictionCorrection(
                "clip.zip", mp4()
            )?.first
        )
    }

    @Test
    fun videoNamedZipMagicCorrectedGenuinePreserved() {

        // Genuine zip container named as video -> .zip.
        assertEquals(
            "bundle.zip",
            FluxContentSniffer.contradictionCorrection(
                "bundle.mkv",
                zipWithFirstEntry("hello.txt")
            )?.first
        )

        // Genuine containers are never "corrected" away.
        assertNull(
            FluxContentSniffer.contradictionCorrection(
                "archive.zip",
                zipWithFirstEntry("hello.txt")
            )
        )
        assertNull(
            FluxContentSniffer.contradictionCorrection(
                "movie.mkv",
                raw(0x1A, 0x45, 0xDF, 0xA3) +
                    ascii("....matroska....")
            )
        )
        assertNull(
            FluxContentSniffer.contradictionCorrection(
                "movie.mp4", mp4()
            )
        )

        // APK (zip family) naming is untouched.
        assertNull(
            FluxContentSniffer.contradictionCorrection(
                "app.zip",
                zipWithFirstEntry("AndroidManifest.xml")
            )
        )

        // Plain correction path still refuses real exts,
        // including a contradictory .zip (that is the
        // contradiction path's job, tested above).
        assertNull(
            FluxContentSniffer.correctedName(
                "Dark.zip",
                raw(0x1A, 0x45, 0xDF, 0xA3) +
                    ascii("....matroska....")
            )
        )
    }
}
