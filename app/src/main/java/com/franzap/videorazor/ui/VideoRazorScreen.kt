package com.franzap.videorazor.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.franzap.videorazor.export.VideoExporter
import com.franzap.videorazor.ui.theme.TrimAccent
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

@Composable
fun VideoRazorScreen(
    videoUri: Uri,
    onReset: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    
    // Player state
    val player = remember {
        ExoPlayer.Builder(context).build().apply {
            setMediaItem(MediaItem.fromUri(videoUri))
            prepare()
        }
    }
    
    var duration by remember { mutableLongStateOf(0L) }
    var currentPosition by remember { mutableLongStateOf(0L) }
    var isPlaying by remember { mutableStateOf(false) }
    
    // Trim state
    var trimStart by remember { mutableLongStateOf(0L) }
    var trimEnd by remember { mutableLongStateOf(0L) }
    
    // UI state
    var removeAudio by remember { mutableStateOf(false) }
    var isExporting by remember { mutableStateOf(false) }
    var exportProgress by remember { mutableFloatStateOf(0f) }
    var showReplaceDialog by remember { mutableStateOf(false) }
    var pendingExportFile by remember { mutableStateOf<File?>(null) }
    
    // Play/pause indicator state (Apple Photos style - flash on tap)
    var showPlayPauseIndicator by remember { mutableStateOf(false) }
    var indicatorShowsPlay by remember { mutableStateOf(true) } // true = play icon, false = pause icon
    
    // Initialize duration when player is ready
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) {
                    duration = player.duration
                    if (trimEnd == 0L) trimEnd = duration
                }
            }
            
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
            }
        }
        player.addListener(listener)
        
        onDispose {
            player.removeListener(listener)
            player.release()
        }
    }
    
    // Update current position
    LaunchedEffect(isPlaying) {
        while (true) {
            currentPosition = player.currentPosition
            // Loop within trim region
            if (currentPosition >= trimEnd) {
                player.seekTo(trimStart)
            }
            delay(16) // ~60fps update
        }
    }
    
    // Auto-hide play/pause indicator (Apple Photos style)
    LaunchedEffect(showPlayPauseIndicator) {
        if (showPlayPauseIndicator) {
            delay(800)
            showPlayPauseIndicator = false
        }
    }
    
    // Haptic feedback helper
    val vibrator = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }
    }
    
    fun hapticTick() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator.vibrate(VibrationEffect.createOneShot(10, VibrationEffect.DEFAULT_AMPLITUDE))
        }
    }
    
    fun hapticHeavy() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator.vibrate(VibrationEffect.createOneShot(30, VibrationEffect.DEFAULT_AMPLITUDE))
        }
    }
    
    // Export function
    fun startExport(replaceOriginal: Boolean) {
        scope.launch {
            isExporting = true
            exportProgress = 0f
            
            val result = VideoExporter.export(
                context = context,
                inputUri = videoUri,
                trimStartMs = trimStart,
                trimEndMs = trimEnd,
                removeAudio = removeAudio,
                replaceOriginal = replaceOriginal,
                onProgress = { progress ->
                    exportProgress = progress
                }
            )
            
            isExporting = false
            
            result.fold(
                onSuccess = { outputFile ->
                    hapticHeavy()
                    Toast.makeText(context, "Saved: ${outputFile.name}", Toast.LENGTH_SHORT).show()
                    
                    // Share the result
                    try {
                        val shareUri = if (outputFile.exists()) {
                            FileProvider.getUriForFile(
                                context,
                                "${context.packageName}.provider",
                                outputFile
                            )
                        } else {
                            null
                        }
                        
                        if (shareUri != null) {
                            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                type = "video/*"
                                putExtra(Intent.EXTRA_STREAM, shareUri)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            context.startActivity(Intent.createChooser(shareIntent, null))
                        }
                    } catch (e: Exception) {
                        // Sharing failed but export succeeded
                        Toast.makeText(context, "Saved but sharing failed", Toast.LENGTH_SHORT).show()
                    }
                },
                onFailure = { error ->
                    Toast.makeText(context, "Export failed: ${error.message}", Toast.LENGTH_LONG).show()
                }
            )
        }
    }
    
    // Replace dialog
    if (showReplaceDialog) {
        AlertDialog(
            onDismissRequest = { showReplaceDialog = false },
            title = { Text("Save Trimmed Video") },
            text = { Text("Replace original file or save as new?") },
            confirmButton = {
                TextButton(onClick = {
                    showReplaceDialog = false
                    startExport(replaceOriginal = true)
                }) {
                    Text("Replace")
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    showReplaceDialog = false
                    startExport(replaceOriginal = false)
                }) {
                    Text("Save New")
                }
            },
            containerColor = Color(0xFF1A1A1A),
            titleContentColor = Color.White,
            textContentColor = Color.White.copy(alpha = 0.7f)
        )
    }
    
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        Column(
            modifier = Modifier.fillMaxSize()
        ) {
            // Top bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onReset) {
                    Icon(
                        Icons.Default.Close,
                        contentDescription = "Close",
                        tint = Color.White.copy(alpha = 0.7f)
                    )
                }
                
                // Audio toggle
                IconButton(onClick = { 
                    removeAudio = !removeAudio
                    player.volume = if (removeAudio) 0f else 1f
                    hapticTick()
                }) {
                    Icon(
                        if (removeAudio) Icons.Default.VolumeOff else Icons.Default.VolumeUp,
                        contentDescription = if (removeAudio) "Audio removed" else "Audio included",
                        tint = if (removeAudio) TrimAccent else Color.White.copy(alpha = 0.7f)
                    )
                }
            }
            
            // Video player
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) {
                        // Apple Photos style: show indicator on every tap
                        indicatorShowsPlay = isPlaying // if playing, will pause → show play icon
                        showPlayPauseIndicator = true
                        if (isPlaying) player.pause() else player.play()
                    },
                contentAlignment = Alignment.Center
            ) {
                AndroidView(
                    factory = { ctx ->
                        PlayerView(ctx).apply {
                            this.player = player
                            useController = false
                            setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
                        }
                    },
                    modifier = Modifier.fillMaxSize()
                )
                
                // Play/pause indicator (Apple Photos style)
                androidx.compose.animation.AnimatedVisibility(
                    visible = showPlayPauseIndicator,
                    enter = fadeIn(animationSpec = tween(150)) + scaleIn(
                        initialScale = 0.7f,
                        animationSpec = tween(150)
                    ),
                    exit = fadeOut(animationSpec = tween(400)) + scaleOut(
                        targetScale = 1.1f,
                        animationSpec = tween(400)
                    )
                ) {
                    Box(
                        modifier = Modifier
                            .size(88.dp)
                            .clip(CircleShape)
                            .background(Color.Black.copy(alpha = 0.55f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = if (indicatorShowsPlay) Icons.Default.PlayArrow else Icons.Default.Pause,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(52.dp)
                        )
                    }
                }
            }
            
            Spacer(modifier = Modifier.height(16.dp))
            
            // Timeline with trim controls
            if (duration > 0) {
                TrimTimeline(
                    duration = duration,
                    currentPosition = currentPosition,
                    trimStart = trimStart,
                    trimEnd = trimEnd,
                    videoUri = videoUri,
                    onTrimStartChange = { newStart ->
                        trimStart = newStart.coerceIn(0L, trimEnd - 100)
                        player.seekTo(trimStart)
                    },
                    onTrimEndChange = { newEnd ->
                        trimEnd = newEnd.coerceIn(trimStart + 100, duration)
                        player.seekTo(trimEnd - 500)
                    },
                    onSeek = { position ->
                        player.seekTo(position.coerceIn(trimStart, trimEnd))
                    },
                    onHandleGrabbed = { hapticHeavy() },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                )
            }
            
            // Bottom controls
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // Time display
                if (duration > 0) {
                    val trimmedDuration = trimEnd - trimStart
                    Text(
                        text = "${formatTime(currentPosition)} / ${formatTime(duration)}  •  trimmed: ${formatTime(trimmedDuration)}",
                        style = MaterialTheme.typography.labelMedium,
                        color = Color.White.copy(alpha = 0.5f)
                    )
                }
                
                Spacer(modifier = Modifier.height(16.dp))
                
                // Export button
                Button(
                    onClick = { 
                        hapticTick()
                        showReplaceDialog = true 
                    },
                    enabled = !isExporting && trimEnd - trimStart > 0,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color.White,
                        contentColor = Color.Black
                    ),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                ) {
                    if (isExporting) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.dp,
                                color = Color.Black
                            )
                            Text("Exporting ${(exportProgress * 100).toInt()}%")
                        }
                    } else {
                        Text("Export")
                    }
                }
                
                Spacer(modifier = Modifier.height(32.dp))
            }
        }
    }
}

private fun formatTime(ms: Long): String {
    val totalSeconds = ms / 1000
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    val millis = (ms % 1000) / 10
    return if (minutes > 0) {
        String.format("%d:%02d.%02d", minutes, seconds, millis)
    } else {
        String.format("%d.%02d", seconds, millis)
    }
}


