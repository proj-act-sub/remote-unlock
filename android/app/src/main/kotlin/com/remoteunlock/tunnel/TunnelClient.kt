package com.remoteunlock.tunnel

import com.remoteunlock.crypto.NoiseHandshake
import com.remoteunlock.crypto.TransportSession
import com.remoteunlock.data.Peer
import com.remoteunlock.qr.QrPayload
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.util.Base64

/**
 * Establishes a Noise IK session with the desktop and either:
 *  - completes a **pairing** (first connect with a one-time token), or
 *  - sends an **unlock** command (subsequent connects after pairing).
 */
class TunnelClient(
    private val host: String,
    private val port: Int,
    private val responderStaticPub: ByteArray,
    private val pairingToken: ByteArray?,
    private val peerName: String,
) {
    companion object {
        fun fromQrPayload(payload: QrPayload): TunnelClient {
            // FIX: split only on the last ':' so IPv6 addresses (unlikely here) don't break.
            val lastColon = payload.ep.lastIndexOf(':')
            require(lastColon != -1) { "QR endpoint '${payload.ep}' missing port" }
            val host = payload.ep.substring(0, lastColon)
            val port = payload.ep.substring(lastColon + 1).toInt()
            val pub  = Base64.getUrlDecoder().decode(payload.pk)
            val tok  = Base64.getUrlDecoder().decode(payload.tok)
            return TunnelClient(host, port, pub, tok, payload.name)
        }

        fun fromPeer(peer: Peer): TunnelClient {
            val pub = Base64.getUrlDecoder().decode(peer.x25519Pub)
            return TunnelClient(peer.host, peer.port, pub, null, peer.name)
        }
    }

    /**
     * Pair with the desktop: perform the Noise IK handshake including the
     * one-time token, then return the resulting [Peer] record.
     */
    suspend fun pair(): Peer = withContext(Dispatchers.IO) {
        Socket(host, port).use { sock ->
            sock.soTimeout = 10_000          // 10 s read timeout — prevents indefinite hangs
            val session = performHandshake(sock.getInputStream(), sock.getOutputStream())
            Peer(
                id           = Base64.getUrlEncoder().withoutPadding()
                                   .encodeToString(session.sessionId),
                name         = peerName,
                x25519Pub    = Base64.getUrlEncoder().withoutPadding()
                                   .encodeToString(session.peerStaticPub),
                host         = host,
                port         = port,
                addedAt      = System.currentTimeMillis(),
            )
        }
    }

    /** Connect and send the unlock command. Returns true on success. */
    suspend fun sendUnlockCommand(): Boolean = withContext(Dispatchers.IO) {
        Socket(host, port).use { sock ->
            sock.soTimeout = 10_000          // 10 s read timeout
            val session = performHandshake(sock.getInputStream(), sock.getOutputStream())

            val ts    = System.currentTimeMillis()
            // FIX #2: PROTOCOL.md requires the "sid" field — desktop uses it to correlate
            // the session and will reject commands that omit it.
            val sidB64 = Base64.getUrlEncoder().withoutPadding()
                             .encodeToString(session.sessionId)
            val cmd   = """{"cmd":"unlock","sid":"$sidB64","ts":$ts}"""

            writeFramed(sock.getOutputStream(), session.encryptAsInitiator(cmd.toByteArray()))

            val encResp  = readFramed(sock.getInputStream())
            val respJson = Json.parseToJsonElement(String(session.decryptAsInitiator(encResp)))
            (respJson as? JsonObject)?.get("ok")
                ?.let { it is JsonPrimitive && it.content == "true" }
                ?: false
        }
    }

    private fun performHandshake(inp: InputStream, out: OutputStream): TransportSession {
        val hs = NoiseHandshake(responderStaticPub, pairingToken)
        val (msg1, state) = hs.buildMsg1(System.currentTimeMillis())
        out.write(msg1)
        out.flush()

        val msg2 = ByteArray(64)
        readExact(inp, msg2)

        return hs.processMsg2(msg2, state)
    }

    // ── Framing helpers ───────────────────────────────────────────────────────

    private fun writeFramed(out: OutputStream, data: ByteArray) {
        out.write(data.size.toLittleEndian())
        out.write(data)
        out.flush()
    }

    private fun readFramed(inp: InputStream): ByteArray {
        val lenBytes = ByteArray(4)
        readExact(inp, lenBytes)
        val len = lenBytes.toLittleEndianInt()
        require(len in 1..65_535) { "Framed length out of range: $len" }
        return ByteArray(len).also { readExact(inp, it) }
    }

    private fun readExact(inp: InputStream, buf: ByteArray) {
        var offset = 0
        while (offset < buf.size) {
            val n = inp.read(buf, offset, buf.size - offset)
            if (n == -1) throw Exception("Unexpected end of stream at offset $offset")
            offset += n
        }
    }

    private fun Int.toLittleEndian(): ByteArray =
        byteArrayOf(toByte(), (this shr 8).toByte(), (this shr 16).toByte(), (this shr 24).toByte())

    private fun ByteArray.toLittleEndianInt(): Int =
        (this[0].toInt() and 0xFF) or
        ((this[1].toInt() and 0xFF) shl 8)  or
        ((this[2].toInt() and 0xFF) shl 16) or
        ((this[3].toInt() and 0xFF) shl 24)
}
