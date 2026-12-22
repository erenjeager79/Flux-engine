package com.flux.engine.transport

import com.flux.engine.FluxHttpTransport
import com.flux.engine.OkHttpFluxTransport
import okhttp3.OkHttpClient

/**
 * F6.1: OkHttp adapter against the shared SS05
 * conformance suite. F6.2 must run the identical suite
 * against any Cronet candidate before accept/reject.
 */
class OkHttpTransportConformanceTest :
    FluxTransportConformanceTest() {

    override fun createTransport(): FluxHttpTransport =
        OkHttpFluxTransport(OkHttpClient())
}
