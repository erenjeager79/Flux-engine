package com.flux.engine

import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

/**
 * Names the reason of a repeated request in plain words, so the speed
 * log can tell a refusal of the server from a weak network. Contains
 * no address and no message of the exception.
 */
object FluxRetryReason {

    fun http(status: Int): String = "server answered $status"

    fun of(e: IOException): String {

        val chain = generateSequence<Throwable>(e) { it.cause }
            .take(8).toList()

        return when {

            e is FluxHttpException -> http(e.status)

            e is FluxStorageException -> "saving failed"

            chain.any {
                it is SSLHandshakeException ||
                    it is SSLPeerUnverifiedException
            } -> "secure connection failed"

            chain.any { it is UnknownHostException } ->
                "address not found"

            chain.any {
                it is ConnectException || it is NoRouteToHostException
            } -> "could not connect"

            chain.any { it is SocketTimeoutException } ->
                "no data in time"

            FluxNetworkLoss.isNetworkLoss(e) ||
                FluxNetworkLoss.isBroken(e) -> "connection broke"

            else -> "unexpected answer"
        }
    }
}
