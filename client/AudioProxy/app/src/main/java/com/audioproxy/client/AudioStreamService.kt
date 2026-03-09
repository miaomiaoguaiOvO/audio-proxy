package com.audioproxy.client

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

class AudioStreamService : Service() {

    companion object {
        private const val TAG = "AudioStreamService"
        private const val CHANNEL_ID = "audio_proxy_channel"
        private const val NOTIFICATION_ID = 1
        private const val HEADER_SIZE = 10
        const val DISCOVERY_PORT = 19982
        const val STATUS_ACTION = "com.audioproxy.STATUS"
    }

    inner class LocalBinder : Binder() {
        fun getService(): AudioStreamService = this@AudioStreamService
    }

    private val binder = LocalBinder()
    private val isRunning = AtomicBoolean(false)

    private var controlSocket: Socket? = null
    private var udpSocket: DatagramSocket? = null
    private var sampleRate = 48000
    private var channels = 2
    private var frameSize = 480
    private var codec = "pcm"
    private var audioTrack: AudioTrack? = null
    private var mediaCodec: MediaCodec? = null
    private var receiverThread: Thread? = null
    private var playerThread: Thread? = null
    private var jitterBuffer: JitterBuffer? = null

    private var packetsReceived = 0L
    private var packetsLost = 0L
    private var lastSeq = -1
    @Volatile var currentLatencyMs = 0f; private set
    @Volatile private var lastPacketTime = 0L
    private var minOffsetUs = Long.MAX_VALUE

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (isRunning.get()) return START_STICKY
        val host = intent?.getStringExtra("host") ?: return START_NOT_STICKY
        val port = intent.getIntExtra("port", 19981)

        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification("Connecting to $host..."))

        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AudioProxy::Stream")
        wakeLock?.acquire(3600000L)

        Thread {
            try {
                connectAndStream(host, port)
            } catch (e: Exception) {
                Log.e(TAG, "Connection failed", e)
                broadcastEvent("error", message = "Connection failed: ${e.message}")
                stopSelf()
            }
        }.start()

        return START_STICKY
    }

    private fun connectAndStream(host: String, port: Int) {
        Log.i(TAG, "Connecting to $host:$port")

        controlSocket = Socket().apply {
            connect(InetSocketAddress(host, port), 5000)
            tcpNoDelay = true
        }
        controlSocket!!.soTimeout = 10000

        val reader = BufferedReader(InputStreamReader(controlSocket!!.getInputStream()))
        val writer = PrintWriter(controlSocket!!.getOutputStream(), true)

        udpSocket = DatagramSocket().apply {
            soTimeout = 2000
            receiveBufferSize = 512 * 1024
        }
        writer.println("HELLO ${udpSocket!!.localPort}")

        val configLine = reader.readLine() ?: throw Exception("No config from server")
        Log.i(TAG, "Config: $configLine")
        val cfg = JSONObject(configLine)
        sampleRate = cfg.optInt("sampleRate", sampleRate)
        channels = cfg.optInt("channels", channels)
        frameSize = cfg.optInt("frameSize", frameSize)
        codec = cfg.optString("codec", "pcm")

        val readyLine = reader.readLine()?.trim()
        if (readyLine != "READY") throw Exception("Server not ready: $readyLine")
        Log.i(TAG, "Connected: codec=$codec, ${sampleRate}Hz, ${channels}ch")

        // AudioTrack (low-latency)
        val chMask = if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val minBuf = AudioTrack.getMinBufferSize(sampleRate, chMask, AudioFormat.ENCODING_PCM_16BIT)
        val bufSize = maxOf(minBuf, frameSize * channels * 2 * 3)

        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(chMask).build())
            .setBufferSizeInBytes(bufSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()
        audioTrack!!.play()

        if (codec == "opus") initOpusDecoder()

        jitterBuffer = JitterBuffer(20)
        isRunning.set(true)
        packetsReceived = 0; packetsLost = 0; lastSeq = -1

        updateNotification("Streaming from $host ($codec)")
        broadcastEvent("connected")

        lastPacketTime = System.currentTimeMillis()
        minOffsetUs = Long.MAX_VALUE

        receiverThread = Thread({ udpReceiveLoop() }, "UDP-Rx").apply { priority = Thread.MAX_PRIORITY; start() }
        playerThread = Thread({
            if (codec == "pcm") pcmPlaybackLoop() else opusDecodePlayLoop()
        }, "Playback").apply { priority = Thread.MAX_PRIORITY; start() }
        Thread({ statsLoop() }, "Stats").apply { isDaemon = true; start() }
        Thread({ tcpMonitorLoop() }, "TCP-Mon").apply { isDaemon = true; start() }
    }

    private fun initOpusDecoder() {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, sampleRate, channels)
        format.setByteBuffer("csd-0", ByteBuffer.wrap(buildOpusHeader(channels, sampleRate)))
        val c1 = ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(0L); c1.flip()
        format.setByteBuffer("csd-1", c1)
        val c2 = ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(80_000_000L); c2.flip()
        format.setByteBuffer("csd-2", c2)
        mediaCodec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
        mediaCodec!!.configure(format, null, null, 0); mediaCodec!!.start()
    }

    private fun buildOpusHeader(ch: Int, rate: Int): ByteArray {
        val b = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN)
        b.put("OpusHead".toByteArray()); b.put(1); b.put(ch.toByte()); b.putShort(0); b.putInt(rate); b.putShort(0); b.put(0)
        b.flip(); val a = ByteArray(b.remaining()); b.get(a); return a
    }

    private fun udpReceiveLoop() {
        val buf = ByteArray(65535)
        val pkt = DatagramPacket(buf, buf.size)
        while (isRunning.get()) {
            try {
                udpSocket?.receive(pkt)
                lastPacketTime = System.currentTimeMillis()
                if (pkt.length < HEADER_SIZE) continue
                val bb = ByteBuffer.wrap(pkt.data, pkt.offset, HEADER_SIZE).order(ByteOrder.BIG_ENDIAN)
                val seq = bb.short.toInt() and 0xFFFF
                val tsUs = bb.long
                val payloadLen = pkt.length - HEADER_SIZE
                
                // Track clock offset (assume minimum network ping is ~5ms)
                val arrivalUs = System.nanoTime() / 1000
                val offsetUs = arrivalUs - tsUs
                if (offsetUs < minOffsetUs) {
                    minOffsetUs = offsetUs
                }

                if (payloadLen <= 0) continue
                if (lastSeq >= 0) {
                    val exp = (lastSeq + 1) and 0xFFFF
                    if (seq != exp) packetsLost += if (seq > exp) (seq - exp).toLong() else ((0xFFFF - exp) + seq + 1).toLong()
                }
                lastSeq = seq
                val payload = ByteArray(payloadLen)
                System.arraycopy(pkt.data, pkt.offset + HEADER_SIZE, payload, 0, payloadLen)
                jitterBuffer?.put(AudioFrame(seq, tsUs, payload))
                packetsReceived++
            } catch (_: java.net.SocketTimeoutException) {
                // Ignore timeout — server naturally stops sending packets when there is no system audio playing (silent).
                // The tcpMonitorLoop will handle actual server network disconnections.
            } catch (e: Exception) { if (isRunning.get()) Log.e(TAG, "Rx error", e) }
        }
    }

    private fun pcmPlaybackLoop() {
        Log.i(TAG, "PCM playback started")
        // Wait for a few frames to accumulate before playing
        Thread.sleep(10)
        while (isRunning.get()) {
            val frame = jitterBuffer?.take(5) ?: continue
            val playTimeUs = System.nanoTime() / 1000
            val generationLocalUs = frame.timestampUs + minOffsetUs - 5000L // Assume 5ms best-case network delay
            currentLatencyMs = (playTimeUs - generationLocalUs) / 1000f
            audioTrack?.write(frame.pcmData, 0, frame.pcmData.size)
        }
    }

    private fun opusDecodePlayLoop() {
        Log.i(TAG, "Opus decode started")
        Thread.sleep(10)
        val mc = mediaCodec ?: return; val info = MediaCodec.BufferInfo()
        while (isRunning.get()) {
            val frame = jitterBuffer?.take(5) ?: continue
            val playTimeUs = System.nanoTime() / 1000
            val generationLocalUs = frame.timestampUs + minOffsetUs - 5000L
            currentLatencyMs = (playTimeUs - generationLocalUs) / 1000f
            val inIdx = mc.dequeueInputBuffer(5_000)
            if (inIdx >= 0) {
                val inBuf = mc.getInputBuffer(inIdx) ?: continue
                inBuf.clear(); inBuf.put(frame.pcmData)
                mc.queueInputBuffer(inIdx, 0, frame.pcmData.size, frame.timestampUs, 0)
            }
            var outIdx = mc.dequeueOutputBuffer(info, 5_000)
            while (outIdx >= 0) {
                val outBuf = mc.getOutputBuffer(outIdx) ?: break
                val pcm = ByteArray(info.size); outBuf.get(pcm); outBuf.clear()
                mc.releaseOutputBuffer(outIdx, false)
                audioTrack?.write(pcm, 0, pcm.size)
                outIdx = mc.dequeueOutputBuffer(info, 0)
            }
        }
    }

    private fun statsLoop() {
        while (isRunning.get()) {
            Thread.sleep(300)
            if (!isRunning.get()) break
            val bufLevel = jitterBuffer?.size() ?: 0
            val frameDurMs = frameSize.toFloat() / sampleRate * 1000f
            sendStatusBroadcast(Intent(STATUS_ACTION).apply {
                setPackage(packageName)
                putExtra("type", "stats")
                putExtra("latency", currentLatencyMs)
                putExtra("bufferLatency", bufLevel * frameDurMs)
                putExtra("bufferLevel", bufLevel)
                putExtra("packetsReceived", packetsReceived)
                putExtra("packetsLost", packetsLost)
                putExtra("codec", codec)
            })
        }
    }

    /** Monitor TCP control socket — detects server shutdown */
    private fun tcpMonitorLoop() {
        try {
            val socket = controlSocket ?: return
            socket.soTimeout = 0  // blocking read
            val input = socket.getInputStream()
            while (isRunning.get()) {
                val b = input.read()  // blocks until data or EOF
                if (b == -1) {
                    // Server closed the connection
                    Log.i(TAG, "Server closed TCP connection")
                    if (isRunning.get()) {
                        broadcastEvent("disconnected", reason = "Server disconnected")
                        disconnect()
                    }
                    return
                }
            }
        } catch (e: Exception) {
            if (isRunning.get()) {
                Log.i(TAG, "TCP connection lost: ${e.message}")
                broadcastEvent("disconnected", reason = "Connection lost")
                disconnect()
            }
        }
    }

    fun disconnect() {
        Log.i(TAG, "Disconnecting")
        isRunning.set(false)
        try { PrintWriter(controlSocket?.getOutputStream(), true).println("BYE") } catch (_: Exception) {}
        try { controlSocket?.close() } catch (_: Exception) {}
        try { udpSocket?.close() } catch (_: Exception) {}
        try { mediaCodec?.stop(); mediaCodec?.release() } catch (_: Exception) {}
        try { audioTrack?.stop(); audioTrack?.release() } catch (_: Exception) {}
        try { wakeLock?.release() } catch (_: Exception) {}
        mediaCodec = null; audioTrack = null; controlSocket = null; udpSocket = null; jitterBuffer = null
        broadcastEvent("disconnected", reason = "Disconnected")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() { super.onDestroy(); if (isRunning.get()) disconnect() }

    // ------------------------------------------------------------------
    // Broadcast helpers — MUST set package for Android 13+ delivery
    // ------------------------------------------------------------------
    private fun broadcastEvent(type: String, reason: String? = null, message: String? = null) {
        sendStatusBroadcast(Intent(STATUS_ACTION).apply {
            setPackage(packageName)
            putExtra("type", type)
            reason?.let { putExtra("reason", it) }
            message?.let { putExtra("message", it) }
        })
    }

    private fun sendStatusBroadcast(intent: Intent) {
        try { sendBroadcast(intent) } catch (e: Exception) { Log.w(TAG, "Broadcast failed", e) }
    }

    // ------------------------------------------------------------------
    // Notifications
    // ------------------------------------------------------------------
    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "Audio Proxy", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Audio Proxy").setContentText(text)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(pi).setOngoing(true).build()
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(text))
    }
}
