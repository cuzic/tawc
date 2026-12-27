package me.phie.tawc.audio

import android.content.Context
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Process
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.util.Log
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import kotlin.concurrent.thread

/**
 * The app's end of tawc-audio (audiobridge/, notes/audio.md): a socket
 * in the shared folder with one connection for the speaker and one for
 * the microphone, a thread each. Both sleep in a read while there is
 * nothing to do. Messages: audiobridge/protocol.h. Saya opens no
 * microphone: the input connection is only held open, and tawc-audio
 * records silence.
 */
internal class AudioLink(private val context: Context, private val file: File) {
    private val bound = LocalSocket(LocalSocket.SOCKET_SEQPACKET)
    private val server: LocalServerSocket
    private val connections = Collections.synchronizedSet(HashSet<LocalSocket>())
    private val threads = Collections.synchronizedSet(HashSet<Thread>())
    @Volatile private var stopped = false

    init {
        file.delete()
        bound.bind(LocalSocketAddress(file.path, LocalSocketAddress.Namespace.FILESYSTEM))
        server = LocalServerSocket(bound.fileDescriptor)
        start("tawc-audio-accept", ::accept)
    }

    fun stop() {
        stopped = true
        // close() alone doesn't wake a blocked accept() or read().
        runCatching { Os.shutdown(server.fileDescriptor, OsConstants.SHUT_RDWR) }
        synchronized(connections) { connections.forEach(::hangUp) }
        for (t in synchronized(threads) { threads.toList() }) t.join(2000)
        runCatching { server.close() }
        runCatching { bound.close() }
        file.delete()
    }

    private fun start(name: String, body: () -> Unit) {
        threads += thread(name = name, isDaemon = true) {
            try {
                body()
            } catch (t: Throwable) {
                Log.w(TAG, "audio: $name stopped", t)
            } finally {
                threads -= Thread.currentThread()
            }
        }
    }

    private fun hangUp(s: LocalSocket) {
        runCatching { Os.shutdown(s.fileDescriptor, OsConstants.SHUT_RDWR) }
    }

    private fun accept() {
        while (!stopped) {
            val s = try {
                server.accept()
            } catch (e: IOException) {
                if (!stopped) Log.w(TAG, "audio: accept failed", e)
                return
            }
            connections += s
            // stop() may have gone through the list already.
            if (stopped) hangUp(s)
            val c = Connection(s)
            c.timeoutMs = HELLO_MS
            val hello = c.read() >= HEADER && c.op == HELLO && c.a == MAGIC && c.b == VERSION &&
                s.peerCredentials.uid == Process.myUid()
            if (!hello) {
                close(s)
                continue
            }
            c.timeoutMs = 0
            val speaker = c.c == 0
            start(if (speaker) "tawc-audio-out" else "tawc-audio-in") {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                try {
                    if (speaker) serveSpeaker(c) else serveMicrophone(c)
                } finally {
                    // Without its other half tawc-audio starts over.
                    close(s)
                }
            }
        }
    }

    private fun close(s: LocalSocket) {
        connections -= s
        hangUp(s)
        runCatching { s.close() }
    }

    /** One end of a connection and its packet buffer: a header, then PCM. */
    private class Connection(private val socket: LocalSocket) {
        val bytes = ByteArray(HEADER + MAX_FRAMES * AudioPorts.OUT_FRAME)
        private val view = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        private val answer = ByteArray(HEADER)
        private val pfd = StructPollfd().apply { fd = socket.fileDescriptor }
        private val pfds = arrayOf(pfd)

        val op get() = view.getInt(0)
        val a get() = view.getInt(4)
        val b get() = view.getInt(8)
        val c get() = view.getInt(12)

        /** [read] gives up after this long; 0 never. */
        var timeoutMs = 0
            set(value) {
                if (field == value) return
                field = value
                socket.soTimeout = value
            }

        /** The size of the next packet, 0 at the end, [TIMEOUT]. */
        fun read(): Int {
            while (true) {
                try {
                    return Os.read(socket.fileDescriptor, bytes, 0, bytes.size)
                } catch (e: ErrnoException) {
                    if (e.errno == OsConstants.EAGAIN) return TIMEOUT
                    if (e.errno != OsConstants.EINTR) return 0
                }
            }
        }

        fun writeMessage(op: Int, a: Int, b: Int, c: Int) {
            ByteBuffer.wrap(answer).order(ByteOrder.LITTLE_ENDIAN).putInt(op).putInt(a).putInt(b).putInt(c)
            if (poll(OsConstants.POLLOUT, 0)) write(answer, answer.size)
        }

        /** A failure shows in the next [read]. */
        private fun write(buf: ByteArray, size: Int) {
            runCatching { Os.write(socket.fileDescriptor, buf, 0, size) }
        }

        private fun poll(events: Int, timeoutMs: Int): Boolean {
            pfd.events = events.toShort()
            pfd.revents = 0
            return try {
                Os.poll(pfds, timeoutMs) > 0
            } catch (_: ErrnoException) {
                false
            }
        }
    }

    // ---- Speaker ------------------------------------------------------

    private fun serveSpeaker(c: Connection) {
        val playback = Playback(
            open = { lowLatency -> TrackSpeaker.open(context, lowLatency) },
            // The fast path is for calls, and nothing records here.
            wantsLowLatency = { false },
            nowUs = ::nowUs,
        )
        fun pause() {
            playback.stop()
            c.timeoutMs = 0
        }
        try {
            while (true) {
                val n = c.read()
                if (n == TIMEOUT) {
                    pause()
                    continue
                }
                if (n < HEADER) return
                when (c.op) {
                    PLAY -> {
                        c.timeoutMs = IDLE_PAUSE_MS
                        playback.play(c.bytes, HEADER, n - HEADER, sentUs = c.a, margin = c.b, silent = c.c != 0)
                            ?.let { c.writeMessage(LEVEL, it.lowest, it.gaps, it.delayUs) }
                    }
                    SILENT -> pause()
                }
            }
        } finally {
            playback.stop()
        }
    }

    private class TrackSpeaker private constructor(private val track: AudioTrack) : Speaker {
        private val stamp = AudioTimestamp()
        private val fast = track.performanceMode == AudioTrack.PERFORMANCE_MODE_LOW_LATENCY
        override val period = AudioPorts.RATE / 1000 * if (fast) 5 else 20
        override val firstPeriod = AudioPorts.RATE / 1000 * if (fast) 10 else 50
        override val taken get() = track.playbackHeadPosition

        override fun start() = track.play()

        override fun write(pcm: ByteArray, offset: Int, bytes: Int): Boolean {
            val n = track.write(pcm, offset, bytes, AudioTrack.WRITE_BLOCKING)
            if (n < 0) Log.w(TAG, "audio out: AudioTrack.write returned $n, reopening")
            return n >= 0
        }

        override fun delayUs(written: Int): Int {
            if (track.getTimestamp(stamp) && stamp.framePosition > 0) {
                val queued = (written - stamp.framePosition.toInt()).toLong() * 1_000_000 / AudioPorts.RATE
                val delay = queued - (System.nanoTime() - stamp.nanoTime) / 1000
                if (delay in 1..MAX_DELAY_US) return delay.toInt()
            }
            // Not known right after the start.
            return ((written - taken) * 1000L / (AudioPorts.RATE / 1000)).toInt() + if (fast) 15_000 else 45_000
        }

        override fun close() = AudioPorts.close(track)

        companion object {
            fun open(context: Context, lowLatency: Boolean): Speaker? =
                AudioPorts.openTrack(context, BUFFER_MS, lowLatency)?.let {
                    // By default a track waits for a full buffer.
                    if (android.os.Build.VERSION.SDK_INT >= 31) runCatching { it.setStartThresholdInFrames(1) }
                    TrackSpeaker(it)
                }
        }
    }

    // ---- Microphone ---------------------------------------------------

    // shortcut: no microphone, RECORD/END are read and ignored, so Linux apps
    // record silence; port capture() from upstream TAWC if Saya ever needs one.
    private fun serveMicrophone(c: Connection) {
        while (c.read() >= HEADER) Unit
    }

    private companion object {
        const val TAG = "tawc"

        // audiobridge/protocol.h
        const val MAGIC = 0x55415754
        const val VERSION = 1
        const val HEADER = 16
        const val MAX_FRAMES = 2048
        const val HELLO = 1
        const val PLAY = 2
        const val SILENT = 3
        const val LEVEL = 4

        const val TIMEOUT = -1
        const val HELLO_MS = 2000
        const val BUFFER_MS = 90
        const val MAX_DELAY_US = 2_000_000L
        /** Nothing came for this long: pause the track, freeing the route. */
        const val IDLE_PAUSE_MS = 3000

        /** CLOCK_MONOTONIC in us, like tawc-audio's. */
        fun nowUs(): Int = (System.nanoTime() / 1000).toInt()
    }
}
