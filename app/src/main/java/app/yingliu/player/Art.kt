package app.yingliu.player

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

fun readBitmap(bytes: ByteArray, max: Int = 1080): Bitmap? {
    val info = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, info)
    if (info.outWidth <= 0 || info.outHeight <= 0) return null
    val options = BitmapFactory.Options().apply { inSampleSize = 1 }
    while (maxOf(info.outWidth, info.outHeight) / options.inSampleSize > max * 1.5) options
        .inSampleSize *= 2
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
}

internal data class ArtFiles(
    val nfo: Entry?,
    val poster: Entry?,
    val backdrop: Entry?,
    val supplement: Entry?,
    val subtitles: List<Entry>,
    val siblings: Map<String, Entry>,
) {
    fun signature(item: Entry): String {
        val stem = item.name.stem().lowercase()
        val faces =
            if (nfo == null) emptyList() else (1..64).mapNotNull { siblings["$stem-actor-$it.jpg"] }
        return directorySignature(
            listOfNotNull(item, nfo, poster, backdrop, supplement) + subtitles + faces
        )
    }
}

internal fun Entry.artFiles(
    siblings: Map<String, Entry>,
    single: Boolean,
    subtitles: List<Entry> = emptyList(),
): ArtFiles {
    val stem = name.stem().lowercase()
    fun picture(vararg names: String): Entry? =
        names.firstNotNullOfOrNull { name ->
            listOf("jpg", "jpeg", "png", "webp").firstNotNullOfOrNull { siblings["$name.$it"] }
        }
    return ArtFiles(
        siblings["$stem.nfo"] ?: if (single) siblings["movie.nfo"] else null,
        picture("$stem-poster", stem) ?: if (single) picture("poster", "folder") else null,
        picture("$stem-fanart", "$stem-thumb")
            ?: if (single) picture("fanart", "backdrop") else null,
        siblings["$stem.yingliu.xml"],
        subtitles,
        siblings,
    )
}

class Art(private val ctx: Context) {
    private val dir = File(ctx.cacheDir, "covers").apply { mkdirs() }

    private val imageSlots = Semaphore(4)

    internal suspend fun fetchEmby(source: Source, name: String, db: LibraryDb) {
        require(validSegment(name) && name.startsWith("${source.id}-emby-"))
        imageSlots.withPermit {
            if (cached(name)) return@withPermit
            val data =
                Share.connect(source, db.password(source)).use { (it as EmbyShare).image(name) }
            val kind = name.substringAfter("${source.id}-emby-").first()
            val tmp = File.createTempFile("image", ".tmp", dir)
            try {
                if (kind == 'g') {
                    // The gallery will decode the file for display. Do not recompress the JPEG.
                    val info = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(data, 0, data.size, info)
                    if (info.outWidth !in 1..2560 || info.outHeight !in 1..2560) return@withPermit
                    if (info.outMimeType != "image/jpeg") return@withPermit
                    tmp.writeBytes(data)
                } else {
                    val max =
                        when (kind) {
                            'a' -> 180
                            't' -> 400
                            else -> 1280
                        }
                    val bitmap = readBitmap(data, max) ?: return@withPermit
                    try {
                        tmp.outputStream().use {
                            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 88, it))
                        }
                    } finally {
                        bitmap.recycle()
                    }
                }
                check(tmp.renameTo(File(dir, name)))
            } finally {
                tmp.delete()
            }
        }
    }

    fun cached(path: String) = path.isNotEmpty() && File(dir, path).isFile

    fun trim() {
        val files = dir.listFiles()?.sortedBy { it.lastModified() } ?: return
        var size = files.sumOf { it.length() }
        for (f in files) {
            if (size < 180L * 1024 * 1024) break
            val len = f.length()
            if (f.delete()) size -= len
        }
    }

    fun remove(id: String) {
        dir.listFiles()?.filter { it.name.startsWith("$id-") }?.forEach { it.delete() }
    }

    fun remove(item: Entry) {
        val stills = item.film.stills.flatMap { listOf(it, stillThumbnail(it)) }
        for (name in
            listOf(item.artwork, item.poster) + item.film.actors.map { it.image } + stills) {
            if (name.startsWith("${item.source}-") && validSegment(name)) File(dir, name).delete()
        }
    }

    private fun store(item: Entry, kind: String, bitmap: Bitmap): String {
        val suffix =
            MessageDigest.getInstance("SHA-256")
                .digest("${item.path}:${item.modified}:${item.size}".toByteArray())
                .take(12)
                .joinToString("") { "%02x".format(it) }
        val file = File(dir, "${item.source}-$suffix-$kind.jpg")
        val tmp = File.createTempFile("cover", ".tmp", dir)
        try {
            tmp.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 86, it)) }
            check(tmp.renameTo(file))
        } finally {
            tmp.delete()
            bitmap.recycle()
        }
        return file.name
    }

    internal fun inspect(share: Share, item: Entry, files: ArtFiles): Entry {
        fun movie(entry: Entry?) =
            entry?.let { runCatching { parseMovie(share.small(it, 1024 * 1024)) }.getOrNull() }
        val meta = movie(files.nfo)
        val extra = if (meta?.film?.code.isNullOrBlank()) null else movie(files.supplement)
        val info = meta?.film?.withCompanion(extra?.film) ?: FilmInfo()
        val actors =
            info.actors.mapIndexed { i, actor ->
                val face =
                    files.siblings[actor.image.lowercase()]?.let {
                        runCatching {
                                readBitmap(share.small(it, 2 * 1024 * 1024), 160)?.let { bmp ->
                                    store(item, "face-$i", bmp)
                                }
                            }
                            .getOrNull()
                    }
                actor.copy(image = face.orEmpty())
            }
        var embedded = item.embeddedSubs
        fun cover(entry: Entry?, kind: String) =
            entry?.let {
                runCatching {
                        readBitmap(share.small(it, 10 * 1024 * 1024))?.let { bmp ->
                            store(item, kind, bmp)
                        }
                    }
                    .getOrNull()
            }
        val poster = cover(files.poster, "p")
        var backdrop = cover(files.backdrop, "b")
        var duration = item.duration
        var width = item.width
        var height = item.height
        // Leave unchanged video data alone on rescans, even when an NFO/poster was added.
        if (backdrop == null && item.artwork.endsWith("-t.jpg") && cached(item.artwork))
            backdrop = item.artwork
        if (duration == 0L || width == 0 || backdrop == null || embedded == Subtitles.UNKNOWN)
            runCatching {
                share.open(item.path).use { file ->
                    var remaining = 12 * 1024 * 1024
                    val window =
                        ReadWindow(file.length, 256 * 1024) { at, buffer, size ->
                            if (remaining <= 0) throw IOException("Thumbnail budget")
                            file.read(buffer, at, 0, minOf(size, remaining)).also {
                                remaining -= it
                            }
                        }
                    val data =
                        object : MediaDataSource() {
                            override fun close() = Unit

                            override fun getSize() = file.length

                            override fun readAt(
                                position: Long,
                                buffer: ByteArray,
                                offset: Int,
                                size: Int,
                            ): Int {
                                if (position >= file.length || position < 0) return -1
                                return try {
                                    window.read(position, buffer, offset, size)
                                } catch (e: Exception) {
                                    -1
                                }
                            }
                        }
                    val reader = MediaMetadataRetriever()
                    try {
                        reader.setDataSource(data)
                        duration =
                            reader
                                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                                ?.toLongOrNull() ?: duration
                        width =
                            reader
                                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                                ?.toIntOrNull() ?: width
                        height =
                            reader
                                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                                ?.toIntOrNull() ?: height
                        if (backdrop == null && width > 0 && height > 0) {
                            val w = width.coerceAtMost(960)
                            val h = (w.toLong() * height / width).coerceIn(1, 1280).toInt()
                            val frame =
                                reader.getScaledFrameAtTime(
                                    minOf(20_000L, duration / 8) * 1000,
                                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                                    w,
                                    h,
                                )
                            if (frame != null) backdrop = store(item, "t", frame)
                        }
                    } finally {
                        reader.release()
                    }
                    if (embedded == Subtitles.UNKNOWN && remaining > 0)
                        embedded = embeddedSubtitles(data)
                }
            }
        return item.copy(
            duration = duration,
            width = width,
            height = height,
            artwork = backdrop ?: poster.orEmpty(),
            poster = poster.orEmpty(),
            title = meta?.title.orEmpty(),
            description = meta?.plot.orEmpty(),
            embeddedSubs = embedded,
            film =
                info.copy(
                    actors = actors,
                    subtitles =
                        info.subtitles
                            .merge(embedded)
                            .merge(item.externalSubtitles(files.subtitles)),
                ),
        )
    }

    // Reuse the bounded thumbnail window. A failed probe is not proof of no subtitles.
    private fun embeddedSubtitles(data: MediaDataSource): Subtitles {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(data)
            var state = Subtitles.UNKNOWN
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/")) state = state.merge(Subtitles.NONE)
                if (
                    mime.startsWith("text/") ||
                        mime.startsWith("application/") &&
                            listOf("sub", "ttml", "vtt", "cea-", "tx3g", "ssa").any { it in mime }
                ) {
                    state =
                        state.merge(
                            subtitleLanguage(format.getString(MediaFormat.KEY_LANGUAGE).orEmpty())
                        )
                }
            }
            return state
        } finally {
            extractor.release()
        }
    }
}
