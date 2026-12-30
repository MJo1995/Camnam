package com.camnam.app.ui.vault

import android.net.Uri
import android.os.SystemClock
import android.provider.DocumentsContract
import android.view.SurfaceView
import android.view.ViewGroup
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.BrokenImage
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.VolumeOff
import androidx.compose.material.icons.rounded.VolumeUp
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.AudioAttributes
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import com.camnam.app.R
import com.camnam.app.crypto.VaultDataSource
import com.camnam.app.data.VaultMediaType
import com.camnam.app.ui.components.SecureFlagEffect
import com.camnam.app.ui.theme.CamNamColors
import com.camnam.app.ui.theme.CamNamShapes
import com.camnam.app.ui.theme.CamNamSpacing
import com.camnam.app.ui.theme.LtrIsolated
import com.camnam.app.ui.theme.tabularNumbers
import java.io.File
import kotlinx.coroutines.delay

/**
 * `Route.VaultPlayer(fileId)` — Secure In-App Media3 Player & Intruder Photo Viewer.
 *
 * Security & lifecycle invariants:
 * - Continuous reference-counted [SecureFlagEffect] + `SurfaceView.setSecure(true)` on `PlayerView`.
 * - Video playback uses offline `ExoPlayer` with `AudioAttributes.DEFAULT` + audio focus backed
 *   strictly by `ProgressiveMediaSource.Factory(VaultDataSource.Factory)` (zero temp files).
 * - Immediately hides media and releases `ExoPlayer` on `!isUnlocked`, real `RemoteWipe`, or delete;
 *   keeps only the empty SAF launcher alive while `awaitingSafResult == true` so `ON_STOP` from
 *   DocumentsUI does not destroy the callback before saving completes.
 * - Throttles `onUserActivity()` to once every `15s` during active playback (zero coroutine churn).
 * - Deletes partial/aborted SAF documents cleanly via `DocumentsContract.deleteDocument`.
 */
@kotlin.OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VaultPlayerScreen(
    viewModel: VaultPlayerViewModel,
    applyTopInset: Boolean = true,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    SecureFlagEffect(enabled = true)

    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }

    val createVideoLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("video/mp4"),
    ) { uri ->
        if (uri != null) {
            viewModel.exportToStream(
                openOutputStream = { context.contentResolver.openOutputStream(uri, "w") },
                onAborted = {
                    runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }
                },
            )
        } else {
            viewModel.cancelPendingExport()
        }
    }
    val createImageLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("image/jpeg"),
    ) { uri ->
        if (uri != null) {
            viewModel.exportToStream(
                openOutputStream = { context.contentResolver.openOutputStream(uri, "w") },
                onAborted = {
                    runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }
                },
            )
        } else {
            viewModel.cancelPendingExport()
        }
    }

    var showDeleteDialog by remember { mutableStateOf(false) }
    var showExportDialog by remember { mutableStateOf(false) }

    val resources = context.resources
    val exportFailedText = stringResource(R.string.vault_export_failed_snackbar)
    val deleteFailedText = stringResource(R.string.vault_delete_failed_snackbar)

    LaunchedEffect(uiState.shouldCloseViewer, uiState.awaitingSafResult) {
        if (uiState.shouldCloseViewer && !uiState.awaitingSafResult) {
            showDeleteDialog = false
            showExportDialog = false
            onBack()
        }
    }

    LaunchedEffect(viewModel) {
        viewModel.events.collect { event ->
            when (event) {
                is VaultPlayerUiEvent.LaunchSafExport -> {
                    val launched = runCatching {
                        if (event.mimeType == "image/jpeg") {
                            createImageLauncher.launch(event.suggestedName)
                        } else {
                            createVideoLauncher.launch(event.suggestedName)
                        }
                    }.isSuccess
                    if (!launched) {
                        viewModel.notifyExportLaunchFailed()
                    }
                }
                VaultPlayerUiEvent.ExportSuccess -> {
                    snackbarHostState.showSnackbar(
                        resources.getQuantityString(R.plurals.vault_export_success_snackbar, 1, 1),
                    )
                }
                VaultPlayerUiEvent.ExportFailed -> {
                    snackbarHostState.showSnackbar(exportFailedText)
                }
                VaultPlayerUiEvent.DeleteFailed -> {
                    snackbarHostState.showSnackbar(deleteFailedText)
                }
            }
        }
    }

    val scaffoldInsets = if (applyTopInset) {
        WindowInsets.safeDrawing
    } else {
        WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)
    }
    val topBarInsets = if (applyTopInset) {
        WindowInsets.statusBars.union(WindowInsets.displayCutout)
            .only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
    } else {
        WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal)
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = CamNamColors.SurfaceBase,
        contentWindowInsets = scaffoldInsets,
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = {
            TopAppBar(
                windowInsets = topBarInsets,
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = CamNamColors.SurfaceBase,
                    titleContentColor = CamNamColors.OnSurface,
                    navigationIconContentColor = CamNamColors.OnSurface,
                    actionIconContentColor = CamNamColors.OnSurface,
                ),
                title = {
                    Text(
                        text = stringResource(R.string.screen_title_vault_player),
                        style = MaterialTheme.typography.titleLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.size(CamNamSpacing.MinTouchTarget),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = stringResource(R.string.action_back),
                        )
                    }
                },
                actions = {
                    if (uiState.entry != null && !uiState.decryptError && uiState.isUnlocked) {
                        IconButton(
                            enabled = !uiState.isExporting,
                            onClick = {
                                viewModel.onUserActivity()
                                showExportDialog = true
                            },
                            modifier = Modifier.size(CamNamSpacing.MinTouchTarget),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Download,
                                contentDescription = stringResource(R.string.action_export),
                            )
                        }
                    }
                    if (uiState.entry != null && uiState.isUnlocked) {
                        IconButton(
                            onClick = {
                                viewModel.onUserActivity()
                                showDeleteDialog = true
                            },
                            modifier = Modifier.size(CamNamSpacing.MinTouchTarget),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Delete,
                                contentDescription = stringResource(R.string.action_delete),
                                tint = CamNamColors.StatusError,
                            )
                        }
                    }
                },
            )
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(CamNamColors.SurfaceBase)
                .padding(innerPadding),
            contentAlignment = Alignment.Center,
        ) {
            val activeEntry = uiState.entry
            val mediaFile = uiState.mediaFile
            when {
                uiState.shouldCloseViewer || !uiState.isUnlocked -> {
                    CircularProgressIndicator(color = CamNamColors.Primary)
                }

                uiState.decryptError -> {
                    VaultViewerErrorCard(
                        onDelete = {
                            viewModel.onUserActivity()
                            showDeleteDialog = true
                        },
                        onBack = onBack,
                    )
                }

                activeEntry == null -> {
                    CircularProgressIndicator(color = CamNamColors.Primary)
                }

                activeEntry.mediaType == VaultMediaType.VIDEO && mediaFile != null -> {
                    VaultVideoPlayerContent(
                        mediaFile = mediaFile,
                        dataSourceFactory = viewModel.vaultDataSourceFactory,
                        onPlaybackError = viewModel::onPlaybackError,
                        onUserActivity = viewModel::onUserActivity,
                    )
                }

                activeEntry.mediaType == VaultMediaType.INTRUDER_PHOTO -> {
                    val bitmap = uiState.photoBitmap
                    if (uiState.isLoadingPhoto || bitmap == null) {
                        CircularProgressIndicator(color = CamNamColors.Primary)
                    } else {
                        Image(
                            bitmap = bitmap.asImageBitmap(),
                            contentDescription = stringResource(R.string.vault_item_intruder_photo),
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            }
        }
    }

    if (showDeleteDialog) {
        VaultDeleteConfirmDialog(
            count = 1,
            onDismiss = {
                viewModel.onUserActivity()
                showDeleteDialog = false
            },
            onConfirm = {
                showDeleteDialog = false
                viewModel.deleteCurrentEntry()
            },
        )
    }

    if (showExportDialog) {
        VaultExportConfirmDialog(
            count = 1,
            onDismiss = {
                viewModel.onUserActivity()
                showExportDialog = false
            },
            onConfirm = {
                showExportDialog = false
                viewModel.prepareSingleExport()
            },
        )
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun VaultVideoPlayerContent(
    mediaFile: File,
    dataSourceFactory: VaultDataSource.Factory,
    onPlaybackError: () -> Unit,
    onUserActivity: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val exoPlayer = remember(mediaFile.absolutePath) {
        val mediaSourceFactory = ProgressiveMediaSource.Factory(dataSourceFactory)
        ExoPlayer.Builder(context)
            .setAudioAttributes(AudioAttributes.DEFAULT, /* handleAudioFocus = */ true)
            .setMediaSourceFactory(mediaSourceFactory)
            .build()
    }

    var isPlaying by remember(exoPlayer) { mutableStateOf(false) }
    var isMuted by remember(exoPlayer) { mutableStateOf(false) }
    var positionMs by remember(exoPlayer) { mutableLongStateOf(0L) }
    var durationMs by remember(exoPlayer) { mutableLongStateOf(0L) }
    var isScrubbing by remember(exoPlayer) { mutableStateOf(false) }
    var scrubFraction by remember(exoPlayer) { mutableFloatStateOf(0f) }
    var lastActivityTouchMs by remember(exoPlayer) { mutableLongStateOf(0L) }
    var playerViewRef by remember { mutableStateOf<PlayerView?>(null) }

    DisposableEffect(exoPlayer, mediaFile.absolutePath) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
                if (playing) {
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastActivityTouchMs >= ACTIVITY_TOUCH_THROTTLE_MS) {
                        lastActivityTouchMs = now
                        onUserActivity()
                    }
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                val dur = exoPlayer.duration
                if (dur > 0L) durationMs = dur
            }

            override fun onPlayerError(error: PlaybackException) {
                onPlaybackError()
            }
        }
        exoPlayer.addListener(listener)
        exoPlayer.setMediaItem(MediaItem.fromUri(Uri.fromFile(mediaFile)))
        exoPlayer.prepare()
        exoPlayer.playWhenReady = true

        onDispose {
            // Detach PlayerView surface before releasing ExoPlayer.
            playerViewRef?.player = null
            exoPlayer.removeListener(listener)
            exoPlayer.stop()
            exoPlayer.clearMediaItems()
            exoPlayer.release()
        }
    }

    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) {
        exoPlayer.pause()
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        exoPlayer.pause()
    }

    LaunchedEffect(exoPlayer, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                val dur = exoPlayer.duration
                if (dur > 0L) durationMs = dur
                if (!isScrubbing) {
                    positionMs = exoPlayer.currentPosition.coerceAtLeast(0L)
                }
                if (exoPlayer.isPlaying) {
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastActivityTouchMs >= ACTIVITY_TOUCH_THROTTLE_MS) {
                        lastActivityTouchMs = now
                        onUserActivity()
                    }
                }
                delay(500L)
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        AndroidView(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            factory = { ctx ->
                PlayerView(ctx).apply {
                    useController = false
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                    (videoSurfaceView as? SurfaceView)?.setSecure(true)
                    player = exoPlayer
                    playerViewRef = this
                }
            },
            update = { view ->
                playerViewRef = view
                (view.videoSurfaceView as? SurfaceView)?.setSecure(true)
                if (view.player !== exoPlayer) {
                    view.player = exoPlayer
                }
            },
            onRelease = { view ->
                view.player = null
                if (playerViewRef === view) {
                    playerViewRef = null
                }
            },
        )

        // LTR-forced transport controls (bottom inset already applied by VaultPlayerScreen Scaffold).
        LtrIsolated {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                color = CamNamColors.SurfaceContainerLow,
                contentColor = CamNamColors.OnSurface,
                tonalElevation = 0.dp,
                shadowElevation = 0.dp,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = CamNamSpacing.Lg, vertical = CamNamSpacing.Sm),
                ) {
                    val safeDuration = durationMs.coerceAtLeast(1L)
                    val sliderValue = if (isScrubbing) {
                        scrubFraction
                    } else {
                        (positionMs.toFloat() / safeDuration.toFloat()).coerceIn(0f, 1f)
                    }
                    Slider(
                        value = sliderValue,
                        enabled = durationMs > 0L,
                        onValueChange = { fraction ->
                            isScrubbing = true
                            scrubFraction = fraction
                        },
                        onValueChangeFinished = {
                            val targetMs = (scrubFraction * safeDuration).toLong()
                            exoPlayer.seekTo(targetMs)
                            positionMs = targetMs
                            isScrubbing = false
                            onUserActivity()
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
                    ) {
                        IconButton(
                            onClick = {
                                onUserActivity()
                                if (exoPlayer.isPlaying) {
                                    exoPlayer.pause()
                                } else {
                                    exoPlayer.play()
                                }
                            },
                            modifier = Modifier.size(CamNamSpacing.MinTouchTarget),
                        ) {
                            Icon(
                                imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                contentDescription = stringResource(
                                    if (isPlaying) R.string.vault_player_pause else R.string.vault_player_play,
                                ),
                            )
                        }
                        Text(
                            text = "${VaultPolicy.formatDuration(positionMs)} / ${VaultPolicy.formatDuration(durationMs)}",
                            style = MaterialTheme.typography.labelMedium.tabularNumbers(),
                            color = CamNamColors.OnSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(
                            onClick = {
                                onUserActivity()
                                isMuted = !isMuted
                                exoPlayer.volume = if (isMuted) 0f else 1f
                            },
                            modifier = Modifier.size(CamNamSpacing.MinTouchTarget),
                        ) {
                            Icon(
                                imageVector = if (isMuted) Icons.Rounded.VolumeOff else Icons.Rounded.VolumeUp,
                                contentDescription = stringResource(
                                    if (isMuted) R.string.vault_player_unmute else R.string.vault_player_mute,
                                ),
                            )
                        }
                    }
                }
            }
        }
    }
}

@kotlin.OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VaultViewerErrorCard(
    onDelete: () -> Unit,
    onBack: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(CamNamSpacing.Xl),
        shape = CamNamShapes.Card,
        color = CamNamColors.StatusErrorContainer,
        contentColor = CamNamColors.OnStatusErrorContainer,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Column(
            modifier = Modifier.padding(CamNamSpacing.Xl),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Md),
        ) {
            Icon(
                imageVector = Icons.Rounded.BrokenImage,
                contentDescription = null,
                tint = CamNamColors.StatusError,
                modifier = Modifier.size(48.dp),
            )
            Text(
                text = stringResource(R.string.vault_item_decrypt_error),
                style = MaterialTheme.typography.titleMedium,
                textAlign = TextAlign.Center,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(CamNamSpacing.Md),
                verticalArrangement = Arrangement.spacedBy(CamNamSpacing.Sm),
            ) {
                Button(
                    onClick = onDelete,
                    modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
                ) {
                    Text(text = stringResource(R.string.action_delete))
                }
                Button(
                    onClick = onBack,
                    modifier = Modifier.heightIn(min = CamNamSpacing.MinTouchTarget),
                ) {
                    Text(text = stringResource(R.string.action_back))
                }
            }
            Spacer(modifier = Modifier.height(CamNamSpacing.Xs))
        }
    }
}

private const val ACTIVITY_TOUCH_THROTTLE_MS = 15_000L
