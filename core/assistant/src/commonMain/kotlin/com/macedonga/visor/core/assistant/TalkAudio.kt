package com.macedonga.visor.core.assistant

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

// Plain Kotlin alone in this file: .github/talk-check compiles it by itself to test it.

/** The glasses' microphones, whatever rate they come at, as the 16 kHz speech models take, what is above 8 kHz filtered out first. */
internal class MicTo16k {
    private var rate = 0
    private var taps = FloatArray(0)
    private var past = FloatArray(0)
    // The next output's place, in input samples from the start of the next chunk.
    private var at = 0.0

    fun push(samples: ShortArray, from: Int): ShortArray {
        if (samples.isEmpty() || from == RATE) return samples
        if (from != rate) {
            rate = from
            taps = lowPass(from)
            // One more than the filter takes: each output lies between two filtered samples.
            past = FloatArray(taps.size + 1)
            at = 0.0
        }
        val all = FloatArray(past.size + samples.size)
        past.copyInto(all)
        for (i in samples.indices) all[past.size + i] = samples[i].toFloat()
        val step = from.toDouble() / RATE
        val out = ShortArray(((samples.size - at) / step).toInt() + 2)
        var n = 0
        while (at < samples.size) {
            val i = at.toInt()
            val part = (at - i).toFloat()
            val a = filtered(all, i)
            // The filter leaves nothing fast enough for a straight line between two samples to miss.
            out[n++] = (if (part == 0f) a else a + (filtered(all, i + 1) - a) * part).coerceIn(-32768f, 32767f).toInt().toShort()
            at += step
        }
        at -= samples.size
        all.copyInto(past, 0, all.size - past.size)
        return out.copyOf(n)
    }

    // The input sample before [i], filtered.
    private fun filtered(all: FloatArray, i: Int): Float {
        var sum = 0f
        for (t in taps.indices) sum += all[i + 1 + t] * taps[t]
        return sum
    }

    private fun lowPass(from: Int): FloatArray {
        val cut = CUT_HZ / from
        val middle = (TAPS - 1) / 2
        val t = DoubleArray(TAPS) { i ->
            val x = i - middle
            val sinc = if (x == 0) 2 * cut else sin(2 * PI * cut * x) / (PI * x)
            sinc * (0.54 - 0.46 * cos(2 * PI * i / (TAPS - 1)))
        }
        val sum = t.sum()
        return FloatArray(TAPS) { (t[it] / sum).toFloat() }
    }

    private companion object {
        const val RATE = 16_000
        const val CUT_HZ = 7_000.0
        const val TAPS = 49
    }
}

/**
 * Keeps the assistant from hearing itself: the glasses' microphones pick up their own speakers. While an answer plays the
 * microphone goes on as silence, unless it is well louder than the answer has been for a moment: then the wearer talks
 * over it, and their words go on from just before they began. Takes 16 kHz audio, from one thread.
 */
internal class EchoGate {
    private var echo = 0.0
    private var spoken = 0
    private var sinceSpoken = Int.MAX_VALUE / 2
    private var loud = 0
    private var quiet = 0
    private var open = false
    private val held = ArrayDeque<ShortArray>()
    private var heldSize = 0

    /** For the event log: the loudest an answer came back, and what the wearer reached over or without one. */
    var loudestEcho = 0.0
        private set
    var loudestVoice = 0.0
        private set
    var cutIns = 0
        private set

    fun pass(samples: ShortArray, speaking: Boolean): ShortArray {
        if (samples.isEmpty()) return samples
        val n = samples.size
        val level = level(samples)
        if (speaking) {
            // A new answer: what the last one left counts for less, as the volume or the room can have changed.
            if (spoken == 0) echo *= 0.7
            spoken += n
            sinceSpoken = 0
        } else if (sinceSpoken < TAIL) {
            sinceSpoken += n
        }
        if (!speaking && sinceSpoken >= TAIL) {
            // A pause between two answers' ends and starts is the only place the measure begins again.
            spoken = 0
            shut()
            loudestVoice = maxOf(loudestVoice, level)
            return samples
        }
        if (open) {
            quiet = if (level < threshold()) quiet + n else 0
            if (quiet < CLOSE) {
                loudestVoice = maxOf(loudestVoice, level)
                return samples
            }
            shut()
        }
        hold(samples)
        val learning = spoken < LEARN
        if (!learning && level > threshold()) {
            loud += n
            if (loud >= OPEN) {
                open = true
                quiet = 0
                cutIns++
                loudestVoice = maxOf(loudestVoice, level)
                return release()
            }
        } else {
            loud = maxOf(0, loud - n)
            echo = maxOf(echo * 0.999, level)
            loudestEcho = maxOf(loudestEcho, level)
        }
        return ShortArray(n)
    }

    private fun threshold() = maxOf(FLOOR, echo * LOUDER)

    private fun shut() {
        open = false
        loud = 0
        quiet = 0
        held.clear()
        heldSize = 0
    }

    private fun hold(samples: ShortArray) {
        held.addLast(samples)
        heldSize += samples.size
        while (heldSize - held.first().size >= HELD) heldSize -= held.removeFirst().size
    }

    private fun release(): ShortArray {
        val all = ShortArray(heldSize)
        var at = 0
        for (h in held) {
            h.copyInto(all, at)
            at += h.size
        }
        held.clear()
        heldSize = 0
        return all
    }

    private fun level(samples: ShortArray) = sqrt(samples.sumOf { it.toDouble() * it } / samples.size)

    private companion object {
        const val MS = 16
        /** The sound still on its way to the ear, and back over the stream, after the last of an answer was given to iOS. */
        const val TAIL = 600 * MS
        const val LEARN = 800 * MS
        const val OPEN = 130 * MS
        const val CLOSE = 900 * MS
        const val HELD = 450 * MS
        const val LOUDER = 2.0
        const val FLOOR = 400.0
    }
}
