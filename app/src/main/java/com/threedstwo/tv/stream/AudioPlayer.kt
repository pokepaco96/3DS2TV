package com.threedstwo.tv.stream

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.Process
import com.threedstwo.tv.AppLog
import com.threedstwo.tv.core.ntr.AudioBufferSize
import com.threedstwo.tv.core.ntr.NtrConstants

/**
 * Plays NTR-HR DSP audio (PCM16 stereo @ 32728 Hz) with bounded latency and zero blocking on the
 * network receive thread.
 *
 * Incoming frames are copied into a tiny preallocated circular buffer (nanoseconds, zero GC) and
 * drained by a dedicated urgent-audio thread. If the AudioTrack dies (e.g. HDMI/Bluetooth route
 * change) it automatically recreates itself without stalling video.
 */
class AudioPlayer(@Volatile var maxLatencyMs: Int = 110, private val primeMs: Int = 30) {
    private val queueLock = Object()
    private val ring = ByteArray(QUEUE_CAPACITY * NtrConstants.AUDIO_FRAME_BYTES)
    private var readPos = 0
    private var writePos = 0
    private var queuedCount = 0

    @Volatile private var running = false
    @Volatile private var volume = 1f
    @Volatile private var volumeDirty = false
    private var thread: Thread? = null

    @Volatile var droppedFrames = 0L
        private set
    @Volatile var playedFrames = 0L
        private set
    @Volatile var error: String? = null
        private set

    private val samplesPerMs = NtrConstants.AUDIO_SAMPLE_RATE / 1000.0
    private val maxQueuedFrames get() = (maxLatencyMs / 5).coerceIn(8, QUEUE_CAPACITY)

    val isActive: Boolean get() = running && error == null

    fun start(initialVolume: Float) {
        synchronized(queueLock) {
            volume = initialVolume.coerceIn(0f, 1f)
            volumeDirty = true
            if (running) {
                queueLock.notifyAll()
                return
            }
            readPos = 0
            writePos = 0
            queuedCount = 0
            error = null
            running = true
        }
        thread = Thread({ loop() }, "audio-player").apply {
            isDaemon = true
            start()
        }
    }

    fun setVolume(v: Float) {
        volume = v.coerceIn(0f, 1f)
        volumeDirty = true
    }

    /** Called on the UDP network thread: O(1) memory copy into the ring buffer, never blocks. */
    fun write(pcm: ByteArray, offset: Int, silenceFramesBefore: Int) {
        if (!running) return
        synchronized(queueLock) {
            if (!running) return
            val silenceCount = silenceFramesBefore.coerceIn(0, 6)
            repeat(silenceCount) { enqueueSilenceLocked() }
            enqueueLocked(pcm, offset)
            queueLock.notify()
        }
    }

    private fun enqueueSilenceLocked() {
        makeRoomLocked()
        val dst = writePos * NtrConstants.AUDIO_FRAME_BYTES
        java.util.Arrays.fill(ring, dst, dst + NtrConstants.AUDIO_FRAME_BYTES, 0.toByte())
        writePos = (writePos + 1) % QUEUE_CAPACITY
        queuedCount++
    }

    private fun enqueueLocked(pcm: ByteArray, offset: Int) {
        makeRoomLocked()
        val dst = writePos * NtrConstants.AUDIO_FRAME_BYTES
        System.arraycopy(pcm, offset, ring, dst, NtrConstants.AUDIO_FRAME_BYTES)
        writePos = (writePos + 1) % QUEUE_CAPACITY
        queuedCount++
    }

    private fun makeRoomLocked() {
        while (queuedCount >= maxQueuedFrames) {
            readPos = (readPos + 1) % QUEUE_CAPACITY
            queuedCount--
            droppedFrames++
        }
    }

    fun stop() {
        synchronized(queueLock) {
            if (!running) return
            running = false
            readPos = 0
            writePos = 0
            queuedCount = 0
            queueLock.notifyAll()
        }
        try {
            thread?.join(600)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        thread = null
    }

    private fun createTrack(): AudioTrack? = try {
        val minBuf = AudioTrack.getMinBufferSize(
            NtrConstants.AUDIO_SAMPLE_RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT,
        )
        val builder = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_GAME)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(NtrConstants.AUDIO_SAMPLE_RATE)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(AudioBufferSize.bytes(maxLatencyMs + 40, minBuf))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
        }
        builder.build().also {
            it.setVolume(volume)
            volumeDirty = false
            error = null
            AppLog.i("Audio: AudioTrack ${NtrConstants.AUDIO_SAMPLE_RATE} Hz listo")
        }
    } catch (e: Exception) {
        error = e.message ?: e.javaClass.simpleName
        AppLog.e("Audio: no se pudo crear AudioTrack", e)
        null
    }

    private fun releaseTrack(t: AudioTrack?) {
        t ?: return
        try {
            t.pause()
            t.flush()
            t.release()
        } catch (_: Exception) {
        }
    }

    private fun loop() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        } catch (_: Throwable) {
        }
        val frame = ByteArray(NtrConstants.AUDIO_FRAME_BYTES)
        var track: AudioTrack? = createTrack()
        var framesWritten = 0L
        var playing = false
        var lastRetryNs = System.nanoTime()

        try {
            while (running) {
                val hasFrame = synchronized(queueLock) {
                    while (running && queuedCount == 0) {
                        try {
                            queueLock.wait(200)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            return
                        }
                    }
                    if (!running || queuedCount == 0) {
                        false
                    } else {
                        System.arraycopy(ring, readPos * NtrConstants.AUDIO_FRAME_BYTES, frame, 0, NtrConstants.AUDIO_FRAME_BYTES)
                        readPos = (readPos + 1) % QUEUE_CAPACITY
                        queuedCount--
                        true
                    }
                }
                if (!running) break

                val t = track ?: run {
                    val now = System.nanoTime()
                    if (now - lastRetryNs >= TRACK_RETRY_NANOS) {
                        lastRetryNs = now
                        track = createTrack()
                        framesWritten = 0L
                        playing = false
                    }
                    null
                } ?: continue

                if (volumeDirty) {
                    volumeDirty = false
                    try {
                        t.setVolume(volume)
                    } catch (_: Exception) {
                    }
                }

                if (!hasFrame) continue

                if (playing) {
                    val head = t.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                    val queuedMs = (framesWritten - head) / samplesPerMs
                    if (queuedMs > maxLatencyMs) {
                        droppedFrames++
                        continue
                    }
                }

                val written = t.write(frame, 0, NtrConstants.AUDIO_FRAME_BYTES, AudioTrack.WRITE_NON_BLOCKING)
                when {
                    written > 0 -> {
                        framesWritten += written / AudioBufferSize.BYTES_PER_FRAME
                        playedFrames++
                        if (!playing && framesWritten / samplesPerMs >= primeMs) {
                            t.play()
                            playing = true
                        }
                    }
                    written == 0 -> droppedFrames++
                    else -> {
                        // Negative error (e.g. ERROR_DEAD_OBJECT on HDMI/BT route switch): recreate cleanly.
                        AppLog.w("Audio: AudioTrack devolvió error $written; reiniciando salida")
                        releaseTrack(t)
                        track = null
                        playing = false
                        framesWritten = 0L
                        lastRetryNs = System.nanoTime()
                        synchronized(queueLock) {
                            readPos = 0; writePos = 0; queuedCount = 0
                        }
                    }
                }
            }
        } finally {
            releaseTrack(track)
        }
    }

    companion object {
        private const val QUEUE_CAPACITY = 32
        private const val TRACK_RETRY_NANOS = 1_000_000_000L
    }
}
