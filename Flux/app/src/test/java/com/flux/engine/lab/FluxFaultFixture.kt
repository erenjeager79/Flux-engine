package com.flux.engine.lab

import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * F2.2 controlled HTTP fault-injection fixture (P11, L2).
 *
 * One reusable MockWebServer dispatcher serving [data] with
 * scriptable faults: ignored ranges, malformed Content-Range,
 * weak/changed ETags, truncated bodies (lying Content-Length),
 * segment status injection, redirects, and body throttling.
 * Test-source only; production code is never aware of it.
 *
 * Consolidates the ad-hoc dispatchers previously open-coded in
 * the engine test classes so fault scenarios stay one-liners.
 */
class FluxFaultFixture(
    val data: ByteArray,
    var etag: String = "\"fixture-v1\"",
    var ignoreRange: Boolean = false,
    var malformedContentRange: Boolean = false,
    var weakETag: Boolean = false,
    var truncateBodies: Boolean = false,
    var changedETag: String = "\"fixture-v2\"",
    var changeETagAfterSegments: Int = -1,
    var failSegmentsWith: Int? = null,
    var redirectPath: String? = null,
    var throttleBytesPerSecond: Long? = null,
    // F3.2: throttle only the probe/prefix response (range
    // starting at 0) to prove header-gated overlap ordering.
    var probeThrottleBytesPerSecond: Long? = null
) {

    val segmentRequests = AtomicInteger(0)

    fun dispatcher(): Dispatcher = object : Dispatcher() {

        override fun dispatch(
            request: RecordedRequest
        ): MockResponse {

            if (
                redirectPath != null &&
                request.path == redirectPath &&
                request.getHeader("Range") != null
            ) {

                return MockResponse()
                    .setResponseCode(302)
                    .setHeader("Location", "/real.bin")
            }

            val header = request.getHeader("Range")

            if (header == null || ignoreRange) {

                return fullBody()
            }

            val match = Regex(
                """bytes=(\d+)-(\d+)"""
            ).matchEntire(header)
                ?: return MockResponse()
                    .setResponseCode(400)

            val start = match.groupValues[1].toInt()
            val end = minOf(
                match.groupValues[2].toInt(),
                data.lastIndex
            )

            if (start !in data.indices || start > end) {

                return MockResponse()
                    .setResponseCode(416)
            }

            var responseEtag = etag

            if (start > 0) {

                val seen = segmentRequests.incrementAndGet()

                failSegmentsWith?.let { code ->

                    return MockResponse()
                        .setResponseCode(code)
                        .setHeader("Retry-After", "0")
                }

                if (
                    changeETagAfterSegments >= 0 &&
                    seen > changeETagAfterSegments
                ) {

                    responseEtag = changedETag
                }
            }

            if (weakETag) {
                responseEtag = "W/$responseEtag"
            }

            val sliceLength = end - start + 1

            // Truncation delivers only part of the declared
            // range (the engine must notice the short body).
            val actualLength = if (truncateBodies) {
                sliceLength / 2
            } else {
                sliceLength
            }

            val slice = Buffer().write(
                data,
                start,
                actualLength
            )

            val response = MockResponse()
                .setResponseCode(206)
                .setHeader(
                    "Content-Type",
                    "application/octet-stream"
                )
                .setHeader("ETag", responseEtag)
                .setBody(slice)

            applyTruncation(response, sliceLength)
            applyThrottle(response, start == 0)

            if (malformedContentRange) {

                response.setHeader(
                    "Content-Range",
                    "bytes garbage"
                )
            } else {

                response.setHeader(
                    "Content-Range",
                    "bytes $start-$end/${data.size}"
                )
            }

            return response
        }

        private fun fullBody(): MockResponse {

            val actualLength = if (truncateBodies) {
                maxOf(0, data.size - 50_000)
            } else {
                data.size
            }

            val response = MockResponse()
                .setResponseCode(200)
                .setHeader(
                    "Content-Type",
                    "application/octet-stream"
                )
                .setBody(Buffer().write(data, 0, actualLength))

            applyTruncation(response, data.size)
            applyThrottle(response)

            return response
        }

        private fun applyTruncation(
            response: MockResponse,
            declaredBytes: Int
        ) {

            if (truncateBodies) {

                response.setHeader(
                    "Content-Length",
                    declaredBytes.toString()
                )
            }
        }

        private fun applyThrottle(
            response: MockResponse,
            isProbeRange: Boolean = false
        ) {

            val rate = if (isProbeRange) {
                probeThrottleBytesPerSecond
                    ?: throttleBytesPerSecond
            } else {
                throttleBytesPerSecond
            } ?: return

            val chunk = 65_536L
            val periodMs = (chunk * 1000L / rate)
                .coerceAtLeast(1L)

            response.throttleBody(
                chunk,
                periodMs,
                TimeUnit.MILLISECONDS
            )
        }
    }
}
