package fr.maythayus.horsreseau.crypto

import fr.maythayus.horsreseau.link.Fragmenter
import fr.maythayus.horsreseau.link.Reassembler
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.random.Random

class CryptoTest {
    private fun handshake(): Pair<SecureChannel, SecureChannel> {
        val alice = Identity.generate()
        val bob = Identity.generate()
        val init = HandshakeInitiator(alice, "Alice")
        val resp = HandshakeResponder.respond(bob, "Bob", init.hello)
        val aliceKeys = init.finish(resp.hello)
        assertEquals("Bob", aliceKeys.peerName)
        assertEquals("Alice", resp.keys.peerName)
        assertEquals(aliceKeys.safetyCode, resp.keys.safetyCode)
        assertArrayEquals(bob.publicKey, aliceKeys.peerPublicKey)
        return SecureChannel(aliceKeys) to SecureChannel(resp.keys)
    }

    @Test fun lesDeuxCotesSeComprennent() {
        val (a, b) = handshake()
        val m = "Rendez-vous au col à 14h".toByteArray()
        assertArrayEquals(m, b.open(a.seal(m)))
        assertArrayEquals(m, a.open(b.seal(m)))
    }

    @Test fun messageFalsifieRejete() {
        val (a, b) = handshake()
        val c = a.seal("secret".toByteArray())
        c[c.size - 1] = (c[c.size - 1].toInt() xor 1).toByte()
        assertNull(b.open(c))
    }

    @Test fun rejeuRejete() {
        val (a, b) = handshake()
        val c = a.seal("une fois".toByteArray())
        b.open(c)
        assertNull(b.open(c))
    }

    @Test fun intrusAvecAutreIdentiteNePeutPasLire() {
        val alice = Identity.generate()
        val init = HandshakeInitiator(alice, "Alice")
        val resp = HandshakeResponder.respond(Identity.generate(), "Bob", init.hello)
        val keys = init.finish(resp.hello)
        // Un intrus qui rejoue la même ouverture avec sa propre clé obtient d'autres clés.
        val intrus = HandshakeResponder.respond(Identity.generate(), "Bob", init.hello)
        assertNull(SecureChannel(intrus.keys).open(SecureChannel(keys).seal("x".toByteArray())))
    }

    @Test fun decoupageEtReassemblage() {
        val f = Fragmenter()
        val r = Reassembler()
        for (mtu in listOf(20, 182, 509)) {
            val msg = Random.nextBytes(1700)
            var out: ByteArray? = null
            f.split(msg, mtu).forEach { out = r.accept(it) ?: out }
            assertArrayEquals(msg, out)
        }
    }
}

class VoicePacketTest {
    @Test fun emballageDesTrames() {
        val frames = List(10) { i -> Random.nextBytes(13 + i) }
        val out = fr.maythayus.horsreseau.voice.VoicePacket.unpack(fr.maythayus.horsreseau.voice.VoicePacket.pack(frames))
        assertEquals(frames.size, out.size)
        frames.zip(out).forEach { (a, b) -> assertArrayEquals(a, b) }
    }

    @Test fun paquetVoixChiffreDeBoutEnBout() {
        val init = HandshakeInitiator(Identity.generate(), "A")
        val resp = HandshakeResponder.respond(Identity.generate(), "B", init.hello)
        val a = SecureChannel(init.finish(resp.hello))
        val b = SecureChannel(resp.keys)
        val voice = byteArrayOf(Protocol.INNER_VOICE) + Random.nextBytes(330)
        assertArrayEquals(voice, b.open(a.seal(voice)))
    }
}
