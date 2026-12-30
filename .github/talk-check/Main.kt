package com.macedonga.visor.core.assistant

import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random
import kotlin.system.exitProcess

// Tests TalkAudio.kt: kotlinc TalkAudio.kt Main.kt.
var failed = 0
fun check(name: String, ok: Boolean, detail: Any) {
    println("${if (ok) "PASS" else "FAIL"} $name | $detail")
    if (!ok) failed++
}

fun rms(s: ShortArray) = if (s.isEmpty()) 0.0 else sqrt(s.sumOf { it.toDouble() * it } / s.size)
fun tone(hz: Double, rate: Int, seconds: Double, loud: Double) =
    ShortArray((rate * seconds).toInt()) { (loud * sin(2 * PI * hz * it / rate)).toInt().toShort() }

fun resampled(input: ShortArray, rate: Int, chunk: Int): ShortArray {
    val mic = MicTo16k()
    return input.asList().chunked(chunk).flatMap { mic.push(it.toShortArray(), rate).asList() }.toShortArray()
}

/** 20 ms pieces of noise at [level]. */
val random = Random(4)
fun noise(level: Double) = ShortArray(320) { ((random.nextDouble() * 2 - 1) * level * sqrt(3.0)).toInt().toShort() }

fun main() {
    for (rate in listOf(48_000, 44_100, 24_000)) {
        val out = resampled(tone(1_000.0, rate, 2.0, 8_000.0), rate, 1_024)
        check("$rate Hz gives 16 kHz", out.size in 31_990..32_010, out.size)
        val want = tone(1_000.0, 16_000, 2.0, 8_000.0)
        check("$rate Hz keeps a voice's loudness", rms(out.copyOfRange(1_000, 31_000)) / rms(want) in 0.97..1.03, rms(out))
        // Steps between neighbours: a click at a chunk's edge is larger than the tone's own.
        val step = (1_001 until 31_000).maxOf { kotlin.math.abs(out[it] - out[it - 1]) }
        check("$rate Hz has no clicks", step < 3_400, step)
    }
    val high = resampled(tone(11_000.0, 48_000, 1.0, 8_000.0), 48_000, 1_024)
    check("what 16 kHz cannot hold is gone", rms(high.copyOfRange(1_000, 15_000)) < 60, rms(high))
    val whole = resampled(tone(700.0, 48_000, 1.0, 8_000.0), 48_000, 48_000)
    val parts = resampled(tone(700.0, 48_000, 1.0, 8_000.0), 48_000, 337)
    check("pieces of any size sound the same", whole.contentEquals(parts), "${whole.size} ${parts.size}")

    fun run(gate: EchoGate, pieces: Int, speaking: Boolean, level: () -> Double): Double {
        var most = 0.0
        repeat(pieces) { most = maxOf(most, rms(gate.pass(noise(level()), speaking))) }
        return most
    }
    var g = EchoGate()
    check("a voice passes when nothing plays", run(g, 50, false) { 1_500.0 } > 1_400, g.loudestVoice)
    check("an answer is not heard", run(g, 300, true) { random.nextDouble(200.0, 900.0) } == 0.0, g.loudestEcho)
    check("nor its end, still on its way", run(g, 25, false) { 800.0 } == 0.0, "500 ms")
    run(g, 20, false) { 50.0 }
    check("then a voice passes again", run(g, 20, false) { 1_500.0 } > 1_400, g.cutIns)
    check("no cut in so far", g.cutIns == 0, g.cutIns)

    run(g, 100, true) { 700.0 }
    var after = 0
    var got = 0
    while (after < 50 && got == 0) {
        after++
        val out = g.pass(noise(3_000.0), true)
        if (rms(out) > 0) got = out.size
    }
    check("talking over an answer gets through", after in 1..10, "after ${after * 20} ms")
    check("with its first words", got >= 16 * 400, "${got / 16} ms kept")
    // The server stops the answer: the wearer's words must go on through the tail.
    check("and goes on as the answer stops", (1..40).all { rms(g.pass(noise(2_500.0), false)) > 2_000 }, g.cutIns)

    g = EchoGate()
    run(g, 100, true) { 700.0 }
    check("a short knock does not count", run(g, 4, true) { 6_000.0 } == 0.0 && run(g, 50, true) { 700.0 } == 0.0, g.cutIns)
    g = EchoGate()
    run(g, 100, true) { 300.0 }
    run(g, 20, true) { 3_000.0 }
    run(g, 60, true) { 300.0 }
    check("it shuts again if the answer goes on", run(g, 50, true) { 300.0 } == 0.0, g.cutIns)
    check("silence keeps the length", EchoGate().pass(ShortArray(341) { 500 }, true).size == 341, 341)

    println(if (failed == 0) "all passed" else "$failed failed")
    exitProcess(if (failed == 0) 0 else 1)
}
