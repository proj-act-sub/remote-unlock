package com.remoteunlock.crypto

import org.bouncycastle.crypto.digests.Blake3Digest
import org.bouncycastle.crypto.params.Blake3Parameters
import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.security.Security
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.random.Random

/**
 * Noise_IK_25519_ChaChaPoly_BLAKE3 — Initiator (Android) side.
 *
 * The initiator's static keypair lives in AndroidKeyStore (see [KeyManager]).
 * Ephemeral keys are generated fresh per session using BouncyCastle X25519.
 */
class NoiseHandshake(
    /** Responder (desktop) X25519 static public key — from the QR code. */
    private val responderStaticPub: ByteArray,
    /** One-time pairing token — from the QR code. Null for unlock sessions. */
    private val pairingToken: ByteArray?,
) {
    companion object {
        private const val PROTOCOL_NAME = "Noise_IK_25519_ChaChaPoly_BLAKE3"
        private val PROLOGUE = "remoteunlock-v7".toByteArray()

        init {
            // Android ships a LIMITED "BC" provider stub that does NOT support ChaCha20-Poly1305.
            // The previous null-check always short-circuited because Android's stub is already
            // registered under the name "BC", so the full BouncyCastle was never installed and
            // every Cipher.getInstance("ChaCha20-Poly1305","BC") threw NoSuchAlgorithmException.
            //
            // Fix: check whether the registered "BC" is actually our full BouncyCastleProvider
            // instance.  If it isn't (Android stub case), remove it first then insert ours at
            // position 1 so it wins over any remaining providers.
            val existing = Security.getProvider(BouncyCastleProvider.PROVIDER_NAME)
            if (existing == null || existing !is BouncyCastleProvider) {
                Security.removeProvider(BouncyCastleProvider.PROVIDER_NAME)
                Security.insertProviderAt(BouncyCastleProvider(), 1)
            }
        }
    }

    // ── BLAKE3 helpers ────────────────────────────────────────────────────────

    private fun blake3Hash(data: ByteArray): ByteArray {
        val d = Blake3Digest()
        d.update(data, 0, data.size)
        val out = ByteArray(32)
        d.doFinal(out, 0)
        return out
    }

    private fun blake3Keyed(key: ByteArray, data: ByteArray): ByteArray {
        val d = Blake3Digest()
        d.init(Blake3Parameters.key(key))
        d.update(data, 0, data.size)
        val out = ByteArray(32)
        d.doFinal(out, 0)
        return out
    }

    private fun mixHash(h: ByteArray, data: ByteArray): ByteArray {
        val d = Blake3Digest()
        d.update(h, 0, h.size)
        d.update(data, 0, data.size)
        val out = ByteArray(32)
        d.doFinal(out, 0)
        return out
    }

    private fun hkdf2(ck: ByteArray, ikm: ByteArray): Pair<ByteArray, ByteArray> {
        val tmp = blake3Keyed(ck, ikm)
        val ck2 = blake3Keyed(tmp, byteArrayOf(0x01))
        val k   = blake3Keyed(tmp, ck2 + byteArrayOf(0x02))
        return Pair(ck2, k)
    }

    // ── AEAD: ChaCha20-Poly1305 via BouncyCastle ─────────────────────────────

    private fun chachaPolyEncrypt(key: ByteArray, nonce: Long, ad: ByteArray, plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("ChaCha20-Poly1305", "BC")
        val nonceBytes = ByteArray(12).also { System.arraycopy(nonce.toLittleEndian(), 0, it, 4, 8) }
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "ChaCha20"), IvParameterSpec(nonceBytes))
        if (ad.isNotEmpty()) cipher.updateAAD(ad)
        return cipher.doFinal(plaintext)
    }

    private fun chachaPolyDecrypt(key: ByteArray, nonce: Long, ad: ByteArray, ciphertext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("ChaCha20-Poly1305", "BC")
        val nonceBytes = ByteArray(12).also { System.arraycopy(nonce.toLittleEndian(), 0, it, 4, 8) }
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "ChaCha20"), IvParameterSpec(nonceBytes))
        if (ad.isNotEmpty()) cipher.updateAAD(ad)
        return cipher.doFinal(ciphertext)
    }

    private fun Long.toLittleEndian(): ByteArray {
        val b = ByteArray(8); var v = this
        for (i in 0..7) { b[i] = (v and 0xFF).toByte(); v = v ushr 8 }
        return b
    }

    // ── X25519 ephemeral DH (BouncyCastle) ───────────────────────────────────

    data class EphemeralKeypair(val priv: ByteArray, val pub: ByteArray)

    private fun generateEphemeral(): EphemeralKeypair {
        val privBytes = Random.nextBytes(32)
        val privParam = X25519PrivateKeyParameters(privBytes, 0)
        return EphemeralKeypair(privParam.encoded, privParam.generatePublicKey().encoded)
    }

    private fun dhEphemeral(privBytes: ByteArray, remotePub: ByteArray): ByteArray {
        val agreement = X25519Agreement()
        agreement.init(X25519PrivateKeyParameters(privBytes, 0))
        return ByteArray(32).also {
            agreement.calculateAgreement(X25519PublicKeyParameters(remotePub, 0), it, 0)
        }
    }

    // ── Handshake ─────────────────────────────────────────────────────────────

    /**
     * Intermediate handshake state held between [buildMsg1] and [processMsg2].
     */
    data class IntermediateState(
        val ck: ByteArray,
        val hState: ByteArray,
        val ephPub: ByteArray,
        val ephPriv: ByteArray,
    )

    /**
     * Build msg1 and return the intermediate state needed to process msg2.
     * Returns: (msg1_bytes, IntermediateState)
     */
    fun buildMsg1(timestamp: Long): Pair<ByteArray, IntermediateState> {
        // ── Initialize ────────────────────────────────────────────────────────
        val hInit = blake3Hash(PROTOCOL_NAME.toByteArray())
        var ck = hInit.copyOf()
        var h  = mixHash(hInit, PROLOGUE)
        // Pre-message: responder static pubkey
        h = mixHash(h, responderStaticPub)

        // ── Ephemeral keypair ─────────────────────────────────────────────────
        val eph = generateEphemeral()
        h = mixHash(h, eph.pub)

        // es: DH(e_priv, rs)
        val es = dhEphemeral(eph.priv, responderStaticPub)
        val (ck1, kEs) = hkdf2(ck, es)
        ck = ck1

        // Encrypt our static pubkey
        val ourStaticPub = KeyManager.getPublicKeyBytes()
        val encS = chachaPolyEncrypt(kEs, 0L, h, ourStaticPub)
        h = mixHash(h, encS)

        // ss: DH(s_priv, rs) — via AndroidKeyStore
        val jceRsPub = bouncyCastlePubToJce(responderStaticPub)
        val ss = KeyManager.dh(jceRsPub)
        val (ck2, kSs) = hkdf2(ck, ss)
        ck = ck2

        // Payload: token (32 B) + timestamp (8 B)
        val tokenBytes  = pairingToken ?: ByteArray(32) // zeros for unlock flow
        val payload     = tokenBytes + timestamp.toLittleEndian()
        val encPayload  = chachaPolyEncrypt(kSs, 0L, h, payload)
        h = mixHash(h, encPayload)

        val msg1 = eph.pub + encS + encPayload
        return Pair(msg1, IntermediateState(ck, h, eph.pub, eph.priv))
    }

    /**
     * Process msg2 from the responder, complete the handshake,
     * and return the resulting [TransportSession].
     */
    fun processMsg2(msg2: ByteArray, state: IntermediateState): TransportSession {
        if (msg2.size != 64) throw Exception("msg2 length mismatch: expected 64, got ${msg2.size}")

        val eRPub   = msg2.sliceArray(0..31)
        val encResp = msg2.sliceArray(32..63)

        var ck = state.ck
        var h  = mixHash(state.hState, eRPub)

        // ee: DH(e_priv_i, e_r_pub)
        val ee = dhEphemeral(state.ephPriv, eRPub)
        val (ck1, _) = hkdf2(ck, ee)
        ck = ck1

        // se: DH(s_priv_i, e_r_pub) — via AndroidKeyStore
        val se = KeyManager.dh(bouncyCastlePubToJce(eRPub))
        val (ck2, _) = hkdf2(ck, se)
        ck = ck2

        val (ck3, kFinal) = hkdf2(ck, ByteArray(0))
        ck = ck3

        // Decrypt msg2 payload → 16-byte session id
        val sessionId = chachaPolyDecrypt(kFinal, 0L, h, encResp).sliceArray(0..15)

        // Derive transport keys: initiator-send / responder-send
        val (kInitSend, kRespSend) = hkdf2(ck, ByteArray(0))

        return TransportSession(
            kInitSend     = kInitSend,
            kRespSend     = kRespSend,
            sessionId     = sessionId,
            peerStaticPub = responderStaticPub,
        )
    }

    /**
     * Wrap a raw 32-byte X25519 public key in SubjectPublicKeyInfo DER encoding
     * so it can be used with Android's JCE KeyAgreement via AndroidKeyStore.
     * OID for X25519: 1.3.101.110
     */
    private fun bouncyCastlePubToJce(rawX25519Pub: ByteArray): java.security.PublicKey {
        val header = byteArrayOf(
            0x30, 0x2a,              // SEQUENCE (42 bytes)
            0x30, 0x05,              // SEQUENCE (5 bytes)
            0x06, 0x03, 0x2b, 0x65, 0x6e, // OID X25519
            0x03, 0x21, 0x00         // BIT STRING, 33 bytes, 0 unused bits
        )
        val spec = java.security.spec.X509EncodedKeySpec(header + rawX25519Pub)
        return java.security.KeyFactory.getInstance("XDH").generatePublic(spec)
    }
}

/** Symmetric transport keys for the post-handshake phase. */
data class TransportSession(
    val kInitSend: ByteArray,  // initiator → responder
    val kRespSend: ByteArray,  // responder → initiator
    val sessionId: ByteArray,
    val peerStaticPub: ByteArray,
) {
    private var nSend = 0L
    private var nRecv = 0L

    fun encryptAsInitiator(plaintext: ByteArray): ByteArray =
        chachaPolyEncrypt(kInitSend, nSend++, plaintext)

    fun decryptAsInitiator(ciphertext: ByteArray): ByteArray =
        chachaPolyDecrypt(kRespSend, nRecv++, ciphertext)

    private fun Long.toLittleEndian(): ByteArray {
        val b = ByteArray(8); var v = this
        for (i in 0..7) { b[i] = (v and 0xFF).toByte(); v = v ushr 8 }
        return b
    }

    private fun chachaPolyEncrypt(key: ByteArray, nonce: Long, pt: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("ChaCha20-Poly1305", "BC")
        val nb = ByteArray(12).also { System.arraycopy(nonce.toLittleEndian(), 0, it, 4, 8) }
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "ChaCha20"), IvParameterSpec(nb))
        return cipher.doFinal(pt)
    }

    private fun chachaPolyDecrypt(key: ByteArray, nonce: Long, ct: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("ChaCha20-Poly1305", "BC")
        val nb = ByteArray(12).also { System.arraycopy(nonce.toLittleEndian(), 0, it, 4, 8) }
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "ChaCha20"), IvParameterSpec(nb))
        return cipher.doFinal(ct)
    }
}
