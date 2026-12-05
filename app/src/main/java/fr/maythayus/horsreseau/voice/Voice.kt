package fr.maythayus.horsreseau.voice

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaRecorder
import android.util.Log
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Voix talkie-walkie : micro 8 kHz → AMR-NB (le codec des appels GSM) → paquets de 200 ms.
 *
 * Pourquoi AMR-NB : son encodeur est présent sur TOUS les Android depuis la version 3,
 * sans bibliothèque native, et il descend à 4,75 kbit/s — assez peu pour passer
 * même en Bluetooth longue portée (Coded S8). Opus n'est encodable qu'à partir d'Android 10.
 */
object VoiceFormat {
    const val MIME = MediaFormat.MIMETYPE_AUDIO_AMR_NB
    const val RATE = 8000
    const val FRAME_MS = 20
    const val FRAME_BYTES = RATE / 1000 * FRAME_MS * 2 // 320 octets PCM 16 bits
    const val FRAMES_PER_PACKET = 10 // 200 ms

    /** 12,2 kbit/s (qualité GSM) ou 4,75 kbit/s (portée maximale). */
    fun bitrate(longRange: Boolean) = if (longRange) 4750 else 12200
}

/** Emballage des trames AMR : [longueur][trame][longueur][trame]… */
object VoicePacket {
    fun pack(frames: List<ByteArray>): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        frames.forEach { f ->
            require(f.size in 1..255)
            out.write(f.size); out.write(f)
        }
        return out.toByteArray()
    }

    fun unpack(packet: ByteArray): List<ByteArray> {
        val frames = ArrayList<ByteArray>()
        var o = 0
        while (o < packet.size) {
            val len = packet[o].toInt() and 0xff
            if (len == 0 || o + 1 + len > packet.size) break
            frames += packet.copyOfRange(o + 1, o + 1 + len)
            o += 1 + len
        }
        return frames
    }
}

/** Enregistre tant que le bouton est appuyé ; appelle [onPacket] toutes les 200 ms (depuis un fil secondaire). */
class VoiceRecorder(private val bitrate: Int, private val onPacket: (ByteArray) -> Unit) {
    @Volatile private var running = false
    private var thread: Thread? = null

    fun start() {
        if (running) return
        running = true
        thread = Thread(::loop, "voix-micro").apply { start() }
    }

    fun stop() {
        running = false
        thread?.join(500)
        thread = null
    }

    @SuppressLint("MissingPermission")
    private fun loop() {
        val minBuf = AudioRecord.getMinBufferSize(VoiceFormat.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION, VoiceFormat.RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minBuf, VoiceFormat.FRAME_BYTES * 10),
        )
        val enc = MediaCodec.createEncoderByType(VoiceFormat.MIME)
        try {
            enc.configure(
                MediaFormat.createAudioFormat(VoiceFormat.MIME, VoiceFormat.RATE, 1).apply {
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                },
                null, null, MediaCodec.CONFIGURE_FLAG_ENCODE,
            )
            enc.start()
            rec.startRecording()
            val pcm = ByteArray(VoiceFormat.FRAME_BYTES)
            val frames = ArrayList<ByteArray>()
            val info = MediaCodec.BufferInfo()
            var ptsUs = 0L
            while (running) {
                var read = 0
                while (read < pcm.size && running) {
                    val n = rec.read(pcm, read, pcm.size - read)
                    if (n <= 0) break
                    read += n
                }
                if (read < pcm.size) continue
                val inIdx = enc.dequeueInputBuffer(10_000)
                if (inIdx >= 0) {
                    enc.getInputBuffer(inIdx)!!.apply { clear(); put(pcm) }
                    enc.queueInputBuffer(inIdx, 0, pcm.size, ptsUs, 0)
                    ptsUs += VoiceFormat.FRAME_MS * 1000L
                }
                drain(enc, info, frames)
                if (frames.size >= VoiceFormat.FRAMES_PER_PACKET) {
                    onPacket(VoicePacket.pack(frames)); frames.clear()
                }
            }
            drain(enc, info, frames)
            if (frames.isNotEmpty()) onPacket(VoicePacket.pack(frames))
        } catch (e: Exception) {
            Log.e("HorsReseau", "micro", e)
        } finally {
            runCatching { rec.stop() }; rec.release()
            runCatching { enc.stop() }; enc.release()
        }
    }

    private fun drain(enc: MediaCodec, info: MediaCodec.BufferInfo, frames: MutableList<ByteArray>) {
        while (true) {
            val idx = enc.dequeueOutputBuffer(info, 0)
            if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) return
            if (idx < 0) continue // changement de format : on continue
            if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                val buf = enc.getOutputBuffer(idx)!!
                buf.position(info.offset); buf.limit(info.offset + info.size)
                frames += ByteArray(info.size).also { buf.get(it) }
            }
            enc.releaseOutputBuffer(idx, false)
        }
    }
}

/** Joue sur le haut-parleur les paquets reçus, dans l'ordre, sur un fil dédié. */
class VoicePlayer {
    private val queue = LinkedBlockingQueue<ByteArray>()
    @Volatile private var running = true
    private val thread = Thread(::loop, "voix-hp").apply { start() }

    fun play(packet: ByteArray) {
        // Plus d'une seconde de retard : on jette le plus vieux pour rester en direct.
        while (queue.size > 5) queue.poll()
        queue.offer(packet)
    }

    fun release() {
        running = false
        thread.interrupt()
    }

    private fun loop() {
        val minBuf = AudioTrack.getMinBufferSize(VoiceFormat.RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val track = AudioTrack(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
            AudioFormat.Builder()
                .setSampleRate(VoiceFormat.RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build(),
            maxOf(minBuf, VoiceFormat.FRAME_BYTES * 20),
            AudioTrack.MODE_STREAM,
            AudioManager.AUDIO_SESSION_ID_GENERATE,
        )
        val dec = MediaCodec.createDecoderByType(VoiceFormat.MIME)
        try {
            dec.configure(MediaFormat.createAudioFormat(VoiceFormat.MIME, VoiceFormat.RATE, 1), null, null, 0)
            dec.start()
            track.play()
            val info = MediaCodec.BufferInfo()
            var ptsUs = 0L
            while (running) {
                val packet = try { queue.poll(200, TimeUnit.MILLISECONDS) } catch (e: InterruptedException) { break } ?: continue
                for (frame in VoicePacket.unpack(packet)) {
                    val inIdx = dec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        dec.getInputBuffer(inIdx)!!.apply { clear(); put(frame) }
                        dec.queueInputBuffer(inIdx, 0, frame.size, ptsUs, 0)
                        ptsUs += VoiceFormat.FRAME_MS * 1000L
                    }
                    while (true) {
                        val outIdx = dec.dequeueOutputBuffer(info, 0)
                        if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) break
                        if (outIdx < 0) continue
                        if (info.size > 0) {
                            val buf = dec.getOutputBuffer(outIdx)!!
                            buf.position(info.offset); buf.limit(info.offset + info.size)
                            val pcm = ByteArray(info.size).also { buf.get(it) }
                            track.write(pcm, 0, pcm.size)
                        }
                        dec.releaseOutputBuffer(outIdx, false)
                    }
                }
            }
        } catch (e: Exception) {
            Log.e("HorsReseau", "haut-parleur", e)
        } finally {
            runCatching { track.stop() }; track.release()
            runCatching { dec.stop() }; dec.release()
        }
    }
}
