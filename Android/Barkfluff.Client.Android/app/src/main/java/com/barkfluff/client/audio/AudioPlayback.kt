package com.barkfluff.client.audio

import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Bundle
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.barkfluff.client.R
import com.barkfluff.client.adapter.AttachmentLoader
import com.barkfluff.client.adapter.FileMediaAttachmentLoader
import com.barkfluff.client.cache.ChatCacheRepository
import com.barkfluff.client.cache.CacheScope
import com.barkfluff.client.data.GlobalParam
import com.barkfluff.client.domain.gateway.FileMediaGateway
import com.barkfluff.client.utils.FileCache
import com.barkfluff.client.utils.MediaSessionGate
import com.barkfluff.client.calls.CallEventsService
import com.barkfluff.client.voice.VoicePlaybackSpeed
import com.google.common.util.concurrent.ListenableFuture
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal typealias VoiceKey = Triple<Long, Int, String>

data class AudioTrack(
    val fileId: String,
    val chatId: String = "",
    val chatTitle: String = "",
    val senderName: String = "",
    val messageId: Long = 0L,
    val isVoice: Boolean = true,
    val isGroupChat: Boolean = false,
    val otherUserId: Long = 0L,
    /** Строка чата, в которой стоит трек. У пересланного [messageId] указывает на оригинал. */
    val rowId: Long = 0L,
    /** Номер голосового внутри строки. */
    val rowIndex: Int = 0,
) {
    internal val voiceKey: VoiceKey get() = Triple(rowId, rowIndex, fileId)
}

data class PlaybackState(
    val track: AudioTrack? = null,
    val isPlaying: Boolean = false,
    val positionMillis: Long = 0L,
    val durationMillis: Long = 0L,
    val speed: Float = 1f,
    val hasError: Boolean = false,
)

/** One controller shared by chat, profile and the app player; the service owns the actual player. */
@Singleton
class AudioPlayback @Inject constructor(
    @ApplicationContext private val context: Context,
    private val calls: CallEventsService,
    cache: ChatCacheRepository,
    private val fileMedia: FileMediaGateway,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutableState = MutableStateFlow(PlaybackState(speed = VoicePlaybackSpeed.read(context)))
    val state: StateFlow<PlaybackState> = mutableState.asStateFlow()
    private var connection: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null
    private var progressJob: Job? = null
    private var playRequest = 0L
    internal val lyrics = MutableStateFlow<Pair<String, List<TimedLine>>?>(null)
    internal fun selectedFile(track: AudioTrack): File? = selection?.takeIf { it.first == track }?.second
    private var musicSpeed = 1f
    private var musicPitch = 1f
    internal fun musicParameters() = musicSpeed to musicPitch
    internal fun adjustMusic(speed: Float, pitch: Float) {
        musicSpeed = speed.coerceIn(0.5f, 2f)
        musicPitch = pitch.coerceIn(0.5f, 2f)
        controller?.let(::applySpeed)
    }

    private var selection: Pair<AudioTrack, File>? = null
    private val queue = VoiceQueue()
    private var preloadJob: Job? = null
    /** Загрузчик привязан к медиасессии, в которой создан, поэтому у каждой очереди он свой. */
    internal var queueLoader: () -> AttachmentLoader = { FileMediaAttachmentLoader(fileMedia) }
    private var recordingActive = false
    val playbackAllowed: Boolean get() = !recordingActive && calls.currentCall.value?.isTerminal != false

    fun setRecordingActive(active: Boolean) {
        if (recordingActive == active) return
        recordingActive = active
        if (active) pause()
    }

    private val speedPreferences = context.getSharedPreferences("voice_playback", Context.MODE_PRIVATE)
    private val speedListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "speed") scope.launch {
            controller?.let(::applySpeed)
            if (controller == null) mutableState.value = mutableState.value.copy(speed = VoicePlaybackSpeed.read(context)) else snapshot()
        }
    }

    private val accountPreferences = GlobalParam(context).sharedPreferences
    private var accountScope = CacheScope.from(GlobalParam(context))
    private val accountListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        scope.launch {
            val currentScope = CacheScope.from(GlobalParam(context))
            if (currentScope != accountScope) { accountScope = currentScope; stop() }
        }
    }

    init {
        accountPreferences.registerOnSharedPreferenceChangeListener(accountListener)
        speedPreferences.registerOnSharedPreferenceChangeListener(speedListener)
        scope.launch { calls.currentCall.collect { if (it != null && !it.isTerminal) pause() } }
        scope.launch { cache.clearedEvents.collect { stop() } }
        scope.launch {
            cache.removedMessages.collect { if (it.scope == accountScope) onMessagesRemoved(it.chatId, it.messageIds) }
        }
    }

    /** [voices] — все голосовые чата по порядку: после [track] сами включаются следующие за ним. */
    fun play(track: AudioTrack, file: File, voices: List<AudioTrack> = emptyList()) {
        if (!playbackAllowed) return
        preloadJob?.cancel()
        queue.start(track, voices)
        start(track, file)
        preloadQueue()
    }

    private fun start(track: AudioTrack, file: File) {
        if (!file.isFile) {
            stop()
            mutableState.value = PlaybackState(track = track, speed = VoicePlaybackSpeed.read(context), hasError = true)
            return
        }
        selection = track to file
        mutableState.value = PlaybackState(track = track, speed = VoicePlaybackSpeed.read(context))
        val request = ++playRequest
        withController { player ->
            if (request != playRequest) return@withController
            player.setMediaItem(mediaItem(track, file))
            applySpeed(player)
            player.prepare()
            player.play()
            syncQueue(player)
        }
    }

    private fun mediaItem(track: AudioTrack, file: File): MediaItem {
        val extras = Bundle().apply {
            putString("chat_id", track.chatId)
            putString("chat_title", track.chatTitle)
            putString("sender_name", track.senderName)
            putLong("message_id", track.messageId)
            putBoolean("is_voice", track.isVoice)
            putBoolean("is_group_chat", track.isGroupChat)
            putLong("other_user_id", track.otherUserId)
            putLong("row_id", track.rowId)
            putInt("row_index", track.rowIndex)
        }
        val title = track.senderName.ifBlank {
            context.getString(if (track.isVoice) R.string.voice_playback_title else R.string.attachment_file)
        }
        return MediaItem.Builder()
            .setMediaId(track.fileId)
            .setUri(Uri.fromFile(file))
            .setMediaMetadata(MediaMetadata.Builder().setTitle(title).setArtist(track.chatTitle).setExtras(extras).build())
            .build()
    }

    /** Список открытого чата изменился; [voices] вызывается, только если очередь принадлежит этому чату. */
    fun updateQueue(chatId: String, voices: () -> List<AudioTrack>) {
        if (queue.current?.chatId != chatId) return
        queue.update(voices())
        controller?.let(::syncQueue)
        preloadQueue()
    }

    /** Файл удаляют из кеша: текущий трек останавливается, ожидающее голосовое пропускается. */
    fun removeFile(fileId: String) {
        if (state.value.track?.fileId == fileId) stop()
        else if (queue.removeFile(fileId)) onQueueReduced()
    }

    /** [messageIds] == null означает, что скрыт весь чат. */
    internal fun onMessagesRemoved(chatId: String, messageIds: Set<Long>?) {
        val track = state.value.track ?: return
        if (!track.chatId.equals(chatId, ignoreCase = true)) return
        val rowId = if (track.rowId > 0L) track.rowId else track.messageId
        if (messageIds == null || rowId in messageIds) stop()
        else if (queue.removeRows(messageIds)) onQueueReduced()
    }

    private fun onQueueReduced() {
        // Загрузка могла относиться к убранному голосовому: начинаем заново с актуальной очереди.
        preloadJob?.cancel()
        controller?.let(::syncQueue)
        preloadQueue()
    }

    private fun preloadQueue() {
        if (preloadJob?.isActive == true || queue.nextToLoad() == null) return
        val loader = queueLoader()
        val session = MediaSessionGate.capture(FileCache.currentScopeId())
        preloadJob = scope.launch {
            while (true) {
                val next = queue.nextToLoad() ?: break
                val file = loadQueued(loader, next.fileId)
                // Сессия закрыта: очередь завершит stop() при смене аккаунта, голосовые не считаются недоступными.
                if (session != null && !MediaSessionGate.isCurrent(session)) return@launch
                if (file != null) queue.loaded(next, file) else queue.skip(next)
                controller?.let(::syncQueue)
            }
        }
    }

    private suspend fun loadQueued(loader: AttachmentLoader, fileId: String): File? = withContext(Dispatchers.IO) {
        try {
            (loader.cached(fileId) ?: loader.download(fileId))?.takeIf(::hasAudioSample)
        } catch (_: CancellationException) {
            // Кеш прерывает загрузку и сам, например при удалении файла. Это отказ, а не отмена очереди.
            ensureActive()
            null
        }
    }

    // Нечитаемый следующий файл может задержать плеер в BUFFERING ещё до перехода к нему.
    private fun hasAudioSample(file: File): Boolean = runCatching {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            val audio = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return@runCatching false
            extractor.selectTrack(audio)
            extractor.sampleTrackIndex == audio
        } finally {
            extractor.release()
        }
    }.getOrDefault(false)

    /**
     * Держит в плейлисте текущее голосовое и загруженные следующие. Они должны попасть туда до конца текущего:
     * после STATE_ENDED сервис выходит из foreground, и продолжить из фона система может не дать.
     */
    private fun syncQueue(player: MediaController) {
        val currentItem = player.currentMediaItem ?: return
        if (queue.current == null || currentItem.toTrack().voiceKey != queue.current?.voiceKey) return
        if (player.currentMediaItemIndex > 0) player.removeMediaItems(0, player.currentMediaItemIndex)
        val ready = queue.ready()
        val queued = (1 until player.mediaItemCount).map { player.getMediaItemAt(it).toTrack().voiceKey }
        val kept = queued.zip(ready).takeWhile { (key, next) -> key == next.first.voiceKey }.size
        if (kept < queued.size) player.removeMediaItems(kept + 1, player.mediaItemCount)
        if (kept < ready.size) player.addMediaItems(ready.drop(kept).map { (track, file) -> mediaItem(track, file) })
        continueQueue(player)
    }

    /** Продолжает очередь, если плеер остановился раньше, чем следующее голосовое попало в плейлист, или на битом файле. */
    private fun continueQueue(player: MediaController) {
        val ended = player.playbackState == Player.STATE_ENDED
        // Ошибку голосового, которое выбрал сам пользователь, показываем, а не пропускаем.
        val failed = player.playerError != null && queue.hasAdvanced
        if (!ended && !failed) return
        if (!queue.hasPending) {
            // Очередь закончилась: голосовое, пришедшее позже, само не включится.
            queue.clear()
            return
        }
        if (!player.playWhenReady || !playbackAllowed || !player.hasNextMediaItem()) return
        player.seekToNextMediaItem()
        if (failed) player.prepare()
    }

    private fun onPlayerEvents(player: MediaController) {
        val track = player.currentMediaItem?.toTrack() ?: return
        queue.advanceTo(track)?.let { file ->
            selection = track to file
            preloadQueue()
        }
        syncQueue(player)
    }

    fun pause() {
        playRequest++
        controller?.pause()
        snapshot()
    }

    /** Профиль и закреплённые сообщения продолжают текущий файл без очереди чата. */
    fun resumeSingle() {
        if (!playbackAllowed) return
        preloadJob?.cancel()
        queue.clear()
        controller?.let { player ->
            val next = player.currentMediaItemIndex + 1
            if (next < player.mediaItemCount) player.removeMediaItems(next, player.mediaItemCount)
        }
        resume()
    }

    fun resume() {
        if (!playbackAllowed) return
        val player = controller
        if (player == null || player.currentMediaItem == null) {
            selection?.let { (track, file) -> start(track, file) }
            return
        }
        if (player.playerError != null) player.prepare()
        if (player.playbackState == Player.STATE_ENDED) {
            if (queue.hasPending) {
                // play() начал бы текущее голосовое заново, а очередь ждёт следующее.
                player.playWhenReady = true
                syncQueue(player)
                return
            }
            player.seekTo(0L)
        }
        applySpeed(player)
        player.play()
    }

    fun seekTo(positionMillis: Long) {
        controller?.let {
            // После окончания трека playWhenReady остаётся true: без паузы seek из ENDED сам запускает воспроизведение.
            if (it.playbackState == Player.STATE_ENDED) it.pause()
            it.seekTo(positionMillis.coerceIn(0L, it.duration.coerceAtLeast(0L)))
        }
        snapshot()
    }

    private var resumeAfterScrub = false

    /** Начало перетаскивания таймлайна: играющий трек ставится на паузу до [endScrub]. */
    fun beginScrub() {
        resumeAfterScrub = controller?.isPlaying == true
        if (resumeAfterScrub) pause()
    }

    /** Конец перетаскивания: воспроизведение продолжается, только если трек играл до начала. */
    fun endScrub() {
        if (resumeAfterScrub) {
            resumeAfterScrub = false
            resume()
        }
    }

    fun cycleSpeed() {
        VoicePlaybackSpeed.cycle(context)
        controller?.let(::applySpeed)
        snapshot()
    }

    fun stop() {
        lyrics.value = null
        selection = null
        preloadJob?.cancel()
        queue.clear()
        playRequest++
        controller?.run { stop(); clearMediaItems() }
        progressJob?.cancel()
        mutableState.value = PlaybackState(speed = VoicePlaybackSpeed.read(context))
    }

    private fun withController(action: (MediaController) -> Unit) {
        controller?.let { action(it); return }
        val future = connection ?: MediaController.Builder(context,
            SessionToken(context, ComponentName(context, VoicePlaybackService::class.java)),
        ).setListener(object : MediaController.Listener {
            override fun onDisconnected(disconnectedController: MediaController) {
                if (controller === disconnectedController) {
                    controller = null
                    connection = null
                    preloadJob?.cancel()
                    queue.clear()
                    progressJob?.cancel()
                    mutableState.value = PlaybackState(speed = VoicePlaybackSpeed.read(context))
                }
            }
        }).buildAsync().also { connection = it }
        future.addListener({
            runCatching { future.get() }.onSuccess { player ->
                if (controller !== player) {
                    controller = player
                    player.addListener(object : Player.Listener {
                        override fun onEvents(player: Player, events: Player.Events) {
                            controller?.let(::onPlayerEvents)
                            snapshot()
                            progressJob?.cancel()
                            if (player.isPlaying) progressJob = scope.launch {
                                while (isActive && player.isPlaying) { snapshot(); delay(250L) }
                            }
                        }
                    })
                }
                action(player)
                snapshot()
            }.onFailure {
                connection = null
                mutableState.value = mutableState.value.copy(isPlaying = false, hasError = true)
            }
        }, ContextCompat.getMainExecutor(context))
    }

    private fun applySpeed(player: MediaController) {
        val voice = player.currentMediaItem?.mediaMetadata?.extras?.getBoolean("is_voice") == true
        player.playbackParameters = if (voice) PlaybackParameters(VoicePlaybackSpeed.read(context), 1f)
            else PlaybackParameters(musicSpeed, musicPitch)
    }

    private fun snapshot() {
        val player = controller ?: return
        mutableState.value = PlaybackState(
            track = player.currentMediaItem?.toTrack(),
            isPlaying = player.isPlaying,
            positionMillis = player.currentPosition.coerceAtLeast(0L),
            durationMillis = player.duration.coerceAtLeast(0L),
            speed = VoicePlaybackSpeed.read(context),
            hasError = player.playerError != null,
        )
    }

    private fun MediaItem.toTrack(): AudioTrack {
        val extras = mediaMetadata.extras
        return AudioTrack(mediaId,
            extras?.getString("chat_id").orEmpty(), extras?.getString("chat_title").orEmpty(),
            extras?.getString("sender_name").orEmpty(), extras?.getLong("message_id") ?: 0L,
            extras?.getBoolean("is_voice") ?: false,
            extras?.getBoolean("is_group_chat") ?: false,
            extras?.getLong("other_user_id") ?: 0L,
            extras?.getLong("row_id") ?: 0L,
            extras?.getInt("row_index") ?: 0,
        )
    }
}
