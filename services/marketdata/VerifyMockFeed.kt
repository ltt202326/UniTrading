import com.unitrading.marketdata.MarketFrame
import com.unitrading.marketdata.MarketFrameDecoder
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

private val routes = listOf("rim" to "rim", "tdv" to "tdv", "tl" to "rim", "tl" to "tdv")

private class Probe : WebSocket.Listener {
    val completed = CompletableFuture<Int>()
    private val decoders = (1..8).associateWith { MarketFrameDecoder(it, it % 2 == 1) }
    private val pending = mutableMapOf<Long, MutableMap<Int, MarketFrame>>()
    private val message = ByteArrayOutputStream()
    private val text = StringBuilder()
    private var matched = 0

    override fun onText(ws: WebSocket, part: CharSequence, last: Boolean): Nothing? {
        text.append(part)
        if (last) {
            if ("\"subscribed\"" !in text) completed.completeExceptionally(Exception(text.toString()))
            text.clear()
        }
        ws.request(1)
        return null
    }

    override fun onBinary(ws: WebSocket, part: ByteBuffer, last: Boolean): Nothing? {
        try {
            message.write(ByteArray(part.remaining()).also { part.get(it) })
            if (last) {
                val bytes = message.toByteArray()
                message.reset()
                accept(ByteBuffer.wrap(bytes).getShort(2).toInt(), bytes)
            }
        } catch (e: Exception) {
            completed.completeExceptionally(e)
        }
        ws.request(1)
        return null
    }

    private fun accept(id: Int, bytes: ByteArray) {
        val frame = decoders.getValue(id).decode(bytes)
        val samples = pending.getOrPut(frame.windowNanos) { mutableMapOf() }
        check(samples.put(id, frame) == null)
        // Earlier streams can be active while the remaining subscriptions start.
        if (samples.size != decoders.size) return
        pending.remove(frame.windowNanos)
        for (i in 1..4) check(samples.getValue(i) == samples.getValue(i + 4))
        for (i in listOf(1, 3)) {
            val tick = samples.getValue(i)
            val bar = samples.getValue(i + 1)
            check(tick.firstSequence == bar.firstSequence && tick.lastSequence == bar.lastSequence)
            check(tick.trades.last().priceTicks == bar.bar!!.close)
        }
        if (++matched == 45) completed.complete(matched)
    }

    override fun onError(ws: WebSocket, error: Throwable) {
        completed.completeExceptionally(error)
    }
}

fun main(args: Array<String>) {
    val probe = Probe()
    val ws = HttpClient.newHttpClient().newWebSocketBuilder()
        .header("Authorization", "Bearer " + System.getenv("MD_MOCK_RIM_TOKEN"))
        .buildAsync(URI("wss://127.0.0.1:${args.single()}/v1/mock"), probe)
        .get(5, TimeUnit.SECONDS)
    try {
        var id = 0
        for ((broker, feed) in routes) {
            for (channel in listOf("ticks", "bars")) {
                val request = """{"op":"subscribe","id":${++id},"broker":"$broker","feed":"$feed","channel":"$channel","symbol":"ES"}"""
                ws.sendText(request, true).get(5, TimeUnit.SECONDS)
            }
        }
        println("Matched ${probe.completed.get(10, TimeUnit.SECONDS)} windows across $id WSS subscriptions")
    } finally {
        ws.abort()
    }
}
