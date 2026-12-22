package inc.`fun`.joyride.skydive

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.util.Log
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Full-duplex 16kHz PCM microphone capture + 24kHz PCM speech playback used by
 * WebSocket-based real-time video/voice models (Gemini Live & Qwen-Omni-Realtime).
 */
internal class LiveAudioIO(
    private val inputSampleRate: Int = 16_000,
    private val outputSampleRate: Int = 24_000,
    private val onMicChunk: (ByteArray) -> Unit,
) : AutoCloseable {
    private val running = AtomicBoolean(false)
    @Volatile private var muted = false
    private val playQueue = LinkedBlockingQueue<ByteArray>(256)
    @Volatile private var recorder: AudioRecord? = null
    @Volatile private var player: AudioTrack? = null
    @Volatile private var aec: AcousticEchoCanceler? = null
    @Volatile private var ns: NoiseSuppressor? = null
    private var captureThread: Thread? = null
    private var playbackThread: Thread? = null

    fun setMuted(value: Boolean) {
        muted = value
    }

    fun isMuted(): Boolean = muted

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (!running.compareAndSet(false, true)) return true
        val minIn = AudioRecord.getMinBufferSize(
            inputSampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(3200)
        val chunkBytes = (inputSampleRate / 10) * 2 // 100 ms of 16-bit mono PCM (3200 bytes @ 16kHz)

        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                inputSampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minIn * 2, chunkBytes * 4),
            )
        } catch (e: SecurityException) {
            Log.w("Joyride", "Microphone permission denied for live session", e)
            running.set(false)
            return false
        } catch (e: Exception) {
            Log.w("Joyride", "AudioRecord init failed: ${e.message}", e)
            running.set(false)
            return false
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            running.set(false)
            return false
        }
        recorder = rec
        val sessionId = rec.audioSessionId
        runCatching {
            if (AcousticEchoCanceler.isAvailable()) {
                aec = AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
            }
        }
        runCatching {
            if (NoiseSuppressor.isAvailable()) {
                ns = NoiseSuppressor.create(sessionId)?.apply { enabled = true }
            }
        }

        val minOut = AudioTrack.getMinBufferSize(
            outputSampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(4800)
        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(outputSampleRate)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(minOut * 2)
                .setSessionId(sessionId)
                .build()
        }.getOrNull()

        if (track == null || track.state != AudioTrack.STATE_INITIALIZED) {
            track?.release()
            close()
            return false
        }
        player = track
        track.play()
        rec.startRecording()

        captureThread = Thread({
            val buf = ByteArray(chunkBytes)
            while (running.get()) {
                val read = try {
                    rec.read(buf, 0, buf.size)
                } catch (_: Exception) {
                    break
                }
                if (read > 0 && running.get()) {
                    val outChunk = if (muted) ByteArray(read) else buf.copyOf(read)
                    runCatching { onMicChunk(outChunk) }
                }
            }
        }, "Joyride-LiveMic").apply {
            isDaemon = true
            start()
        }

        playbackThread = Thread({
            while (running.get()) {
                val pcm = try {
                    playQueue.poll(120, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    break
                } ?: continue
                if (!running.get()) break
                runCatching { track.write(pcm, 0, pcm.size) }
            }
        }, "Joyride-LiveSpeaker").apply {
            isDaemon = true
            start()
        }
        return true
    }

    fun enqueuePcm(pcm: ByteArray) {
        if (!running.get() || pcm.isEmpty()) return
        if (!playQueue.offer(pcm)) {
            playQueue.poll()
            playQueue.offer(pcm)
        }
    }

    /** Immediately clears buffered assistant audio when the user barges in. */
    fun flushPlayback() {
        playQueue.clear()
        runCatching {
            player?.let { t ->
                if (t.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    t.pause()
                    t.flush()
                    t.play()
                }
            }
        }
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) {
            // Still ensure partially initialized handles are cleaned up.
        }
        playQueue.clear()
        captureThread?.interrupt()
        playbackThread?.interrupt()
        runCatching { recorder?.stop() }
        runCatching { recorder?.release() }
        recorder = null
        runCatching { aec?.release() }
        aec = null
        runCatching { ns?.release() }
        ns = null
        runCatching { player?.pause() }
        runCatching { player?.flush() }
        runCatching { player?.stop() }
        runCatching { player?.release() }
        player = null
    }
}
