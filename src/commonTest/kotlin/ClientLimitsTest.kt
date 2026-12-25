package se.araisan.meme

import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.HttpStatusCode
import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.openWriteChannel
import io.ktor.utils.io.writeByteArray
import io.ktor.utils.io.writeString
import io.ktor.websocket.send
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import io.ktor.client.engine.cio.CIO as ClientCIO

class ClientLimitsTest {
    /** Subscribes to [topic] over a bare socket that never reads, so it neither drains messages nor answers pings. */
    private suspend fun withUnresponsiveSubscriber(
        broker: TopicBroker,
        port: Int,
        topic: String,
        block: suspend () -> Unit,
    ) {
        SelectorManager(Dispatchers.Default).use { selector ->
            aSocket(selector).tcp().connect("127.0.0.1", port).use { socket ->
                val output = socket.openWriteChannel(autoFlush = true)
                output.writeString(
                    "GET /ws HTTP/1.1\r\nHost: localhost\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                        "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n",
                )
                // A final text frame, masked with zeroes.
                val payload = """{"op":"subscribe","topic":"$topic"}""".encodeToByteArray()
                output.writeByteArray(byteArrayOf(0x81.toByte(), (0x80 or payload.size).toByte(), 0, 0, 0, 0) + payload)
                broker.awaitSubscribers(topic, 1)
                block()
            }
        }
    }

    @Test
    fun dropsClientsThatStopAnsweringPings() =
        serverTest({
            configureWebsockets(pingPeriod = 100.milliseconds, pingTimeout = 200.milliseconds)
            configureRouting(it)
        }) { broker, port ->
            withUnresponsiveSubscriber(broker, port, "t") {
                withTimeout(5_000) { while (broker.subscribers("t").isNotEmpty()) delay(10) }
            }
        }

    @Test
    fun dropsClientsWhoseOutboxOverflowsButKeepsTheOthers() =
        serverTest({
            configureWebsockets(pingPeriod = 1.hours)
            configureRouting(it)
        }) { broker, port ->
            val client = HttpClient(ClientCIO) { install(WebSockets) }
            client.use {
                withUnresponsiveSubscriber(broker, port, "t") {
                    client.webSocket("ws://127.0.0.1:$port/ws") {
                        send("""{"op":"subscribe","topic":"t"}""")
                        broker.awaitSubscribers("t", 2)
                        var received = 0
                        val reader = launch { for (frame in incoming) received++ }

                        // Enough to fill the kernel's socket buffers and then the outbox.
                        val data = JsonPrimitive("x".repeat(16 * 1024))
                        var published = 0
                        while (broker.subscribers("t").size == 2 && published < 4_000) {
                            broker.publish("t", data)
                            published++
                            delay(1)
                        }

                        assertEquals(1, broker.subscribers("t").size)
                        assertTrue(published > OUTBOX_CAPACITY)
                        withTimeout(5_000) { while (received < published) delay(10) }
                        reader.cancel()
                    }
                }
            }
        }

    @Test
    fun rejectsMessagesOverTheConfiguredSize() =
        serverTest({
            configureWebsockets(maxMessageBytes = 100)
            configureRouting(it, maxMessageBytes = 100)
        }) { broker, port ->
            fun publishFrame(size: Int): String {
                val start = "{\"op\":\"publish\",\"topic\":\"t\",\"data\":\""
                return start.padEnd(size - 2, 'x') + "\"}"
            }

            val client = HttpClient(ClientCIO) { install(WebSockets) }
            client.use {
                val url = "http://127.0.0.1:$port/publish"
                assertEquals(HttpStatusCode.Accepted, client.post(url) { setBody(publishFrame(100)) }.status)
                assertEquals(HttpStatusCode.PayloadTooLarge, client.post(url) { setBody(publishFrame(101)) }.status)

                client.webSocket("ws://127.0.0.1:$port/ws") {
                    send("""{"op":"subscribe","topic":"t"}""")
                    send(publishFrame(100))
                    assertTrue("\"seq\":2" in receiveText())
                    send(publishFrame(101))
                    withTimeout(5_000) { closeReason.await() }
                }
                // Only the two messages within the limit were published.
                assertEquals(3, broker.publish("t", JsonPrimitive(1)))
            }
        }
}
