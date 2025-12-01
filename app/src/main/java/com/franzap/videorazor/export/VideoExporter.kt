package com.franzap.videorazor.export

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.*

/**
 * Video trimmer using Android's native MediaMuxer.
 * Performs nondestructive (stream copy) trimming — no re-encoding.
 */
object VideoExporter {
    
    private const val TAG = "VideoExporter"
    private const val BUFFER_SIZE = 1024 * 1024 // 1MB buffer
    private val mainHandler = Handler(Looper.getMainLooper())
    
    suspend fun export(
        context: Context,
        inputUri: Uri,
        trimStartMs: Long,
        trimEndMs: Long,
        removeAudio: Boolean,
        replaceOriginal: Boolean,
        onProgress: (Float) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        var extractor: MediaExtractor? = null
        var muxer: MediaMuxer? = null
        
        try {
            // Get input file
            val inputPath = getPathFromUri(context, inputUri)
                ?: return@withContext Result.failure(Exception("Cannot access video file"))
            
            val inputFile = File(inputPath)
            val extension = inputFile.extension.ifEmpty { "mp4" }
            
            // Output file in cache
            val outputFile = File(context.cacheDir, "trim_${System.currentTimeMillis()}.$extension")
            
            Log.d(TAG, "Trimming $inputPath from ${trimStartMs}ms to ${trimEndMs}ms")
            
            // Set up extractor
            extractor = MediaExtractor()
            extractor.setDataSource(inputPath)
            
            // Set up muxer
            val muxerFormat = when (extension.lowercase()) {
                "mp4", "m4v" -> MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
                "webm" -> MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM
                "3gp" -> MediaMuxer.OutputFormat.MUXER_OUTPUT_3GPP
                else -> MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
            }
            
            muxer = MediaMuxer(outputFile.absolutePath, muxerFormat)
            
            // Get rotation from input video
            val rotation = getVideoRotation(context, inputUri)
            Log.d(TAG, "Input video rotation: $rotation")
            
            // Map tracks
            val trackIndexMap = mutableMapOf<Int, Int>() // extractor track -> muxer track
            var videoTrackIndex = -1
            var audioTrackIndex = -1
            
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                
                when {
                    mime.startsWith("video/") -> {
                        videoTrackIndex = i
                        val muxerTrack = muxer.addTrack(format)
                        trackIndexMap[i] = muxerTrack
                        Log.d(TAG, "Added video track: $mime")
                    }
                    mime.startsWith("audio/") && !removeAudio -> {
                        audioTrackIndex = i
                        val muxerTrack = muxer.addTrack(format)
                        trackIndexMap[i] = muxerTrack
                        Log.d(TAG, "Added audio track: $mime")
                    }
                }
            }
            
            // Set rotation on output
            if (rotation != 0) {
                muxer.setOrientationHint(rotation)
            }
            
            if (videoTrackIndex == -1) {
                return@withContext Result.failure(Exception("No video track found"))
            }
            
            muxer.start()
            
            // Convert ms to microseconds
            val trimStartUs = trimStartMs * 1000L
            val trimEndUs = trimEndMs * 1000L
            val durationUs = trimEndUs - trimStartUs
            
            // Allocate buffer
            val buffer = ByteBuffer.allocate(BUFFER_SIZE)
            val bufferInfo = MediaCodec.BufferInfo()
            
            // Process each track
            for ((extractorTrack, muxerTrack) in trackIndexMap) {
                extractor.selectTrack(extractorTrack)
                
                // Seek to start position (seek to sync frame before trimStartUs)
                extractor.seekTo(trimStartUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                
                var reachedEnd = false
                var firstSampleTime = -1L
                
                while (!reachedEnd) {
                    buffer.clear()
                    val sampleSize = extractor.readSampleData(buffer, 0)
                    
                    if (sampleSize < 0) {
                        reachedEnd = true
                        continue
                    }
                    
                    val sampleTime = extractor.sampleTime
                    
                    // Record first sample time for offset calculation
                    if (firstSampleTime == -1L) {
                        firstSampleTime = sampleTime
                    }
                    
                    // Check if we've passed the end point
                    if (sampleTime > trimEndUs) {
                        reachedEnd = true
                        continue
                    }
                    
                    // Only include samples after trim start
                    if (sampleTime >= trimStartUs) {
                        bufferInfo.offset = 0
                        bufferInfo.size = sampleSize
                        // Adjust presentation time to start from 0
                        bufferInfo.presentationTimeUs = sampleTime - trimStartUs
                        bufferInfo.flags = extractor.sampleFlags
                        
                        muxer.writeSampleData(muxerTrack, buffer, bufferInfo)
                        
                        // Report progress
                        val progress = ((sampleTime - trimStartUs).toFloat() / durationUs).coerceIn(0f, 1f)
                        mainHandler.post { onProgress(progress) }
                    }
                    
                    extractor.advance()
                }
                
                extractor.unselectTrack(extractorTrack)
            }
            
            muxer.stop()
            muxer.release()
            muxer = null
            
            extractor.release()
            extractor = null
            
            Log.d(TAG, "Trim complete, output size: ${outputFile.length()}")
            
            // Move to final location
            val finalFile = if (replaceOriginal && inputFile.exists() && inputFile.canWrite()) {
                try {
                    inputFile.delete()
                    outputFile.copyTo(inputFile, overwrite = true)
                    outputFile.delete()
                    inputFile
                } catch (e: Exception) {
                    Log.w(TAG, "Couldn't replace original, saving as new", e)
                    moveToPublicDir(context, outputFile, inputFile.nameWithoutExtension + "_trimmed", extension)
                }
            } else {
                moveToPublicDir(context, outputFile, inputFile.nameWithoutExtension + "_trimmed", extension)
            }
            
            mainHandler.post { onProgress(1f) }
            Result.success(finalFile)
            
        } catch (e: Exception) {
            Log.e(TAG, "Export failed", e)
            Result.failure(e)
        } finally {
            try {
                muxer?.stop()
                muxer?.release()
            } catch (e: Exception) { /* ignore */ }
            try {
                extractor?.release()
            } catch (e: Exception) { /* ignore */ }
        }
    }
    
    private fun moveToPublicDir(context: Context, sourceFile: File, baseName: String, extension: String): File {
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "${baseName}_$timestamp.$extension"
        
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // Use MediaStore for Android 10+
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/$extension")
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES)
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            
            val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                context.contentResolver.openOutputStream(uri)?.use { output ->
                    sourceFile.inputStream().use { input ->
                        input.copyTo(output)
                    }
                }
                
                values.clear()
                values.put(MediaStore.Video.Media.IS_PENDING, 0)
                context.contentResolver.update(uri, values, null, null)
            }
            
            // Keep file in app storage for sharing
            val appFile = File(context.getExternalFilesDir(Environment.DIRECTORY_MOVIES), fileName)
            sourceFile.copyTo(appFile, overwrite = true)
            sourceFile.delete()
            appFile
        } else {
            val moviesDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES)
            moviesDir.mkdirs()
            val destFile = File(moviesDir, fileName)
            sourceFile.copyTo(destFile, overwrite = true)
            sourceFile.delete()
            destFile
        }
    }
    
    private fun getVideoRotation(context: Context, uri: Uri): Int {
        return try {
            val retriever = android.media.MediaMetadataRetriever()
            retriever.setDataSource(context, uri)
            val rotation = retriever.extractMetadata(
                android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION
            )?.toIntOrNull() ?: 0
            retriever.release()
            rotation
        } catch (e: Exception) {
            Log.w(TAG, "Could not get video rotation", e)
            0
        }
    }
    
    private fun getPathFromUri(context: Context, uri: Uri): String? {
        if (uri.scheme == "file") {
            return uri.path
        }
        
        return try {
            val inputStream = context.contentResolver.openInputStream(uri) ?: return null
            
            var fileName = "input_video.mp4"
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIndex = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (nameIndex >= 0) {
                        fileName = cursor.getString(nameIndex) ?: fileName
                    }
                }
            }
            
            val cacheFile = File(context.cacheDir, "input_${System.currentTimeMillis()}_$fileName")
            cacheFile.outputStream().use { output ->
                inputStream.copyTo(output)
            }
            inputStream.close()
            
            cacheFile.absolutePath
        } catch (e: Exception) {
            Log.e(TAG, "Failed to get path from URI", e)
            null
        }
    }
}

