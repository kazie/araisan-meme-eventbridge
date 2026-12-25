package se.araisan.meme

import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.application.log
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.pingPeriod
import io.ktor.server.websocket.timeout
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.FrameTooBigException
import io.ktor.websocket.close
import io.ktor.websocket.readText
import io.ktor.websocket.send
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.io.IOException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Messages buffered per connection before it is considered too slow and disconnected. */
const val OUTBOX_CAPACITY = 1024

private class OutboxOverflow : Exception()

/**
 * [pingTimeout] is generous because a ping waits behind the data already queued for a slow client.
 */
fun Application.configureWebsockets(
    maxMessageBytes: Long = DEFAULT_MAX_MESSAGE_BYTES,
    pingPeriod: Duration = 15.seconds,
    pingTimeout: Duration = 60.seconds,
) {
    install(WebSockets) {
        maxFrameSize = maxMessageBytes
        this.pingPeriod = pingPeriod
        timeout = pingTimeout
    }
}

fun handleWebSocketConnection(broker: TopicBroker): suspend DefaultWebSocketServerSession.() -> Unit =
    {
        // Each connection drains its own outbox, so a slow client only ever delays itself.
        val outbox = Channel<String>(OUTBOX_CAPACITY)
        val subscriber =
            Subscriber { text ->
                outbox.trySend(text).isSuccess.also { accepted -> if (!accepted) outbox.close(OutboxOverflow()) }
            }

        launch {
            // Delivers what was buffered, then fails with OutboxOverflow if the client fell too far behind.
            // Ktor queues sent frames without limit, so wait for each to be written or the outbox never fills up.
            val failure =
                runCatching {
                    for (text in outbox) {
                        send(text)
                        flush()
                    }
                }.exceptionOrNull()
            if (failure is OutboxOverflow) {
                close(CloseReason(CloseReason.Codes.TRY_AGAIN_LATER, "Too slow to receive messages"))
            }
        }

        try {
            for (frame in incoming) {
                if (frame !is Frame.Text) continue

                val error = handleClientMessage(broker, subscriber, frame.readText())
                if (error != null) {
                    subscriber.offer(ServerMessage.Error(error).encode())
                }
            }
        } catch (cause: Exception) {
            if (cause !is IOException && cause !is FrameTooBigException) throw cause
            // Routine: the client vanished, stopped answering pings or sent too large a message. Ktor would log a
            // stack trace for each one.
            call.application.log.info("Dropped a connection: ${cause.message}")
            throw CancellationException("Connection lost", cause)
        } finally {
            broker.unsubscribeAll(subscriber)
            outbox.cancel()
        }
    }

/** Applies one client frame to the broker. Returns an error description, or null on success. */
private suspend fun handleClientMessage(
    broker: TopicBroker,
    subscriber: Subscriber,
    raw: String,
): String? {
    val message = parseClientMessage(raw) ?: return "Malformed message"

    val topic =
        when (message) {
            is ClientMessage.Subscribe -> message.topic
            is ClientMessage.Unsubscribe -> message.topic
            is ClientMessage.Publish -> message.topic
        }
    if (!isValidTopic(topic)) return "Invalid topic"

    when (message) {
        is ClientMessage.Subscribe -> broker.subscribe(subscriber, topic)
        is ClientMessage.Unsubscribe -> broker.unsubscribe(subscriber, topic)
        is ClientMessage.Publish -> broker.publish(topic, message.data, sender = subscriber, echo = message.echo)
    }
    return null
}
