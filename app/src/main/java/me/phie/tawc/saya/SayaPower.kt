package me.phie.tawc.saya

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.File

/**
 * Battery: while no Chrome window is on screen, Chrome runs only [RUN_MS] of every [SLICE_MS]
 * (SIGSTOP/SIGCONT of its launch's process group; blchinezu's "throttled in the background",
 * notes/battery.md there). Slices, not a full pause, so web push and notifications still come
 * in, at most a few seconds late. Left alone [SETTLE_MS] after leaving, while sound plays or a
 * download runs, and [AFTER_USE_MS] after either. Main thread only, except [wake].
 * Back on screen after [LONG_STOP_MS] of slices, Chrome is told the system slept
 * ([SayaDesktop.slept]), so it drops connections that went stale meanwhile.
 */
object SayaPower {
    private const val TAG = "saya"
    private const val SETTLE_MS = 10_000L
    private const val AFTER_USE_MS = 60_000L
    private const val SLICE_MS = 3_000L
    private const val RUN_MS = 300L
    private const val FILES_EVERY_MS = 30_000L
    private const val LONG_STOP_MS = 5 * 60_000L

    private val main = Handler(Looper.getMainLooper())
    private var visible = true
    private var freeUntil = 0L
    private var filesAt = 0L
    private var stopped = emptySet<Int>()
    private var stoppingSince = 0L

    /** A Chrome window came on screen (true) or the last one went (false). */
    fun visible(value: Boolean) {
        visible = value
        main.removeCallbacks(tick)
        main.removeCallbacks(stop)
        if (value) return awake()
        freeUntil = maxOf(freeUntil, SystemClock.elapsedRealtime() + SETTLE_MS)
        main.postDelayed(tick, SETTLE_MS)
    }

    /** Someone needs Chrome now (a media button, a link): it runs for [SETTLE_MS]. Any thread. */
    fun wake() = main.post {
        awake()
        if (visible) return@post
        freeUntil = maxOf(freeUntil, SystemClock.elapsedRealtime() + SETTLE_MS)
        main.removeCallbacks(stop)
    }

    private val tick: Runnable = Runnable {
        if (visible) return@Runnable
        val now = SystemClock.elapsedRealtime()
        if (me.phie.tawc.audio.AudioPorts.playing.get() > 0) freeUntil = now + AFTER_USE_MS
        resume()
        if (now >= freeUntil && now - filesAt >= FILES_EVERY_MS) {
            filesAt = now
            if (downloading()) freeUntil = now + AFTER_USE_MS
        }
        if (now >= freeUntil) main.postDelayed(stop, RUN_MS)
        main.postDelayed(tick, SLICE_MS)
    }

    private val stop = Runnable {
        if (visible) return@Runnable
        if (stoppingSince == 0L) stoppingSince = SystemClock.elapsedRealtime()
        stopped = chromeGroups()
        stopped.forEach { signal(it, OsConstants.SIGSTOP) }
    }

    /** Runs for good, not for a slice. */
    private fun awake() {
        resume()
        if (stoppingSince != 0L && SystemClock.elapsedRealtime() - stoppingSince >= LONG_STOP_MS) SayaDesktop.slept()
        stoppingSince = 0L
    }

    private fun resume() {
        stopped.forEach { signal(it, OsConstants.SIGCONT) }
        stopped = emptySet()
    }

    private fun signal(pgid: Int, sig: Int) = runCatching { Os.kill(-pgid, sig) }
        .onFailure { Log.w(TAG, "power: signal $sig to group $pgid", it) }

    private fun cmdline(pid: String) =
        runCatching { File("/proc/$pid/cmdline").readText() }.getOrDefault("")

    // field 5 of /proc/<pid>/stat; the name (field 2) may hold spaces, so count from its ')'
    private fun pgid(pid: String) = runCatching {
        File("/proc/$pid/stat").readText().substringAfterLast(')').trim().split(' ')[2].toInt()
    }.getOrNull()

    /** Process groups of Chrome's launches: its browser carries the Wayland flag (saya-chrome). */
    private fun chromePids() = File("/proc").list().orEmpty()
        .filter { it.all(Char::isDigit) && "--ozone-platform=wayland" in cmdline(it) }

    private fun chromeGroups(): Set<Int> {
        // Never our own group: an app's is the zygote's, shared with the app itself.
        val own = pgid("self")
        return chromePids().mapNotNull(::pgid).filter { it > 1 && it != own }.toSet()
    }

    // shortcut: the browser's open files only (renderers aren't dumpable); uploads can't be seen
    private fun downloading() = chromePids().any { pid ->
        File("/proc/$pid/fd").listFiles().orEmpty().any {
            runCatching { Os.readlink(it.path).endsWith(".crdownload") }.getOrDefault(false)
        }
    }
}
