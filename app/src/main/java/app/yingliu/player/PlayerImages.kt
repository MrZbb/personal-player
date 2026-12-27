package app.yingliu.player

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.TextureView
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.io.ByteArrayOutputStream
import java.io.InputStream
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private val previewLock = Mutex()

/** A distinct, read-only descriptor keeps thumbnail seeks out of the playback read window. */
@Composable
internal fun previewFrame(p: Playback): ImageBitmap? {
    val image by
        produceState<ImageBitmap?>(null, p) {
            // A tap should not open a second network connection or a decoder.
            delay(135)
            previewLock.withLock {
                withContext(Dispatchers.IO) {
                    val context = p.layout.context.applicationContext
                    try {
                        val file = openPlaybackVideo(context, p.m.db, p.req.source, p.req.item) {}
                        try {
                            ensureActive()
                            val reader = MediaMetadataRetriever()
                            try {
                                reader.setDataSource(file.fd.fileDescriptor)
                                snapshotFlow { p.preview?.div(1000) }
                                    .filterNotNull()
                                    .conflate()
                                    .collect { second ->
                                        ensureActive()
                                        val frame =
                                            reader.getScaledFrameAtTime(
                                                second * 1_000_000L,
                                                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                                                360,
                                                240,
                                            )
                                        if (!isActive) {
                                            frame?.recycle()
                                            return@collect
                                        }
                                        value = frame?.asImageBitmap()
                                        delay(160)
                                    }
                            } finally {
                                reader.release()
                            }
                        } finally {
                            file.close()
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Unsupported formats or a busy decoder still get the timeline readout.
                    }
                }
            }
        }
    return image
}

private suspend fun SurfaceView.pixels(bitmap: Bitmap): Boolean = suspendCoroutine { result ->
    // PixelCopy owns the destination until the callback, even if the user exits playback.
    PixelCopy.request(
        this,
        bitmap,
        { status -> result.resume(status == PixelCopy.SUCCESS) },
        Handler(Looper.getMainLooper()),
    )
}

private fun saveShot(context: Context, picture: Bitmap) {
    val resolver = context.contentResolver
    val values =
        ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "映流_${System.currentTimeMillis()}.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= 29) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/映流")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }
    val uri = checkNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values))
    try {
        checkNotNull(resolver.openOutputStream(uri)).use {
            check(picture.compress(Bitmap.CompressFormat.JPEG, 96, it))
        }
        if (Build.VERSION.SDK_INT >= 29) {
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            check(resolver.update(uri, values, null, null) > 0)
        }
    } catch (e: Exception) {
        runCatching { resolver.delete(uri, null, null) }
        throw e
    }
}

internal fun transformedDimensions(width: Int, height: Int, rotation: Int): Pair<Int, Int> =
    if (((rotation % 360) + 360) % 360 % 180 != 0) height to width else width to height

internal fun applyBitmapTransform(source: Bitmap, rotation: Int, mirrored: Boolean): Bitmap {
    val norm = ((rotation % 360) + 360) % 360
    if (norm == 0 && !mirrored) return source
    val matrix = Matrix()
    if (mirrored) matrix.postScale(-1f, 1f)
    if (norm != 0) matrix.postRotate(norm.toFloat())
    return Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
}

/** Capture only LibVLC's video and optional subtitle surfaces, never the surrounding UI. */
internal suspend fun Playback.saveScreenshot(includeSubtitles: Boolean) {
    if (protectedScreen || m.isPrivate(req.item) || suspended || capturing) return
    val vlc = player ?: return
    capturing = true
    try {
        val surface = layout.findViewById<SurfaceView>(org.videolan.R.id.surface_video)
        val texture = layout.findViewById<TextureView>(org.videolan.R.id.texture_video)
        val rawFrame: Bitmap =
            if (!usedTextureView && surface != null) {
                val track = vlc.currentVideoTrack
                val w = track?.width?.takeIf { it > 0 } ?: surface.width
                val h = track?.height?.takeIf { it > 0 } ?: surface.height
                check(w > 0 && h > 0)
                // Bound allocations for large sources and memory-constrained devices.
                val limit = if (Runtime.getRuntime().maxMemory() < 256L * 1024 * 1024) 1920 else 3840
                val scale = minOf(1f, limit.toFloat() / maxOf(w, h))
                val bmp =
                    Bitmap.createBitmap(
                        (w * scale).toInt().coerceAtLeast(1),
                        (h * scale).toInt().coerceAtLeast(1),
                        Bitmap.Config.ARGB_8888,
                    )
                if (!surface.pixels(bmp)) {
                    bmp.recycle()
                    error("PixelCopy failed")
                }
                bmp
            } else {
                checkNotNull(texture?.bitmap)
            }
        var output: Bitmap = rawFrame
        try {
            currentCoroutineContext().ensureActive()
            if (includeSubtitles && !usedTextureView && surface != null && vlc.spuTrack >= 0) {
                val layer =
                    checkNotNull(
                        layout.findViewById<SurfaceView>(org.videolan.R.id.surface_subtitles)
                    )
                val sub = Bitmap.createBitmap(rawFrame.width, rawFrame.height, Bitmap.Config.ARGB_8888)
                try {
                    check(layer.pixels(sub))
                    currentCoroutineContext().ensureActive()
                    Canvas(rawFrame).drawBitmap(sub, 0f, 0f, null)
                } finally {
                    sub.recycle()
                }
            }
            if (usedTextureView && transform.active) {
                output = applyBitmapTransform(rawFrame, transform.rotation, transform.mirrored)
            }
            check(!suspended && !m.isPrivate(req.item))
            withContext(Dispatchers.IO) { saveShot(layout.context.applicationContext, output) }
            toast = "截图已保存到相册"
        } finally {
            if (output !== rawFrame) output.recycle()
            rawFrame.recycle()
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        toast = if (includeSubtitles) "无法截取字幕，请尝试仅截取画面" else "无法截图，请检查相册权限或稍后重试"
    } finally {
        capturing = false
    }
}

internal data class ManualSubtitle(val extension: String, val bytes: ByteArray)

internal fun readSubtitle(input: InputStream, limit: Int = 8 * 1024 * 1024): ByteArray {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        require(out.size() + read <= limit)
        out.write(buffer, 0, read)
    }
    require(out.size() > 0)
    return out.toByteArray()
}

internal fun manualSubtitle(
    context: Context,
    uri: Uri,
    encoding: SubtitleEncoding = SubtitleEncoding.AUTO,
): ManualSubtitle {
    val resolver = context.contentResolver
    val ext =
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0)?.ext() else null
        } ?: uri.lastPathSegment.orEmpty().ext()
    require(ext in subExt)
    val raw = checkNotNull(resolver.openInputStream(uri)).use { readSubtitle(it) }
    return ManualSubtitle(ext, decodeSubtitleBytes(raw, encoding))
}
