package com.asciimatrixcam.app

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaRecorder
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import android.view.Surface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Photos go to Pictures/ASCII Cam, videos to Movies/ASCII Cam, through MediaStore (no permission needed). */
object Gallery {
    private fun stamp() = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())

    fun savePhoto(context: Context, bitmap: Bitmap): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "ascii-cam-${stamp()}.png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/ASCII Cam")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        return try {
            resolver.openOutputStream(uri)!!.use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
            uri
        } catch (e: Exception) {
            Log.e("AsciiCam", "photo", e)
            resolver.delete(uri, null, null)
            null
        }
    }

    fun newVideo(context: Context): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "ascii-cam-${stamp()}.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/ASCII Cam")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        return context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
    }

    fun finishVideo(context: Context, uri: Uri, ok: Boolean) {
        if (ok) {
            context.contentResolver.update(uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) },
                null, null)
        } else {
            context.contentResolver.delete(uri, null, null)
        }
    }
}

/** H.264 + AAC MP4 of the rendered frames: the renderer draws into [surface]. */
class VideoRecorder(private val context: Context, width: Int, height: Int, withAudio: Boolean) {
    val uri: Uri = Gallery.newVideo(context) ?: error("can't create the video file")
    private val pfd: ParcelFileDescriptor = context.contentResolver.openFileDescriptor(uri, "rw")!!
    private val recorder = MediaRecorder(context)
    val surface: Surface

    init {
        try {
            if (withAudio) recorder.setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
            recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            recorder.setOutputFile(pfd.fileDescriptor)
            recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            recorder.setVideoSize(width, height)
            recorder.setVideoFrameRate(30)
            // Sharp little glyphs are hard to compress; give them plenty of bits
            recorder.setVideoEncodingBitRate(16_000_000)
            if (withAudio) {
                recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                recorder.setAudioSamplingRate(48_000)
                recorder.setAudioEncodingBitRate(128_000)
                recorder.setAudioChannels(1)
            }
            recorder.prepare()
            surface = recorder.surface
        } catch (e: Exception) {
            recorder.release()
            pfd.close()
            Gallery.finishVideo(context, uri, false)
            throw e
        }
    }

    fun start() = recorder.start()

    /** Returns the video, or null if nothing was recorded. Call after the renderer let go of [surface]. */
    fun stop(): Uri? {
        val ok = try {
            recorder.stop()
            true
        } catch (e: RuntimeException) {     // stopped before any frame arrived
            false
        }
        recorder.release()
        pfd.close()
        Gallery.finishVideo(context, uri, ok)
        return if (ok) uri else null
    }
}
