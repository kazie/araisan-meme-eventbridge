package se.araisan.meme

import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.server.application.Application
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** Runs [block] with the port of a real CIO server, since the in-memory test host lacks websockets on native. */
internal fun serverTest(
    configure: Application.(TopicBroker) -> Unit,
    block: suspend CoroutineScope.(TopicBroker, Int) -> Unit,
) = runBlocking {
    val broker = TopicBroker()
    val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") { configure(broker) }.start(wait = false)
    try {
        val port =
            server.engine
                .resolvedConnectors()
                .first()
                .port
        block(broker, port)
    } finally {
        server.stop(gracePeriodMillis = 0, timeoutMillis = 1_000)
    }
}

internal suspend fun DefaultClientWebSocketSession.receiveText(): String =
    withTimeout(5_000) { (incoming.receive() as Frame.Text).readText() }

/** Waits until the broker has registered [count] subscribers on [topic]. */
internal suspend fun TopicBroker.awaitSubscribers(
    topic: String,
    count: Int,
) = withTimeout(5_000) {
    while (subscribers(topic).size < count) delay(10)
}
