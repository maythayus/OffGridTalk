package fr.maythayus.horsreseau

import fr.maythayus.horsreseau.ble.Link
import fr.maythayus.horsreseau.crypto.HandshakeInitiator
import fr.maythayus.horsreseau.crypto.HandshakeResponder
import fr.maythayus.horsreseau.crypto.Identity
import fr.maythayus.horsreseau.crypto.Protocol
import fr.maythayus.horsreseau.crypto.SecureChannel
import fr.maythayus.horsreseau.link.Fragmenter
import fr.maythayus.horsreseau.link.Reassembler

interface SessionListener {
    fun onSecured(session: Session)
    fun onText(session: Session, text: String)
    fun onError(session: Session, reason: String)
    fun onInfo(session: Session, text: String)
    fun onVoice(session: Session, packet: ByteArray)
    fun onVoiceEnd(session: Session)
}

/** Une conversation chiffrée sur un lien Bluetooth. */
class Session(
    val link: Link,
    private val initiator: Boolean,
    private val identity: Identity,
    private val myName: String,
    private val listener: SessionListener,
) {
    companion object { private const val MAX_PENDING_CHUNKS = 12 }

    private val fragmenter = Fragmenter()
    private val reassembler = Reassembler()
    private var handshake: HandshakeInitiator? = null
    var channel: SecureChannel? = null
        private set
    var confirmed = false
        private set

    fun start() {
        if (initiator) {
            val hs = try {
                HandshakeInitiator(identity, myName)
            } catch (e: Exception) {
                listener.onError(this, e.message ?: e.toString())
                link.close()
                return
            }
            handshake = hs
            sendRaw(hs.hello)
            listener.onInfo(this, "Handshake sent (${hs.hello.size} bytes), waiting for the answer…")
        }
    }

    fun onChunk(chunk: ByteArray) {
        val before = reassembler.corrupted
        val msg = reassembler.accept(chunk)
        if (msg == null) {
            if (reassembler.corrupted > before) {
                listener.onError(
                    this,
                    "Bluetooth transfer error: a message arrived damaged and was dropped " +
                        "(or the other phone runs an older OffGrid Talk)",
                )
                // Pendant la poignée de main, un message perdu bloque tout : on raccroche pour rappeler proprement.
                if (channel == null) link.close()
            }
            return
        }
        try {
            when (msg[0]) {
                Protocol.HELLO_I -> if (!initiator && channel == null) {
                    listener.onInfo(this, "Handshake received (${msg.size} bytes), answering…")
                    val r = HandshakeResponder.respond(identity, myName, msg)
                    sendRaw(r.hello)
                    established(SecureChannel(r.keys))
                }
                Protocol.HELLO_R -> handshake?.takeIf { channel == null }?.let { hs ->
                    listener.onInfo(this, "Answer received (${msg.size} bytes), confirming…")
                    established(SecureChannel(hs.finish(msg)))
                    handshake = null
                }
                Protocol.DATA -> {
                    val plain = channel?.open(msg) ?: return listener.onError(this, "unreadable or tampered message, ignored")
                    when (plain.firstOrNull()) {
                        Protocol.INNER_CONFIRM -> if (!confirmed) { confirmed = true; listener.onSecured(this) }
                        Protocol.INNER_TEXT -> listener.onText(this, String(plain, 1, plain.size - 1, Charsets.UTF_8))
                        Protocol.INNER_VOICE -> listener.onVoice(this, plain.copyOfRange(1, plain.size))
                        Protocol.INNER_VOICE_END -> listener.onVoiceEnd(this)
                    }
                }
            }
        } catch (e: Exception) {
            listener.onError(this, e.message ?: e.toString())
            if (channel == null) link.close()
        }
    }

    private fun established(ch: SecureChannel) {
        channel = ch
        sendSealed(byteArrayOf(Protocol.INNER_CONFIRM))
    }

    fun sendText(text: String): Boolean {
        if (!confirmed) return false
        sendSealed(byteArrayOf(Protocol.INNER_TEXT) + text.toByteArray(Charsets.UTF_8))
        return true
    }

    /** Renvoie false si le lien est saturé : le paquet est jeté pour ne pas accumuler de retard. */
    fun sendVoice(packet: ByteArray): Boolean {
        if (!confirmed) return false
        if (link.pending > MAX_PENDING_CHUNKS) { droppedVoice++; return false }
        sendSealed(byteArrayOf(Protocol.INNER_VOICE) + packet)
        return true
    }

    fun endVoice() {
        if (confirmed) sendSealed(byteArrayOf(Protocol.INNER_VOICE_END))
    }

    /** Nombre de paquets voix jetés faute de débit (indique qu'on est trop loin ou trop lent). */
    var droppedVoice = 0
        private set

    private fun sendSealed(plain: ByteArray) {
        val ch = channel ?: return
        sendRaw(ch.seal(plain))
    }

    private fun sendRaw(msg: ByteArray) {
        fragmenter.split(msg, link.maxChunk).forEach(link::send)
    }
}
