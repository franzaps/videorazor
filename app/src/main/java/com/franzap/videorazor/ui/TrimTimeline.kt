package com.franzap.videorazor.ui

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.franzap.videorazor.ui.theme.TrimAccent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private const val HANDLE_WIDTH_DP = 16
private const val ZOOM_SCALE = 4f
private const val ZOOM_HOLD_DELAY_MS = 300L // Time to hold still before zooming (like Apple Photos)
private const val STILL_THRESHOLD_PX = 3f // Movement per check cycle to count as "still"
private const val STILL_CHECK_INTERVAL_MS = 50L // How often to check if user is still

@Composable
fun TrimTimeline(
    duration: Long,
    currentPosition: Long,
    trimStart: Long,
    trimEnd: Long,
    videoUri: Uri,
    onTrimStartChange: (Long) -> Unit,
    onTrimEndChange: (Long) -> Unit,
    onSeek: (Long) -> Unit,
    onHandleGrabbed: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    
    var containerSize by remember { mutableStateOf(IntSize.Zero) }
    val handleWidthPx = with(density) { HANDLE_WIDTH_DP.dp.toPx() }
    
    // Thumbnail strip
    var thumbnails by remember { mutableStateOf<List<Bitmap>>(emptyList()) }
    val thumbnailCount = 12
    
    // Drag state
    var draggingHandle by remember { mutableStateOf<HandleType?>(null) }
    var fingerTime by remember { mutableLongStateOf(0L) } // Time at finger position
    var fingerNormalized by remember { mutableFloatStateOf(0.5f) } // Finger position as ratio (0-1) in content area
    var recentMovement by remember { mutableFloatStateOf(0f) }
    var stillSinceTime by remember { mutableLongStateOf(0L) }
    var isZooming by remember { mutableStateOf(false) }
    
    val zoomScale by animateFloatAsState(
        targetValue = if (isZooming) ZOOM_SCALE else 1f,
        animationSpec = tween(300),
        label = "zoom"
    )
    
    // Load thumbnails
    LaunchedEffect(videoUri, duration) {
        if (duration <= 0) return@LaunchedEffect
        
        withContext(Dispatchers.IO) {
            try {
                val retriever = MediaMetadataRetriever()
                retriever.setDataSource(context, videoUri)
                
                val thumbs = mutableListOf<Bitmap>()
                for (i in 0 until thumbnailCount) {
                    val timeUs = (duration * i / thumbnailCount) * 1000
                    val frame = retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    frame?.let { thumbs.add(it) }
                }
                retriever.release()
                thumbnails = thumbs
            } catch (e: Exception) {
                // Thumbnails are optional, continue without them
            }
        }
    }
    
    // Check for zoom activation - polls for "still" state while dragging
    LaunchedEffect(draggingHandle) {
        if (draggingHandle != null) {
            stillSinceTime = System.currentTimeMillis()
            
            while (draggingHandle != null) {
                delay(STILL_CHECK_INTERVAL_MS)
                if (draggingHandle == null) break
                
                val now = System.currentTimeMillis()
                if (recentMovement > STILL_THRESHOLD_PX) {
                    stillSinceTime = now
                    recentMovement = 0f
                } else {
                    recentMovement = 0f
                    if (!isZooming && (now - stillSinceTime) >= ZOOM_HOLD_DELAY_MS) {
                        isZooming = true
                        onHandleGrabbed()
                    }
                }
            }
        }
    }
    
    
    Box(
        modifier = modifier
            .height(80.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0xFF1A1A1A))
            .onSizeChanged { containerSize = it }
    ) {
        if (containerSize.width > 0 && duration > 0) {
            val contentWidth = containerSize.width - 2 * handleWidthPx
            
            // Calculate the visible time range when zoomed
            // Key: finger stays at same screen position during zoom
            val visibleDuration = duration / zoomScale
            val visibleStart = if (isZooming && draggingHandle != null) {
                // Position visible range so fingerTime stays at fingerNormalized position
                (fingerTime - fingerNormalized * visibleDuration).coerceIn(0f, duration - visibleDuration)
            } else {
                // Not zooming - show full range (visibleStart = 0)
                0f
            }
            val visibleEnd = visibleStart + visibleDuration
            
            // Map time to X position (accounting for zoom and pan)
            fun timeToX(time: Long): Float {
                return if (zoomScale > 1f) {
                    val normalizedInVisibleRange = (time - visibleStart).toFloat() / visibleDuration
                    handleWidthPx + normalizedInVisibleRange * contentWidth
                } else {
                    handleWidthPx + (time.toFloat() / duration) * contentWidth
                }
            }
            
            fun xToTime(x: Float): Long {
                return if (zoomScale > 1f) {
                    val normalized = ((x - handleWidthPx) / contentWidth).coerceIn(0f, 1f)
                    (visibleStart + normalized * visibleDuration).toLong()
                } else {
                    val normalized = ((x - handleWidthPx) / contentWidth).coerceIn(0f, 1f)
                    (normalized * duration).toLong()
                }
            }
            
            // Calculate handle positions
            val startHandleX = timeToX(trimStart)
            val endHandleX = timeToX(trimEnd)
            
            // State for pointer handlers to read current values
            val currentStartHandleX by rememberUpdatedState(startHandleX)
            val currentEndHandleX by rememberUpdatedState(endHandleX)
            val currentVisibleStart by rememberUpdatedState(visibleStart)
            val currentVisibleDuration by rememberUpdatedState(visibleDuration)
            
            // Convert screen X to time (reads current zoom state)
            val screenXToTime: (Float) -> Long = { x ->
                val normalized = ((x - handleWidthPx) / contentWidth).coerceIn(0f, 1f)
                (currentVisibleStart + normalized * currentVisibleDuration).toLong()
            }
            
            // Thumbnail strip
            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .clipToBounds()
                    .pointerInput(duration) {
                        detectTapGestures { offset ->
                            val time = xToTime(offset.x)
                            if (time in trimStart..trimEnd) {
                                onSeek(time)
                            }
                        }
                    }
            ) {
                // When zoomed, thumbnails are larger
                val baseThumbWidth = size.width / thumbnailCount
                val scaledThumbWidth = baseThumbWidth * zoomScale
                val thumbHeight = size.height
                
                thumbnails.forEachIndexed { index, bitmap ->
                    val thumbTime = duration * index / thumbnailCount
                    // Calculate X position based on current zoom/pan state
                    val x = timeToX(thumbTime) - handleWidthPx
                    
                    // Only draw visible thumbnails
                    if (x + scaledThumbWidth > 0 && x < size.width) {
                        drawImage(
                            image = bitmap.asImageBitmap(),
                            dstOffset = androidx.compose.ui.unit.IntOffset(x.toInt(), 0),
                            dstSize = IntSize(scaledThumbWidth.toInt() + 1, thumbHeight.toInt())
                        )
                    }
                }
                
                // Dim regions outside trim
                drawRect(
                    color = Color.Black.copy(alpha = 0.7f),
                    topLeft = Offset.Zero,
                    size = Size(startHandleX, size.height)
                )
                
                drawRect(
                    color = Color.Black.copy(alpha = 0.7f),
                    topLeft = Offset(endHandleX, 0f),
                    size = Size(size.width - endHandleX, size.height)
                )
                
                // Trim region border (top and bottom)
                drawRect(
                    color = TrimAccent,
                    topLeft = Offset(startHandleX, 0f),
                    size = Size(endHandleX - startHandleX, 3.dp.toPx())
                )
                drawRect(
                    color = TrimAccent,
                    topLeft = Offset(startHandleX, size.height - 3.dp.toPx()),
                    size = Size(endHandleX - startHandleX, 3.dp.toPx())
                )
                
                // Current position indicator (hidden when trimming)
                if (draggingHandle == null) {
                    val posX = timeToX(currentPosition)
                    if (posX > startHandleX && posX < endHandleX) {
                        drawLine(
                            color = Color.White,
                            start = Offset(posX, 0f),
                            end = Offset(posX, size.height),
                            strokeWidth = 2.dp.toPx()
                        )
                    }
                }
            }
            
            // Left handle - finger controls trim position
            Box(
                modifier = Modifier
                    .offset(x = with(density) { (startHandleX - handleWidthPx).toDp() })
                    .width(HANDLE_WIDTH_DP.dp)
                    .fillMaxHeight()
                    .pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                val downEvent = awaitPointerEvent()
                                if (downEvent.type != PointerEventType.Press) continue
                                val down = downEvent.changes.firstOrNull() ?: continue
                                
                                draggingHandle = HandleType.START
                                recentMovement = 0f
                                // Track finger position using CURRENT handle position
                                var fingerX = (currentStartHandleX - handleWidthPx) + down.position.x
                                fingerNormalized = ((fingerX - handleWidthPx) / contentWidth).coerceIn(0f, 1f)
                                fingerTime = screenXToTime(fingerX)
                                
                                var active = true
                                while (active) {
                                    val event = awaitPointerEvent()
                                    val change = event.changes.firstOrNull()
                                    
                                    if (change == null || !change.pressed) {
                                        active = false
                                        draggingHandle = null
                                        stillSinceTime = 0
                                        isZooming = false
                                    } else {
                                        val delta = change.positionChange()
                                        if (delta != Offset.Zero) {
                                            change.consume()
                                            recentMovement += kotlin.math.abs(delta.x)
                                            fingerX += delta.x
                                            fingerNormalized = ((fingerX - handleWidthPx) / contentWidth).coerceIn(0f, 1f)
                                            fingerTime = screenXToTime(fingerX)
                                            val newTime = fingerTime.coerceIn(0L, trimEnd - 500)
                                            onTrimStartChange(newTime)
                                        }
                                    }
                                }
                            }
                        }
                    }
            ) {
                HandleVisual(isStart = true)
            }
            
            // Right handle - finger controls trim position
            Box(
                modifier = Modifier
                    .offset(x = with(density) { endHandleX.toDp() })
                    .width(HANDLE_WIDTH_DP.dp)
                    .fillMaxHeight()
                    .pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                val downEvent = awaitPointerEvent()
                                if (downEvent.type != PointerEventType.Press) continue
                                val down = downEvent.changes.firstOrNull() ?: continue
                                
                                draggingHandle = HandleType.END
                                recentMovement = 0f
                                // Track finger position using CURRENT handle position
                                var fingerX = currentEndHandleX + down.position.x
                                fingerNormalized = ((fingerX - handleWidthPx) / contentWidth).coerceIn(0f, 1f)
                                fingerTime = screenXToTime(fingerX)
                                
                                var active = true
                                while (active) {
                                    val event = awaitPointerEvent()
                                    val change = event.changes.firstOrNull()
                                    
                                    if (change == null || !change.pressed) {
                                        active = false
                                        draggingHandle = null
                                        stillSinceTime = 0
                                        isZooming = false
                                    } else {
                                        val delta = change.positionChange()
                                        if (delta != Offset.Zero) {
                                            change.consume()
                                            recentMovement += kotlin.math.abs(delta.x)
                                            fingerX += delta.x
                                            fingerNormalized = ((fingerX - handleWidthPx) / contentWidth).coerceIn(0f, 1f)
                                            fingerTime = screenXToTime(fingerX)
                                            val newTime = fingerTime.coerceIn(trimStart + 500, duration)
                                            onTrimEndChange(newTime)
                                        }
                                    }
                                }
                            }
                        }
                    }
            ) {
                HandleVisual(isStart = false)
            }
        }
    }
}

private enum class HandleType { START, END }

@Composable
private fun HandleVisual(isStart: Boolean) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(TrimAccent)
    ) {
        // Grip lines
        Column(
            modifier = Modifier
                .align(Alignment.Center)
                .padding(horizontal = 4.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            repeat(3) {
                Box(
                    modifier = Modifier
                        .width(6.dp)
                        .height(2.dp)
                        .background(Color.Black.copy(alpha = 0.4f))
                )
            }
        }
    }
}

