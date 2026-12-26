package app.videodownloader

import de.sciss.jump3r.mp3.*
import de.sciss.jump3r.mpg.Common
import de.sciss.jump3r.mpg.Interface
import de.sciss.jump3r.mpg.MPGLib
import java.io.IOException
import java.io.OutputStream

/** Streams 16-bit PCM into an MP3. Uses the LAME port's core, avoiding its desktop-only classes. */
class Mp3Encoder(sampleRate: Int, private val channels: Int, kbps: Int, private val out: OutputStream, independent: Boolean = false) : Mp3Piece {
    override fun write(pcm: ShortArray, frames: Int) = write(pcm, frames, channels)

    private val lame = Lame()
    private val flags: LameGlobalFlags
    private var left = IntArray(0)
    private var right = IntArray(0)
    private var mp3 = ByteArray(0)

    init {
        val gain = GainAnalysis(); val bits = BitStream(); val presets = Presets(); val qpvt = QuantizePVT()
        val quant = Quantize(); val vbr = VBRTag(); val ver = Version(); val id3 = ID3Tag()
        val res = Reservoir(); val tak = Takehiro(); val mpg = MPGLib(); val intf = Interface(); val common = Common()
        lame.setModules(gain, bits, presets, qpvt, quant, vbr, ver, id3, mpg)
        bits.setModules(gain, mpg, ver, vbr)
        id3.setModules(bits, ver)
        presets.setModules(lame)
        quant.setModules(bits, res, qpvt, tak)
        qpvt.setModules(tak, res, lame.enc.psy)
        res.setModules(bits)
        tak.setModules(qpvt)
        vbr.setModules(lame, bits, ver)
        mpg.setModules(intf, common)
        intf.setModules(vbr, common)
        flags = lame.lame_init()
        flags.num_channels = channels
        flags.in_samplerate = sampleRate
        flags.out_samplerate = sampleRate
        flags.mode = if (channels == 1) MPEGMode.MONO else MPEGMode.JOINT_STEREO
        flags.VBR = VbrMode.vbr_off
        flags.brate = kbps
        flags.quality = 7 // fast setting, for low-end processors
        flags.bWriteVbrTag = false
        flags.findReplayGain = false
        flags.disable_reservoir = independent // every frame can then stand on its own
        id3.id3tag_init(flags)
        flags.write_id3tag_automatic = false
        if (lame.lame_init_params(flags) < 0) throw IOException("MP3 is not possible for this sound format")
    }

    /** [pcm] is interleaved and may have more than two channels; only the first two are used. */
    fun write(pcm: ShortArray, frames: Int, stride: Int) {
        if (frames == 0) return
        if (left.size < frames) { left = IntArray(frames); right = IntArray(frames); mp3 = ByteArray(frames * 2 + 16384) }
        for (i in 0 until frames) {
            left[i] = pcm[i * stride].toInt() shl 16
            right[i] = if (channels > 1) pcm[i * stride + 1].toInt() shl 16 else left[i]
        }
        emit(lame.lame_encode_buffer_int(flags, left, right, frames, mp3, 0, mp3.size))
    }

    override fun finish() {
        if (mp3.size < 16384) mp3 = ByteArray(16384)
        emit(lame.lame_encode_flush(flags, mp3, 0, mp3.size))
        lame.lame_close(flags)
    }

    private fun emit(n: Int) {
        if (n < 0) throw IOException("MP3 conversion failed ($n)")
        out.write(mp3, 0, n)
    }
}
