package app.yingliu.player

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.runtime.*
import androidx.lifecycle.viewModelScope
import java.io.File
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

data class OnlineInfo(
    val title: String,
    val plot: String,
    val poster: String = "",
    val backdrop: String = "",
    val film: FilmInfo = FilmInfo(),
)

data class CatalogMatch(val id: Long, val title: String, val original: String, val year: String)

internal data class CatalogQuery(val title: String, val year: String, val tv: Boolean) {
    val type
        get() = if (tv) "tv" else "movie"

    fun best(matches: List<CatalogMatch>): CatalogMatch? {
        fun clean(s: String) = s.lowercase().filter { it.isLetterOrDigit() }
        val wanted = clean(title)
        return matches.singleOrNull {
            wanted.isNotBlank() &&
                (clean(it.title) == wanted || clean(it.original) == wanted) &&
                (year.isEmpty() || it.year == year)
        }
    }
}

internal fun catalogQuery(e: Entry): CatalogQuery {
    val episode = e.episodeInfo()
    val raw = episode?.title ?: e.copy(title = "").display
    val stamp =
        Regex("""(?:^|[. _\[(（-])((?:19|20)\d{2})(?:$|[. _\])）-])""").find(raw)?.takeIf {
            it.range.first > 0
        }
    val title =
        raw.take(stamp?.range?.first ?: raw.length)
            .replace(Regex("""\[[^\]]*]"""), "")
            .trim(' ', '.', '_', '-', '【', '】')
    return CatalogQuery(title.take(160), stamp?.groupValues?.get(1).orEmpty(), episode != null)
}

private class CatalogError(val reason: String) : IOException()

internal class Tmdb(
    private val token: String,
    private val dir: File,
    private val client: OkHttpClient = secureClient,
) {
    private fun get(path: String, params: Map<String, String>): JSONObject {
        val url =
            "https://api.themoviedb.org/3/$path"
                .toHttpUrl()
                .newBuilder()
                .addQueryParameter("language", "zh-CN")
        for ((key, value) in params) url.addQueryParameter(key, value)
        val request =
            Request.Builder().url(url.build()).header("Authorization", "Bearer $token").build()
        return client.newCall(request).execute().use { response ->
            when (response.code) {
                401,
                403 -> throw CatalogError("请检查 TMDB API 读取访问令牌")
                429 -> throw CatalogError("请求过于频繁，请稍后再试")
                200 -> JSONObject(response.limitedBytes(3_000_000L).toString(Charsets.UTF_8))
                else -> throw CatalogError("TMDB 返回 ${response.code}")
            }
        }
    }

    fun search(query: CatalogQuery): List<CatalogMatch> {
        val data =
            get("search/${query.type}", mapOf("query" to query.title)).getJSONArray("results")
        val field = if (query.tv) "name" else "title"
        return buildList {
            for (index in 0 until data.length()) {
                val obj = data.getJSONObject(index)
                add(
                    CatalogMatch(
                        obj.getLong("id"),
                        obj.getString(field),
                        obj.optString("original_$field"),
                        obj.optString(if (query.tv) "first_air_date" else "release_date").take(4),
                    )
                )
            }
        }
    }

    private fun image(path: String, size: String, source: String): String {
        if (!Regex("""/[a-zA-Z0-9_-]+\.(?:jpg|png|webp)""").matches(path)) return ""
        val file = File(dir, "$source-tmdb-${identifier(size + path)}.jpg")
        if (file.isFile) return file.name
        val request = Request.Builder().url("https://image.tmdb.org/t/p/$size$path").build()
        val bitmap =
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return ""
                readBitmap(response.limitedBytes(10L * 1024 * 1024))
            } ?: return ""
        val tmp = File.createTempFile("tmdb", ".tmp", dir)
        try {
            tmp.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 86, it)) }
            check(tmp.renameTo(file))
            return file.name
        } finally {
            bitmap.recycle()
            tmp.delete()
        }
    }

    suspend fun details(query: CatalogQuery, match: CatalogMatch, source: String): OnlineInfo {
        val context = currentCoroutineContext()
        context.ensureActive()
        val obj = get("${query.type}/${match.id}", mapOf("append_to_response" to "credits"))
        val cast = obj.optJSONObject("credits")?.optJSONArray("cast")
        val actors =
            if (cast == null) ""
            else
                (0 until minOf(6, cast.length()))
                    .mapNotNull { cast.optJSONObject(it)?.optString("name") }
                    .joinToString("、")
        val score = obj.optDouble("vote_average", 0.0)
        val plot =
            listOfNotNull(
                    listOfNotNull(
                            match.year.takeIf { it.isNotEmpty() },
                            if (score > 0) String.format(Locale.ROOT, "TMDB %.1f", score)
                            else "TMDB",
                        )
                        .joinToString("   ·   "),
                    if (actors.isNotBlank()) "主演  $actors" else null,
                    obj.optString("overview").take(2000).takeIf { it.isNotEmpty() },
                )
                .joinToString("\n\n")
        context.ensureActive()
        val poster =
            runCatching { image(obj.optString("poster_path"), "w500", source) }.getOrDefault("")
        context.ensureActive()
        val backdrop =
            runCatching { image(obj.optString("backdrop_path"), "w1280", source) }.getOrDefault("")
        fun names(field: String): List<String> {
            val data = obj.optJSONArray(field) ?: return emptyList()
            return (0 until minOf(data.length(), 30))
                .mapNotNull {
                    data.optJSONObject(it)?.optString("name")?.trim()?.takeIf(String::isNotEmpty)
                }
                .distinct()
        }
        val film =
            FilmInfo(
                original = match.original,
                year = match.year.toIntOrNull() ?: 0,
                rating = normalizedRating(score, 10.0),
                ratingSource = "TMDB",
                actors = actors.split("、").filter(String::isNotBlank).map { Performer(it) },
                genres = names("genres"),
                studios = names("production_companies"),
                collection = obj.optJSONObject("belongs_to_collection")?.optString("name").orEmpty(),
            )
        return OnlineInfo(match.title.take(160), plot, poster, backdrop, film)
    }
}

class OnlineCatalog(private val m: PlayerModel) {
    private val app = m.getApplication<Application>()
    private val prefs = app.getSharedPreferences("catalog", 0)
    private val key = SavedSecret(prefs, "readToken")
    private val destination = "https://api.themoviedb.org"
    private val dir = File(app.cacheDir, "covers").apply { mkdirs() }
    var automatic by mutableStateOf(prefs.getBoolean("auto", false))
        private set

    var configured by mutableStateOf(prefs.contains("readToken"))
        private set

    var settings by mutableStateOf(false)
    var item by mutableStateOf<Entry?>(null)
        private set

    var query by mutableStateOf("")
    var matches by mutableStateOf(emptyList<CatalogMatch>())
        private set

    var busy by mutableStateOf(false)
        private set

    var status by mutableStateOf("")
    private var job: Job? = null
    private val tried = mutableSetOf<String>()

    fun save(token: String, auto: Boolean) {
        if (busy) return
        if (!configured && token.isBlank()) {
            status = "请填写 API 读取访问令牌"
            return
        }
        busy = true
        job =
            m.viewModelScope.launch {
                try {
                    val edit = prefs.edit()
                    if (token.isNotBlank()) {
                        val encrypted =
                            withContext(Dispatchers.IO) { key.encode(token.trim(), destination) }
                        edit.putString("readToken", encrypted)
                    }
                    edit.putBoolean("auto", auto).apply()
                    configured = true
                    automatic = auto
                    tried.clear()
                    status = ""
                    settings = false
                    m.notice = "已保存影片资料设置"
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    if (isActive) status = "保存失败，请检查设备密钥"
                } finally {
                    if (isActive) busy = false
                }
            }
    }

    fun clear() {
        close()
        automatic = false
        configured = false
        prefs.edit().clear().apply()
        settings = false
    }

    fun select(e: Entry) {
        if (m.isPrivate(e)) return
        status = ""
        if (!configured) settings = true
        else {
            item = e
            query = catalogQuery(e).title
            matches = emptyList()
        }
    }

    fun close() {
        job?.cancel()
        item = null
        busy = false
        matches = emptyList()
        status = ""
    }

    private fun client() = Tmdb(key.read(destination), dir)

    private fun group(item: Entry) = item.episodeInfo()?.groupKey ?: item.key

    private suspend fun apply(e: Entry, items: List<Entry>, match: CatalogMatch, api: Tmdb) {
        val info = api.details(catalogQuery(e), match, e.source)
        currentCoroutineContext().ensureActive()
        val targets = items.filter { it.source == e.source && !m.isPrivate(it) }
        if (targets.isNotEmpty()) m.db.onlineMetadata(targets, info)
    }

    fun search(choice: CatalogMatch? = null) {
        if (busy || query.isBlank()) return
        val e = item ?: return
        if (m.isPrivate(e)) {
            close()
            return
        }
        val q = catalogQuery(e).copy(title = query.trim().take(160))
        val targets =
            if (choice != null)
                m.tools.publicEntries(m.entries).filter {
                    !it.folder && !it.hidden && group(it) == group(e)
                }
            else emptyList()
        busy = true
        status = ""
        job =
            m.viewModelScope.launch {
                try {
                    if (choice == null) {
                        matches = withContext(Dispatchers.IO) { client().search(q) }
                        status = if (matches.isEmpty()) "没有匹配结果，请调整片名" else "选择正确的条目"
                    } else {
                        withContext(Dispatchers.IO) { apply(e, targets, choice, client()) }
                        m.reload()
                        m.notice = "已更新影片资料，优先保留本地 NFO 和海报"
                        item = null
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: CatalogError) {
                    if (isActive) status = e.reason
                } catch (_: Exception) {
                    if (isActive) status = "无法获取资料，请检查网络和令牌"
                } finally {
                    if (isActive) busy = false
                }
            }
    }

    suspend fun fillMissing(roots: List<Location>) {
        val entries = m.tools.publicLibrary
        val groups =
            withContext(Dispatchers.IO) {
                entries
                    .filter { e ->
                        !e.folder &&
                            !e.hidden &&
                            roots.any { root ->
                                e.source == root.source.id &&
                                    (root.path.isEmpty() || e.path.startsWith(root.path + "/"))
                            } &&
                            (e.description.isBlank() ||
                                e.poster.isEmpty() ||
                                !File(dir, e.poster).exists())
                    }
                    .groupBy(::group)
                    .values
            }
        var processed = 0
        for (group in groups) {
            val first = group.first()
            val attempt = identifier(group.joinToString { "${it.key}:${it.modified}" })
            if (!automatic || processed >= 30) break
            if (attempt in tried || m.isPrivate(first)) continue
            val q = catalogQuery(first)
            if (q.title.isBlank()) continue
            m.scanning = "正在匹配影片资料 · ${++processed}"
            try {
                withContext(Dispatchers.IO) {
                    val api = client()
                    val match = q.best(api.search(q))
                    ensureActive()
                    if (match != null && automatic && !m.isPrivate(first))
                        apply(first, group, match, api)
                }
                tried.add(attempt)
                delay(350)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                status = (e as? CatalogError)?.reason ?: "自动获取资料失败，请检查网络或令牌"
                break
            }
        }
        if (processed > 0) m.reload()
    }
}
