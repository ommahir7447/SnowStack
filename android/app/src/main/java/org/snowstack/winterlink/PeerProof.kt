package org.snowstack.winterlink

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/** Call off the UI thread. Never replace an unreadable identity behind the user's back. */
@Synchronized
fun loadPeerKey(): KeyPair {
    val alias = "org.snowstack.winterlink.peer.v2"
    val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    if (store.containsAlias(alias)) {
        val publicKey = checkNotNull(store.getCertificate(alias)).publicKey
        val privateKey = checkNotNull(store.getKey(alias, null) as? PrivateKey)
        return KeyPair(publicKey, privateKey)
    }
    val spec = KeyGenParameterSpec.Builder(
        alias, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY
    ).setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
        .setDigests(KeyProperties.DIGEST_SHA256)
        .build()
    return KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
        .apply { initialize(spec) }.generateKeyPair()
}

/**
 * One instance per confirmed Nearby connection. Serialize calls and send each returned
 * frame on that same connection. Keep handling controls after ready to repair a lost R.
 * The peer ID identifies a key, not a person. Keep checking Nearby's pairing digits.
 *
 * H = role | public key | fresh challenge. P signs both H frames, signer first.
 * R signs both complete P frames, signer first. It carries the sender's P as well,
 * so a reordered R can be verified without waiting for a separate P. All fields are
 * canonical, delimiter-free ASCII. Retries reuse the exact same signatures.
 */
class PeerProof(private val me: String, private val identity: KeyPair) {
    private val other = when (me) {
        "A" -> "B"
        "B" -> "A"
        else -> throw IllegalArgumentException("Unknown rider role")
    }
    private val publicKey = identity.public.encoded.also { requireP256Format(it) }
    private val challenge = encode(ByteArray(32).also { SecureRandom().nextBytes(it) })
    private val intro = "WL2|H|$me|${encode(publicKey)}|$challenge"
    private var theirIntro: String? = null
    private var theirKey: ECPublicKey? = null
    private var myProof: String? = null
    private var theirProof: String? = null
    private var myReady: String? = null
    private var theirReady: String? = null
    private var verifiedId: String? = null

    /** Available after proof of possession. Wait for ready before sending app data. */
    val peerId: String? get() = verifiedId
    val ready: Boolean get() = theirReady != null

    fun hello(): String = intro

    fun tick(): List<String> = when {
        ready -> emptyList()
        myProof == null -> listOf(intro)
        // Repeating P asks even a finished peer for its R. R never itself starts a loop.
        else -> listOfNotNull(myProof, myReady)
    }

    fun accept(wire: String): List<String> {
        require(wire.length in 1..512) { "Invalid control length" }
        if (wire == theirReady) return emptyList()
        if (wire == theirProof) return listOf(checkNotNull(myReady))
        if (wire == theirIntro) return listOf(checkNotNull(myProof))

        val parts = wire.split('|', limit = 8)
        require(parts.size in 5..7 && parts[0] == "WL2" && parts[2] == other)
        val kind = parts[1]
        require(when (kind) {
            "H" -> parts.size == 5
            "P" -> parts.size == 6
            "R" -> parts.size == 7
            else -> false
        }) { "Invalid control type or field count" }

        val fields = "$other|${parts[3]}|${parts[4]}"
        val offer = "WL2|H|$fields"
        require(theirIntro == null || theirIntro == offer) { "Peer changed during pairing" }
        val key = theirKey ?: run {
            require(parts[4] != challenge && decode(parts[4]).size == 32)
            val bytes = decode(parts[3])
            require(!bytes.contentEquals(publicKey)) { "Cannot pair with this installation" }
            readKey(bytes)
        }
        val proof = if (kind == "H") null else "WL2|P|$fields|${parts[5]}"
        if (proof != null) {
            require(theirProof == null || theirProof == proof) { "Peer proof changed" }
            if (theirProof == null) verify(key, "WL2|P|$offer|$intro", parts[5])
            if (kind == "R") {
                require(theirReady == null) { "Peer confirmation changed" }
                val sent = requireNotNull(myProof) { "Unexpected confirmation" }
                verify(key, "WL2|R|$proof|$sent", parts[6])
            }
        }

        // Commit only after verifying every signature in the received frame.
        val localFields = intro.removePrefix("WL2|H|")
        val sent = myProof ?: "WL2|P|$localFields|${sign("WL2|P|$intro|$offer")}"
        val reply = if (proof == null) null else myReady ?:
            "WL2|R|$localFields|${sent.substringAfterLast('|')}|${sign("WL2|R|$sent|$proof")}"
        val firstProof = theirProof == null
        theirIntro = offer
        theirKey = key
        myProof = sent
        if (proof == null) return listOf(sent)
        if (firstProof) verifiedId = fingerprint(key.encoded)
        theirProof = proof
        myReady = reply
        if (kind == "R") theirReady = wire
        return if (firstProof || kind == "P") listOf(checkNotNull(reply)) else emptyList()
    }

    private fun sign(transcript: String): String = Signature.getInstance("SHA256withECDSA").run {
        initSign(identity.private)
        update(transcript.toByteArray(Charsets.US_ASCII))
        encode(sign())
    }

    private fun verify(key: ECPublicKey, transcript: String, signature: String) {
        val bytes = decode(signature)
        requireDerSignature(bytes)
        val valid = try {
            Signature.getInstance("SHA256withECDSA").run {
                initVerify(key)
                update(transcript.toByteArray(Charsets.US_ASCII))
                verify(bytes)
            }
        } catch (e: GeneralSecurityException) {
            throw IllegalArgumentException("Malformed peer signature", e)
        }
        require(valid) { "Invalid peer signature" }
    }

    private companion object {
        // Require exactly two minimally encoded positive DER integers. Providers differ
        // in their handling of malformed lengths, zero scalars and trailing bytes.
        fun requireDerSignature(bytes: ByteArray) {
            require(bytes.size in 8..72 && bytes[0].toInt() == 0x30 && bytes[1].toInt() == bytes.size - 2)
            var offset = 2
            repeat(2) {
                require(offset + 2 < bytes.size && bytes[offset].toInt() == 2)
                val length = bytes[offset + 1].toInt()
                offset += 2
                require(length in 1..33 && offset + length <= bytes.size)
                val first = bytes[offset].toInt()
                require(first > 0 || (first == 0 && length > 1 && bytes[offset + 1] < 0))
                require(length < 33 || first == 0)
                offset += length
            }
            require(offset == bytes.size)
        }

        // Exact DER SubjectPublicKeyInfo header for id-ecPublicKey, prime256v1 and
        // an uncompressed point. Disallow alternative encodings of the same peer ID.
        val p256Header = Base64.getDecoder().decode("MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE")

        fun requireP256Format(bytes: ByteArray) {
            require(bytes.size == p256Header.size + 64 &&
                bytes.copyOfRange(0, p256Header.size).contentEquals(p256Header)) {
                "Expected a P-256 public key"
            }
        }

        fun readKey(bytes: ByteArray): ECPublicKey {
            requireP256Format(bytes)
            val key = try {
                KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(bytes)) as ECPublicKey
            } catch (e: GeneralSecurityException) {
                throw IllegalArgumentException("Malformed peer key", e)
            }
            require(key.encoded.contentEquals(bytes))
            // Some providers defer the point check until signature verification.
            val curve = key.params.curve
            val p = (curve.field as ECFieldFp).p
            val x = key.w.affineX
            val y = key.w.affineY
            require(x.signum() >= 0 && x < p && y.signum() >= 0 && y < p &&
                y.pow(2).mod(p) == (x.pow(3) + curve.a * x + curve.b).mod(p)) {
                "Invalid P-256 point"
            }
            return key
        }

        fun encode(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

        fun decode(text: String): ByteArray = Base64.getUrlDecoder().decode(text).also {
            require(encode(it) == text) { "Non-canonical encoding" }
        }

        fun fingerprint(bytes: ByteArray): String {
            val hex = "0123456789abcdef"
            return buildString(64) {
                for (b in MessageDigest.getInstance("SHA-256").digest(bytes)) {
                    append(hex[(b.toInt() ushr 4) and 15])
                    append(hex[b.toInt() and 15])
                }
            }
        }
    }
}
