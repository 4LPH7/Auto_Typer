package com.alph7.autotyper.engine

import com.alph7.autotyper.TypingSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

private data class Call(val text: String, val keys: List<String>, val interval: Double)

private open class Recorder : KeyWriter {
    val calls = ArrayList<Call>()
    override fun write(text: String, keys: List<String>, intervalSeconds: Double, cancelled: () -> Boolean) {
        calls.add(Call(text, keys, intervalSeconds))
    }

    val typed: String get() = calls.joinToString("") { it.text }
    val pressed: List<String> get() = calls.flatMap { it.keys }
}

private class Outcome {
    val progress = ArrayList<Pair<Int, Int>>()
    val countdowns = ArrayList<Int>()
    var iterations = -1
    var completed = false
}

private fun quick(
    speedMs: Int = 0,
    delayMs: Int = 0,
    loopCount: Int = 1,
    jitterPct: Int = 0,
    capsMode: String = "as_is",
) = TypingSettings(speedMs, delayMs, loopCount, jitterPct, capsMode)

/** Runs the engine on this thread; waits are recorded in [waits] instead of slept. */
private fun runEngine(
    text: String,
    settings: TypingSettings = quick(),
    writer: Recorder = Recorder(),
    countdownMs: Int = 0,
    waits: MutableList<Double> = ArrayList(),
    random: Random = Random(1),
    hooks: (TypingEngine, Outcome) -> TypingListener = { _, _ -> object : TypingListener {} },
    onWait: (TypingEngine) -> Unit = {},
): Pair<Recorder, Outcome> {
    val result = Outcome()
    lateinit var engine: TypingEngine
    val recording = object : TypingListener {
        override fun onCountdown(remaining: Int) {
            result.countdowns.add(remaining)
            hooks(engine, result).onCountdown(remaining)
        }

        override fun onProgress(done: Int, total: Int) {
            result.progress.add(done to total)
            hooks(engine, result).onProgress(done, total)
        }

        override fun onComplete(elapsedSeconds: Double, iterations: Int) {
            result.iterations = iterations
            result.completed = true
        }
    }
    engine = TypingEngine(
        writer = writer,
        listener = recording,
        waiter = { seconds, _ -> waits.add(seconds); onWait(engine) },
        random = random,
    )
    engine.run(text, settings, countdownMs)
    return writer to result
}

class TypingEngineTest {
    @Test
    fun typesAllText() {
        val (writer, _) = runEngine("hello world")
        assertEquals("hello world", writer.typed)
    }

    @Test
    fun nonAsciiTextReachesTheWriter() {
        val text = "café — 你好 🙂"
        assertEquals(text, runEngine(text).first.typed)
    }

    @Test
    fun specialKeysArePressedNotTyped() {
        val (writer, _) = runEngine("a{Enter}b{Tab}")
        assertEquals("ab", writer.typed)
        assertEquals(listOf("enter", "tab"), writer.pressed)
    }

    @Test
    fun keysHappenInOrderWithinAWord() {
        val (writer, _) = runEngine("abc{Left}{Backspace}X{F5}y")
        assertEquals(
            listOf(
                Call("abc", listOf("left"), 0.0),
                Call("", listOf("backspace"), 0.0),
                Call("X", listOf("f5"), 0.0),
                Call("y", emptyList(), 0.0),
            ),
            writer.calls,
        )
    }

    @Test
    fun combosArePressedAsOneKey() {
        val (writer, _) = runEngine("x{Ctrl+A}{Ctrl+Shift+S}")
        assertEquals(
            listOf(Call("x", listOf("ctrl+a"), 0.0), Call("", listOf("ctrl+shift+s"), 0.0)),
            writer.calls,
        )
    }

    @Test
    fun appliesCapsMode() {
        assertEquals("HELLO", runEngine("hello", quick(capsMode = "uppercase")).first.typed)
    }

    @Test
    fun reportsProgressToCompletion() {
        val (_, result) = runEngine("abcdef")
        assertEquals(6 to 6, result.progress.last())
        assertTrue(result.completed)
    }

    @Test
    fun wordDelayIsAWaitNeverTheWriterInterval() {
        val (writer, _) = runEngine("ab cd ef", quick(delayMs = 50))
        assertTrue(writer.calls.all { it.interval == 0.0 })
    }

    @Test
    fun waitsAfterEveryWord() {
        val waits = ArrayList<Double>()
        val (writer, _) = runEngine("hello big world{Enter}bye", quick(delayMs = 50), waits = waits)
        assertEquals(listOf(0.05, 0.05, 0.05), waits) // after "hello ", "big ", "world{Enter}"
        assertEquals("hello big worldbye", writer.typed)
    }

    @Test
    fun sleepMarkerWaitsBetweenKeystrokes() {
        val waits = ArrayList<Double>()
        val (writer, _) = runEngine("ab{Sleep 300}cd", waits = waits)
        assertEquals(listOf(0.3), waits)
        assertEquals("abcd", writer.typed)
    }

    @Test
    fun sleepDoesNotCountAsProgress() {
        assertEquals(3 to 3, runEngine("ab{Sleep 10}c").second.progress.last())
    }

    @Test
    fun loopCountRepeatsTheText() {
        val (writer, result) = runEngine("x", quick(loopCount = 3))
        assertEquals("xxx", writer.typed)
        assertEquals(3, result.iterations)
    }

    @Test
    fun jitterVariesTheIntervalWithinBounds() {
        val (writer, _) = runEngine("a b c d e f g h i j k l", quick(speedMs = 100, jitterPct = 50))
        val intervals = writer.calls.map { it.interval }
        assertTrue(intervals.toSet().size > 1)
        assertTrue(intervals.all { it in 0.05..0.15 })
    }

    @Test
    fun clampsSettingsLikeThePc() {
        val (writer, _) = runEngine("a", quick(speedMs = 999_999))
        assertEquals(10.0, writer.calls.single().interval, 0.0)
    }

    @Test
    fun countsDownBeforeEachRepeat() {
        val waits = ArrayList<Double>()
        val (_, result) = runEngine("x", quick(loopCount = 2), countdownMs = 2_000, waits = waits)
        assertEquals(listOf(2, 1, 2, 1), result.countdowns)
        assertEquals(listOf(1.0, 1.0, 1.0, 1.0), waits)
    }

    @Test
    fun stopDuringTheCountdownTypesNothing() {
        val (writer, result) = runEngine(
            "hello",
            countdownMs = 3_000,
            hooks = { engine, _ -> object : TypingListener { override fun onCountdown(remaining: Int) = engine.stop() } },
        )
        assertEquals("", writer.typed)
        assertEquals(listOf(3), result.countdowns)
        assertEquals(1, result.iterations)
    }

    @Test
    fun stopEndsTheRunAndSkipsLaterRepeats() {
        val (writer, result) = runEngine(
            "ab cd",
            quick(loopCount = 5),
            hooks = { engine, _ -> object : TypingListener { override fun onProgress(done: Int, total: Int) = engine.stop() } },
        )
        assertEquals("ab ", writer.typed)
        assertEquals(1, result.iterations)
    }

    @Test
    fun pauseHoldsTheRunUntilResume() {
        var polls = 0
        val (writer, result) = runEngine(
            "ab cd",
            hooks = { engine, res ->
                object : TypingListener {
                    override fun onProgress(done: Int, total: Int) {
                        if (res.progress.size == 1) engine.pause()
                    }
                }
            },
            onWait = { engine ->
                if (engine.isPaused) {
                    polls++
                    if (polls == 3) engine.resume()
                }
            },
        )
        assertEquals(3, polls)
        assertEquals("ab cd", writer.typed)
        assertEquals(1, result.iterations)
    }

    @Test
    fun stopWakesAPausedRun() {
        val (writer, _) = runEngine(
            "ab cd",
            hooks = { engine, res ->
                object : TypingListener {
                    override fun onProgress(done: Int, total: Int) {
                        if (res.progress.size == 1) engine.pause()
                    }
                }
            },
            onWait = { engine -> if (engine.isPaused) engine.stop() },
        )
        assertEquals("ab ", writer.typed)
    }

    @Test
    fun aFractionalDelayWaitsItsFractionFirst() {
        val waits = ArrayList<Double>()
        val (_, result) = runEngine("x", countdownMs = 1_500, waits = waits)
        assertEquals(listOf(2, 1), result.countdowns)
        assertEquals(listOf(0.5, 1.0), waits)
    }

    @Test
    fun noDelayTypesAtOnce() {
        val waits = ArrayList<Double>()
        val (writer, result) = runEngine("x", countdownMs = 0, waits = waits)
        assertEquals(emptyList<Int>(), result.countdowns)
        assertEquals("x", writer.typed)
    }

    @Test
    fun theWriterIsToldToStopMidChunk() {
        // A kill must not wait for the rest of an 8-key chunk (up to ~160 s at the slowest speed).
        lateinit var engine: TypingEngine
        val seen = ArrayList<Boolean>()
        val writer = object : Recorder() {
            override fun write(text: String, keys: List<String>, intervalSeconds: Double, cancelled: () -> Boolean) {
                super.write(text, keys, intervalSeconds, cancelled)
                seen.add(cancelled())
                engine.kill()
                seen.add(cancelled())
            }
        }
        engine = TypingEngine(writer, waiter = { _, _ -> })
        engine.run("abcdefgh ijk", quick(), 0)
        assertEquals(listOf(false, true), seen)
        assertEquals(1, writer.calls.size) // nothing after the kill
        assertTrue(engine.isKilled && engine.isStopped)
    }

    @Test
    fun resumeCanCountDownFirst() {
        var resumed = false
        val (writer, result) = runEngine(
            "ab cd",
            hooks = { engine, res ->
                object : TypingListener {
                    override fun onProgress(done: Int, total: Int) {
                        if (res.progress.size == 1) engine.pause()
                    }
                }
            },
            onWait = { engine ->
                if (engine.isPaused && !resumed) {
                    resumed = true
                    engine.resume(2)
                }
            },
        )
        assertEquals(listOf(2, 1), result.countdowns)
        assertEquals("ab cd", writer.typed)
    }
}
