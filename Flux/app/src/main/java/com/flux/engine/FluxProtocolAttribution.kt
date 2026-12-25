package com.flux.engine

/**
 * Negotiated-protocol attribution (P09/F1.3).
 *
 * Learning profiles are keyed by the protocol actually
 * negotiated on the wire, never by the selected client/policy:
 * a "negotiated" client that fell back to HTTP/1.1 must not
 * pollute the HTTP/2 profile, and vice versa.
 *
 * Buckets preserve the existing profile space:
 *   1 = HTTP/1.1-class actuals (forced h1 multi-socket and
 *       negotiated HTTP/1.1 are the same wire behavior)
 *   2 = multiplexed actuals (HTTP/2, QUIC, SPDY)
 *   0 = unknown/unattributable (no learning either way)
 */
object FluxProtocolAttribution {

    fun learningTransport(negotiatedProtocol: String): Int {

        return when (negotiatedProtocol.uppercase()) {

            "HTTP_2", "QUIC", "SPDY_3_1" -> 2

            "HTTP_1_1", "HTTP_1_0" -> 1

            else -> 0
        }
    }
}
