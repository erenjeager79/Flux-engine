package com.flux.engine

import okhttp3.internal.http2.ErrorCode
import okhttp3.internal.http2.StreamResetException
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException

class FluxRetryReasonTest {

    @Test
    fun namesTheReasonWithoutAnyAddress() {

        val expected = mapOf(
            FluxHttpException(503, "5") to "server answered 503",
            FluxStorageException(IOException("x")) to "saving failed",
            SocketTimeoutException("timeout") to "no data in time",
            UnknownHostException("files.example") to "address not found",
            ConnectException("files.example/1.2.3.4") to
                "could not connect",
            SocketException("Connection reset") to "connection broke",
            IOException("unexpected end of stream on https://a.b/") to
                "connection broke",
            EOFException() to "connection broke",
            StreamResetException(ErrorCode.CANCEL) to "connection broke",
            SSLHandshakeException("a.b") to "secure connection failed",
            IOException("https://a.b/secret") to "unexpected answer",
            IOException("x", SocketTimeoutException()) to
                "no data in time"
        )

        for ((error, reason) in expected) {
            assertEquals(reason, FluxRetryReason.of(error))
        }
    }
}
