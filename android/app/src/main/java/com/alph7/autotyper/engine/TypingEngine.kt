package com.alph7.autotyper.engine

import com.alph7.autotyper.TypingSettings
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * Something that can type a chunk of text, then press [keys].
 *
 * Each key is a canonical key name (`enter`, `f5`) or a combo such as `ctrl+shift+s`.
 * [intervalSeconds] is the pause after each keystroke. The writer checks [cancelled] before every
 * keystroke and during each pause, so a stop or kill lands within one keystroke, not after the chunk.
 */
fun interface KeyWriter {
    fun write(text: String, keys: List<String>, intervalSeconds: Double, cancelled: () -> Boolean)
}

/** Sleeps for [seconds] but returns early once [stopped] is true. Tests replace it. */
fun interface Waiter {
    fun wait(seconds: Double, stopped: () -> Boolean)
}

/** Sleeps in short slices so a stop is noticed within [SLICE_NANOS]. */
object RealWaiter : Waiter {
    private val SLICE_NANOS = TimeUnit.MILLISECONDS.toNanos(20)

    override fun wait(seconds: Double, stopped: () -> Boolean) {
        val end = System.nanoTime() + (seconds * 1e9).toLong()
        while (!stopped()) {
            val left = end - System.nanoTime()
            if (left <= 0) return
            TimeUnit.NANOSECONDS.sleep(minOf(left, SLICE_NANOS))
        }
    }
}

/** What the engine reports while it runs; every callback comes from the thread running [TypingEngine.run]. */
interface TypingListener {
    /** Seconds left before typing starts or continues. */
    fun onCountdown(remaining: Int) {}

    /** [done] of [total] keystrokes are sent. */
    fun onProgress(done: Int, total: Int) {}

    /** The run is over; [iterations] repeats were started (all of them unless stopped). */
    fun onComplete(elapsedSeconds: Double, iterations: Int) {}
}

/**
 * Types tokenized text through a [KeyWriter]: a port of `auto_typer/typer.py` without the desktop-only
 * parts (clipboard paste, focus guard). One engine runs one session: create a new one per run.
 *
 * [run] blocks the calling thread; [pause], [resume] and [stop] may be called from any thread.
 */
class TypingEngine(
    private val writer: KeyWriter,
    private val listener: TypingListener = object : TypingListener {},
    private val waiter: Waiter = RealWaiter,
    private val random: Random = Random.Default,
    private val clock: () -> Double = { System.nanoTime() / 1e9 },
) {
    @Volatile private var stopped = false
    @Volatile private var killed = false
    @Volatile private var paused = false
    @Volatile private var resumeCountdownMs = 0

    val isPaused: Boolean get() = paused
    val isStopped: Boolean get() = stopped
    val isKilled: Boolean get() = killed

    /** Requests the run to end; interrupts a countdown, a pause, a wait and a chunk being typed. */
    fun stop() {
        stopped = true
        paused = true // wakes a paused run so it can see the stop
    }

    /** The kill switch: a stop that records that the kill switch ended the run. */
    fun kill() {
        killed = true
        stop()
    }

    fun pause() {
        paused = true
    }

    /** Continues after a pause, counting down [countdownSeconds] first. Does nothing once stopped. */
    fun resume(countdownSeconds: Int = 0) {
        if (stopped) return
        resumeCountdownMs = countdownSeconds * 1_000
        paused = false
    }

    /**
     * Types [text] with [settings], then calls [TypingListener.onComplete]. Each repeat starts after
     * [countdownMs] milliseconds (0 = at once); the countdown reports whole seconds left.
     */
    fun run(text: String, settings: TypingSettings, countdownMs: Int = DEFAULT_COUNTDOWN_MS) {
        val clamped = settings.clamped()
        val started = clock()
        val tokens = tokenize(applyCapsMode(text, clamped.capsMode))
        val total = keystrokes(tokens)
        val loops = if (clamped.loopCount == 0) INFINITE_LOOPS else clamped.loopCount

        var iteration = 0
        while (iteration < loops) {
            iteration++
            if (!runOnce(tokens, total, clamped, countdownMs)) break
        }
        listener.onComplete(clock() - started, if (stopped) iteration else loops)
    }

    /** Types the token list once. Returns false if stopped. */
    private fun runOnce(tokens: List<Token>, total: Int, settings: TypingSettings, countdownMs: Int): Boolean {
        countdown(countdownMs)
        if (stopped) return false

        var done = 0
        for (batch in chunks(tokens)) {
            val chunk = materialize(batch)
            val sends = chunk.text.isNotEmpty() || chunk.keys.isNotEmpty()
            if (!checkpoint(sends)) return false
            if (sends) writer.write(chunk.text, chunk.keys, interval(settings)) { stopped }
            if (stopped) return false
            done += chunk.width
            listener.onProgress(done, total)
            if (chunk.pauseSeconds > 0) wait(chunk.pauseSeconds)
            if (isWordGap(batch.last())) {
                if (!waitIfPaused()) return false
                wait(settings.delayMs / 1000.0)
            }
        }
        return true
    }

    private class Chunk(val text: String, val keys: List<String>, val pauseSeconds: Double, val width: Int)

    /** Token batches: a run of characters, ending after a key, combo, pause, word gap or [TOKENS_PER_CHUNK]. */
    private fun chunks(tokens: List<Token>): Sequence<List<Token>> = sequence {
        var batch = ArrayList<Token>()
        for (token in tokens) {
            batch.add(token)
            if (token !is Token.Typed || batch.size >= TOKENS_PER_CHUNK || isWordGap(token)) {
                yield(batch)
                batch = ArrayList()
            }
        }
        if (batch.isNotEmpty()) yield(batch)
    }

    private fun materialize(batch: List<Token>): Chunk {
        val text = StringBuilder()
        val keys = ArrayList<String>()
        var pause = 0.0
        var width = 0
        for (token in batch) {
            when (token) {
                is Token.Typed -> { text.append(token.text); width++ }
                is Token.Key -> { keys.add(token.name); width++ }
                is Token.Combo -> { keys.add(token.name); width++ }
                is Token.Pause -> pause += token.seconds
            }
        }
        return Chunk(text.toString(), keys, pause, width)
    }

    /**
     * Counts down [ms] milliseconds, reporting whole seconds left (rounded up). A fractional delay
     * waits its fraction first: 1.5 s shows 2 for half a second, then 1.
     */
    private fun countdown(ms: Int) {
        var remaining = maxOf(ms, 0)
        while (remaining > 0) {
            if (stopped) return
            val shown = (remaining + 999) / 1_000
            listener.onCountdown(shown)
            val step = remaining - (shown - 1) * 1_000
            wait(step / 1000.0)
            remaining -= step
        }
    }

    private fun interval(settings: TypingSettings): Double {
        var base = settings.speedMs / 1000.0
        if (settings.jitterPct != 0) {
            val jitter = settings.jitterPct / 100.0
            base *= 1 + random.nextDouble(-jitter, jitter)
        }
        return maxOf(0.0, base)
    }

    /** Blocks while paused, then counts down if a resume asked for it. Returns false if stopped. */
    private fun checkpoint(sends: Boolean): Boolean {
        if (!waitIfPaused()) return false
        if (sends && resumeCountdownMs > 0) {
            val ms = resumeCountdownMs
            resumeCountdownMs = 0
            countdown(ms)
            if (stopped) return false
        }
        return true
    }

    private fun waitIfPaused(): Boolean {
        while (paused) {
            if (stopped) return false
            waiter.wait(PAUSE_POLL_S) { stopped }
        }
        return true
    }

    private fun wait(seconds: Double) {
        if (seconds > 0) waiter.wait(seconds) { stopped }
    }

    companion object {
        const val DEFAULT_COUNTDOWN_MS = 3_000
        const val MAX_COUNTDOWN_MS = 30_000
        private const val TOKENS_PER_CHUNK = 8
        private const val INFINITE_LOOPS = 1_000_000_000
        private const val PAUSE_POLL_S = 0.05
    }
}
