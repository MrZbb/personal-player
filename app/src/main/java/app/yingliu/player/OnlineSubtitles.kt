package app.yingliu.player

import android.app.Application
import androidx.compose.runtime.*
import androidx.core.content.edit
import androidx.lifecycle.viewModelScope
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import kotlinx.coroutines.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

data class OnlineSubtitleMatch(
    val id: Long,
    val title: String,
    val subtitleName: String,
    val language: String,
    val format: String,
    val score: Double,
)

private class SubtitleApiError(val reason: String) : IOException(reason)

private val subtitleDownloadClient by lazy {
    OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .callTimeout(25, TimeUnit.SECONDS)
        .build()
}

internal fun parseAssrtSearch(json: String): List<OnlineSubtitleMatch> {
    val root = JSONObject(json)
    if (root.optInt("status", -1) != 0) {
        val msg = root.optString("errmsg")
        throw SubtitleApiError(msg.ifBlank { "字幕服务返回错误（${root.optInt("status")}）" })
    }
    val subs = root.optJSONObject("sub")?.optJSONArray("subs") ?: return emptyList()
    return buildList {
        for (i in 0 until subs.length()) {
            val obj = subs.optJSONObject(i) ?: continue
            val id = obj.optLong("id", 0L)
            if (id <= 0L) continue
            val langObj = obj.optJSONObject("lang")
            val lang =
                langObj?.optString("desc")?.takeIf { it.isNotBlank() }
                    ?: obj.optString("lang").takeIf { !it.startsWith("{") }.orEmpty()
            val nativeName = obj.optString("native_name")
            val videoName = obj.optString("videoname")
            add(
                OnlineSubtitleMatch(
                    id = id,
                    title = nativeName.ifBlank { videoName }.ifBlank { "字幕 #$id" },
                    subtitleName = videoName.ifBlank { nativeName },
                    language = lang,
                    format = obj.optString("subtype").uppercase(Locale.ROOT),
                    score = obj.optDouble("vote_score", 0.0),
                )
            )
        }
    }
}

internal data class SubtitleFileCandidate(val filename: String, val url: String)

internal fun parseAssrtDetail(json: String): List<SubtitleFileCandidate> {
    val root = JSONObject(json)
    if (root.optInt("status", -1) != 0) {
        val msg = root.optString("errmsg")
        throw SubtitleApiError(msg.ifBlank { "获取字幕下载链接失败" })
    }
    val sub = root.optJSONObject("sub")?.optJSONArray("subs")?.optJSONObject(0) ?: return emptyList()
    val results = mutableListOf<SubtitleFileCandidate>()
    val list = sub.optJSONArray("filelist")
    if (list != null) {
        for (i in 0 until list.length()) {
            val f = list.optJSONObject(i) ?: continue
            val name = f.optString("f")
            val url = f.optString("url")
            if (name.ext() in subExt && url.isNotBlank()) {
                results.add(SubtitleFileCandidate(name, url))
            }
        }
    }
    val fallbackUrl = sub.optString("url")
    val fallbackName = sub.optString("filename")
    if (results.isEmpty() && fallbackUrl.isNotBlank()) {
        results.add(SubtitleFileCandidate(fallbackName, fallbackUrl))
    }
    return results
}

internal fun pickBestSubtitleCandidate(
    candidates: List<SubtitleFileCandidate>,
    preferredLang: String,
): SubtitleFileCandidate? {
    if (candidates.isEmpty()) return null
    val choices = candidates.mapIndexed { i, c -> trackChoice(i, c.filename) }
    val picked = pickPreferredTrack(choices, preferredLang.ifBlank { "zh" })
    if (picked != null) return candidates[picked.index]
    return candidates.firstOrNull { it.filename.ext() == "ass" || it.filename.ext() == "srt" }
        ?: candidates.first()
}

internal fun extractSubtitleFromZip(
    zipBytes: ByteArray,
    preferredLang: String = "zh",
    maxBytes: Int = 8 * 1024 * 1024,
): ManualSubtitle? {
    val found = mutableListOf<Pair<String, ByteArray>>()
    ZipInputStream(ByteArrayInputStream(zipBytes)).use { zin ->
        var entries = 0
        while (entries < 64) {
            val entry = zin.nextEntry ?: break
            entries++
            val name = entry.name.substringAfterLast('/')
            if (
                !entry.isDirectory &&
                    !entry.name.startsWith("__MACOSX") &&
                    !entry.name.contains("..") &&
                    name.ext() in subExt
            ) {
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var exceeded = false
                while (true) {
                    val n = zin.read(buf)
                    if (n < 0) break
                    if (out.size() + n > maxBytes) {
                        exceeded = true
                        break
                    }
                    out.write(buf, 0, n)
                }
                if (!exceeded && out.size() > 0) {
                    found.add(name to out.toByteArray())
                }
            }
            zin.closeEntry()
        }
    }
    if (found.isEmpty()) return null
    val choices = found.mapIndexed { i, (name, _) -> trackChoice(i, name) }
    val bestIdx = pickPreferredTrack(choices, preferredLang.ifBlank { "zh" })?.index ?: 0
    val (name, raw) = found[bestIdx]
    return ManualSubtitle(name.ext(), raw)
}

internal class AssrtClient(
    private val token: String,
    private val client: OkHttpClient = secureClient,
    private val downloader: OkHttpClient = subtitleDownloadClient,
) {
    private fun apiGet(path: String, params: Map<String, String>): String {
        val url = "https://api.assrt.net/v1/$path".toHttpUrl().newBuilder()
        for ((k, v) in params) url.addQueryParameter(k, v)
        val request =
            Request.Builder()
                .url(url.build())
                .header("Authorization", "Bearer $token")
                .build()
        return client.newCall(request).execute().use { response ->
            when (response.code) {
                401,
                403 -> throw SubtitleApiError("请检查伪射手（ASSRT）API 令牌")
                429 -> throw SubtitleApiError("字幕查询过于频繁，请稍后再试")
                200 -> response.limitedBytes(2_000_000L).toString(Charsets.UTF_8)
                else -> throw SubtitleApiError("字幕服务返回 HTTP ${response.code}")
            }
        }
    }

    fun search(query: String, isFile: Boolean = false): List<OnlineSubtitleMatch> {
        val trimmed = query.trim()
        if (trimmed.length < 3) throw SubtitleApiError("请输入至少 3 个字符的搜索词")
        val params = mutableMapOf("q" to trimmed, "cnt" to "15")
        if (isFile) params["is_file"] = "1"
        return parseAssrtSearch(apiGet("sub/search", params))
    }

    fun download(
        id: Long,
        preferredLang: String,
        encoding: SubtitleEncoding,
    ): ManualSubtitle {
        val detail = apiGet("sub/detail", mapOf("id" to id.toString()))
        val candidates = parseAssrtDetail(detail)
        val chosen =
            pickBestSubtitleCandidate(candidates, preferredLang)
                ?: throw SubtitleApiError("该条目中没有可用的 SRT/ASS/VTT 字幕文件")
        val safeUrl =
            chosen.url.toHttpUrlOrNull()?.let { parsed ->
                if (parsed.scheme == "http" && parsed.host.endsWith(".assrt.net", true)) {
                    parsed.newBuilder().scheme("https").build()
                } else if (parsed.isHttps) parsed
                else null
            } ?: throw SubtitleApiError("字幕下载链接不安全，已取消下载")
        // Never send the user's API token to external file CDN hosts.
        val request = Request.Builder().url(safeUrl).build()
        val raw =
            downloader.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw SubtitleApiError("字幕下载失败（HTTP ${response.code}）")
                response.limitedBytes(8L * 1024 * 1024)
            }
        val ext = chosen.filename.ext()
        val extracted =
            if (ext in subExt) {
                ManualSubtitle(ext, raw)
            } else if (raw.size >= 4 && raw[0] == 0x50.toByte() && raw[1] == 0x4B.toByte()) {
                extractSubtitleFromZip(raw, preferredLang)
                    ?: throw SubtitleApiError("压缩包中未找到支持的 SRT/ASS/SSA/VTT 字幕")
            } else {
                throw SubtitleApiError("暂不支持此字幕包格式（${ext.ifBlank { "未知" }}），请选择其他条目")
            }
        return ManualSubtitle(extracted.extension, decodeSubtitleBytes(extracted.bytes, encoding))
    }
}

class OnlineSubtitles(private val m: PlayerModel) {
    private val app = m.getApplication<Application>()
    private val prefs = app.getSharedPreferences("online-subtitles", 0)
    private val secret = SavedSecret(prefs, "assrtToken")
    private val destination = "https://api.assrt.net"

    var configured by mutableStateOf(prefs.contains("assrtToken"))
        private set

    var settings by mutableStateOf(false)
    var busy by mutableStateOf(false)
        private set

    var status by mutableStateOf("")
    private var job: Job? = null

    fun save(token: String) {
        if (busy) return
        if (!configured && token.isBlank()) {
            status = "请填写伪射手（ASSRT）API 令牌"
            return
        }
        busy = true
        job =
            m.viewModelScope.launch {
                try {
                    if (token.isNotBlank()) {
                        val encrypted =
                            withContext(Dispatchers.IO) { secret.encode(token.trim(), destination) }
                        prefs.edit { putString("assrtToken", encrypted) }
                    }
                    configured = true
                    status = ""
                    settings = false
                    m.notice = "已保存在线字幕设置"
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
        job?.cancel()
        configured = false
        status = ""
        prefs.edit { clear() }
        settings = false
    }

    internal fun client(): AssrtClient = AssrtClient(secret.read(destination))

    suspend fun search(query: String, isFile: Boolean = false): List<OnlineSubtitleMatch> =
        withContext(Dispatchers.IO) { client().search(query, isFile) }

    internal suspend fun download(
        id: Long,
        preferredLang: String,
        encoding: SubtitleEncoding,
    ): ManualSubtitle = withContext(Dispatchers.IO) { client().download(id, preferredLang, encoding) }
}
