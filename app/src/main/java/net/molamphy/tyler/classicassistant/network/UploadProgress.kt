package net.molamphy.tyler.classicassistant.network

import java.net.InetAddress
import java.net.Socket
import javax.net.SocketFactory
import okhttp3.MediaType
import okhttp3.RequestBody
import okio.BufferedSink

/**
 * Sends [bytes] and reports the share sent so far, from 0 to 1. It starts again at 0 if the
 * request has to be sent again. [onSent] is called on a network thread.
 */
internal class ProgressRequestBody(
    private val bytes: ByteArray,
    private val contentType: MediaType,
    private val onSent: (Float) -> Unit
) : RequestBody() {
    override fun contentType() = contentType
    override fun contentLength() = bytes.size.toLong()

    override fun writeTo(sink: BufferedSink) {
        onSent(0f)
        var sent = 0
        while (sent < bytes.size) {
            val count = minOf(CHUNK_BYTES, bytes.size - sent)
            sink.write(bytes, sent, count)
            // Blocks while the connection can't take more, so progress stalls when the network does
            sink.flush()
            sent += count
            onSent(sent.toFloat() / bytes.size)
        }
    }

    private companion object {
        const val CHUNK_BYTES = 8 * 1024
    }
}

/**
 * Opens sockets that hold little unsent data. By default Android can accept a whole recording
 * into the send buffer at once, which would look like it was sent even if the network is dead.
 */
internal class SmallSendBufferSocketFactory(
    private val delegate: SocketFactory = getDefault()
) : SocketFactory() {
    override fun createSocket(): Socket = delegate.createSocket().limited()

    override fun createSocket(host: String, port: Int): Socket = delegate.createSocket(host, port).limited()

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        delegate.createSocket(host, port, localHost, localPort).limited()

    override fun createSocket(host: InetAddress, port: Int): Socket = delegate.createSocket(host, port).limited()

    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
        delegate.createSocket(address, port, localAddress, localPort).limited()

    private fun Socket.limited() = apply { sendBufferSize = SEND_BUFFER_BYTES }

    private companion object {
        /** About a second of speech. Much less would slow down uploads on distant connections. */
        const val SEND_BUFFER_BYTES = 32 * 1024
    }
}
