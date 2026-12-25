package de.zimmerkamera

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import org.webrtc.EglBase
import org.webrtc.GlRectDrawer
import org.webrtc.VideoFrame
import org.webrtc.VideoFrameDrawer
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Speichert Clips als MP4. Das Mikrofon läuft nur, solange micGate wahr ist (Ton-Hinweis sichtbar). */
class Recorder(private val ctx: Context, private val egl: EglBase.Context, private val micGate: () -> Boolean) {
    private val handler = Handler(HandlerThread("aufnahme").apply { start() }.looper)
    private var clip: Clip? = null
    private var audio = false
    private var rate = 3_000_000
    private var maxMs = 600_000L
    private var failedAt = 0L
    @Volatile private var want = false
    @Volatile private var busy = false
    @Volatile var recording = false; private set

    fun update(on: Boolean, withAudio: Boolean, bitrate: Int, clipMs: Long) {
        want = on
        handler.post {
            audio = withAudio; rate = bitrate; maxMs = clipMs
            val c = clip ?: return@post
            if (!on || c.audio != withAudio || System.currentTimeMillis() - c.startedAt > clipMs) end()
        }
    }

    fun onFrame(f: VideoFrame) {
        if (!want || busy) return
        busy = true
        f.retain()
        handler.post {
            try {
                if (want && System.currentTimeMillis() - failedAt > 5000) {
                    val w = f.rotatedWidth and 1.inv(); val h = f.rotatedHeight and 1.inv()
                    if (clip != null && (clip!!.w != w || clip!!.h != h)) end()
                    val c = clip ?: Clip(w, h, audio).also { clip = it; recording = true }
                    c.draw(f)
                }
            } catch (e: Exception) { Log.e("ZK", "Aufnahme", e); failedAt = System.currentTimeMillis(); end() }
            finally { f.release(); busy = false }
        }
    }

    private fun end() {
        val c = clip ?: return
        clip = null; recording = false
        try { c.finish() } catch (e: Exception) { Log.e("ZK", "Aufnahme beenden", e) }
    }

    fun dispose() { want = false; handler.post { end(); handler.looper.quitSafely() } }

    private inner class Clip(val w: Int, val h: Int, val audio: Boolean) {
        val startedAt = System.currentTimeMillis()
        private val base = System.nanoTime()
        private val tmp = File(dir(ctx), "laufend-$startedAt.tmp")
        private val muxer = MediaMuxer(tmp.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        private val video = MediaCodec.createEncoderByType("video/avc")
        private val gl: EglBase
        private val drawer = GlRectDrawer()
        private val frames = VideoFrameDrawer()
        private val info = MediaCodec.BufferInfo()
        private var videoTrack = -1
        private var audioTrack = -1
        private var started = false
        private var written = 0
        private val waiting = ArrayList<Triple<Boolean, ByteBuffer, MediaCodec.BufferInfo>>()
        @Volatile private var stopAudio = false
        private var mic: Thread? = null

        init {
            val fmt = MediaFormat.createVideoFormat("video/avc", w, h).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, rate)
                setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            }
            video.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            gl = EglBase.create(egl, EglBase.CONFIG_RECORDABLE)
            gl.createSurface(video.createInputSurface())
            gl.makeCurrent()
            video.start()
            if (audio) mic = Thread { runMic() }.apply { start() }
        }

        fun draw(f: VideoFrame) {
            gl.makeCurrent()
            frames.drawFrame(f, drawer, null, 0, 0, w, h)
            gl.swapBuffers(System.nanoTime() - base)
            drain(video, info, true, 0)
        }

        /** Liefert true, wenn der Encoder fertig ist. */
        private fun drain(codec: MediaCodec, info: MediaCodec.BufferInfo, isVideo: Boolean, waitUs: Long): Boolean {
            while (true) {
                val i = codec.dequeueOutputBuffer(info, waitUs)
                if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) addTrack(isVideo, codec.outputFormat)
                else if (i >= 0) {
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0) write(isVideo, codec.getOutputBuffer(i)!!, info)
                    codec.releaseOutputBuffer(i, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return true
                } else if (i == MediaCodec.INFO_TRY_AGAIN_LATER) return false
            }
        }

        @Synchronized private fun addTrack(isVideo: Boolean, f: MediaFormat) {
            if (started) return
            if (isVideo) videoTrack = muxer.addTrack(f) else audioTrack = muxer.addTrack(f)
            if (videoTrack >= 0 && (!audio || audioTrack >= 0 || stopAudio)) begin()
        }

        private fun begin() {
            muxer.start(); started = true
            waiting.sortBy { it.third.presentationTimeUs }
            waiting.forEach { (v, b, i) -> put(v, b, i) }
            waiting.clear()
        }

        @Synchronized private fun write(isVideo: Boolean, b: ByteBuffer, i: MediaCodec.BufferInfo) {
            if (started) { put(isVideo, b, i); return }
            if (waiting.size > 300) return
            b.position(i.offset); b.limit(i.offset + i.size)
            val copy = ByteBuffer.allocateDirect(i.size).put(b).also { it.flip() }
            waiting.add(Triple(isVideo, copy, MediaCodec.BufferInfo().apply { set(0, i.size, i.presentationTimeUs, i.flags) }))
        }

        private fun put(isVideo: Boolean, b: ByteBuffer, i: MediaCodec.BufferInfo) {
            val t = if (isVideo) videoTrack else audioTrack
            if (t < 0) return
            muxer.writeSampleData(t, b, i)
            if (isVideo) written++
        }

        @SuppressLint("MissingPermission")
        private fun runMic() {
            var rec: AudioRecord? = null
            var aac: MediaCodec? = null
            try {
                val hz = 44100
                val min = AudioRecord.getMinBufferSize(hz, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                val fmt = MediaFormat.createAudioFormat("audio/mp4a-latm", hz, 1).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, 96000)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
                }
                aac = MediaCodec.createEncoderByType("audio/mp4a-latm").apply { configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE); start() }
                if (!micGate()) return
                rec = AudioRecord(MediaRecorder.AudioSource.MIC, hz, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min * 4, 16384))
                rec.startRecording()
                val info = MediaCodec.BufferInfo()
                val pcm = ByteArray(2048)
                val first = (System.nanoTime() - base) / 1000
                var total = 0L
                while (!stopAudio && micGate()) {
                    val n = rec.read(pcm, 0, pcm.size)
                    if (n <= 0) break
                    val i = aac.dequeueInputBuffer(20000)
                    val at = first + total * 1_000_000 / (hz * 2)
                    total += n
                    if (i >= 0) { aac.getInputBuffer(i)!!.apply { clear(); put(pcm, 0, n) }; aac.queueInputBuffer(i, 0, n, at, 0) }
                    drain(aac, info, false, 0)
                }
            } catch (e: Exception) { Log.e("ZK", "Mikrofon", e) }
            finally {
                try { rec?.stop() } catch (_: Exception) {}
                rec?.release()
                try { aac?.stop() } catch (_: Exception) {}
                aac?.release()
                stopAudio = true
                synchronized(this) { if (!started && videoTrack >= 0) begin() }   // Clip läuft ohne Ton weiter
            }
        }

        fun finish() {
            stopAudio = true
            mic?.join(2000)
            var ok = false
            try {
                video.signalEndOfInputStream()
                val until = System.currentTimeMillis() + 2000
                while (!drain(video, info, true, 10000) && System.currentTimeMillis() < until) Unit
                synchronized(this) {
                    if (!started && videoTrack >= 0) begin()     // Ton kam nie an: Bild trotzdem retten
                    if (started) { muxer.stop(); ok = written > 0 }
                }
            } catch (e: Exception) { Log.e("ZK", "Clip abschließen", e) }
            finally {
                muxer.release()
                frames.release(); drawer.release(); gl.release()
                try { video.stop() } catch (_: Exception) {}
                video.release()
            }
            val name = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.GERMANY).format(Date(startedAt)) + (if (audioTrack >= 0) "_Ton" else "") + ".mp4"
            if (!ok || !tmp.renameTo(File(tmp.parentFile, name))) tmp.delete()
            prune(ctx)
        }
    }

    companion object {
        fun dir(ctx: Context): File = (ctx.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: File(ctx.filesDir, "Movies")).apply { mkdirs() }
        fun clips(ctx: Context) = dir(ctx).listFiles { f -> f.name.endsWith(".mp4") }.orEmpty().sortedBy { it.name }

        /** Älteste Videos löschen, wenn das Limit erreicht oder weniger als 1 GB frei ist. */
        fun prune(ctx: Context) {
            val limit = Prefs(ctx).maxGb * 1_000_000_000L
            val all = clips(ctx).toMutableList()
            var sum = all.sumOf { it.length() }
            while (all.size > 1 && (sum > limit || dir(ctx).usableSpace < 1_000_000_000L)) { val f = all.removeAt(0); sum -= f.length(); f.delete() }
        }
    }
}
