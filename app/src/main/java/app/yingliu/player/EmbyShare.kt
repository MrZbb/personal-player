package app.yingliu.player

import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.util.Locale
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject

private val idPattern = Regex("[a-zA-Z0-9_-]{1,128}")

private fun checkedId(value: String): String =
    value.takeIf { idPattern.matches(it) } ?: throw SourceProblem("Emby 返回了无效的项目编号")

private fun JSONArray?.objects(): List<JSONObject> =
    if (this == null) emptyList() else List(length()) { getJSONObject(it) }

private fun JSONObject.text(key: String) = if (isNull(key)) "" else optString(key).trim()

private fun JSONObject.date(key: String) =
    runCatching { Instant.parse(text(key)).toEpochMilli() }.getOrDefault(0L)

private fun JSONObject.millis(key: String) = (optLong(key, 0) / 10000).coerceIn(0, 31_536_000_000L)

private fun JSONObject.named(key: String) =
    optJSONArray(key).objects().map { it.text("Name") }.filter { it.isNotBlank() }

internal fun embyItemId(path: String): String =
    checkedId(path.substringAfterLast('/').stem().substringAfterLast(" · "))

private fun embyImage(source: String, item: String, type: String, tag: String): String =
    if (tag.isBlank() || !idPattern.matches(item)) ""
    else "$source-emby-$type-$item-${identifier(tag).take(16)}.jpg"

private val ratingTag = Regex("""评分 · ([^·]{1,40}) · ([0-5](?:[.][0-9]{1,5})?)/5""")
private val primaryTag = Regex("""评分 · ([^·]{1,40})""")
private val imageName = Regex("""([pba]|[gt][0-9]{1,2})-([a-zA-Z0-9_-]{1,128})-[a-f0-9]{16}\.jpg""")

internal fun stillThumbnail(name: String) = name.replaceFirst("-emby-g", "-emby-t")

private fun stills(source: String, id: String, tags: JSONArray?): List<String> {
    if (tags == null) return emptyList()
    // The first backdrop is already the film header. Preserve the remaining server indices.
    val seen = mutableSetOf<String>()
    return buildList {
        for (index in 0 until minOf(tags.length(), 64)) {
            if (tags.isNull(index)) continue
            val key = tags.optString(index)
            if (key.isBlank() || !seen.add(key) || index == 0) continue
            add(embyImage(source, id, "g$index", key))
        }
    }
}

internal data class ActorDetails(
    val birthday: String,
    val birthplace: String,
    val aliases: String,
    val height: String,
    val overview: String,
) {
    val empty
        get() = listOf(birthday, birthplace, aliases, height, overview).all(String::isBlank)
}

internal fun embyEntry(source: String, library: String, data: JSONObject): Entry {
    val id = checkedId(data.text("Id"))
    val user = data.optJSONObject("UserData") ?: JSONObject()
    val videoStreams = data.optJSONArray("MediaStreams").objects()
    val picture = videoStreams.firstOrNull { it.text("Type") == "Video" }
    val duration = data.millis("RunTimeTicks")
    val played = user.optBoolean("Played")
    val position = if (played && duration > 0) duration else user.millis("PlaybackPositionTicks")
    val created = data.date("DateCreated")
    val container = data.text("Container").substringBefore(',').lowercase(Locale.ROOT)
    val extension = container.takeIf { it in movieExt } ?: "mp4"
    val people = data.optJSONArray("People").objects()
    val tags = data.named("TagItems") + data.optJSONArray("Tags").strings()
    fun tag(prefix: String) =
        tags.firstOrNull { it.startsWith(prefix) }?.removePrefix(prefix).orEmpty()
    val series = data.text("SeriesName").replace(Regex("[/\\\\\\p{Cntrl}]"), " ").take(150)
    val episode =
        if (data.text("Type") == "Episode" && series.isNotEmpty() && data.has("IndexNumber"))
            "$series S${data.optInt("ParentIndexNumber",1)}E${data.optInt("IndexNumber")} · "
        else ""
    val title = data.text("Name").ifBlank { "视频 $id" }
    val poster =
        embyImage(source, id, "p", data.optJSONObject("ImageTags")?.text("Primary").orEmpty())
    val backdrop =
        embyImage(source, id, "b", data.optJSONArray("BackdropImageTags")?.optString(0).orEmpty())
    val tracks = videoStreams.filter { it.text("Type") == "Subtitle" }
    val subtitles =
        tracks
            .fold(if (picture == null) Subtitles.UNKNOWN else Subtitles.NONE) { state, track ->
                state.merge(
                    subtitleLanguage(track.text("Language") + " " + track.text("DisplayTitle"))
                )
            }
            .merge(Entry(source, "$title.$extension").externalSubtitles(emptyList()))
    val rating = normalizedRating(data.optDouble("CommunityRating", 0.0), 10.0)
    val primary =
        if (rating <= 0) ""
        else
            tags.firstNotNullOfOrNull { tag ->
                primaryTag.matchEntire(tag)?.let { ratingSite(it.groupValues[1]).ifEmpty { null } }
            } ?: "Emby"
    val scores = linkedMapOf<String, Double>()
    for (label in tags) {
        val match = ratingTag.matchEntire(label) ?: continue
        val site = ratingSite(match.groupValues[1])
        val value = normalizedRating(match.groupValues[2].toDouble(), 5.0)
        if (site.isNotEmpty() && site != primary && value > 0) scores.putIfAbsent(site, value)
        if (scores.size >= 16) break
    }
    return Entry(
        source = source,
        path = "${checkedId(library)}/$episode$id.$extension",
        size = data.optLong("Size", 0).coerceAtLeast(0),
        modified = created,
        title = title,
        description = data.text("Overview"),
        duration = duration,
        width = picture?.optInt("Width") ?: 0,
        height = picture?.optInt("Height") ?: 0,
        progress = position,
        watched = if (position > 0 || played) user.date("LastPlayedDate").coerceAtLeast(1) else 0,
        favorite = user.optBoolean("IsFavorite"),
        poster = poster,
        artwork = backdrop.ifEmpty { poster },
        addedAt = created,
        embeddedSubs = subtitles,
        film =
            FilmInfo(
                code = tag("编号 · "),
                original = data.text("OriginalTitle"),
                year = data.optInt("ProductionYear"),
                rating = rating,
                ratingSource = primary,
                otherRatings = scores,
                stills = stills(source, id, data.optJSONArray("BackdropImageTags")),
                minutes = (duration / 60000).toInt(),
                actors =
                    people
                        .filter { it.text("Type") == "Actor" && it.text("Name").isNotEmpty() }
                        .map {
                            Performer(
                                it.text("Name"),
                                embyImage(source, it.text("Id"), "a", it.text("PrimaryImageTag")),
                                it.text("Id").takeIf(idPattern::matches).orEmpty(),
                            )
                        },
                directors = people.filter { it.text("Type") == "Director" }.map { it.text("Name") },
                genres = data.optJSONArray("Genres").strings().ifEmpty { data.named("GenreItems") },
                studios = data.named("Studios"),
                collection = tag("系列 · ").ifBlank { data.text("CollectionName") },
                subtitles = subtitles,
            ),
    )
}

/**
 * Only API paths constructed here may receive the token. Never follow a returned file or image URL.
 */
private class EmbyApi(private val source: Source, private val token: String = "") {
    private val client = mediaHttp(source)
    private val base =
        HttpUrl.Builder()
            .scheme(source.domain)
            .host(source.host)
            .port(source.port)
            .apply {
                source.share.split('/').filter(String::isNotEmpty).forEach(::addPathSegment)
                addPathSegment("emby")
            }
            .build()

    fun send(
        path: String,
        query: Map<String, String> = emptyMap(),
        post: JSONObject? = null,
        at: Long? = null,
    ): Response {
        val url =
            base
                .newBuilder()
                .apply {
                    path.split('/').forEach(::addPathSegment)
                    query.forEach { (k, v) -> addQueryParameter(k, v) }
                }
                .build()
        val req =
            Request.Builder()
                .url(url)
                .apply {
                    header(
                        "X-Emby-Authorization",
                        """MediaBrowser Client="Yingliu", Device="Android", DeviceId="${source.id}", Version="${BuildConfig.VERSION_NAME}" """
                            .trim(),
                    )
                    if (token.isNotBlank()) header("X-Emby-Token", token)
                    if (post != null)
                        post(
                            post
                                .toString()
                                .toRequestBody("application/json; charset=utf-8".toMediaType())
                        )
                    if (at != null) {
                        header("Accept-Encoding", "identity")
                        header("Range", "bytes=$at-")
                    }
                }
                .build()
        val reply = client.newCall(req).execute()
        if (reply.isSuccessful) return reply
        reply.close()
        throw SourceProblem(
            when (reply.code) {
                401,
                403 ->
                    if (token.isEmpty()) "Emby 登录失败，请检查账号、密码和登录权限"
                    else "Emby 登录已失效或没有权限，请在管理来源中重新输入密码"
                404 -> "Emby 地址或项目不存在，请检查服务器地址并刷新片库"
                in 300..399 -> "Emby 要求跳转，请直接填写最终的服务器地址"
                else -> "Emby 请求失败（HTTP ${reply.code}）"
            }
        )
    }

    fun json(
        path: String,
        query: Map<String, String> = emptyMap(),
        post: JSONObject? = null,
    ): JSONObject =
        send(path, query, post).use {
            try {
                JSONObject(it.limitedBytes(12L * 1024 * 1024).toString(Charsets.UTF_8))
            } catch (e: Exception) {
                throw SourceProblem("未收到有效的 Emby 数据，请检查地址和服务版本", e)
            }
        }
}

internal fun embyLogin(source: Source, password: String): String {
    require(source.kind == SourceKind.EMBY && source.user.isNotBlank())
    val result =
        try {
            EmbyApi(source)
                .json(
                    "Users/AuthenticateByName",
                    post = JSONObject().put("Username", source.user).put("Pw", password),
                )
        } catch (e: SourceProblem) {
            throw e
        } catch (e: IOException) {
            throw SourceProblem("无法连接 Emby，请检查服务器地址、网络和证书", e)
        }
    val id = checkedId(result.optJSONObject("User")?.text("Id").orEmpty())
    val token = result.text("AccessToken")
    if (token.isBlank() || token.any { it.code !in 33..126 })
        throw SourceProblem("Emby 没有返回有效的登录凭据")
    return JSONObject().put("uid", id).put("token", token).toString()
}

internal class EmbyShare(private val source: Source, session: CharArray) : Share(source) {
    private val uid: String
    private val api: EmbyApi

    init {
        val saved = JSONObject(String(session))
        uid = checkedId(saved.getString("uid"))
        api = EmbyApi(source, saved.getString("token").also { require(it.isNotBlank()) })
    }

    override fun listFiles(path: String): List<Entry> {
        if (path.isEmpty()) {
            val views = api.json("Users/$uid/Views").getJSONArray("Items").objects()
            return views
                .filter {
                    it.text("CollectionType").lowercase() !in
                        setOf(
                            "music",
                            "books",
                            "photos",
                            "playlists",
                            "boxsets",
                            "livetv",
                            "channels",
                            "audiobooks",
                        )
                }
                .map { item ->
                    val id = checkedId(item.text("Id"))
                    Entry(
                        source.id,
                        id,
                        folder = true,
                        title = item.text("Name").ifBlank { "媒体库 $id" },
                        favorite = item.optJSONObject("UserData")?.optBoolean("IsFavorite") == true,
                    )
                }
                .distinctBy { it.path }
        }
        val result = linkedMapOf<String, Entry>()
        var start = 0
        val params =
            mapOf(
                "ParentId" to checkedId(path),
                "Recursive" to "true",
                "IncludeItemTypes" to "Movie,Episode,Video,MusicVideo",
                "Fields" to
                    "CommunityRating,Overview,Studios,People,Genres,Tags,OriginalTitle,DateCreated,ProductionYear,MediaStreams,Size,SeriesName,ParentIndexNumber,UserData,UserDataLastPlayedDate",
                "EnableUserData" to "true",
                // Bulk imports can tie on both date and sort name. Emby needs a unique final
                // key to keep tied items on the same side of each StartIndex boundary.
                "SortBy" to "DateCreated,SortName,Id",
                "SortOrder" to "Descending",
                "Limit" to "100",
            )
        do {
            val page = api.json("Users/$uid/Items", params + ("StartIndex" to start.toString()))
            val rows = page.getJSONArray("Items").objects()
            val total = page.optInt("TotalRecordCount", start + rows.size)
            val before = result.size
            for (row in rows) {
                val entry = embyEntry(source.id, path, row)
                result[entry.path] = entry
            }
            start += rows.size
            if (start >= total) {
                if (result.size != start) throw SourceProblem("Emby 片库在读取时发生变化，请刷新重试")
                break
            }
            if (result.size == before || start > 100000) throw SourceProblem("Emby 分页不完整，已保留原有片库")
        } while (true)
        return result.values.toList()
    }

    override fun openFile(path: String): ShareFile {
        val id = embyItemId(path)
        return rangedFile("Emby") { at ->
            api.send("Videos/$id/stream", mapOf("Static" to "true"), at = at)
        }
    }

    fun actorDetails(person: Performer): ActorDetails {
        val id = checkedId(person.personId)
        val data = api.json("Users/$uid/Items/$id")
        if (
            data.text("Id") != id ||
                data.text("Type") != "Person" ||
                data.text("Name") != person.name
        )
            throw SourceProblem("演员资料已变更，请刷新片库")
        val birthday =
            runCatching { LocalDate.parse(data.text("PremiereDate").take(10)) }
                .getOrNull()
                ?.takeIf { it.year >= 1850 && !it.isAfter(LocalDate.now()) }
        val lines = data.text("Overview").take(4000).lines().map(String::trim)
        fun field(label: String) =
            lines.firstOrNull { it.startsWith(label) }?.removePrefix(label)?.trim().orEmpty()
        return ActorDetails(
            birthday?.toString().orEmpty(),
            data
                .optJSONArray("ProductionLocations")
                .strings()
                .distinct()
                .joinToString("、")
                .take(200),
            field("别名：").take(500),
            field("身高：").take(30),
            lines
                .filterNot { it.startsWith("别名：") || it.startsWith("身高：") }
                .joinToString("\n")
                .trim(),
        )
    }

    fun image(name: String): ByteArray {
        require(name.startsWith("${source.id}-emby-"))
        val match =
            imageName.matchEntire(name.removePrefix("${source.id}-emby-")) ?: throw IOException()
        val kind = match.groupValues[1]
        val id = checkedId(match.groupValues[2])
        val type =
            when (kind.first()) {
                'b' -> "Backdrop/0"
                'g',
                't' -> {
                    val index = kind.drop(1).toInt()
                    if (index !in 1..63) throw IOException()
                    "Backdrop/$index"
                }
                else -> "Primary"
            }
        val width =
            when (kind.first()) {
                'g' -> 2560
                't' -> 400
                'b' -> 1280
                'p' -> 640
                else -> 180
            }
        val dimensions =
            mutableMapOf(
                "MaxWidth" to width.toString(),
                "Format" to "jpg",
                "Quality" to if (kind.startsWith("g")) "95" else "85",
            )
        if (kind.first() in "gt") dimensions["MaxHeight"] = width.toString()
        return api.send("Items/$id/Images/$type", dimensions).use {
            if (it.header("Content-Type")?.startsWith("image/") != true) throw IOException()
            it.limitedBytes(6L * 1024 * 1024)
        }
    }

    fun subtitles(item: Entry, dir: File, encoding: SubtitleEncoding): List<File> {
        if (item.embeddedSubs == Subtitles.NONE) return emptyList()
        val id = embyItemId(item.path)
        val media =
            api.json("Users/$uid/Items/$id").optJSONArray("MediaSources")?.optJSONObject(0)
                ?: return emptyList()
        val mediaId = checkedId(media.text("Id"))
        return media
            .optJSONArray("MediaStreams")
            .objects()
            .filter {
                it.optBoolean("IsExternal") &&
                    it.text("Type") == "Subtitle" &&
                    it.optInt("Index", -1) >= 0
            }
            .take(12)
            .mapIndexedNotNull { i, track ->
                runCatching {
                        val index = track.getInt("Index")
                        val ext = track.text("Codec").lowercase().takeIf { it in subExt } ?: "srt"
                        val lang =
                            track
                                .text("Language")
                                .filter { it.isLetterOrDigit() || it == '-' }
                                .take(16)
                        val raw =
                            api.send("Videos/$id/$mediaId/Subtitles/$index/Stream.$ext").use {
                                it.limitedBytes(8388608)
                            }
                        File(dir, "emby-$i.$lang.$ext").apply {
                            writeBytes(decodeSubtitleBytes(raw, encoding))
                        }
                    }
                    .getOrNull()
            }
    }

    fun setFavorite(item: Entry, enabled: Boolean) {
        val suffix = if (enabled) "" else "/Delete"
        api.send("Users/$uid/FavoriteItems/${embyItemId(item.path)}$suffix", post = JSONObject())
            .close()
    }

    fun setProgress(item: Entry, position: Long, duration: Long, updated: Long) {
        val done = duration > 0 && position >= duration
        val body =
            JSONObject()
                .put("Played", done)
                .put(
                    "PlaybackPositionTicks",
                    if (done) 0L else position.coerceIn(0L, 31_536_000_000L) * 10000,
                )
                .put("LastPlayedDate", Instant.ofEpochMilli(updated).toString())
        api.send("Users/$uid/Items/${embyItemId(item.path)}/UserData", post = body).close()
    }

    fun logout() {
        api.send("Sessions/Logout", post = JSONObject()).close()
    }
}

// Keep files, playlists and history intact. Collapse only known duplicate records in browse pages.
internal fun preferEmby(items: List<Entry>, sources: Map<String, Source>): List<Entry> {
    if (sources.values.none { it.kind == SourceKind.EMBY }) return items
    fun identity(item: Entry, kind: SourceKind): Triple<String, String, Long>? {
        val source = sources[item.source] ?: return null
        if (
            source.kind != kind ||
                item.hidden ||
                item.folder ||
                item.size <= 0 ||
                item.film.code.isBlank()
        )
            return null
        return Triple(source.host.lowercase(), item.film.code.uppercase(), item.size)
    }
    val inEmby = items.mapNotNull { identity(it, SourceKind.EMBY) }.toHashSet()
    return items.filterNot { identity(it, SourceKind.DAV) in inEmby }
}
