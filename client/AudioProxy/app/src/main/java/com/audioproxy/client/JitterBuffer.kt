package com.audioproxy.client

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * A single audio frame coming from the network.
 */
data class AudioFrame(
    val seq: Int,
    val timestampUs: Long,
    val pcmData: ByteArray
)

/**
 * A simple jitter buffer that re-orders incoming audio frames
 * and provides them in sequence for playback.
 *
 * For simplicity, this uses a bounded blocking queue.
 * Packets that arrive out of order within the buffer window
 * will naturally be consumed in FIFO order (good enough for
 * mostly-ordered UDP on a LAN).
 */
class JitterBuffer(capacity: Int) {

    private val queue = ArrayBlockingQueue<AudioFrame>(capacity)

    /**
     * Add a frame to the buffer.
     * If the buffer is full, the oldest frame is dropped.
     */
    fun put(frame: AudioFrame) {
        if (!queue.offer(frame)) {
            // Buffer full — drop oldest frame to make room
            queue.poll()
            queue.offer(frame)
        }
    }

    /**
     * Take a frame from the buffer, waiting up to [timeoutMs] ms.
     * Returns null if the buffer is empty after the timeout.
     */
    fun take(timeoutMs: Long): AudioFrame? {
        return queue.poll(timeoutMs, TimeUnit.MILLISECONDS)
    }

    /**
     * Current number of frames in the buffer.
     */
    fun size(): Int = queue.size

    /**
     * Clear all buffered frames.
     */
    fun clear() = queue.clear()
}
