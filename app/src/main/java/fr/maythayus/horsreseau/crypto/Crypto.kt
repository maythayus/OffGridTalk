package fr.maythayus.horsreseau.crypto

import org.bouncycastle.crypto.InvalidCipherTextException
import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.digests.SHA512Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMExtractor
import org.bouncycastle.pqc.crypto.mlkem.MLKEMGenerator
import org.bouncycastle.pqc.crypto.mlkem.MLKEMKeyGenerationParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMKeyPairGenerator
import org.bouncycastle.pqc.crypto.mlkem.MLKEMParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMPrivateKeyParameters
import org.bouncycastle.pqc.crypto.mlkem.MLKEMPublicKeyParameters
import java.io.ByteArrayOutputStream
import java.security.SecureRandom

/**
 * Protocole OffGrid Talk v1 : poignée de main hybride classique + post-quantique.
 *
 *  - X25519 (3 échanges Diffie-Hellman : éphémère/éphémère, statique/éphémère, éphémère/statique)
 *  - ML-KEM-1024 (FIPS 203, niveau de sécurité NIST le plus élevé, résiste à un ordinateur quantique)
 *  - HKDF-SHA-512 sur l'ensemble, salé par l'empreinte SHA-512 de toute la poignée de main
 *  - ChaCha20-Poly1305 (clé 256 bits) pour chaque message, compteur anti-rejeu
 *
 * Si l'un des deux mécanismes (X25519 ou ML-KEM) tient, la conversation reste secrète.
 */
object Protocol {
    /** v2 : chaque message porte un CRC32 (voir Framing.kt), incompatible avec v1. */
    const val VERSION: Byte = 2
    const val HELLO_I: Byte = 0x01
    const val HELLO_R: Byte = 0x02
    const val DATA: Byte = 0x03

    const val INNER_CONFIRM: Byte = 0x01
    const val INNER_TEXT: Byte = 0x02
    const val INNER_VOICE: Byte = 0x03
    const val INNER_VOICE_END: Byte = 0x04

    const val X25519_LEN = 32
    val KEM_PARAMS: MLKEMParameters = MLKEMParameters.ml_kem_1024
    const val KEM_PUB_LEN = 1568
    const val KEM_CT_LEN = 1568
    const val MAX_NAME = 32

    internal val INFO = "HorsReseau v1 X25519+MLKEM1024 ChaCha20Poly1305".toByteArray()
    internal val CONFIRM = "hors-reseau-confirm".toByteArray()
}

class ProtocolException(msg: String) : Exception(msg)

/** Identité long terme de l'appareil (clé X25519 statique). */
class Identity(privateKey: ByteArray) {
    internal val priv = X25519PrivateKeyParameters(privateKey, 0)
    val privateKey: ByteArray get() = priv.encoded
    val publicKey: ByteArray = priv.generatePublicKey().encoded

    companion object {
        fun generate(rnd: SecureRandom = SecureRandom()) = Identity(X25519PrivateKeyParameters(rnd).encoded)
    }
}

class SessionKeys(
    internal val sendKey: ByteArray,
    internal val recvKey: ByteArray,
    val peerPublicKey: ByteArray,
    val peerName: String,
    /** 30 chiffres à comparer de vive voix : s'ils sont identiques, personne ne s'est intercalé. */
    val safetyCode: String,
)

internal object Prim {
    fun dh(priv: X25519PrivateKeyParameters, pub: ByteArray): ByteArray {
        val out = ByteArray(32)
        X25519Agreement().apply { init(priv) }.calculateAgreement(X25519PublicKeyParameters(pub, 0), out, 0)
        if (out.all { it == 0.toByte() }) throw ProtocolException("invalid public key")
        return out
    }

    fun sha512(vararg parts: ByteArray): ByteArray {
        val d = SHA512Digest()
        parts.forEach { d.update(it, 0, it.size) }
        return ByteArray(64).also { d.doFinal(it, 0) }
    }

    fun hkdf(ikm: ByteArray, salt: ByteArray, len: Int): ByteArray {
        val g = HKDFBytesGenerator(SHA512Digest())
        g.init(HKDFParameters(ikm, salt, Protocol.INFO))
        return ByteArray(len).also { g.generateBytes(it, 0, len) }
    }

    fun safetyCode(a: ByteArray, b: ByteArray): String {
        val (lo, hi) = if (compare(a, b) <= 0) a to b else b to a
        val h = sha512("safety".toByteArray(), lo, hi)
        return (0 until 6).joinToString(" ") { i ->
            var v = 0L
            for (j in 0 until 5) v = (v shl 8) or (h[i * 5 + j].toLong() and 0xff)
            "%05d".format(v % 100000)
        }
    }

    private fun compare(a: ByteArray, b: ByteArray): Int {
        for (i in a.indices) {
            val c = (a[i].toInt() and 0xff) - (b[i].toInt() and 0xff)
            if (c != 0) return c
        }
        return 0
    }

    fun encodeName(name: String): ByteArray {
        val bytes = name.toByteArray(Charsets.UTF_8)
        return if (bytes.size <= Protocol.MAX_NAME) bytes else bytes.copyOf(Protocol.MAX_NAME)
    }

    fun decodeName(bytes: ByteArray): String = String(bytes, Charsets.UTF_8).take(Protocol.MAX_NAME)

    /**
     * Génère une paire ML-KEM et vérifie qu'elle fonctionne sur CE téléphone (encapsulation puis
     * décapsulation avec soi-même) avant de l'envoyer. Une clé abîmée par le téléphone lui-même
     * est ainsi détectée ici, avec un message clair, plutôt que chez l'autre.
     */
    fun selfTestedKemKeyPair(rnd: SecureRandom): Pair<MLKEMPrivateKeyParameters, ByteArray> {
        repeat(3) {
            val kp = MLKEMKeyPairGenerator().apply { init(MLKEMKeyGenerationParameters(rnd, Protocol.KEM_PARAMS)) }
                .generateKeyPair()
            val priv = kp.private as MLKEMPrivateKeyParameters
            val pub = (kp.public as MLKEMPublicKeyParameters).encoded
            val ok = runCatching {
                val enc = MLKEMGenerator(rnd).generateEncapsulated(MLKEMPublicKeyParameters(Protocol.KEM_PARAMS, pub))
                MLKEMExtractor(priv).extractSecret(enc.encapsulation).contentEquals(enc.secret)
            }.getOrDefault(false)
            if (pub.size == Protocol.KEM_PUB_LEN && ok) return priv to pub
        }
        throw ProtocolException("ML-KEM self-test failed on this phone: please report your phone model")
    }

    fun concat(vararg parts: ByteArray): ByteArray =
        ByteArrayOutputStream().apply { parts.forEach { write(it) } }.toByteArray()
}

/** Côté qui lance la connexion. */
class HandshakeInitiator(
    private val identity: Identity,
    name: String,
    rnd: SecureRandom = SecureRandom(),
) {
    private val eph = X25519PrivateKeyParameters(rnd)
    private val kemPriv: MLKEMPrivateKeyParameters
    val hello: ByteArray

    init {
        val (priv, kemPub) = Prim.selfTestedKemKeyPair(rnd)
        kemPriv = priv
        hello = Prim.concat(
            byteArrayOf(Protocol.HELLO_I, Protocol.VERSION),
            identity.publicKey, eph.generatePublicKey().encoded, kemPub, Prim.encodeName(name),
        )
    }

    fun finish(helloR: ByteArray): SessionKeys {
        val fixed = 2 + 32 + 32 + Protocol.KEM_CT_LEN
        if (helloR.size !in fixed..fixed + Protocol.MAX_NAME || helloR[0] != Protocol.HELLO_R) throw ProtocolException("invalid response")
        if (helloR[1] != Protocol.VERSION) throw ProtocolException("incompatible version: update OffGrid Talk on both phones")
        var o = 2
        val sR = helloR.copyOfRange(o, o + 32); o += 32
        val eR = helloR.copyOfRange(o, o + 32); o += 32
        val ct = helloR.copyOfRange(o, o + Protocol.KEM_CT_LEN); o += Protocol.KEM_CT_LEN
        val name = Prim.decodeName(helloR.copyOfRange(o, helloR.size))

        val kemSecret = MLKEMExtractor(kemPriv).extractSecret(ct)
        val ikm = Prim.concat(
            Prim.dh(eph, eR),
            Prim.dh(identity.priv, eR),
            Prim.dh(eph, sR),
            kemSecret,
        )
        val okm = Prim.hkdf(ikm, Prim.sha512(hello, helloR), 64)
        return SessionKeys(
            sendKey = okm.copyOfRange(0, 32),
            recvKey = okm.copyOfRange(32, 64),
            peerPublicKey = sR,
            peerName = name,
            safetyCode = Prim.safetyCode(identity.publicKey, sR),
        )
    }
}

/** Côté qui reçoit la connexion. */
object HandshakeResponder {
    class Result(val hello: ByteArray, val keys: SessionKeys)

    fun respond(identity: Identity, name: String, helloI: ByteArray, rnd: SecureRandom = SecureRandom()): Result {
        val fixed = 2 + 32 + 32 + Protocol.KEM_PUB_LEN
        if (helloI.size !in fixed..fixed + Protocol.MAX_NAME || helloI[0] != Protocol.HELLO_I) throw ProtocolException("invalid opening message")
        if (helloI[1] != Protocol.VERSION) throw ProtocolException("incompatible version: update OffGrid Talk on both phones")
        var o = 2
        val sI = helloI.copyOfRange(o, o + 32); o += 32
        val eI = helloI.copyOfRange(o, o + 32); o += 32
        val kemPub = helloI.copyOfRange(o, o + Protocol.KEM_PUB_LEN); o += Protocol.KEM_PUB_LEN
        val peerName = Prim.decodeName(helloI.copyOfRange(o, helloI.size))

        val eph = X25519PrivateKeyParameters(rnd)
        val enc = try {
            MLKEMGenerator(rnd).generateEncapsulated(MLKEMPublicKeyParameters(Protocol.KEM_PARAMS, kemPub))
        } catch (e: Exception) {
            throw ProtocolException("the other phone's key arrived damaged (${e.message}); please call again")
        }
        val helloR = Prim.concat(
            byteArrayOf(Protocol.HELLO_R, Protocol.VERSION),
            identity.publicKey, eph.generatePublicKey().encoded, enc.encapsulation, Prim.encodeName(name),
        )
        val ikm = Prim.concat(
            Prim.dh(eph, eI),
            Prim.dh(eph, sI),
            Prim.dh(identity.priv, eI),
            enc.secret,
        )
        val okm = Prim.hkdf(ikm, Prim.sha512(helloI, helloR), 64)
        return Result(
            helloR,
            SessionKeys(
                sendKey = okm.copyOfRange(32, 64),
                recvKey = okm.copyOfRange(0, 32),
                peerPublicKey = sI,
                peerName = peerName,
                safetyCode = Prim.safetyCode(identity.publicKey, sI),
            ),
        )
    }
}

/** Chiffrement des messages une fois la poignée de main faite. */
class SecureChannel(val keys: SessionKeys) {
    private var sendCounter = 0L
    private var lastRecv = -1L

    fun seal(plain: ByteArray): ByteArray {
        val counter = sendCounter++
        val header = header(counter)
        val c = ChaCha20Poly1305().apply { init(true, AEADParameters(KeyParameter(keys.sendKey), 128, nonce(counter), header)) }
        val out = ByteArray(c.getOutputSize(plain.size))
        val n = c.processBytes(plain, 0, plain.size, out, 0)
        c.doFinal(out, n)
        return header + out
    }

    /** Renvoie null si le message est falsifié, rejoué ou mal formé. */
    fun open(msg: ByteArray): ByteArray? {
        if (msg.size < 9 + 16 || msg[0] != Protocol.DATA) return null
        var counter = 0L
        for (i in 1..8) counter = (counter shl 8) or (msg[i].toLong() and 0xff)
        if (counter <= lastRecv) return null
        val c = ChaCha20Poly1305().apply {
            init(false, AEADParameters(KeyParameter(keys.recvKey), 128, nonce(counter), msg.copyOfRange(0, 9)))
        }
        val out = ByteArray(c.getOutputSize(msg.size - 9))
        return try {
            val n = c.processBytes(msg, 9, msg.size - 9, out, 0)
            c.doFinal(out, n)
            lastRecv = counter
            out
        } catch (e: InvalidCipherTextException) {
            null
        }
    }

    private fun header(counter: Long) = ByteArray(9).also {
        it[0] = Protocol.DATA
        for (i in 0 until 8) it[1 + i] = (counter ushr (56 - 8 * i)).toByte()
    }

    private fun nonce(counter: Long) = ByteArray(12).also {
        for (i in 0 until 8) it[4 + i] = (counter ushr (56 - 8 * i)).toByte()
    }
}
