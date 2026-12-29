package net.molamphy.tyler.classicassistant

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import net.molamphy.tyler.classicassistant.network.OpenRouterClient
import net.molamphy.tyler.classicassistant.network.defaultHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UploadProgressTest {

    private val sent = CopyOnWriteArrayList<Float>()

    private fun waitUntil(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition()) {
            assertTrue("Timed out, sent: $sent", System.nanoTime() < deadline)
            Thread.sleep(10)
        }
    }

    @Test
    fun `everything is reported as sent while still waiting for the reply`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"text":"hi"}""").setHeadersDelay(2, TimeUnit.SECONDS))
            val client = OpenRouterClient(defaultHttpClient(), "key", server.url("/or").toString())
            runBlocking {
                val call = launch(Dispatchers.IO) { assertEquals("hi", client.transcribe(ByteArray(100_000), "m", sent::add)) }
                waitUntil { sent.lastOrNull() == 1f }
                assertTrue("The reply should still be on its way", call.isActive)
                call.join()
            }
            assertEquals(0f, sent.first())
            assertEquals(sent.sorted(), sent.toList())
            assertEquals(1, server.requestCount)
        }
    }

    /** Three seconds of speech would fit in a default send buffer, and look sent at once. */
    @Test
    fun `progress stalls when the connection does`() {
        ServerSocket().use { server ->
            server.receiveBufferSize = 4 * 1024
            server.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
            // Connects, but nothing is ever read
            val client = OpenRouterClient(defaultHttpClient(), "key", "http://127.0.0.1:${server.localPort}")
            runBlocking {
                val call = launch(Dispatchers.IO) { client.transcribe(ByteArray(3 * 32_000), "m", sent::add) }
                waitUntil { sent.size > 1 }
                delay(1_000)
                assertTrue("Sent: $sent", sent.last() < 0.9f)
                call.cancelAndJoin()
            }
        }
    }
}
