@file:OptIn(ExperimentalForeignApi::class)

package com.macedonga.visor.shared

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.viewinterop.UIKitInteropProperties
import androidx.compose.ui.viewinterop.UIKitView
import com.macedonga.visor.core.assistant.Assistant
import com.macedonga.visor.core.assistant.AssistantPhase
import com.macedonga.visor.core.assistant.Talk
import com.macedonga.visor.core.assistant.TalkSpeaker
import com.macedonga.visor.core.assistant.TurnSource
import com.macedonga.visor.core.connection.GlassesConnection
import com.macedonga.visor.core.media.BroadcastCodec
import com.macedonga.visor.core.media.BroadcastState
import com.macedonga.visor.core.media.BroadcastTarget
import com.macedonga.visor.core.media.IosLiveStream
import com.macedonga.visor.core.media.LADDER
import com.macedonga.visor.core.media.LiveLayer
import com.macedonga.visor.core.media.LiveOutputs
import com.macedonga.visor.core.media.LiveOverlay
import com.macedonga.visor.core.media.LiveSettings
import com.macedonga.visor.core.media.LiveWifi
import com.macedonga.visor.core.media.PhoneSpeaker
import com.macedonga.visor.core.media.RecordStart
import com.macedonga.visor.core.media.StreamQuality
import com.macedonga.visor.core.protocol.currentTimeMillis
import com.macedonga.visor.media.duration
import com.macedonga.visor.res.Res
import com.macedonga.visor.res.live_nothing_yet
import com.macedonga.visor.res.live_photo_failed
import com.macedonga.visor.res.live_problem_wifi_busy
import com.macedonga.visor.res.live_save_failed
import com.macedonga.visor.res.live_saved_glasses_photo
import com.macedonga.visor.res.live_saved_photo
import com.macedonga.visor.res.live_saved_replay
import com.macedonga.visor.res.live_saved_video
import com.macedonga.visor.res.live_talk_failed
import com.macedonga.visor.res.live_talk_on
import com.macedonga.visor.ui.VisorIcons
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.readValue
import kotlinx.cinterop.useContents
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.StringResource
import platform.CoreGraphics.CGRectZero
import platform.Foundation.NSUserDefaults
import platform.QuartzCore.CALayer
import platform.QuartzCore.CATransaction
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationState
import platform.UIKit.UIBackgroundTaskInvalid
import platform.UIKit.UIView

/** The Live on an iPhone: the stream over the import's networks, what is kept into the gallery and Photos, a broadcast, the microphones in the speaker. */
class IosLive(
    internal val stream: IosLiveStream,
    private val outputs: LiveOutputs,
    connection: GlassesConnection,
    private val importing: StateFlow<Boolean>,
    private val assistant: Assistant,
    private val scope: CoroutineScope,
) : PhoneLive {
    private val kept = LiveDefaults()
    override val settings: StateFlow<LiveSettings> = kept.settings
    override fun update(change: (LiveSettings) -> LiveSettings) = kept.update(change)

    // The import's ladder picks the network each time.
    override val wifiChoices = emptyList<LiveWifi>()
    override val glasses = connection.state
    override val status = stream.status
    override val running = stream.running
    override val decodedSize = stream.decodedSize
    override val since = stream.since
    override val device = stream.device
    override val health = stream.health
    override val rung = stream.rung
    override val auto = stream.auto
    override val stats = stream.receiver.stats
    override val recording = outputs.recording
    override val broadcast: StateFlow<BroadcastState> = outputs.broadcast.state
    override val records = true
    override val broadcasts = true
    override val replayHeldUs: Long get() = outputs.replay.heldUs

    // The assistant's latest turn that is not the phone's own, once this Live has shown, as on Android.
    override val caption: StateFlow<LiveCaption?> = combine(assistant.turns, assistant.phase, stream.since) { turns, phase, since ->
        turns.lastOrNull { it.source != TurnSource.PHONE && it.note == null }?.takeIf { since > 0 && it.at >= since }?.let {
            LiveCaption(it.interactionId, it.question, it.answer, busy = phase == AssistantPhase.THINKING || phase == AssistantPhase.SPEAKING)
        }
    }.stateIn(scope, SharingStarted.Eagerly, null)

    private val _notice = MutableStateFlow<LiveNotice?>(null)
    override val notice: StateFlow<LiveNotice?> = _notice.asStateFlow()

    override fun start() {
        // One Wi-Fi session at a time: an import holds it until it ends.
        if (importing.value) return say(Res.string.live_problem_wifi_busy, warning = true)
        stream.start(settings.value)
    }

    override fun stop() = stream.leave()

    override fun listen(on: Boolean) {
        listens = on
        // During a conversation the iPhone would play the wearer back to themselves.
        outputs.listening = on && _talk.value == TalkState.OFF
    }

    private var listens = false
    private val _talk = MutableStateFlow(TalkState.OFF)
    override val talk: StateFlow<TalkState> = _talk.asStateFlow()
    private var talking: Job? = null

    override fun toggleTalk() {
        val now = talking
        if (now?.isActive == true) now.cancel() else talking = scope.launch { converse() }
    }

    /** The conversation, until it is cancelled, the model is gone or the Live ends. */
    private suspend fun converse() {
        _talk.value = TalkState.CONNECTING
        outputs.listening = false
        val speaker = PhoneSpeaker(SPEECH_HZ, stream::note)
        val lost = CompletableDeferred<String?>()
        var talk: Talk? = null
        val watch = scope.launch {
            stream.running.first { !it }
            lost.complete(null)
        }
        try {
            check(speaker.start()) { "the iPhone gives no sound" }
            val t = assistant.startTalk(::talkView, ::talkPhoto, Voice(speaker)) { lost.complete(it) }
            talk = t
            outputs.microphone = t::hear
            _talk.value = TalkState.ON
            say(Res.string.live_talk_on, speaker.route)
            val silence = scope.launch {
                delay(MICROPHONE_WAIT_MS)
                stream.note(if (t.heardMs == 0L) "Talk: no sound comes from the glasses' microphones" else "Talk: the glasses' microphones are heard")
            }
            val why = try {
                lost.await()
            } finally {
                silence.cancel()
            }
            if (why != null) say(Res.string.live_talk_failed, why, warning = true)
        } catch (ended: CancellationException) {
            throw ended
        } catch (failed: Exception) {
            stream.note("Talk: did not start: ${failed.message}")
            say(Res.string.live_talk_failed, failed.message.orEmpty(), warning = true)
        } finally {
            watch.cancel()
            outputs.microphone = null
            talk?.close()
            speaker.release()
            _talk.value = TalkState.OFF
            outputs.listening = listens
        }
    }

    private class Voice(private val speaker: PhoneSpeaker) : TalkSpeaker {
        override fun play(samples: ShortArray, rate: Int) = speaker.play(samples, rate)
        override fun stop() = speaker.stop()
        override val leftMs: Long get() = speaker.leftMs
    }

    /** The picture now, as large as the stream has it. */
    private suspend fun talkView(): ByteArray? = stream.frameNow()?.let { modelJpeg(it, VIEW_SIDE) }

    /** A photo from the glasses' camera, or the picture when none comes. */
    private suspend fun talkPhoto(): ByteArray? {
        val asked = currentTimeMillis()
        val photo = stream.capturePhoto() ?: return talkView().also { stream.note("Talk: no photo, so the AI gets the picture again") }
        val size = imageAt(photo, 0)?.size?.useContents { "${width.toInt()}x${height.toInt()}" }
        stream.note("Talk: a photo of ${size ?: "a kind this iPhone does not read"} in ${currentTimeMillis() - asked} ms")
        return modelJpeg(photo, PHOTO_SIDE) ?: talkView()
    }

    /** Whether the Live has a reason to go on with nobody watching: something is being made of it. */
    override fun keepsGoing(): Boolean = outputs.recording.value != null || outputs.broadcast.running

    override fun say(text: StringResource, arg: String?, saved: Boolean, warning: Boolean, glassesHost: Boolean, icon: ImageVector?) {
        _notice.value = LiveNotice(text, arg, saved, warning, glassesHost, icon)
    }

    override fun dismiss(notice: LiveNotice) {
        if (_notice.value == notice) _notice.value = null
    }

    override fun useGlassesHost() = Unit

    override fun toggleRecording() {
        scope.launch {
            if (outputs.recording.value != null) {
                val name = outputs.stopRecording()
                if (name == null) say(Res.string.live_nothing_yet) else say(Res.string.live_saved_video, saved = true)
            } else when (outputs.startRecording()) {
                RecordStart.NOT_READY -> say(Res.string.live_nothing_yet)
                RecordStart.FAILED -> say(Res.string.live_save_failed, warning = true)
                RecordStart.STARTED -> Unit
            }
        }
    }

    override fun saveReplay() {
        scope.launch {
            val held = outputs.replay.heldUs
            val name = try {
                outputs.saveReplay()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (refused: Exception) {
                stream.note("Replay: ${refused.message}")
                return@launch say(Res.string.live_save_failed, warning = true)
            }
            if (name == null) say(Res.string.live_nothing_yet) else say(Res.string.live_saved_replay, duration(held / 1000), saved = true)
        }
    }

    /** The picture on screen saved as a photo; from the replay ring when nothing is on screen. */
    override fun snapshot(grab: suspend () -> ByteArray?) {
        val now = currentTimeMillis()
        scope.launch {
            val jpeg = grab()
            val name = if (jpeg != null) outputs.savePhoto(jpeg, now) else outputs.saveFrame()
            if (name == null) say(Res.string.live_nothing_yet) else say(Res.string.live_saved_photo, saved = true)
        }
    }

    /** A real photo from the glasses' camera, at their capture size, while the stream goes on. */
    override fun glassesPhoto() {
        scope.launch {
            val now = currentTimeMillis()
            val heic = stream.capturePhoto()
            val name = heic?.let { outputs.savePhoto(it, now, heic = true) }
            if (name == null) say(Res.string.live_photo_failed, warning = true, icon = VisorIcons.Camera) else say(Res.string.live_saved_glasses_photo, saved = true)
        }
    }

    override fun startBroadcast() {
        val s = settings.value
        val config = outputs.config ?: return say(Res.string.live_nothing_yet)
        val rung = stream.rung.value ?: LADDER.first()
        // H.264 needs about half as much again for the same picture.
        val bitrate = if (s.rtmpCodec == BroadcastCodec.H264) minOf(6_000_000, rung.bitrate * 3 / 2) else rung.bitrate
        outputs.broadcast.start(BroadcastTarget(s.rtmpUrl, s.rtmpKey, s.rtmpCodec), config, rung.frameRate, bitrate) { outputs.aac }
    }

    override fun stopBroadcast() = outputs.broadcast.stop()
    override fun note(text: String) = stream.note(text)
    override fun phoneNetwork(): String? = null
    override suspend fun savedNetworks(): List<String> = emptyList()

    init {
        outputs.note = stream::note
        // The replay ring follows the setting, whoever changes it.
        scope.launch {
            settings.collect { outputs.replay.windowUs = it.replaySeconds * 1_000_000L }
        }
        // Notices go after a few seconds, warnings after longer.
        scope.launch {
            notice.collectLatest { n ->
                if (n == null) return@collectLatest
                delay(if (n.warning) 6_000 else 3_500)
                dismiss(n)
            }
        }
        keepTimeAway()
    }

    /**
     * A recording or a broadcast goes on for the time iOS gives once Visor is left. Before that time runs out the
     * recording is closed and kept, into Photos too, and the broadcast ends, as a stop by hand does.
     */
    private fun keepTimeAway() = scope.launch(Dispatchers.Main) {
        val app = UIApplication.sharedApplication
        var task = UIBackgroundTaskInvalid
        fun end() {
            if (task == UIBackgroundTaskInvalid) return
            app.endBackgroundTask(task)
            task = UIBackgroundTaskInvalid
        }
        combine(outputs.recording, outputs.broadcast.state, outputs.keeping) { r, b, k -> r != null || b.airing || k > 0 }
            .distinctUntilChanged()
            .collectLatest { making ->
                if (!making) return@collectLatest end()
                if (task == UIBackgroundTaskInvalid) task = app.beginBackgroundTaskWithName("Visor Live") {
                    stream.note("Background: iOS ended the Live's time")
                    end()
                }
                while (true) {
                    delay(1_000)
                    if (app.applicationState != UIApplicationState.UIApplicationStateBackground || app.backgroundTimeRemaining > STOP_BEFORE_S) continue
                    stream.note("Background: the time iOS gives is running out; the recording is kept and the broadcast ends")
                    outputs.broadcast.stop()
                    // Apart, so the hold that ends with it does not cut the file short.
                    scope.launch { outputs.stopRecording() }
                    break
                }
            }
    }
}

// What the Live AI servers speak at.
private const val SPEECH_HZ = 24_000
private const val MICROPHONE_WAIT_MS = 5_000L

// The longest side of what the AI is sent: the stream's own, and as much of a photo as a model takes in.
private const val VIEW_SIDE = 1920.0
private const val PHOTO_SIDE = 2048.0

// Enough to finish an MP4 and copy it into Photos.
private const val STOP_BEFORE_S = 10.0

/** The stream's picture on an iPhone: the layer VideoToolbox decodes into, in a view of its own. */
private class LayerPicture(private val live: LiveLayer) : LivePicture {
    @Composable
    override fun View(modifier: Modifier) {
        // Touches go to the screen over it: a tap steps back to the controls.
        UIKitView(factory = { LayerHost(live.layer) }, modifier = modifier, properties = UIKitInteropProperties(interactionMode = null))
    }

    override var onShown: () -> Unit
        get() = live.onShown
        set(value) {
            live.onShown = value
        }

    override fun sample(w: Int, h: Int): IntArray? = live.colours(w, h)

    // Null: the photo comes from the frames the ring holds, decoded at their full size.
    override suspend fun grab(): ByteArray? = null

    fun release() = live.release()
}

@Composable
internal fun rememberLivePicture(live: IosLive): LivePicture {
    val picture = remember(live) { LayerPicture(LiveLayer(live.stream)) }
    DisposableEffect(picture) { onDispose { picture.release() } }
    return picture
}

/** Holds a video layer at its own size. */
internal class LayerHost(private val video: CALayer) : UIView(frame = CGRectZero.readValue()) {
    init {
        layer.addSublayer(video)
        userInteractionEnabled = false
    }

    override fun layoutSubviews() {
        super.layoutSubviews()
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        video.frame = bounds
        CATransaction.commit()
    }
}

/** The Live's settings in the app's defaults, under "live.". */
private class LiveDefaults {
    private val defaults = NSUserDefaults.standardUserDefaults
    val settings = MutableStateFlow(load())

    fun update(change: (LiveSettings) -> LiveSettings) {
        val next = change(settings.value)
        defaults.setBool(next.manual, P + "manual")
        defaults.setObject(next.quality.name, P + "quality")
        defaults.setInteger(next.bitrate.toLong(), P + "bitrate")
        defaults.setInteger(next.frameRate.toLong(), P + "frame_rate")
        defaults.setObject(next.overlays.joinToString(",") { it.name }, P + "overlays")
        defaults.setInteger(next.replaySeconds.toLong(), P + "replay_seconds")
        defaults.setBool(next.listen, P + "listen")
        defaults.setObject(next.rtmpUrl, P + "rtmp_url")
        defaults.setObject(next.rtmpKey, P + "rtmp_key")
        defaults.setObject(next.rtmpCodec.name, P + "rtmp_codec")
        settings.value = next
    }

    private fun load(): LiveSettings {
        val d = LiveSettings()
        fun has(key: String) = defaults.objectForKey(P + key) != null
        fun text(key: String) = defaults.stringForKey(P + key)
        return d.copy(
            manual = if (has("manual")) defaults.boolForKey(P + "manual") else d.manual,
            quality = text("quality")?.let { q -> StreamQuality.entries.firstOrNull { it.name == q } } ?: d.quality,
            bitrate = if (has("bitrate")) defaults.integerForKey(P + "bitrate").toInt() else d.bitrate,
            frameRate = if (has("frame_rate")) defaults.integerForKey(P + "frame_rate").toInt() else d.frameRate,
            overlays = text("overlays")?.split(',')?.mapNotNull { o -> LiveOverlay.entries.firstOrNull { it.name == o } }?.toSet() ?: d.overlays,
            replaySeconds = if (has("replay_seconds")) defaults.integerForKey(P + "replay_seconds").toInt() else d.replaySeconds,
            listen = if (has("listen")) defaults.boolForKey(P + "listen") else d.listen,
            rtmpUrl = text("rtmp_url") ?: d.rtmpUrl,
            rtmpKey = text("rtmp_key") ?: d.rtmpKey,
            rtmpCodec = text("rtmp_codec")?.let { c -> BroadcastCodec.entries.firstOrNull { it.name == c } } ?: d.rtmpCodec,
        )
    }

    private companion object {
        const val P = "live."
    }
}
