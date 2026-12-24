package com.flux.engine

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

class FluxVersionTest {

    /** The speed log names the version, so it must be the right one. */
    @Test
    fun theSpeedLogNamesTheBuiltVersion() {

        val file = generateSequence(File("").absoluteFile) { it.parentFile }
            .flatMap {
                sequenceOf(
                    File(it, "build.gradle"),
                    File(it, "app/build.gradle"),
                    File(it, "Flux/app/build.gradle")
                )
            }
            .first { it.isFile && "versionName" in it.readText() }

        assertTrue(
            "versionName '${FluxTransferRunner.VERSION}'" in file.readText()
        )
    }
}
