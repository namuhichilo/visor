package com.macedonga.visor.core.assistant

/** Where a [Talk]'s answers sound. */
interface TalkSpeaker {
    /** Mono 16-bit audio after what is already there. */
    fun play(samples: ShortArray, rate: Int)

    /** Everything not played yet goes silent. */
    fun stop()

    /** How much is left to play, in milliseconds. */
    val leftMs: Long
}

/** A spoken conversation over the Live view, with the Live AI model: see [Assistant.startTalk]. */
class Talk internal constructor(private val session: LiveSession, private val speaker: TalkSpeaker, private val note: (String) -> Unit) {
    private val mic = MicTo16k()
    private val gate = EchoGate()
    private var samples = 0L

    /** How much of the glasses' microphones came in. */
    val heardMs: Long get() = samples / 16

    /** The glasses' microphones, mono. Called from one thread. */
    fun hear(pcm: ShortArray, rate: Int) {
        val heard = mic.push(pcm, rate)
        if (heard.isEmpty()) return
        samples += heard.size
        session.hearPcm16k(gate.pass(heard, speaker.leftMs > 0))
    }

    fun close() {
        session.close()
        speaker.stop()
        note(
            "Talk: ended. Heard ${heardMs / 1000} s; loudest voice ${gate.loudestVoice.toInt()}, loudest echo of an answer " +
                "${gate.loudestEcho.toInt()}, talked over ${gate.cutIns} times",
        )
    }
}
