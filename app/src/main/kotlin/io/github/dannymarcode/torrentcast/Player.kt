package io.github.dannymarcode.torrentcast

import android.app.ActivityManager
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.util.Log
import io.github.dannymarcode.torrentcast.core.ActivityLog
import io.github.dannymarcode.torrentcast.core.DeviceProfile
import io.github.dannymarcode.torrentcast.core.HlsSession
import io.github.dannymarcode.torrentcast.core.MediaException
import io.github.dannymarcode.torrentcast.core.MediaInfo
import io.github.dannymarcode.torrentcast.core.MediaServer
import io.github.dannymarcode.torrentcast.core.MediaSource
import io.github.dannymarcode.torrentcast.core.Mode
import io.github.dannymarcode.torrentcast.core.Plan
import io.github.dannymarcode.torrentcast.core.Planner
import io.github.dannymarcode.torrentcast.core.StreamSettings
import io.github.dannymarcode.torrentcast.core.Tools
import io.github.dannymarcode.torrentcast.torrent.Streamer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.Charset
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/**
 * Sends videos to the TV and keeps track of what it is doing.
 *
 * If the TV rejects a video, the next heavier way of sending it is tried
 * automatically: original file, then repackaged, then converted.
 * Everything here runs on the main thread unless it says otherwise.
 */
class Player(private val context: Context, private val log: ActivityLog, private val torrents: Torrents) {
    private val scope: CoroutineScope = MainScope()
    private val server = MediaServer()
    private val native = File(context.applicationInfo.nativeLibraryDir)
    private val tools = Tools(File(native, "libffmpeg.so").path, File(native, "libmediaprobe.so").path)
    private val workFolder = File(context.cacheDir, "playback")
    private val choices = context.getSharedPreferences("choices", Context.MODE_PRIVATE)
    private val positions = context.getSharedPreferences("positions", Context.MODE_PRIVATE)

    private val mutableState = MutableStateFlow(PlayerState())
    val state: StateFlow<PlayerState> = mutableState.asStateFlow()

    private val mutableChooseDevice =
        MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Fires when the list of TVs should be shown. */
    val chooseDevice: SharedFlow<Unit> = mutableChooseDevice

    /** Set on the main thread, but read while preparing a video too. */
    @Volatile private var tv: Tv? = null
    private var whenConnected: (() -> Unit)? = null
    private var selectJob: Job? = null
    private var playJob: Job? = null
    private var attempt: Attempt? = null
    private var jumpJob: Job? = null
    private var stallJob: Job? = null
    private var recoveries = 0

    /** Where a jump is heading. The TV keeps reporting the old place until it gets there. */
    private var jumpingTo: Long? = null
    private var jumpSentAt = Long.MAX_VALUE

    /** One try at playing a video in one particular way. */
    private class Attempt(val entry: MediaServer.Entry, val folder: File, source: MediaSource) {
        /** Set if the video is in a torrent, so some of it may still be on its way. */
        val stream = source as? Streamer.StreamedFile
        var plan: Plan? = null
        var url: String? = null
        var failed = false

        /** When the TV was told to play it, and when it first did. */
        var sentAt = 0L
        var playedAt = 0L
        var lastStatus: TvStatus? = null
        @Volatile var session: HlsSession? = null
            private set
        @Volatile var closed = false
            private set

        @Synchronized fun use(session: HlsSession) {
            if (closed) {
                session.close()
                throw MediaException("Cancelled")
            }
            this.session = session
            entry.serveSession(session)
        }

        @Synchronized fun close() {
            closed = true
            entry.withdraw()
            session?.close()
            folder.deleteRecursively()
        }
    }

    init {
        // Anything here was left by a run that was killed.
        workFolder.deleteRecursively()
        workFolder.mkdirs()
        noteLastExit()
        if (choices.getBoolean(TRYING_EXTRAS, false)) {
            log.add("the app closed while trying experimental settings, so they are off now")
            forgetExtras()
        }
    }

    private fun source(video: Video): MediaSource = if (video.torrentId != null) torrents.source(video.uri) else ContentSource(context, video.uri)

    // ---- Choosing a video ----

    fun select(video: Video) {
        selectJob?.cancel()
        mutableState.update { it.copy(selection = Selection(video, settings = usualSettings())) }
        selectJob = scope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    val source = source(video)
                    val complete = (source as? Streamer.StreamedFile)?.isComplete != false
                    val entry = server.publish(source)
                    try {
                        val info = tools.probe(entry.sourceUrl())
                        Triple(info, Planner.plan(info, video.fileName, deviceProfile(), settings = usualSettings()), complete)
                    } finally {
                        entry.withdraw()
                    }
                }
            }
            result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
            mutableState.update { state ->
                val selection = state.selection?.takeIf { it.video == video } ?: return@update state
                state.copy(
                    selection = result.fold(
                        onSuccess = { (info, plan, complete) ->
                            selection.copy(
                                info = info, plan = plan, tracks = Tracks(info.defaultAudio, if (complete) defaultSubtitles(info) else Subtitles.Off),
                                resumeAtMs = savedPosition(video, info),
                            )
                        },
                        onFailure = { selection.copy(error = torrents.problem(video.uri) ?: explain(it)) },
                    ),
                )
            }
        }
    }

    fun changeSelection(tracks: Tracks) = mutableState.update { state ->
        state.copy(selection = state.selection?.copy(tracks = tracks))
    }

    fun changeSelectionSettings(settings: StreamSettings) {
        rememberExtras(settings)
        mutableState.update { state ->
            val selection = state.selection ?: return@update state
            val info = selection.info ?: return@update state
            val plan = Planner.plan(info, selection.video.fileName, deviceProfile(), settings = settings)
            state.copy(selection = selection.copy(settings = settings, plan = plan))
        }
    }

    fun dismissSelection() {
        // Backing out also calls off playing it once a TV is chosen.
        whenConnected = null
        selectJob?.cancel()
        mutableState.update { it.copy(selection = null) }
    }

    /** Subtitles marked "forced" translate the odd foreign line, so they belong on by default. */
    private fun defaultSubtitles(info: MediaInfo): Subtitles =
        info.subtitles.firstOrNull { it.isForced && it.isText }?.let { Subtitles.Embedded(it) } ?: Subtitles.Off

    // ---- Playing ----

    fun playSelection(fromStart: Boolean) {
        val selection = state.value.selection ?: return
        val from = if (fromStart) 0 else selection.resumeAtMs
        val begin = {
            // Of whatever this one is taking over from.
            savePosition()
            dismissSelection()
            recoveries = 0
            start(selection.video, selection.info, selection.tracks, from, Mode.DIRECT, selection.settings)
        }
        if (tv != null) {
            begin()
        } else {
            whenConnected = begin
            mutableChooseDevice.tryEmit(Unit)
        }
    }

    fun changeTracks(tracks: Tracks) {
        val now = state.value.now ?: return
        start(now.video, now.info, tracks, now.positionMs, Mode.DIRECT, now.settings)
    }

    /** Every video starts on Automatic, except that the experimental extras are remembered. */
    private fun usualSettings() =
        StreamSettings(useChip = choices.getBoolean(USE_CHIP, false), easeOff = choices.getBoolean(EASE_OFF, false))

    private fun rememberExtras(settings: StreamSettings) =
        choices.edit().putBoolean(USE_CHIP, settings.useChip).putBoolean(EASE_OFF, settings.easeOff).apply()

    private fun forgetExtras() = choices.edit().clear().apply()

    /** Marks experimental settings as on trial, so that if they bring down the app they aren't used again. */
    private fun tryingExtras(trying: Boolean) = choices.edit().putBoolean(TRYING_EXTRAS, trying).commit()

    private fun noteLastExit() {
        log.add("--- started version ${runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull()}")
        if (Build.VERSION.SDK_INT >= 30) runCatching {
            context.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(null, 0, 1).firstOrNull()?.let {
                log.add("last time it closed: reason ${it.reason}, ${it.description ?: "no description"}")
            }
        }
        val usual = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            log.add("CRASH ${error.stackTraceToString().take(2500)}")
            usual?.uncaughtException(thread, error)
        }
    }

    /** Carries on from the same place with new settings. */
    fun changeSettings(settings: StreamSettings) {
        val now = state.value.now ?: return
        rememberExtras(settings)
        start(now.video, now.info, now.tracks, now.positionMs, Mode.DIRECT, settings)
    }

    /** For when the TV accepts a video but shows it badly. */
    fun convertInstead() {
        val now = state.value.now ?: return
        start(now.video, now.info, now.tracks, now.positionMs, Mode.CONVERT)
    }

    fun retry() {
        val now = state.value.now ?: return
        recoveries = 0
        val again = { start(now.video, now.info, now.tracks, now.positionMs, Mode.DIRECT) }
        if (tv != null) {
            again()
        } else {
            whenConnected = again
            mutableChooseDevice.tryEmit(Unit)
        }
    }

    fun togglePause() {
        val tv = tv ?: return
        if (state.value.now?.phase == Phase.PAUSED) tv.play() else tv.pause()
    }

    /**
     * Jumps to [positionMs]. If the phone has to convert or repackage that part first,
     * the TV carries on until it's ready instead of sitting on a loading circle.
     */
    fun seekTo(positionMs: Long) {
        val now = state.value.now ?: return
        val current = attempt ?: return
        val target = positionMs.coerceIn(0, (now.durationMs - 1000).coerceAtLeast(0))
        jumpingTo = target
        jumpSentAt = Long.MAX_VALUE
        recoveries = 0
        updateNow { it.copy(positionMs = target) }
        log.add("jump to ${target / 1000} s")

        jumpJob?.cancel()
        val session = current.session
        val plan = current.plan
        current.stream?.prepareFor(current.stream.at(target, now.durationMs))
        if (session == null || plan == null) {
            sendJump(target)
            return
        }
        updateNow { it.copy(message = "Getting that part ready") }
        jumpJob = scope.launch {
            val seconds = target / 1000.0
            withContext(Dispatchers.IO) {
                runCatching {
                    session.prepareJump(plan.segmentAt(seconds))
                    // Near the end of a segment the TV needs the next one almost at once.
                    session.segment(plan.segmentAt(seconds + 1.5))
                }
            }
            if (current !== attempt) return@launch
            updateNow { it.copy(message = "") }
            sendJump(target)
        }
    }

    private fun sendJump(target: Long) {
        jumpSentAt = SystemClock.elapsedRealtime()
        tv?.seek(target)
    }

    fun setVolume(volume: Float) {
        mutableState.update { it.copy(volume = volume) }
        tv?.setVolume(volume)
    }

    fun stop() {
        savePosition()
        tv?.stop()
        clearPlayback()
    }

    private fun clearPlayback() {
        tryingExtras(false)
        playJob?.cancel()
        closeAttempt()
        mutableState.update { it.copy(now = null) }
    }

    private fun closeAttempt() {
        jumpJob?.cancel()
        stallJob?.cancel()
        stallJob = null
        jumpingTo = null
        val old = attempt ?: return
        attempt = null
        // Stopping the converter can take a moment.
        cleanup.execute { old.close() }
    }

    private fun start(
        video: Video, known: MediaInfo?, tracks: Tracks, fromMs: Long, atLeast: Mode,
        settings: StreamSettings = StreamSettings(), message: String = "Getting the video ready",
    ) {
        playJob?.cancel()
        closeAttempt()
        mutableState.update {
            it.copy(now = NowPlaying(video, known, tracks, Phase.PREPARING, message, settings = settings, positionMs = fromMs, durationMs = known.durationMs))
        }
        PlaybackService.start(context)

        playJob = scope.launch {
            try {
                // Two conversions at once could use more memory than the phone has to spare.
                withContext(Dispatchers.IO) { cleanup.submit {}.get() }
                val address = (tv ?: throw MediaException("Connect to a TV first.")).address
                val host = withContext(Dispatchers.IO) { address?.let(MediaServer::addressFacing) }
                    ?: throw MediaException("Your phone isn't on Wi-Fi. Join the same network as your TV and try again.")
                val source = withContext(Dispatchers.IO) { source(video) }
                val current = Attempt(server.publish(source), File(workFolder, System.nanoTime().toString()), source)
                attempt = current
                withContext(Dispatchers.IO) { prepare(current, video, known, tracks, fromMs, atLeast, settings) }
                load(current, video, tracks, host, fromMs)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Something newer has taken over. Its predecessor's problems are of no interest.
                ensureActive()
                if (!backToAutomatic("preparing failed: ${e.message}")) fail(e)
            }
        }
    }

    /**
     * Chosen settings are a bonus and must never be the reason a video won't play. If they
     * don't work out, carries on from the same place on Automatic. False if already on it.
     */
    private fun backToAutomatic(reason: String): Boolean {
        val now = state.value.now ?: return false
        // The extras only matter when converting, so don't blame them for anything else.
        val extras = now.settings.hasExtras && now.mode == Mode.CONVERT
        if (!extras && now.settings.withoutExtras().isAutomatic || tv == null) return false
        log.add("back to automatic from ${now.settings}: $reason")
        if (extras) forgetExtras()
        start(
            now.video, now.info, now.tracks, now.positionMs, Mode.DIRECT,
            message = if (extras) "The experimental settings didn't manage this, so going back to the usual way"
            else "Those settings didn't work, so going back to automatic",
        )
        return true
    }

    /** Works out how to send the video and gets the beginning ready. Runs off the main thread. */
    private fun prepare(
        current: Attempt, video: Video, known: MediaInfo?, tracks: Tracks, fromMs: Long, atLeast: Mode, settings: StreamSettings,
    ) {
        current.folder.mkdirs()
        val entry = current.entry
        val device = deviceProfile()
        var info = known ?: tools.probe(entry.sourceUrl())
        val stream = current.stream
        // Text subtitles are spread through the whole file, so they have to wait until all of it is here.
        val chosen = if ((tracks.subtitles as? Subtitles.Embedded)?.track?.isText == true && stream?.isComplete == false) Subtitles.Off else tracks.subtitles
        val embedded = (chosen as? Subtitles.Embedded)?.track
        val burnIn = embedded?.takeIf { !it.isText }
        val audio = info.audio.firstOrNull { it.index == tracks.audio?.index } ?: info.defaultAudio

        if (atLeast < Mode.CONVERT && burnIn == null && stream?.isComplete != false && Planner.needsScan(info, device, settings)) {
            say("Reading the whole file. This can take a minute")
            info = tools.probe(entry.sourceUrl(), scan = true)
        }
        val plan = Planner.plan(info, video.fileName, device, audio, burnIn, atLeast, settings)
        current.plan = plan
        if (plan.mode == Mode.CONVERT && plan.settings.hasExtras) tryingExtras(true)
        // Enough to see how it got going, plus anything that goes wrong later.
        val requests = AtomicInteger()
        entry.onRequest = { what, status -> if (requests.incrementAndGet() <= 12 || status != 200) log.add("TV asked for $what: $status") }
        updateNow { it.copy(info = info, plan = plan, durationMs = info.durationMs, tracks = Tracks(audio, chosen)) }

        if (embedded?.isText == true) {
            say("Getting the subtitles")
            val file = File(current.folder, "subtitles.vtt")
            tools.extractSubtitles(entry.sourceUrl(), embedded.index, file)
            entry.serveSubtitles(file)
        } else if (chosen is Subtitles.External) {
            if (stream != null) say("Getting the subtitles")
            entry.serveSubtitles(convertSubtitles(chosen, current.folder))
        }
        if (stream != null) waitForEnough(current, stream, video, info, fromMs)

        if (plan.mode == Mode.DIRECT) {
            entry.serveDirect(plan.contentType)
        } else {
            say(if (plan.mode == Mode.CONVERT) "Converting the first few seconds" else "Getting the video ready")
            val session = HlsSession(plan, tools, File(current.folder, "video"), log, sourceUrl = entry::sourceUrl)
            current.use(session)
            session.onChipFailed = { reason -> scope.launch { if (current === attempt) backToAutomatic("video chip: $reason") } }
            session.prepare(plan.segmentAt(fromMs / 1000.0), entry.sourceUrl()) {
                say("Your phone can't keep up in 1080p, so switching to 720p")
            }
        }
    }

    /**
     * Waits until enough of a torrent has arrived to start playing without stopping again straight
     * away. The slower it comes in compared with how fast it plays, the longer the head start.
     */
    private fun waitForEnough(current: Attempt, stream: Streamer.StreamedFile, video: Video, info: MediaInfo, fromMs: Long) {
        val perSecond = (stream.size / info.duration).coerceAtLeast(1.0)
        // Data for a moment isn't exactly where its share of the time would suggest.
        val from = (stream.at(fromMs, info.durationMs) - (perSecond * 4).toLong()).coerceAtLeast(0)
        stream.prepareFor(from)
        while (true) {
            if (current.closed) throw MediaException("Cancelled")
            torrents.problem(video.uri)?.let { throw MediaException(it) }
            val figures = torrents.figures(video.uri)
            val seconds = if (figures.rate > perSecond * 1.5) 16 else if (figures.rate > perSecond) 30 else 60
            val needed = minOf(stream.size - from, (perSecond * seconds).toLong() + 1_000_000)
            val ready = stream.readyFrom(from)
            if (ready >= needed) break
            val speed = if (figures.peers == 0) "looking for others who have it" else "%.1f MB/s".format(figures.rate / 1e6)
            say(if (torrents.needsWifi(video.uri)) WAITING_FOR_WIFI else "Downloading enough to start: ${ready * 100 / needed}%, $speed")
            Thread.sleep(300)
        }
        log.add("%.0f%% downloaded when starting".format(stream.progress * 100))
    }

    /** Whether the TV has caught up with the download, or is about to. */
    private fun hasCaughtUp(current: Attempt): Boolean {
        val stream = current.stream ?: return false
        val now = state.value.now ?: return false
        if (now.durationMs <= 0) return false
        val at = stream.at(now.positionMs, now.durationMs)
        val tenSeconds = stream.size * 10_000 / now.durationMs
        return stream.readyFrom(at) < minOf(tenSeconds, stream.size - at)
    }

    private fun Streamer.StreamedFile.at(positionMs: Long, durationMs: Long): Long =
        if (durationMs <= 0) 0 else (size.toDouble() * positionMs / durationMs).toLong().coerceIn(0, size)

    private fun load(current: Attempt, video: Video, tracks: Tracks, host: String, fromMs: Long) {
        if (current !== attempt) return
        val tv = tv ?: throw MediaException("The connection to the TV was lost.")
        val plan = current.plan!!
        val url = if (plan.mode == Mode.DIRECT) current.entry.directUrl(host) else current.entry.playlistUrl(host)
        val shape = plan.info.video?.let { "${it.codec} ${it.width}x${it.height} ${it.pixelFormat} %.3f fps".format(it.fps) }
        log.add("sending ${video.fileName} ($shape) to ${tv.model} as ${plan.mode} from ${fromMs / 1000} s, ${plan.settings}")
        current.sentAt = SystemClock.elapsedRealtime()
        current.url = url

        val subtitles = tracks.subtitles
        val asText = subtitles is Subtitles.External || subtitles is Subtitles.Embedded && subtitles.track.isText
        updateNow { it.copy(phase = Phase.BUFFERING, message = "") }
        tv.load(
            TvMedia(
                url = url, contentType = plan.contentType, title = video.title,
                durationMs = plan.info.durationMs, startMs = fromMs,
                subtitlesUrl = if (asText) current.entry.subtitlesUrl(host) else null,
                subtitlesLanguage = (subtitles as? Subtitles.Embedded)?.track?.language?.ifEmpty { null } ?: "en",
                fragmented = plan.fragmented,
            ),
        ) { accepted, detail -> if (!accepted) rejected(current, detail) }
    }

    /** The TV couldn't play it, so move on to the next way of sending it. */
    private fun rejected(current: Attempt, reason: String) {
        if (current !== attempt || current.failed) return
        current.failed = true
        val now = state.value.now ?: return
        val mode = current.plan?.mode ?: return
        Log.w(TAG, "TV rejected ${mode.name}: $reason")
        log.add("TV rejected ${mode.name}: $reason")
        when {
            current.entry.contacted && waitAndCarryOn(current) -> Unit
            !current.entry.contacted -> fail(
                MediaException(
                    "Your TV couldn't reach your phone. Check they're on the same Wi-Fi (not a guest network) " +
                        "and turn off any VPN, or let it reach your local network.",
                ),
            )
            backToAutomatic("TV rejected it") -> Unit
            mode == Mode.CONVERT -> fail(MediaException("Your TV couldn't play this video, even after converting it."))
            else -> start(
                now.video, now.info, now.tracks, now.positionMs, Mode.entries[mode.ordinal + 1],
                now.settings, message = "Your TV didn't accept that. Trying another way",
            )
        }
    }

    /** If the TV gave up only because the download fell behind, starts again from there once there is enough. */
    private fun waitAndCarryOn(current: Attempt): Boolean {
        val now = state.value.now ?: return false
        if (!hasCaughtUp(current)) return false
        log.add("the download fell behind at ${now.positionMs / 1000} s")
        start(now.video, now.info, now.tracks, now.positionMs, now.mode ?: Mode.DIRECT, now.settings, WAITING)
        return true
    }

    /** The video ended long before it should have. Never just close without a word. */
    private fun stoppedEarly(current: Attempt, reason: String) {
        if (current !== attempt || current.failed) return
        current.failed = true
        val now = state.value.now ?: return
        log.add("TV stopped early: $reason")
        when {
            waitAndCarryOn(current) -> Unit
            backToAutomatic("TV stopped early") -> Unit
            recoveries < 2 -> {
                recoveries++
                start(
                    now.video, now.info, now.tracks, now.positionMs, now.mode ?: Mode.DIRECT, now.settings,
                    "Your TV stopped the video, so starting it again",
                )
            }
            else -> fail(MediaException("Your TV keeps stopping this video. You can copy a report from the menu, under About TorrentCast."))
        }
    }

    private fun fail(error: Throwable) {
        Log.e(TAG, "playback failed", error)
        log.add("failed: $error ${error.cause?.message.orEmpty().takeLast(300)}")
        tryingExtras(false)
        closeAttempt()
        updateNow { it.copy(phase = Phase.FAILED, message = torrents.problem(it.video.uri) ?: explain(error)) }
    }

    private fun say(message: String) = updateNow { if (it.phase == Phase.PREPARING) it.copy(message = message) else it }

    private fun updateNow(change: (NowPlaying) -> NowPlaying) =
        mutableState.update { state -> state.copy(now = state.now?.let(change)) }

    private fun explain(error: Throwable) =
        if (error is MediaException) {
            error.message!!
        } else {
            // Not expected, so include what's needed to track it down.
            "Something went wrong in TorrentCast. Please report this: ${error.javaClass.simpleName}, ${error.message}"
        }

    private fun readSubtitles(uri: Uri): ByteArray {
        if (uri.scheme != "torrent") return context.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
        val source = torrents.source(uri)
        check(source.size < 20_000_000)
        val until = SystemClock.elapsedRealtime() + 60_000
        source.open { SystemClock.elapsedRealtime() < until }.use { reader ->
            val all = ByteArray(source.size.toInt())
            val some = ByteArray(64 * 1024)
            var done = 0
            while (done < all.size) {
                val count = reader.read(done.toLong(), some, minOf(some.size, all.size - done))
                some.copyInto(all, done, 0, count)
                done += count
            }
            return all
        }
    }

    /** Subtitle files are often in an old Windows encoding, so fall back to that when they aren't UTF-8. */
    private fun convertSubtitles(subtitles: Subtitles.External, folder: File): File {
        val bytes = runCatching { readSubtitles(subtitles.uri) }
            .getOrElse { throw MediaException("That subtitle file couldn't be opened.", it) }
        val hasUtf16Mark = bytes.size > 1 && (bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() || bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte())
        val text = if (hasUtf16Mark) {
            String(bytes, Charsets.UTF_16)
        } else {
            runCatching {
                Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
            }.getOrElse { String(bytes, Charset.forName("windows-1252")) }
        }
        val original = File(folder, "original.sub").apply { writeText(text.removePrefix("\uFEFF")) }
        return File(folder, "subtitles.vtt").also { tools.extractSubtitles(original.path, 0, it) }
    }

    // ---- Remembering where you were ----

    private fun savedPosition(video: Video, info: MediaInfo): Long =
        positions.getLong(key(video), 0).takeIf { it < info.durationMs * 95 / 100 } ?: 0

    private fun savePosition() {
        val now = state.value.now ?: return
        torrents.noteWatched(now.video, now.positionMs, now.durationMs)
        positions.edit().apply {
            if (now.positionMs > 30_000) putLong(key(now.video), now.positionMs) else remove(key(now.video))
        }.apply()
    }

    private fun key(video: Video) = "${video.fileName}/${video.size}"

    // ---- What the TV tells us ----

    fun castUnavailable(problem: String) = mutableState.update { it.copy(castProblem = problem) }

    fun connected(tv: Tv) {
        this.tv = tv
        log.add("connected to ${tv.name}, ${tv.model}")
        mutableState.update { it.copy(device = tv.name, deviceModel = tv.model) }
        val waiting = whenConnected
        whenConnected = null
        waiting?.invoke()
    }

    /** [error] is 0 when someone chose to disconnect. */
    fun disconnected(error: Int = 0) {
        if (tv != null || error != 0) log.add("TV disconnected, code $error")
        whenConnected = null
        savePosition()
        if (error != 0 && state.value.now != null) {
            if (state.value.now?.settings?.hasExtras == true) forgetExtras()
            fail(MediaException("Your TV disconnected. Try again, or restart it if this keeps happening."))
        } else {
            clearPlayback()
        }
        tv = null
        mutableState.update { it.copy(device = null) }
    }

    fun volumeChanged(volume: Float) = mutableState.update { it.copy(volume = volume) }

    fun progress(url: String?, positionMs: Long) {
        if (url == null || url != attempt?.url) return
        jumpingTo?.let { target ->
            // Still showing the old place. After a while, believe the TV instead.
            val patient = jumpSentAt == Long.MAX_VALUE || SystemClock.elapsedRealtime() - jumpSentAt < 20_000
            if (abs(positionMs - target) > 6_000 && patient) return
            jumpingTo = null
        }
        val before = state.value.now?.positionMs ?: 0
        updateNow { if (it.phase == Phase.PLAYING || it.phase == Phase.PAUSED) it.copy(positionMs = positionMs) else it }
        val playedAt = attempt?.playedAt ?: 0
        if (playedAt > 0 && SystemClock.elapsedRealtime() - playedAt > 30_000 && choices.getBoolean(TRYING_EXTRAS, false)) tryingExtras(false)
        // Save every 10 seconds in case the app is killed.
        if (before / 10_000 != positionMs / 10_000) savePosition()
    }

    /** [url] is what the TV says this is about, which can be the video before. */
    fun status(url: String?, status: TvStatus) {
        val current = attempt ?: return
        if (current.url == null || url != null && url != current.url) return
        if (status != current.lastStatus) log.add("TV says $status")
        current.lastStatus = status
        watchForStall(current, status)
        when (status) {
            TvStatus.BUFFERING -> updateNow {
                it.copy(phase = Phase.BUFFERING, message = if (it.message.isEmpty() && hasCaughtUp(current)) WAITING else it.message)
            }
            TvStatus.PLAYING -> {
                if (current.playedAt == 0L) current.playedAt = SystemClock.elapsedRealtime()
                updateNow { it.copy(phase = Phase.PLAYING, message = if (it.message == WAITING) "" else it.message) }
            }
            TvStatus.PAUSED -> updateNow { it.copy(phase = Phase.PAUSED) }
            TvStatus.FAILED -> rejected(current, "playback error")
            TvStatus.FINISHED -> {
                val now = state.value.now ?: return
                if (now.durationMs - now.positionMs > maxOf(60_000, now.durationMs / 10)) {
                    stoppedEarly(current, "it says it finished at ${now.positionMs / 1000} s")
                } else {
                    positions.edit().remove(key(now.video)).apply()
                    torrents.noteWatched(now.video, 0, now.durationMs, finished = true)
                    clearPlayback()
                }
            }
            TvStatus.CANCELLED -> when {
                // About the video that this one is replacing.
                state.value.now?.phase == Phase.BUFFERING -> Unit
                current.playedAt == 0L || SystemClock.elapsedRealtime() - current.playedAt < 15_000 ->
                    stoppedEarly(current, "it was cancelled")
                // Someone stopped it with another remote.
                else -> stop()
            }
        }
    }

    /** If the TV sits loading for too long, send it the video again from the same place, which starts afresh. */
    private fun watchForStall(current: Attempt, status: TvStatus) {
        if (status != TvStatus.BUFFERING) {
            stallJob?.cancel()
            stallJob = null
            return
        }
        if (stallJob != null) return
        stallJob = scope.launch {
            delay(STALL_MS)
            // Sending it again wouldn't make the download any faster.
            while (hasCaughtUp(current)) {
                updateNow { if (it.phase == Phase.BUFFERING) it.copy(message = WAITING) else it }
                delay(1000)
                if (!hasCaughtUp(current)) delay(STALL_MS)
            }
            val now = state.value.now ?: return@launch
            if (current !== attempt || recoveries >= 2 || jumpJob?.isActive == true) return@launch
            if (backToAutomatic("TV stuck loading")) return@launch
            recoveries++
            log.add("TV has been loading for ${STALL_MS / 1000} s, so starting it again")
            start(now.video, now.info, now.tracks, now.positionMs, now.mode ?: Mode.DIRECT, message = "Your TV got stuck, so starting it again")
        }
    }

    // ---- Details for the curious ----

    /** What the converter is managing right now. */
    fun liveFigures(): LiveFigures? = attempt?.session?.let { LiveFigures(it.speed(), it.bitrate(), it.quality) }

    /** Compares a converted piece with the original, from 0 to 1. Slow, so call it off the main thread. */
    fun measureSimilarity(): Double? {
        val current = attempt ?: return null
        if (current.plan?.mode != Mode.CONVERT) return null
        return runCatching { current.session?.similarity(current.entry.sourceUrl()) }.getOrNull()
    }

    fun recentActivity(): String = log.toString()

    fun note(text: String) = log.add(text)

    private fun deviceProfile() = DeviceProfile.forModel(tv?.model)

    private companion object {
        const val TAG = "TorrentCast"
        const val USE_CHIP = "use video chip"
        const val EASE_OFF = "ease off"
        const val TRYING_EXTRAS = "trying extras"
        const val STALL_MS = 25_000L
        const val WAITING = "Waiting for more to download"
        val cleanup = Executors.newSingleThreadExecutor()
    }
}

private val MediaInfo?.durationMs: Long get() = ((this?.duration ?: 0.0) * 1000).toLong()
