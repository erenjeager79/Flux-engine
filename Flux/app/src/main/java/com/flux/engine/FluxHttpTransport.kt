package com.flux.engine

import java.io.Closeable
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * F6.1 transport contract extraction (P07 SS05, P17).
 *
 * The blocking contract below is the P07 SS05 reference,
 * verbatim: streaming responses, read() returns -1 only
 * at EOF, explicit cancellation, deterministic cleanup,
 * safe sensitive-header ownership (callers own header
 * values; this layer never logs them — request toString
 * is redacted by construction), no implicit scheduler
 * decisions, no full-response buffering.
 *
 * [OkHttpFluxTransport] adapts the existing OkHttp stack
 * behind the contract without any scheduler/storage
 * rewrite. execute() blocks: callers must not invoke it
 * on the UI thread, and coroutine callers must propagate
 * cancellation to [FluxTransportCall.cancel]. A suspending
 * or bounded-async variant is evaluated before any Cronet
 * integration (SS05) — Cronet callback threads must never
 * block awaiting consumers.
 */
data class FluxHttpRequest(
    val url: String,
    val headers: List<Pair<String, String>>,
    val rangeStart: Long?,
    val rangeEndExclusive: Long?
) {
    init {
        require((rangeStart == null) == (rangeEndExclusive == null))
        if (rangeStart != null && rangeEndExclusive != null) {
            require(rangeStart >= 0L)
            require(rangeEndExclusive > rangeStart)
        }
    }

    override fun toString(): String =
        "FluxHttpRequest(redacted)"
}

interface FluxTransportCall : Closeable {
    fun execute(): FluxTransportResponse
    fun cancel()
}

interface FluxTransportResponse : Closeable {
    val statusCode: Int
    val negotiatedProtocol: String
    val effectiveUrl: String
    fun headers(name: String): List<String>
    fun read(buffer: ByteArray, offset: Int, length: Int): Int
}

interface FluxHttpTransport {
    fun createCall(request: FluxHttpRequest): FluxTransportCall
}

/** OkHttp-backed transport implementing the SS05 contract. */
class OkHttpFluxTransport(
    private val client: OkHttpClient
) : FluxHttpTransport {

    override fun createCall(
        request: FluxHttpRequest
    ): FluxTransportCall =
        OkHttpFluxCall(client, request)

    private class OkHttpFluxCall(
        private val client: OkHttpClient,
        private val request: FluxHttpRequest
    ) : FluxTransportCall {

        private var call: okhttp3.Call? = null
        private var response: FluxTransportResponse? = null

        override fun execute(): FluxTransportResponse {

            val builder = Request.Builder()
                .url(request.url)

            for ((name, value) in request.headers) {
                builder.header(name, value)
            }

            val start = request.rangeStart
            val endExclusive = request.rangeEndExclusive
            if (start != null && endExclusive != null) {
                // HTTP Range end is inclusive.
                builder.header(
                    "Range",
                    "bytes=$start-${endExclusive - 1L}"
                )
            }

            val okCall = client.newCall(builder.build())
            call = okCall

            val okResponse = okCall.execute()
            val adapted = OkHttpFluxResponse(okResponse)
            response = adapted
            return adapted
        }

        override fun cancel() {
            call?.cancel()
        }

        override fun close() {
            try {
                response?.close()
            } finally {
                response = null
                call = null
            }
        }
    }

    private class OkHttpFluxResponse(
        private val response: okhttp3.Response
    ) : FluxTransportResponse {

        override val statusCode: Int
            get() = response.code

        override val negotiatedProtocol: String
            get() = response.protocol.toString()
                .lowercase()

        override val effectiveUrl: String
            get() = response.request.url.toString()

        override fun headers(name: String): List<String> =
            response.headers(name)

        override fun read(
            buffer: ByteArray,
            offset: Int,
            length: Int
        ): Int {

            val body = response.body ?: return -1
            return body.source().read(buffer, offset, length)
        }

        override fun close() {
            response.close()
        }
    }
}
