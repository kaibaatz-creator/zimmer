package de.zimmerkamera

import android.os.Handler
import android.os.Looper
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

private val main = Handler(Looper.getMainLooper())

/** Kleiner MQTT-Client über WebSocket. Alles läuft auf dem Hauptthread. */
private class Broker(val url: String, val topic: String, val onData: (String) -> Unit, val onState: () -> Unit) {
    var ready = false
    private var closed = false
    private var delay = 1000L
    private var ws: WebSocket? = null
    private var buf = ByteArray(0)
    private val reopen = Runnable { open() }
    private val beat = object : Runnable {
        override fun run() { packet(0xC0, ByteArray(0)); main.postDelayed(this, 15000) }
    }

    init { open() }

    private fun open() {
        if (closed) return
        buf = ByteArray(0)
        val req = Request.Builder().url(url).header("Sec-WebSocket-Protocol", "mqtt").build()
        ws = http.newWebSocket(req, object : WebSocketListener() {
            private fun mine(w: WebSocket, f: () -> Unit) { main.post { if (w === ws && !closed) f() } }
            override fun onOpen(webSocket: WebSocket, response: Response) = mine(webSocket) {
                packet(0x10, str("MQTT") + byteArrayOf(4, 2, 0, 30) + str("zk" + Crypto.hex(9)))
                main.postDelayed(beat, 15000)
            }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = mine(webSocket) { feed(bytes.toByteArray()) }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null); mine(webSocket) { lost() } }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = mine(webSocket) { lost() }
        })
    }

    private fun lost() {
        ws?.cancel(); ws = null
        ready = false
        main.removeCallbacks(beat); main.removeCallbacks(reopen)
        onState()
        main.postDelayed(reopen, delay)
        delay = (delay * 2).coerceAtMost(30000)
    }

    private fun packet(type: Int, body: ByteArray) {
        val out = ByteArrayOutputStream(body.size + 5)
        out.write(type)
        var n = body.size
        do { val x = n % 128; n /= 128; out.write(if (n > 0) x or 128 else x) } while (n > 0)
        out.write(body)
        ws?.send(out.toByteArray().toByteString())
    }

    private fun feed(chunk: ByteArray) {
        val b = buf + chunk
        var pos = 0
        while (pos + 2 <= b.size) {
            var len = 0; var mul = 1; var i = pos + 1; var done = false
            while (i < b.size && i < pos + 5) {
                val x = b[i++].toInt(); len += (x and 127) * mul; mul *= 128
                if (x and 128 == 0) { done = true; break }
            }
            if (len > 200000) { lost(); return }
            if (!done || i + len > b.size) break
            handle(b[pos].toInt() and 255, b.copyOfRange(i, i + len))
            pos = i + len
        }
        buf = b.copyOfRange(pos, b.size)
    }

    private fun handle(head: Int, body: ByteArray) {
        when (head shr 4) {
            2 -> if (body.size > 1 && body[1].toInt() == 0) packet(0x82, byteArrayOf(0, 1) + str(topic) + byteArrayOf(0)) else lost()
            9 -> { ready = true; delay = 1000; onState() }
            3 -> if (body.size > 2) {
                val start = 2 + (body[0].toInt() and 255) * 256 + (body[1].toInt() and 255) + if (head and 6 != 0) 2 else 0
                if (start <= body.size) onData(String(body, start, body.size - start))
            }
        }
    }

    fun publish(to: String, text: String) { if (ready) packet(0x30, str(to) + text.toByteArray()) }
    fun close() { closed = true; main.removeCallbacks(beat); main.removeCallbacks(reopen); ws?.close(1000, null) }

    private fun str(s: String): ByteArray { val u = s.toByteArray(); return byteArrayOf((u.size shr 8).toByte(), u.size.toByte()) + u }

    companion object {
        val http: OkHttpClient = OkHttpClient.Builder().pingInterval(20, TimeUnit.SECONDS).build()
    }
}

/** Vermittlung zwischen den Handys. Die Server sehen nur verschlüsselte Nachrichten. */
class Signal(private val crypto: Crypto, private val onMessage: (String, JSONObject) -> Unit, private val onState: (Boolean) -> Unit) {
    private val seen = LinkedHashSet<String>()
    private var brokers = emptyList<Broker>()
    val online get() = brokers.any { it.ready }

    init {
        brokers = listOf("wss://broker.hivemq.com:8884/mqtt", "wss://broker.emqx.io:8084/mqtt")
            .map { Broker(it, topic(crypto.camId), ::receive) { onState(online) } }
    }

    private fun receive(raw: String) {
        try {
            val m = JSONObject(raw)
            val src = m.getString("src"); val data = m.getString("data")
            if (data in seen) return
            val plain = crypto.open(src, crypto.camId, data)
            seen.add(data)
            if (seen.size > 500) seen.remove(seen.first())
            onMessage(src, JSONObject(plain))
        } catch (e: Exception) { Log.w("ZK", "Nachricht verworfen: $e") }
    }

    fun send(dst: String, o: JSONObject) {
        val text = JSONObject().put("src", crypto.camId).put("data", crypto.seal(crypto.camId, dst, o.toString())).toString()
        brokers.forEach { it.publish(topic(dst), text) }
    }

    fun close() = brokers.forEach { it.close() }
    private fun topic(id: String) = "zimmerkamera/v1/$id"
}
