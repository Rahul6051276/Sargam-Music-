package com.example.player

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.example.data.model.CuratedCatalog
import com.example.data.model.PlayerUiState
import com.example.data.model.RepeatModeState
import com.example.data.model.Track
import com.example.data.remote.NewPipeRepository
import com.example.data.repository.MusicLibraryRepository
import com.example.service.SargamPlaybackService
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.random.Random

class PlaybackController(
    context: Context,
    private val newPipeRepository: NewPipeRepository,
    private val libraryRepository: MusicLibraryRepository
) {
    companion object {
        private const val TAG = "PlaybackController"
        private const val MAX_MID_TRACK_RETRIES = 2
        private const val BUFFERING_WATCHDOG_TIMEOUT_MS = 12_000L
    }

    private val appContext = context.applicationContext
    private val mainExecutor = ContextCompat.getMainExecutor(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var mediaController: MediaController? = null
    private var resolveJob: Job? = null
    private var positionTickerJob: Job? = null
    private var autoPlayJob: Job? = null
    private var bufferingWatchdogJob: Job? = null

    private var currentTrackRetryCount = 0
    private var lastKnownPositionMs = 0L

    private val _uiState = MutableStateFlow(PlayerUiState())
    val uiState: StateFlow<PlayerUiState> = _uiState.asStateFlow()

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            _uiState.update { it.copy(isPlaying = isPlaying) }
            if (isPlaying) {
                currentTrackRetryCount = 0
                bufferingWatchdogJob?.cancel()
                startPositionTicker()
            } else {
                positionTickerJob?.cancel()
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            val buffering = playbackState == Player.STATE_BUFFERING
            _uiState.update { state ->
                val controllerDuration = mediaController?.duration?.takeIf { it > 0L }
                state.copy(
                    isBuffering = buffering,
                    durationMs = controllerDuration ?: state.durationMs
                )
            }

            if (buffering && mediaController?.playWhenReady == true && !_uiState.value.isPlayingOfflineFile) {
                startBufferingWatchdog()
            } else {
                bufferingWatchdogJob?.cancel()
            }

            if (playbackState == Player.STATE_ENDED) {
                handleTrackCompleted()
            }
        }

        @OptIn(UnstableApi::class)
        override fun onPlayerError(error: PlaybackException) {
            bufferingWatchdogJob?.cancel()
            val cause = error.cause
            val detail = when (cause) {
                is HttpDataSource.InvalidResponseCodeException ->
                    "HTTP ${cause.responseCode} ${cause.responseMessage.orEmpty()}".trim()
                is HttpDataSource.HttpDataSourceException ->
                    cause.message ?: cause.cause?.message ?: cause.javaClass.simpleName
                else ->
                    cause?.message ?: error.message ?: error.errorCodeName
            }
            val fullMessage = "ExoPlayer error (${error.errorCodeName}): $detail"
            Log.e(TAG, fullMessage, error)

            // Automatic seamless recovery if YouTube stream dropped or expired mid-song
            val activeState = _uiState.value
            val resumePos = (mediaController?.currentPosition?.takeIf { it > 0L } ?: lastKnownPositionMs)
                .coerceAtLeast(0L)
            if (!activeState.isPlayingOfflineFile &&
                activeState.currentIndex in activeState.queue.indices &&
                currentTrackRetryCount < MAX_MID_TRACK_RETRIES
            ) {
                currentTrackRetryCount++
                Log.w(
                    TAG,
                    "Auto-recovering mid-track stream (attempt $currentTrackRetryCount/$MAX_MID_TRACK_RETRIES) at ${resumePos}ms"
                )
                prepareAndPlayIndex(
                    index = activeState.currentIndex,
                    startPositionMs = resumePos,
                    isRecoveryRetry = true
                )
                return
            }

            _uiState.update {
                it.copy(
                    isPlaying = false,
                    isBuffering = false,
                    isResolvingStream = false,
                    errorMessage = fullMessage
                )
            }
        }
    }

    fun connect() {
        if (controllerFuture != null) return
        val sessionToken = SessionToken(
            appContext,
            ComponentName(appContext, SargamPlaybackService::class.java)
        )
        val future = MediaController.Builder(appContext, sessionToken).buildAsync()
        controllerFuture = future
        future.addListener(
            {
                runCatching { future.get() }
                    .onSuccess { controller ->
                        mediaController = controller
                        controller.addListener(playerListener)
                        syncControllerState()
                    }
                    .onFailure { err ->
                        Log.e(TAG, "Failed connecting MediaController: ${err.message}", err)
                    }
            },
            mainExecutor
        )
    }

    fun playTrack(track: Track, queue: List<Track> = listOf(track)) {
        val effectiveQueue = if (queue.any { it.videoId == track.videoId }) {
            queue
        } else {
            listOf(track) + queue
        }
        val startIndex = effectiveQueue.indexOfFirst { it.videoId == track.videoId }.coerceAtLeast(0)
        _uiState.update {
            it.copy(
                queue = effectiveQueue,
                currentIndex = startIndex,
                currentTrack = effectiveQueue[startIndex],
                errorMessage = null
            )
        }
        prepareAndPlayIndex(startIndex)
    }

    fun playQueue(tracks: List<Track>, startIndex: Int = 0) {
        if (tracks.isEmpty()) return
        val safeIndex = startIndex.coerceIn(0, tracks.lastIndex)
        _uiState.update {
            it.copy(
                queue = tracks,
                currentIndex = safeIndex,
                currentTrack = tracks[safeIndex],
                errorMessage = null
            )
        }
        prepareAndPlayIndex(safeIndex)
    }

    fun togglePlayPause() {
        val controller = mediaController ?: return
        if (controller.isPlaying) {
            controller.pause()
        } else {
            if (controller.mediaItemCount == 0 && _uiState.value.currentTrack != null) {
                prepareAndPlayIndex(_uiState.value.currentIndex.coerceAtLeast(0))
            } else {
                controller.play()
            }
        }
    }

    fun skipToNext() {
        val state = _uiState.value
        val queue = state.queue
        if (queue.isEmpty()) return

        val nextIndex = if (state.shuffleEnabled && queue.size > 1) {
            var candidate = Random.nextInt(queue.size)
            while (candidate == state.currentIndex) {
                candidate = Random.nextInt(queue.size)
            }
            candidate
        } else if (state.currentIndex + 1 < queue.size) {
            state.currentIndex + 1
        } else if (state.autoPlayEnabled && state.currentTrack != null) {
            fetchAndAppendAutoPlay(state.currentTrack, playImmediatelyAfterAppend = true)
            return
        } else {
            0
        }
        prepareAndPlayIndex(nextIndex)
    }

    fun skipToPrevious() {
        val controller = mediaController
        if (controller != null && controller.currentPosition > 3500L) {
            controller.seekTo(0L)
            lastKnownPositionMs = 0L
            _uiState.update { it.copy(positionMs = 0L) }
            return
        }
        val state = _uiState.value
        val queue = state.queue
        if (queue.isEmpty()) return

        val prevIndex = if (state.currentIndex - 1 >= 0) {
            state.currentIndex - 1
        } else {
            queue.lastIndex
        }
        prepareAndPlayIndex(prevIndex)
    }

    fun playQueueIndex(index: Int) {
        val queue = _uiState.value.queue
        if (index in queue.indices) {
            prepareAndPlayIndex(index)
        }
    }

    fun seekTo(positionMs: Long) {
        val clamped = positionMs.coerceAtLeast(0L)
        lastKnownPositionMs = clamped
        mediaController?.seekTo(clamped)
        _uiState.update { it.copy(positionMs = clamped) }
    }

    fun toggleShuffle() {
        _uiState.update { it.copy(shuffleEnabled = !it.shuffleEnabled) }
    }

    fun toggleAutoPlay() {
        val nowEnabled = !_uiState.value.autoPlayEnabled
        _uiState.update { it.copy(autoPlayEnabled = nowEnabled) }
        if (nowEnabled) {
            maybePrefetchAutoPlay()
        }
    }

    fun cycleRepeatMode() {
        _uiState.update { state ->
            val nextMode = when (state.repeatMode) {
                RepeatModeState.OFF -> RepeatModeState.ALL
                RepeatModeState.ALL -> RepeatModeState.ONE
                RepeatModeState.ONE -> RepeatModeState.OFF
            }
            state.copy(repeatMode = nextMode)
        }
    }

    fun clearError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    private fun startBufferingWatchdog() {
        bufferingWatchdogJob?.cancel()
        bufferingWatchdogJob = scope.launch {
            delay(BUFFERING_WATCHDOG_TIMEOUT_MS)
            val controller = mediaController ?: return@launch
            val state = _uiState.value
            if (controller.playbackState == Player.STATE_BUFFERING &&
                controller.playWhenReady &&
                !state.isPlayingOfflineFile &&
                state.currentIndex in state.queue.indices &&
                currentTrackRetryCount < MAX_MID_TRACK_RETRIES
            ) {
                currentTrackRetryCount++
                val resumePos = (controller.currentPosition.takeIf { it > 0L } ?: lastKnownPositionMs)
                    .coerceAtLeast(0L)
                Log.w(
                    TAG,
                    "Buffering watchdog triggered after ${BUFFERING_WATCHDOG_TIMEOUT_MS}ms; refreshing stream at ${resumePos}ms"
                )
                prepareAndPlayIndex(
                    index = state.currentIndex,
                    startPositionMs = resumePos,
                    isRecoveryRetry = true
                )
            }
        }
    }

    private fun handleTrackCompleted() {
        bufferingWatchdogJob?.cancel()
        val state = _uiState.value
        val queue = state.queue
        if (queue.isEmpty()) return

        when (state.repeatMode) {
            RepeatModeState.ONE -> {
                lastKnownPositionMs = 0L
                mediaController?.seekTo(0L)
                mediaController?.play()
            }
            RepeatModeState.ALL -> {
                skipToNext()
            }
            RepeatModeState.OFF -> {
                if (state.shuffleEnabled && queue.size > 1) {
                    skipToNext()
                } else if (state.currentIndex + 1 < queue.size) {
                    prepareAndPlayIndex(state.currentIndex + 1)
                } else if (state.autoPlayEnabled && state.currentTrack != null) {
                    fetchAndAppendAutoPlay(state.currentTrack, playImmediatelyAfterAppend = true)
                } else {
                    _uiState.update { it.copy(isPlaying = false, positionMs = it.durationMs) }
                }
            }
        }
    }

    private fun maybePrefetchAutoPlay() {
        val state = _uiState.value
        val track = state.currentTrack ?: return
        if (!state.autoPlayEnabled || state.isFetchingAutoPlay) return
        val remainingTracks = state.queue.lastIndex - state.currentIndex
        if (remainingTracks <= 2) {
            fetchAndAppendAutoPlay(track, playImmediatelyAfterAppend = false)
        }
    }

    private fun fetchAndAppendAutoPlay(seedTrack: Track, playImmediatelyAfterAppend: Boolean) {
        if (autoPlayJob?.isActive == true && !playImmediatelyAfterAppend) return
        autoPlayJob?.cancel()
        autoPlayJob = scope.launch {
            _uiState.update { it.copy(isFetchingAutoPlay = true) }
            try {
                val existingIds = _uiState.value.queue.map { it.videoId }.toSet()
                val preferClassic = CuratedCatalog.isClassicEraTrack(seedTrack)
                val radioLabel = if (preferClassic) "Classic Auto-Play Radio" else "Auto-Play Radio"

                val relatedTracks = newPipeRepository.fetchRelatedRadioTracks(
                    videoId = seedTrack.videoId,
                    excludeVideoIds = existingIds,
                    preferClassicEra = preferClassic,
                    fallbackAlbumTag = radioLabel
                )

                if (relatedTracks.isNotEmpty()) {
                    var startIndexToPlay = -1
                    _uiState.update { state ->
                        val updatedQueue = state.queue + relatedTracks
                        if (playImmediatelyAfterAppend) {
                            startIndexToPlay = state.queue.size
                        }
                        state.copy(
                            queue = updatedQueue,
                            isFetchingAutoPlay = false
                        )
                    }
                    Log.d(TAG, "Appended ${relatedTracks.size} Auto-Play Radio tracks (classicEra=$preferClassic)")
                    if (playImmediatelyAfterAppend && startIndexToPlay >= 0) {
                        prepareAndPlayIndex(startIndexToPlay)
                    }
                } else {
                    _uiState.update { it.copy(isFetchingAutoPlay = false) }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Log.w(TAG, "Auto-Play Radio fetch skipped/offline: ${e.message}")
                _uiState.update { it.copy(isFetchingAutoPlay = false) }
            }
        }
    }

    private fun prepareAndPlayIndex(
        index: Int,
        startPositionMs: Long = 0L,
        isRecoveryRetry: Boolean = false
    ) {
        val queue = _uiState.value.queue
        if (index !in queue.indices) return
        val track = queue[index]

        if (!isRecoveryRetry) {
            currentTrackRetryCount = 0
            lastKnownPositionMs = startPositionMs
        }

        bufferingWatchdogJob?.cancel()
        resolveJob?.cancel()
        resolveJob = scope.launch {
            _uiState.update {
                it.copy(
                    currentIndex = index,
                    currentTrack = track,
                    isResolvingStream = true,
                    isBuffering = true,
                    positionMs = startPositionMs,
                    durationMs = track.durationSeconds * 1000L,
                    errorMessage = null
                )
            }

            try {
                // Step 1: Check Room Database & internal storage first for instant offline playback
                val localFile = libraryRepository.getLocalFileIfDownloaded(track.videoId)
                val (mediaUri, mimeType, isOffline) = if (localFile != null) {
                    Log.d(TAG, "Playing offline file for ${track.title}: ${localFile.absolutePath}")
                    Triple(Uri.fromFile(localFile), null, true)
                } else {
                    // Step 2: Resolve progressive audio-only YouTube stream URL via NewPipeExtractor
                    val resolved = withContext(Dispatchers.IO) {
                        newPipeRepository.resolveAudioStream(track.videoId)
                    }
                    Log.d(
                        TAG,
                        "Streaming ${track.title} (${resolved.extension}, ${resolved.bitrateKbps}kbps, mime=${resolved.mimeType})"
                    )
                    Triple(Uri.parse(resolved.url), resolved.mimeType, false)
                }

                val controller = awaitMediaController()

                val metadataBuilder = MediaMetadata.Builder()
                    .setTitle(track.title)
                    .setArtist(track.artist)
                    .setAlbumTitle(track.albumName.ifBlank { "Sargam Hi-Fi" })

                if (track.thumbnailUrl.isNotBlank()) {
                    metadataBuilder.setArtworkUri(Uri.parse(track.thumbnailUrl))
                }

                val mediaItemBuilder = MediaItem.Builder()
                    .setMediaId(track.videoId)
                    .setCustomCacheKey("audio_${track.videoId}")
                    .setUri(mediaUri)
                    .setMediaMetadata(metadataBuilder.build())

                if (!mimeType.isNullOrBlank()) {
                    mediaItemBuilder.setMimeType(mimeType)
                }

                if (startPositionMs > 0L) {
                    controller.setMediaItem(mediaItemBuilder.build(), startPositionMs)
                } else {
                    controller.setMediaItem(mediaItemBuilder.build())
                }
                controller.prepare()
                controller.play()

                _uiState.update {
                    it.copy(
                        isResolvingStream = false,
                        isPlayingOfflineFile = isOffline,
                        errorMessage = null
                    )
                }

                if (!isOffline) {
                    maybePrefetchAutoPlay()
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                val rootCause = generateSequence<Throwable>(e) { it.cause }.last()
                val detailedReason = buildString {
                    append("Stream failed: ")
                    append(e.message ?: e.javaClass.simpleName)
                    if (rootCause !== e && !rootCause.message.isNullOrBlank() &&
                        e.message?.contains(rootCause.message!!) != true
                    ) {
                        append(" (")
                        append(rootCause.message)
                        append(")")
                    }
                }
                Log.e(TAG, "Error preparing track '${track.title}' [${track.videoId}]: $detailedReason", e)
                _uiState.update {
                    it.copy(
                        isResolvingStream = false,
                        isBuffering = false,
                        isPlaying = false,
                        errorMessage = detailedReason
                    )
                }
            }
        }
    }

    private suspend fun awaitMediaController(): MediaController {
        mediaController?.let { return it }
        if (controllerFuture == null) connect()
        val future = controllerFuture ?: throw IllegalStateException("MediaController unavailable")
        return suspendCancellableCoroutine { cont ->
            future.addListener(
                {
                    if (cont.isActive) {
                        runCatching { future.get() }
                            .onSuccess { controller ->
                                mediaController = controller
                                cont.resume(controller)
                            }
                            .onFailure { err ->
                                Log.e(TAG, "awaitMediaController failed: ${err.message}", err)
                                cont.cancel(err)
                            }
                    }
                },
                mainExecutor
            )
        }
    }

    private fun syncControllerState() {
        val controller = mediaController ?: return
        val pos = controller.currentPosition.coerceAtLeast(0L)
        lastKnownPositionMs = pos
        _uiState.update {
            it.copy(
                isPlaying = controller.isPlaying,
                positionMs = pos,
                durationMs = controller.duration.takeIf { d -> d > 0L } ?: it.durationMs
            )
        }
        if (controller.isPlaying) {
            startPositionTicker()
        }
    }

    private fun startPositionTicker() {
        positionTickerJob?.cancel()
        positionTickerJob = scope.launch {
            while (isActive) {
                val controller = mediaController
                if (controller != null) {
                    val pos = controller.currentPosition.coerceAtLeast(0L)
                    lastKnownPositionMs = pos
                    val dur = controller.duration.takeIf { it > 0L }
                    _uiState.update { state ->
                        state.copy(
                            positionMs = pos,
                            durationMs = dur ?: state.durationMs
                        )
                    }
                }
                delay(500L)
            }
        }
    }
}
