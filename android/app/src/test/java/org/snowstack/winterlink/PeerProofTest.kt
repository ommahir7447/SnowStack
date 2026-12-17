package org.snowstack.winterlink

import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PeerProofTest {
    private fun key(curve: String = "secp256r1"): KeyPair =
        KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec(curve)) }
            .generateKeyPair()

    private val keyA = key()
    private val keyB = key()
    private val a = PeerProof("A", keyA)
    private val b = PeerProof("B", keyB)

    private fun id(key: KeyPair): String = MessageDigest.getInstance("SHA-256")
        .digest(key.public.encoded).joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun encode(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    private fun edit(wire: String, index: Int, value: String): String =
        wire.split('|').toMutableList().apply { this[index] = value }.joinToString("|")

    private fun tamper(wire: String, index: Int): String {
        val bytes = Base64.getUrlDecoder().decode(wire.split('|')[index])
        bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte()
        return edit(wire, index, encode(bytes))
    }

    private fun reject(receiver: PeerProof, wire: String) {
        val before = Triple(receiver.peerId, receiver.ready, receiver.tick())
        assertThrows(IllegalArgumentException::class.java) { receiver.accept(wire) }
        assertEquals(before, Triple(receiver.peerId, receiver.ready, receiver.tick()))
    }

    @Test fun identityRequiresSignatureAndReadinessRequiresReciprocalConfirmation() {
        val pa = a.accept(b.hello()).single()
        val pb = b.accept(a.hello()).single()
        assertNull(a.peerId)
        assertNull(b.peerId)
        assertFalse(a.ready)
        assertEquals(listOf(pa), a.tick())
        val ra = a.accept(pb).single()
        val rb = b.accept(pa).single()
        assertEquals(id(keyB), a.peerId)
        assertEquals(id(keyA), b.peerId)
        assertFalse(a.ready)
        assertFalse(b.ready)
        assertEquals(listOf(pa, ra), a.tick())
        assertTrue(a.accept(rb).isEmpty())
        assertTrue(b.accept(ra).isEmpty())
        assertTrue(a.ready && b.ready)
        assertTrue(a.tick().isEmpty() && b.tick().isEmpty())
        for (frame in listOf(a.hello(), b.hello(), pa, pb, ra, rb)) {
            assertTrue(frame.startsWith("WL2|") && frame.length <= 512)
        }
    }

    @Test fun lossReorderingAndDuplicatesConvergeWithoutPingPong() {
        // A's initial H and the first P are lost. B never sees a standalone H.
        assertEquals(listOf(b.hello()), b.tick())
        val pa = a.accept(b.tick().single()).single()
        assertEquals(pa, a.accept(b.hello()).single())
        val rb = b.accept(a.tick().single()).single()
        assertEquals(id(keyA), b.peerId)
        assertFalse(b.ready)
        // A receives R before the separate P. Lose A's response to R as well.
        val ra = a.accept(rb).single()
        assertTrue(a.ready)
        assertFalse(b.ready)
        assertTrue(a.tick().isEmpty())
        assertTrue(a.accept(rb).isEmpty())
        // B retries. A is done but must still answer B's duplicate proof.
        val retried = b.tick().flatMap { a.accept(it) }
        assertEquals(listOf(ra), retried)
        assertTrue(b.accept(retried.single()).isEmpty())
        assertTrue(b.ready)
        assertTrue(b.accept(ra).isEmpty())
        // Delayed initial frames produce at most P, R, then silence.
        val pb = b.accept(a.hello()).single()
        assertEquals(ra, a.accept(pb).single())
        assertEquals(rb, b.accept(pa).single())
        assertTrue(a.accept(rb).isEmpty())
        assertTrue(a.tick().isEmpty() && b.tick().isEmpty())
    }

    @Test fun replayFailsAcrossConnectionsButTheVerifiedIdIsStable() {
        val pa = a.accept(b.hello()).single()
        val pb = b.accept(a.hello()).single()
        val rb = b.accept(pa).single()
        a.accept(rb)
        val nextA = PeerProof("A", keyA)
        val nextB = PeerProof("B", keyB)
        assertNotEquals(a.hello(), nextA.hello())
        assertNotEquals(b.hello(), nextB.hello())
        reject(nextA, pb)
        reject(nextA, rb)
        // Replaying even the whole old exchange cannot answer a fresh challenge.
        val stale = PeerProof("A", keyA)
        stale.accept(b.hello())
        reject(stale, pb)
        reject(stale, rb)
        assertNull(stale.peerId)
        val proofB = nextB.accept(nextA.hello()).single()
        val readyA = nextA.accept(proofB).single()
        nextA.accept(nextB.accept(readyA).single())
        assertTrue(nextA.ready && nextB.ready)
        assertEquals(a.peerId, nextA.peerId)
        reject(nextA, b.hello())
        reject(nextA, rb)
    }

    @Test fun rejectWrongRoleReflectionsAndChangedPeers() {
        assertThrows(IllegalArgumentException::class.java) { PeerProof("C", keyA) }
        reject(a, a.hello())
        reject(a, PeerProof("B", keyA).hello())
        reject(a, edit(b.hello(), 2, "C"))
        reject(a, edit(b.hello(), 4, a.hello().split('|')[4]))
        val changed = PeerProof("B", key())
        val restarted = PeerProof("B", keyB)
        val pa = a.accept(b.hello()).single()
        reject(a, changed.hello())
        reject(a, restarted.hello())
        reject(a, changed.accept(a.hello()).single())
        reject(a, restarted.accept(a.hello()).single())
        a.accept(b.accept(pa).single())
        assertTrue(a.ready)
        reject(a, changed.hello())
        reject(a, restarted.hello())
        assertEquals(id(keyB), a.peerId)
    }

    @Test fun invalidKeyOrNoncanonicalEncodingNeverPinsAnIdentity() {
        val header = b.hello()
        val wrongCurve = key("secp384r1")
        assertThrows(IllegalArgumentException::class.java) { PeerProof("B", wrongCurve) }
        val invalidPoint = keyB.public.encoded.clone().apply { fill(0, size - 64) }
        val fields = header.split('|')
        for (bad in listOf(
            "", "WL2|", "x".repeat(513), header + "|", header + "\n", header + "=",
            edit(header, 0, "WL1"), edit(header, 1, "?"), edit(header, 1, "P"),
            edit(header, 3, fields[3] + "=="), edit(header, 3, "@%"),
            edit(header, 3, encode(wrongCurve.public.encoded)),
            edit(header, 3, encode(invalidPoint)), edit(header, 4, encode(ByteArray(31))),
            edit(header, 4, encode(ByteArray(33))), edit(header, 4, "")
        )) reject(a, bad)
        assertNull(a.peerId)
        assertTrue(a.accept(header).single().startsWith("WL2|P|"))
    }

    @Test fun tamperingNeverDowngradesOrPartiallyCommitsProof() {
        val pb = b.accept(a.hello()).single()
        val pa = a.accept(b.hello()).single()
        val rb = b.accept(pa).single()
        reject(a, tamper(pb, 5))
        reject(a, tamper(rb, 5))
        reject(a, tamper(rb, 6))
        reject(a, edit(rb, 6, pb.substringAfterLast('|')))
        reject(a, edit(pb, 5, "MAYCAQACAQA"))
        reject(a, pb + "|")
        reject(a, edit(pb, 1, "R"))
        reject(a, edit(rb, 1, "P"))
        assertNull(a.peerId)
        a.accept(pb)
        reject(a, tamper(pb, 5))
        reject(a, tamper(rb, 6))
        assertFalse(a.ready)
        a.accept(rb)
        reject(a, tamper(rb, 6))
        assertTrue(a.ready)
    }

    @Test fun proofBindsBothKeysRolesAndBothChallengesInOrder() {
        val offerA = a.hello()
        val offerB = b.hello()
        val proof = b.accept(offerA).single()
        val signature = Base64.getUrlDecoder().decode(proof.substringAfterLast('|'))
        fun checkTranscript(text: String) = Signature.getInstance("SHA256withECDSA").run {
            initVerify(keyB.public)
            update(text.toByteArray(Charsets.US_ASCII))
            verify(signature)
        }
        assertTrue(checkTranscript("WL2|P|$offerB|$offerA"))
        assertFalse(checkTranscript("WL2|P|$offerA|$offerB"))
        for (i in 2..4) {
            val altA = if (i == 2) edit(offerA, 2, "B") else tamper(offerA, i)
            val altB = if (i == 2) edit(offerB, 2, "A") else tamper(offerB, i)
            assertFalse(checkTranscript("WL2|P|$altB|$offerA"))
            assertFalse(checkTranscript("WL2|P|$offerB|$altA"))
        }
        reject(a, tamper(proof, 4))
        reject(a, edit(proof, 3, encode(key().public.encoded)))
        assertNull(a.peerId)
    }
}
