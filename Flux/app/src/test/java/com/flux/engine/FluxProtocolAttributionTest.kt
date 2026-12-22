package com.flux.engine

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * F1.3 negotiated-protocol attribution tests (P09 section 04).
 *
 * Learning keys on the protocol actually negotiated, never the
 * selected client: negotiated HTTP/1.1 on the fallback client is
 * HTTP/1.1 evidence; unknown actuals are unattributable (0).
 */
class FluxProtocolAttributionTest {

    @Test
    fun http2MapsToNegotiatedBucket() {
        assertEquals(
            2,
            FluxProtocolAttribution.learningTransport("HTTP_2")
        )
    }

    @Test
    fun quicMapsToNegotiatedBucket() {
        assertEquals(
            2,
            FluxProtocolAttribution.learningTransport("QUIC")
        )
    }

    @Test
    fun spdyMapsToNegotiatedBucket() {
        assertEquals(
            2,
            FluxProtocolAttribution.learningTransport("SPDY_3_1")
        )
    }

    @Test
    fun http11MapsToHttp1Bucket() {
        assertEquals(
            1,
            FluxProtocolAttribution.learningTransport("HTTP_1_1")
        )
    }

    @Test
    fun http10MapsToHttp1Bucket() {
        assertEquals(
            1,
            FluxProtocolAttribution.learningTransport("HTTP_1_0")
        )
    }

    @Test
    fun casingIsNormalized() {
        assertEquals(
            2,
            FluxProtocolAttribution.learningTransport("http_2")
        )
        assertEquals(
            1,
            FluxProtocolAttribution.learningTransport("Http_1_1")
        )
    }

    @Test
    fun emptyIsUnattributable() {
        assertEquals(
            0,
            FluxProtocolAttribution.learningTransport("")
        )
    }

    @Test
    fun unknownMarkerIsUnattributable() {
        assertEquals(
            0,
            FluxProtocolAttribution.learningTransport("UNKNOWN")
        )
    }

    @Test
    fun unrecognizedValuesAreUnattributable() {
        assertEquals(
            0,
            FluxProtocolAttribution.learningTransport("H2C-UPGRADE")
        )
        assertEquals(
            0,
            FluxProtocolAttribution.learningTransport(" HTTP_2 ")
        )
    }
}
