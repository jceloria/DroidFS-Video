package sushi.hardcore.droidfs.vlc

import android.annotation.SuppressLint
import android.util.Log
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/**
 * Minimal client of the cast control protocol, to do what LibVLC doesn't: close the
 * media receiver app a previous cast session left running on the device.
 *
 * LibVLC joins a media receiver that is already running instead of starting one. When
 * the session that started it ended without stopping it (a load that never completed,
 * an app that was killed), that receiver no longer answers load requests and nothing
 * plays. Closing it first makes LibVLC start a new one.
 */
object CastReceiver {
    private const val TAG = "DroidFSCast"
    private const val SENDER_ID = "sender-droidfs"
    private const val RECEIVER_ID = "receiver-0"
    private const val NAMESPACE_CONNECTION = "urn:x-cast:com.google.cast.tp.connection"
    private const val NAMESPACE_HEARTBEAT = "urn:x-cast:com.google.cast.tp.heartbeat"
    private const val NAMESPACE_RECEIVER = "urn:x-cast:com.google.cast.receiver"
    // the app LibVLC casts with
    private const val MEDIA_RECEIVER_APP_ID = "CC1AD845"
    private const val CONNECT_TIMEOUT_MS = 3000
    private const val READ_TIMEOUT_MS = 2000
    private const val TOTAL_TIMEOUT_MS = 5000L
    private const val MAX_MESSAGE_SIZE = 1 shl 20

    /**
     * Blocks for up to a few seconds: not to be called from the main thread.
     *
     * @return true if a media receiver was running and has been closed
     */
    fun closeMediaReceiver(host: String, port: Int): Boolean {
        return try {
            connect(host, port).use { socket ->
                val output = socket.outputStream
                val input = DataInputStream(socket.inputStream)
                send(output, NAMESPACE_CONNECTION, """{"type":"CONNECT"}""")
                send(output, NAMESPACE_RECEIVER, """{"type":"GET_STATUS","requestId":1}""")
                val deadline = System.currentTimeMillis() + TOTAL_TIMEOUT_MS
                var stopSent = false
                while (System.currentTimeMillis() < deadline) {
                    val (namespace, payload) = receive(input) ?: continue
                    val message = JSONObject(payload)
                    when {
                        namespace == NAMESPACE_HEARTBEAT && message.optString("type") == "PING" ->
                            send(output, NAMESPACE_HEARTBEAT, """{"type":"PONG"}""")
                        namespace == NAMESPACE_RECEIVER && message.optString("type") == "RECEIVER_STATUS" -> {
                            val sessionId = mediaReceiverSessionId(message)
                            if (sessionId == null) {
                                Log.i(TAG, if (stopSent) "media receiver closed" else "no media receiver running")
                                return stopSent
                            }
                            if (!stopSent) {
                                Log.i(TAG, "closing the media receiver left running")
                                val stop = JSONObject()
                                    .put("type", "STOP")
                                    .put("requestId", 2)
                                    .put("sessionId", sessionId)
                                send(output, NAMESPACE_RECEIVER, stop.toString())
                                stopSent = true
                            }
                        }
                    }
                }
                Log.i(TAG, "media receiver status not received in time, stop sent: $stopSent")
                stopSent
            }
        } catch (e: Exception) {
            // best effort: the cast is attempted anyway
            Log.i(TAG, "could not check the media receiver: $e")
            false
        }
    }

    private fun mediaReceiverSessionId(receiverStatus: JSONObject): String? {
        val applications = receiverStatus.optJSONObject("status")?.optJSONArray("applications") ?: return null
        for (i in 0 until applications.length()) {
            val application = applications.optJSONObject(i) ?: continue
            if (application.optString("appId") == MEDIA_RECEIVER_APP_ID) {
                return application.optString("sessionId").takeIf { it.isNotEmpty() }
            }
        }
        return null
    }

    // Cast devices use self-signed certificates, which LibVLC accepts as well. Only
    // control messages are sent on this connection.
    @SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager")
    private fun connect(host: String, port: Int): SSLSocket {
        val trustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val context = SSLContext.getInstance("TLS")
        context.init(null, arrayOf(trustManager), SecureRandom())
        val socket = context.socketFactory.createSocket() as SSLSocket
        try {
            socket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
            socket.soTimeout = READ_TIMEOUT_MS
            socket.startHandshake()
        } catch (e: Exception) {
            socket.close()
            throw e
        }
        return socket
    }

    /**
     * A cast message is a protocol buffer preceded by its length:
     * 1: protocol version, 2: source, 3: destination, 4: namespace,
     * 5: payload type (0 for text), 6: text payload
     */
    private fun send(output: OutputStream, namespace: String, payload: String) {
        val message = ByteArrayOutputStream()
        writeVarintField(message, 1, 0)
        writeStringField(message, 2, SENDER_ID)
        writeStringField(message, 3, RECEIVER_ID)
        writeStringField(message, 4, namespace)
        writeVarintField(message, 5, 0)
        writeStringField(message, 6, payload)
        val size = message.size()
        val packet = ByteArrayOutputStream(size + 4)
        packet.write(size ushr 24)
        packet.write(size ushr 16)
        packet.write(size ushr 8)
        packet.write(size)
        message.writeTo(packet)
        output.write(packet.toByteArray())
        output.flush()
    }

    private fun writeVarint(output: ByteArrayOutputStream, value: Int) {
        var remaining = value
        while (remaining >= 0x80) {
            output.write((remaining and 0x7F) or 0x80)
            remaining = remaining ushr 7
        }
        output.write(remaining)
    }

    private fun writeVarintField(output: ByteArrayOutputStream, field: Int, value: Int) {
        writeVarint(output, field shl 3)
        writeVarint(output, value)
    }

    private fun writeStringField(output: ByteArrayOutputStream, field: Int, value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        writeVarint(output, (field shl 3) or 2)
        writeVarint(output, bytes.size)
        output.write(bytes)
    }

    /**
     * @return the namespace and text payload of the next message, or null if it has none
     */
    private fun receive(input: DataInputStream): Pair<String, String>? {
        val size = input.readInt()
        if (size < 0 || size > MAX_MESSAGE_SIZE) {
            throw IllegalStateException("invalid cast message size: $size")
        }
        val message = ByteArray(size)
        input.readFully(message)
        var namespace: String? = null
        var payload: String? = null
        var position = 0
        fun readVarint(): Long {
            var result = 0L
            var shift = 0
            while (true) {
                val byte = message[position++].toInt() and 0xFF
                result = result or ((byte and 0x7F).toLong() shl shift)
                if ((byte and 0x80) == 0) {
                    return result
                }
                shift += 7
            }
        }
        while (position < size) {
            val tag = readVarint().toInt()
            when (tag and 7) {
                0 -> readVarint()
                2 -> {
                    val length = readVarint().toInt()
                    if (length < 0 || position + length > size) {
                        throw IllegalStateException("invalid cast message")
                    }
                    when (tag ushr 3) {
                        4 -> namespace = String(message, position, length, Charsets.UTF_8)
                        6 -> payload = String(message, position, length, Charsets.UTF_8)
                    }
                    position += length
                }
                else -> throw IllegalStateException("unexpected cast message field")
            }
        }
        return if (namespace != null && payload != null) Pair(namespace, payload) else null
    }
}
