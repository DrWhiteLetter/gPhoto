package com.gphoto

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.view.Surface
import android.view.TextureView
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.gphoto.core.Photo
import com.gphoto.core.PhotoLibrary
import com.gphoto.core.PreviewSize
import com.gphoto.core.VideoLibrary
import com.gphoto.core.VideoLimitExceeded
import com.gphoto.core.VideoPurpose
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext

@Composable
internal fun VideoViewer(
    library: PhotoLibrary,
    previews: PreviewCache,
    photo: Photo,
    current: Boolean,
    allowPlayback: Boolean,
) {
    var requested by rememberSaveable(photo.id) { mutableStateOf(false) }
    if (!current) {
        LaunchedEffect(photo) { requested = false }
    }
    val videos = library as? VideoLibrary
    if (requested && videos != null && current) {
        LoadVideo(videos, photo, allowPlayback)
        return
    }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Preview(previews, library, photo, PreviewSize.Detail)
        if (videos != null && current && allowPlayback) {
            FilledTonalIconButton(onClick = { requested = true }, modifier = Modifier.size(60.dp)) {
                Icon(Icons.Filled.PlayArrow, contentDescription = stringResource(R.string.video_play))
            }
        }
    }
}

@Composable
private fun LoadVideo(library: VideoLibrary, photo: Photo, allowPlayback: Boolean) {
    var position by rememberSaveable(photo.id) { mutableIntStateOf(0) }
    var shouldPlay by rememberSaveable(photo.id) { mutableStateOf(true) }
    val cache = LocalContext.current.cacheDir
    var playback by remember(photo) { mutableStateOf<File?>(null) }
    var problem by remember(photo) { mutableStateOf<Int?>(null) }
    var feedback by remember(photo) { mutableStateOf<Feedback?>(null) }

    LaunchedEffect(library, photo) {
        var file: File? = null
        try {
            val available = withContext(Dispatchers.IO) {
                val staging = File.createTempFile("gphoto-playback-", ".mp4", cache)
                file = staging
                staging.outputStream().buffered().use { library.video(photo, VideoPurpose.Playback, it) }
            }
            if (available) {
                playback = file
                awaitCancellation()
            } else {
                problem = R.string.video_unavailable
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: VideoLimitExceeded) {
            problem = R.string.video_too_large
        } catch (failure: Exception) {
            feedback = Feedback(Action.PlayVideo, failure)
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { file?.delete() }
        }
    }

    val loaded = playback
    when {
        loaded != null -> LocalVideo(
            loaded, allowPlayback, position, shouldPlay,
            onPosition = { position = it },
            onPlayRequest = { shouldPlay = it },
        )
        problem != null -> Text(stringResource(requireNotNull(problem)), Modifier.padding(12.dp))
        feedback != null -> FeedbackCard(requireNotNull(feedback))
        else -> Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            CircularProgressIndicator(Modifier.size(28.dp))
            Text(stringResource(R.string.video_loading))
        }
    }
}

@Composable
private fun LocalVideo(
    file: File,
    allowPlayback: Boolean,
    position: Int,
    shouldPlay: Boolean,
    onPosition: (Int) -> Unit,
    onPlayRequest: (Boolean) -> Unit,
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val lifecycleState by lifecycle.currentStateFlow.collectAsState()
    val canPlay = allowPlayback && lifecycleState.isAtLeast(Lifecycle.State.RESUMED)
    val latestPosition by rememberUpdatedState(position)
    val savePosition by rememberUpdatedState(onPosition)
    val requestPlay by rememberUpdatedState(onPlayRequest)
    var view by remember(file) { mutableStateOf<PlaybackView?>(null) }
    var aspect by remember(file) { mutableFloatStateOf(16f / 9f) }
    var prepared by remember(file) { mutableStateOf(false) }
    var playing by remember(file) { mutableStateOf(false) }
    var failed by remember(file) { mutableStateOf(false) }
    DisposableEffect(lifecycle, view) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                view?.setPlaying(false)
                view?.position()?.let(savePosition)
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(view, prepared, canPlay, shouldPlay) {
        if (prepared) view?.setPlaying(canPlay && shouldPlay)
    }
    if (failed) {
        Text(stringResource(R.string.video_decode_failed), Modifier.padding(12.dp))
        return
    }

    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val width = minOf(maxWidth, maxHeight * aspect)
        AndroidView(
            modifier = Modifier.size(width, width / aspect),
            factory = { context ->
                PlaybackView(
                    context = context,
                    file = file,
                    onReady = { width, height ->
                        aspect = (width.toFloat() / height).coerceIn(0.1f, 10f)
                        prepared = true
                        view?.seekTo(latestPosition)
                    },
                    onPlaying = { playing = it },
                    onCompletion = {
                        savePosition(0)
                        requestPlay(false)
                    },
                    onSurfaceLost = { previousPosition ->
                        previousPosition?.let(savePosition)
                        prepared = false
                        playing = false
                    },
                    onError = { failed = true },
                ).also { view = it }
            },
            onRelease = { player ->
                player.release()
                view = null
            },
        )
        if (prepared) {
            FilledTonalIconButton(
                onClick = { requestPlay(!shouldPlay) },
                enabled = canPlay,
                modifier = Modifier.align(Alignment.BottomCenter).padding(12.dp),
            ) {
                if (playing) {
                    Icon(painterResource(R.drawable.ic_pause), stringResource(R.string.video_pause))
                } else {
                    Icon(Icons.Filled.PlayArrow, stringResource(R.string.video_play))
                }
            }
        } else {
            CircularProgressIndicator(Modifier.size(28.dp))
        }
    }
}

private class PlaybackView(
    context: Context,
    private val file: File,
    private val onReady: (Int, Int) -> Unit,
    private val onPlaying: (Boolean) -> Unit,
    private val onCompletion: () -> Unit,
    private val onSurfaceLost: (Int?) -> Unit,
    private val onError: () -> Unit,
) : TextureView(context), TextureView.SurfaceTextureListener {
    private var decoder: MediaPlayer? = null
    private var surface: Surface? = null
    private var ready = false
    private var completed = false

    init {
        surfaceTextureListener = this
    }

    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
        try {
            surface = Surface(texture)
            val player = MediaPlayer().also { decoder = it }
            player.setSurface(surface)
            player.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
            player.setOnPreparedListener {
                ready = true
                onReady(it.videoWidth.coerceAtLeast(1), it.videoHeight.coerceAtLeast(1))
            }
            player.setOnCompletionListener {
                completed = true
                onPlaying(false)
                onCompletion()
            }
            player.setOnErrorListener { _, _, _ ->
                onError()
                true
            }
            player.setDataSource(file.absolutePath)
            player.prepareAsync()
        } catch (_: Exception) {
            release()
            onError()
        }
    }

    fun setPlaying(play: Boolean) {
        val player = decoder?.takeIf { ready } ?: return
        try {
            if (play) {
                completed = false
                player.start()
            } else if (player.isPlaying) {
                player.pause()
            }
            onPlaying(play)
        } catch (_: IllegalStateException) {
            onError()
        }
    }

    fun position(): Int? = decoder?.takeIf { ready }?.let {
        if (completed) 0 else runCatching { it.currentPosition }.getOrNull()
    }

    fun seekTo(position: Int) {
        if (position > 0) decoder?.takeIf { ready }?.seekTo(position.toLong(), MediaPlayer.SEEK_CLOSEST)
    }

    fun release() {
        if (decoder != null) onSurfaceLost(position())
        ready = false
        completed = false
        decoder?.release()
        decoder = null
        surface?.release()
        surface = null
    }

    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
        release()
        return true
    }

    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = Unit
    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
}
