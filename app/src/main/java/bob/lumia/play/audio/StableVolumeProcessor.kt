package bob.lumia.play.audio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.pow

/**
 * "Stable volume": channel-linked RMS leveller (slow, smooth gain toward a target loudness, partial strength,
 * gated so silence/noise is not pumped up) followed by a zero-latency peak limiter (instant attack, 100 ms release)
 * and a final clamp, so output never clips. Works for any channel count and sample rate, PCM 16-bit and float.
 * The DSP runs in Zig (liblumiadsp.so) when it loads, else in the identical Kotlin loop below.
 * It is always active in the sink and bypasses internally, so toggling it never reconfigures the AudioTrack.
 */
@UnstableApi
class StableVolumeProcessor : BaseAudioProcessor() {
    @Volatile var enabled = true
    /** Current leveller gain in dB, for the stats overlay. */
    val currentGainDb: Float get() {
        val g = state.get(S_GAIN) * state.get(S_LIM)
        return if (g.isFinite()) 20f * log10(maxOf(g, 1e-6f)) else 0f
    }

    /** NaN/Inf must never enter (or leave) the leveller: one NaN sample would poison the envelope forever. */
    private fun sanitize(v: Float): Float = if (v.isFinite()) v else 0f
    val usingZig: Boolean get() = ZigDsp.available

    private val state: FloatBuffer = ByteBuffer.allocateDirect(32 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
    private var work: FloatBuffer = ByteBuffer.allocateDirect(4096 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
    private var channels = 2

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT && inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        // channelCount 0 (or absurd) would divide by zero below; clamp to a sane range instead of
        // failing playback for a malformed format.
        channels = inputAudioFormat.channelCount.coerceIn(1, 64)
        initState(inputAudioFormat.sampleRate.toFloat())
        return inputAudioFormat
    }

    private fun coef(seconds: Float, fs: Float) = 1f - exp(-1f / (seconds * fs))

    private fun initState(fsIn: Float) {
        val fs = if (fsIn.isFinite() && fsIn >= 1000f) fsIn else 48000f
        for (i in 0 until 32) state.put(i, 0f)
        state.put(S_ENV, 0f); state.put(S_GAIN, 1f); state.put(S_TARGET, 1f); state.put(S_LIM, 1f); state.put(S_COUNT, 1f)
        state.put(5, coef(0.20f, fs))   // envelope attack
        state.put(6, coef(0.60f, fs))   // envelope release
        state.put(7, coef(0.08f, fs))   // gain going down (loud scene arrives)
        state.put(8, coef(1.50f, fs))   // gain going up (slow, no pumping)
        state.put(9, coef(0.10f, fs))   // limiter release
        state.put(10, -21f)             // target RMS, dBFS
        state.put(11, 0.75f)            // levelling strength (1 = full)
        state.put(12, 12f)              // max boost dB
        state.put(13, 12f)              // max cut dB
        state.put(14, -50f)             // gate: below this, no boost
        state.put(15, 0.944f)           // limiter ceiling (-0.5 dBFS)
        state.put(16, 1f)
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return
        val float = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
        val bps = if (float) 4 else 2
        val samples = remaining / bps
        val out = replaceOutputBuffer(remaining)
        if (!enabled) { out.put(inputBuffer); out.flip(); return }
        if (work.capacity() < samples) work = ByteBuffer.allocateDirect(samples * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        val w = work
        w.clear()
        val inb = inputBuffer.order(ByteOrder.nativeOrder())
        if (float) { for (i in 0 until samples) w.put(i, sanitize(inb.getFloat(inb.position() + i * 4))) }
        else { for (i in 0 until samples) w.put(i, inb.getShort(inb.position() + i * 2) / 32768f) }
        inputBuffer.position(inputBuffer.limit())
        // A previously poisoned state (NaN envelope/gain) resets instead of propagating forever.
        if (!state.get(S_ENV).isFinite() || !state.get(S_GAIN).isFinite() ||
            !state.get(S_TARGET).isFinite() || !state.get(S_LIM).isFinite()) {
            initState(maxOf(inputAudioFormat.sampleRate, 8000).toFloat())
        }
        val frames = if (channels > 0) samples / channels else 0
        // JNI bounds: the native side trusts frames * channels, so check it against the buffer here (and again in Zig)
        if (ZigDsp.available && channels in 1..64 && frames.toLong() * channels <= w.capacity() && state.capacity() >= 17) ZigDsp.nProcess(state, w, frames, channels)
        else processKotlin(w, frames, channels)
        if (float) { for (i in 0 until samples) out.putFloat(sanitize(w.get(i)).coerceIn(-1f, 1f)) }
        else { for (i in 0 until samples) out.putShort((sanitize(w.get(i)) * 32767f).toInt().coerceIn(-32768, 32767).toShort()) }
        out.flip()
    }

    /** Same algorithm as stablevol.zig. */
    private fun processKotlin(x: FloatBuffer, frames: Int, ch: Int) {
        if (ch <= 0 || frames <= 0) return
        val st = state
        var e = sanitize(st.get(S_ENV)); var g = sanitize(st.get(S_GAIN)); var gt = sanitize(st.get(S_TARGET))
        var lim = sanitize(st.get(S_LIM)); var cnt = sanitize(st.get(S_COUNT))
        if (g <= 0f) g = 1f; if (gt <= 0f) gt = 1f; if (lim <= 0f || lim > 1f) lim = 1f; if (e < 0f) e = 0f
        val aA = st.get(5); val aR = st.get(6); val gD = st.get(7); val gU = st.get(8); val lR = st.get(9); val ceil = st.get(15)
        val invCh = 1f / ch
        for (i in 0 until frames) {
            val b = i * ch
            var ms = 0f
            for (c in 0 until ch) { val v = sanitize(x.get(b + c)); x.put(b + c, v); ms += v * v }
            if (!ms.isFinite()) ms = 0f
            ms *= invCh
            e += (if (ms > e) aA else aR) * (ms - e)
            cnt -= 1f
            if (cnt <= 0f) {
                cnt = 32f
                val levelDb = 10f * log10(e + 1e-10f)
                var want = 0f
                if (levelDb > st.get(14)) want = ((st.get(10) - levelDb) * st.get(11)).coerceIn(-st.get(13), st.get(12))
                gt = 10f.pow(want / 20f)
            }
            g += (if (gt < g) gD else gU) * (gt - g)
            if (!e.isFinite()) e = 0f
            if (!g.isFinite() || g <= 0f) g = 1f
            if (!gt.isFinite() || gt <= 0f) gt = 1f
            var peak = 0f
            for (c in 0 until ch) { val a = abs(sanitize(x.get(b + c)) * g); if (a > peak) peak = a }
            if (peak > 0f && peak * lim > ceil) lim = ceil / peak else lim += (1f - lim) * lR
            if (!lim.isFinite() || lim <= 0f || lim > 1f) lim = 1f
            val k = g * lim
            for (c in 0 until ch) x.put(b + c, sanitize(x.get(b + c) * k).coerceIn(-1f, 1f))
        }
        st.put(S_ENV, e); st.put(S_GAIN, g); st.put(S_TARGET, gt); st.put(S_LIM, lim); st.put(S_COUNT, cnt)
    }

    override fun onReset() { initState(maxOf(inputAudioFormat.sampleRate, 8000).toFloat()) }

    private companion object { const val S_ENV = 0; const val S_GAIN = 1; const val S_TARGET = 2; const val S_LIM = 3; const val S_COUNT = 4 }
}
