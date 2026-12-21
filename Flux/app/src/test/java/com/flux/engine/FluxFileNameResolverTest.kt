package com.flux.engine

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Owner round 9 (dl.bin defect): endpoint-hosted files
 * published as "dl.bin" while DM Pro / 1DM showed real
 * names, and the file only played after manual rename
 * to .mp4. Resolution order is contractual:
 * Content-Disposition filename* > filename > query name
 * > final-URL basename > requested basename, then MIME
 * extension correction for missing/generic extensions.
 */
class FluxFileNameResolverTest {

    private fun resolve(

        cd: String? = null,
        finalUrl: String? = null,
        requestedUrl: String? = null,
        mime: String? = null

    ) = FluxFileNameResolver.resolve(
        cd, finalUrl, requestedUrl, mime
    )

    @Test
    fun contentDispositionQuotedFilenameWins() {

        assertEquals(

            "4k_Thetestdata.mp4",

            resolve(

                cd = "attachment; filename=\"4k_Thetestdata.mp4\"",
                finalUrl = "https://cdn.example.com/dl?token=abc",
                mime = "application/octet-stream"
            )
        )
    }

    @Test
    fun contentDispositionStarRfc5987Decoded() {

        assertEquals(

            "my file 4k.mp4",

            resolve(

                cd = "attachment; filename*=UTF-8''" +
                    "my%20file%204k.mp4",
                finalUrl = "https://cdn.example.com/dl",
                mime = "video/mp4"
            )
        )
    }

    @Test
    fun queryParameterNameBeatsEndpointBasename() {

        assertEquals(

            "real-name.mkv",

            resolve(

                finalUrl = "https://cdn.example.com/dl" +
                    "?file=real-name.mkv&token=abc",
                mime = "application/octet-stream"
            )
        )
    }

    @Test
    fun finalUrlBasenameUsedWhenNoBetterSource() {

        assertEquals(

            "video.mp4",

            resolve(

                finalUrl = "https://cdn.example.com/" +
                    "video/clip.mp4?hd=1",
                mime = "video/mp4"
            )
        )
    }

    @Test
    fun ownerDlEndpointWithVideoMimeBecomesMp4() {

        // The exact round-9 defect shape: endpoint path
        // basename "dl", no CD, no query name, video
        // payload -> must publish playable "dl.mp4",
        // never "dl.bin".
        assertEquals(

            "dl.mp4",

            resolve(

                finalUrl = "https://cdn.example.com/dl",
                requestedUrl = "https://cdn.example.com/dl",
                mime = "video/mp4"
            )
        )
    }

    @Test
    fun dlEndpointUnknownMimeKeepsHonestBin() {

        assertEquals(

            "dl.bin",

            resolve(

                finalUrl = "https://cdn.example.com/dl",
                mime = "application/octet-stream"
            )
        )
    }

    @Test
    fun requestedBasenameFallbackAndGenericBinCorrection() {

        // Final URL is a bare root; requested URL carries
        // the name, with a generic .bin that the known
        // MIME type must correct.
        assertEquals(

            "movie.mkv",

            resolve(

                finalUrl = "https://cdn.example.com/",
                requestedUrl = "https://cdn.example.com/movie.bin",
                mime = "video/x-matroska"
            )
        )
    }

    @Test
    fun extensionlessStemGetsMimeExtension() {

        assertEquals(

            "archive.zip",

            resolve(

                finalUrl = "https://cdn.example.com/archive",
                mime = "application/zip"
            )
        )
    }

    @Test
    fun properExtensionKeptDespiteOctetStream() {

        assertEquals(

            "clip.mp4",

            resolve(

                finalUrl = "https://cdn.example.com/clip.mp4",
                mime = "application/octet-stream"
            )
        )
    }
}
