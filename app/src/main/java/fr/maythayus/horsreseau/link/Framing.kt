package fr.maythayus.horsreseau.link

import java.security.SecureRandom
import java.util.zip.CRC32

/**
 * Le Bluetooth ne transporte que de petits paquets (20 à 512 octets selon le téléphone).
 * On découpe chaque message en morceaux : [id][index][total][données].
 *
 * Chaque message complet se termine par un CRC32 de 4 octets. Si des morceaux de deux messages
 * différents se mélangent (deux appels simultanés, paquet abîmé), le message est rejeté au lieu
 * d'être passé tel quel à la cryptographie.
 */
class Fragmenter(rnd: SecureRandom = SecureRandom()) {
    // Point de départ aléatoire : deux liens ouverts en même temps n'utilisent pas les mêmes ids.
    private var nextId = rnd.nextInt(256)

    fun split(message: ByteArray, maxChunk: Int): List<ByteArray> {
        val framed = message + crc(message)
        val room = maxChunk - HEADER
        require(room >= 1) { "packet too small" }
        val total = (framed.size + room - 1) / room
        require(total in 1..255) { "message too long for this link" }
        val id = (nextId++ and 0xff).toByte()
        return (0 until total).map { i ->
            val from = i * room
            val to = minOf(framed.size, from + room)
            byteArrayOf(id, i.toByte(), total.toByte()) + framed.copyOfRange(from, to)
        }
    }

    companion object {
        const val HEADER = 3
        const val CRC_LEN = 4

        fun crc(data: ByteArray): ByteArray {
            val v = CRC32().apply { update(data) }.value
            return byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
        }
    }
}

class Reassembler {
    private var id = -1
    private var total = 0
    private val parts = ArrayList<ByteArray>()

    /** Messages rejetés parce que leurs morceaux étaient incohérents ou abîmés. */
    var corrupted = 0
        private set

    /** Renvoie le message complet quand le dernier morceau arrive et que son CRC est bon, sinon null. */
    fun accept(chunk: ByteArray): ByteArray? {
        if (chunk.size < Fragmenter.HEADER) return null
        val cid = chunk[0].toInt() and 0xff
        val idx = chunk[1].toInt() and 0xff
        val tot = chunk[2].toInt() and 0xff
        if (idx == 0) {
            if (parts.isNotEmpty()) corrupted++ // un message précédent est resté incomplet
            id = cid; total = tot; parts.clear()
        } else if (cid != id || tot != total || idx != parts.size) {
            if (parts.isNotEmpty()) corrupted++
            id = -1; parts.clear(); return null
        }
        parts += chunk.copyOfRange(Fragmenter.HEADER, chunk.size)
        if (parts.size < total) return null
        val framed = parts.fold(ByteArray(0)) { acc, p -> acc + p }
        id = -1; parts.clear()
        if (framed.size < Fragmenter.CRC_LEN) { corrupted++; return null }
        val body = framed.copyOfRange(0, framed.size - Fragmenter.CRC_LEN)
        val crc = framed.copyOfRange(framed.size - Fragmenter.CRC_LEN, framed.size)
        if (!crc.contentEquals(Fragmenter.crc(body))) { corrupted++; return null }
        return body
    }
}
