package fr.maythayus.horsreseau.link

/**
 * Le Bluetooth ne transporte que de petits paquets (20 à 512 octets selon le téléphone).
 * On découpe chaque message en morceaux : [id][index][total][données].
 */
class Fragmenter {
    private var nextId = 0

    fun split(message: ByteArray, maxChunk: Int): List<ByteArray> {
        val room = maxChunk - HEADER
        require(room >= 1) { "paquet trop petit" }
        val total = (message.size + room - 1) / room
        require(total in 1..255) { "message trop long pour ce lien" }
        val id = (nextId++ and 0xff).toByte()
        return (0 until total).map { i ->
            val from = i * room
            val to = minOf(message.size, from + room)
            byteArrayOf(id, i.toByte(), total.toByte()) + message.copyOfRange(from, to)
        }
    }

    companion object { const val HEADER = 3 }
}

class Reassembler {
    private var id = -1
    private var total = 0
    private val parts = ArrayList<ByteArray>()

    /** Renvoie le message complet quand le dernier morceau arrive, sinon null. */
    fun accept(chunk: ByteArray): ByteArray? {
        if (chunk.size < Fragmenter.HEADER) return null
        val cid = chunk[0].toInt() and 0xff
        val idx = chunk[1].toInt() and 0xff
        val tot = chunk[2].toInt() and 0xff
        if (idx == 0) {
            id = cid; total = tot; parts.clear()
        } else if (cid != id || tot != total || idx != parts.size) {
            id = -1; parts.clear(); return null
        }
        parts += chunk.copyOfRange(Fragmenter.HEADER, chunk.size)
        if (parts.size < total) return null
        val out = parts.fold(ByteArray(0)) { acc, p -> acc + p }
        id = -1; parts.clear()
        return out
    }
}
