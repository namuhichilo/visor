@file:OptIn(ExperimentalForeignApi::class)

package com.macedonga.visor.core.media

import com.macedonga.visor.core.protocol.Monitor
import com.macedonga.visor.core.protocol.nanoTime
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.set
import platform.AVFAudio.AVAudioEngine
import platform.AVFAudio.AVAudioEngineConfigurationChangeNotification
import platform.AVFAudio.AVAudioFormat
import platform.AVFAudio.AVAudioPCMBuffer
import platform.AVFAudio.AVAudioPlayerNode
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionCategoryPlayback
import platform.AVFAudio.AVAudioSessionPortDescription
import platform.AVFAudio.currentRoute
import platform.Foundation.NSNotificationCenter
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue

/**
 * Mono speech wherever this iPhone's sound goes now: the glasses while they are its Bluetooth headphones, else its own
 * speaker. [note] hears where that is, and each change of it.
 */
class PhoneSpeaker(private val rate: Int, private val note: (String) -> Unit) {
    private val lock = Monitor()
    private val engine = AVAudioEngine()
    private val player = AVAudioPlayerNode()
    private val format = AVAudioFormat(standardFormatWithSampleRate = rate.toDouble(), channels = 1u)
    private var holding = false
    private var endsAtMs = 0L

    /** The names of the devices the sound goes to. */
    val route: String
        get() = AVAudioSession.sharedInstance().currentRoute.outputs.mapNotNull { it as? AVAudioSessionPortDescription }
            .joinToString { it.portName }.ifEmpty { "nothing" }

    /** Their kinds, as iOS calls them: BluetoothA2DPOutput for headphones, Speaker for the iPhone's own. */
    private val kind: String
        get() = AVAudioSession.sharedInstance().currentRoute.outputs.mapNotNull { it as? AVAudioSessionPortDescription }
            .joinToString { it.portType.toString() }

    val leftMs: Long get() = lock.locked { (endsAtMs - now()).coerceAtLeast(0) }

    init {
        engine.attachNode(player)
        engine.connect(player, to = engine.mainMixerNode, format = format)
    }

    // A new route (the glasses' sound on or off, a call) stops the engine; it starts again on the new one. Not on the
    // engine's own thread, which hears of it: starting waits for that thread, so waiting there for the lock would hang both.
    private val routeChange = NSNotificationCenter.defaultCenter.addObserverForName(AVAudioEngineConfigurationChangeNotification, engine, null) { _ ->
        dispatch_async(dispatch_get_main_queue()) { rerouted() }
    }

    private fun rerouted() = lock.locked {
        if (!holding) return@locked
        // What was queued went with the old route.
        endsAtMs = 0
        player.stop()
        val up = run()
        note("Talk: the sound now goes to $route ($kind)${if (up) "" else ", but does not start"}")
    }

    /** Takes the iPhone's sound; false when iOS does not give it. */
    fun start(): Boolean = lock.locked {
        AVAudioSession.sharedInstance().setCategory(AVAudioSessionCategoryPlayback, error = null)
        if (!holding) holding = PhoneAudio.take()
        (holding && run()).also { note("Talk: the sound goes to $route ($kind)${if (it) "" else ", but does not start"}") }
    }

    private fun run(): Boolean {
        // A player whose engine did not start throws.
        if (!engine.running && !engine.startAndReturnError(null)) return false
        player.play()
        return true
    }

    fun play(samples: ShortArray, from: Int) {
        require(from == rate) { "speech at $from Hz, not $rate" }
        if (samples.isEmpty()) return
        val buffer = AVAudioPCMBuffer(pCMFormat = format, frameCapacity = samples.size.convert())
        buffer.frameLength = samples.size.convert()
        val out = buffer.floatChannelData?.get(0) ?: return
        for (i in samples.indices) out[i] = samples[i] / 32768f
        lock.locked {
            if (!holding || !run()) return@locked
            player.scheduleBuffer(buffer, completionHandler = null)
            endsAtMs = maxOf(endsAtMs, now()) + samples.size * 1000L / rate
        }
    }

    /** What has not played yet goes silent. */
    fun stop() = lock.locked {
        endsAtMs = 0
        player.stop()
    }

    fun release() {
        NSNotificationCenter.defaultCenter.removeObserver(routeChange)
        lock.locked {
            endsAtMs = 0
            player.stop()
            engine.stop()
            if (holding) PhoneAudio.give()
            holding = false
        }
    }

    private fun now() = nanoTime() / 1_000_000
}

/** The glasses' microphones from the stream, all of them mixed into one. */
internal class GlassesEars(val format: AacFormat, private val hear: (samples: ShortArray, rate: Int) -> Unit) {
    private val decoder = AacDecoder(format)

    /** Called from one thread. */
    fun feed(packet: AudioPacket) {
        val pcm = decoder.decode(packet) ?: return
        val channels = pcm.floatChannelData ?: return
        val count = format.channels
        hear(
            ShortArray(pcm.frameLength.toInt()) { i ->
                var sum = 0f
                for (c in 0 until count) sum += channels[c]!![i]
                (sum / count * 32767f).coerceIn(-32768f, 32767f).toInt().toShort()
            },
            format.sampleRate,
        )
    }
}
