package app.yingliu.player

import android.app.Application
import android.content.SharedPreferences
import android.util.Base64
import androidx.compose.runtime.*
import androidx.lifecycle.viewModelScope
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

internal val secureClient by lazy {
    OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .callTimeout(24, TimeUnit.SECONDS)
        .build()
}

internal fun Response.limitedBytes(limit: Long): ByteArray {
    val stream = body?.source() ?: throw IOException()
    if (stream.request(limit + 1)) throw IOException("Response too large")
    return stream.readByteArray()
}

// Bind each stored credential to its purpose and destination via the existing Keystore vault.
internal class SavedSecret(private val prefs: SharedPreferences, private val key: String) {
    private fun identity(destination: String) =
        Source(id = key, name = key, host = destination, share = "")

    fun encode(value: String, destination: String): String =
        Base64.encodeToString(Vault.encrypt(identity(destination), value), Base64.NO_WRAP)

    fun read(destination: String): String {
        val encoded = prefs.getString(key, null) ?: throw KeyUnavailable()
        val chars = Vault.decrypt(identity(destination), Base64.decode(encoded, Base64.NO_WRAP))
        return try {
            String(chars)
        } finally {
            chars.fill('\u0000')
        }
    }
}

internal data class WatchState(
    val progressAt: Long = 0,
    val watched: Long = 0,
    val progress: Long = 0,
    val duration: Long = 0,
    val favoriteAt: Long = 0,
    val favorite: Boolean = false,
) {
    fun merge(other: WatchState): WatchState {
        val next = if (other.progressAt > progressAt) other else this
        val heart = if (other.favoriteAt > favoriteAt) other else this
        return next.copy(favoriteAt = heart.favoriteAt, favorite = heart.favorite)
    }

    fun json() =
        JSONObject()
            .put("time", progressAt)
            .put("watched", watched)
            .put("position", progress)
            .put("duration", duration)
            .put("starTime", favoriteAt)
            .put("star", favorite)

    companion object {
        fun parse(obj: JSONObject): WatchState {
            val state =
                WatchState(
                    obj.getLong("time"),
                    obj.getLong("watched"),
                    obj.getLong("position"),
                    obj.getLong("duration"),
                    obj.getLong("starTime"),
                    obj.getBoolean("star"),
                )
            val latest = System.currentTimeMillis() + 86_400_000L
            require(
                state.progressAt in 0..latest &&
                    state.favoriteAt in 0..latest &&
                    state.watched in 0..state.progressAt &&
                    state.progress in 0..31_536_000_000L &&
                    state.duration in 0..31_536_000_000L
            )
            return state
        }
    }
}

internal fun syncId(source: Source, item: Entry): String {
    val host = if (source.kind == SourceKind.LOCAL) source.host else source.host.lowercase()
    val size = if (item.folder) "dir" else item.size.toString()
    return identifier(
        listOf(
                source.kind.name,
                host,
                source.port.toString(),
                source.user,
                source.domain,
                join(source.share, item.path),
                size,
            )
            .joinToString("\u0000")
    )
}

internal fun syncUrl(address: String): HttpUrl {
    val url = address.trim().toHttpUrl()
    require(
        url.isHttps &&
            url.username.isEmpty() &&
            url.password.isEmpty() &&
            url.query == null &&
            url.fragment == null
    )
    return url.newBuilder().addPathSegment("yingliu-progress-v1.json").build()
}

private const val maxSyncBytes = 8L * 1024 * 1024

internal class SyncFailure(val reason: String) : IOException(reason)

private fun syncError(code: Int): Nothing =
    throw SyncFailure(
        when (code) {
            401,
            403 -> "请核对 WebDAV 账号及读写权限"
            404,
            409 -> "请确认同步目录已经存在"
            in 300..399 -> "请直接填写最终的 HTTPS 目录地址"
            else -> "同步服务器返回 $code"
        }
    )

// Never overwrite a file we cannot identify or a version another device just updated.
internal fun exchangeWatchState(
    client: OkHttpClient,
    url: HttpUrl,
    authorization: String,
    local: Map<String, WatchState>,
    beforeWrite: () -> Unit = {},
): Map<String, WatchState> {
    val request =
        Request.Builder()
            .url(url)
            .header("Authorization", authorization)
            .cacheControl(CacheControl.FORCE_NETWORK)
            .build()
    repeat(3) {
        var etag: String? = null
        val remote = linkedMapOf<String, WatchState>()
        var exists = false
        client.newCall(request).execute().use { response ->
            when (response.code) {
                200 -> {
                    exists = true
                    etag = response.header("ETag")
                    val data =
                        JSONObject(response.limitedBytes(maxSyncBytes).toString(Charsets.UTF_8))
                    require(data.getInt("yingliu") == 1)
                    val records = data.getJSONObject("records")
                    val valid = Regex("[0-9a-f]{64}")
                    for (id in records.keys()) {
                        require(valid.matches(id))
                        remote[id] = WatchState.parse(records.getJSONObject(id))
                    }
                }
                404 -> Unit
                else -> syncError(response.code)
            }
        }
        val merged = remote.toMutableMap()
        for ((id, state) in local) {
            if (state.progressAt == 0L && state.favoriteAt == 0L) continue
            merged[id] = remote[id]?.merge(state) ?: state
        }
        if (merged == remote && exists) return merged
        if (exists && !etag.orEmpty().matches(Regex("\"[^\"\\s]*\"")))
            throw SyncFailure("服务器未提供强 ETag，已停止写入以保护其他设备的记录")
        val records = JSONObject()
        merged.forEach { (key, state) -> records.put(key, state.json()) }
        val bytes = JSONObject().put("yingliu", 1).put("records", records).toString().toByteArray()
        if (bytes.size > maxSyncBytes) throw SyncFailure("同步记录超过 8 MiB")
        val save =
            request
                .newBuilder()
                .header(if (exists) "If-Match" else "If-None-Match", etag ?: "*")
                .put(bytes.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
        beforeWrite()
        client.newCall(save).execute().use { response ->
            when (response.code) {
                200,
                201,
                204 -> return merged
                412 -> Unit
                else -> syncError(response.code)
            }
        }
    }
    throw SyncFailure("其他设备正在更新，稍后重试")
}

private data class LocalState(val item: Entry, val id: String, val state: WatchState)

private fun LibraryDb.localStates(
    items: Map<String, Entry>,
    sources: Map<String, Source>,
): List<LocalState> =
    readableDatabase
        .rawQuery(
            "SELECT source,path,progressAt,watched,progress,duration,favoriteAt,favorite,size FROM library",
            null,
        )
        .use { c ->
            buildList {
                while (c.moveToNext()) {
                    val source = sources[c.getString(0)] ?: continue
                    if (source.kind == SourceKind.EMBY) continue // Emby has its own account state.
                    val item = items["${source.id}:${c.getString(1)}"] ?: continue
                    if (item.size != c.getLong(8)) continue
                    add(
                        LocalState(
                            item,
                            syncId(source, item),
                            WatchState(
                                c.getLong(2),
                                c.getLong(3),
                                c.getLong(4),
                                c.getLong(5),
                                c.getLong(6),
                                c.getInt(7) == 1,
                            ),
                        )
                    )
                }
            }
        }

private fun LibraryDb.applyStates(rows: List<LocalState>, states: Map<String, WatchState>): Int {
    val db = writableDatabase
    var count = 0
    db.beginTransaction()
    try {
        for ((e, id, previous) in rows) {
            val next = states[id] ?: continue
            if (next.progressAt > previous.progressAt && !e.folder) {
                db.execSQL(
                    """UPDATE library SET watched=?,progress=?,progressAt=?,
                    duration=CASE WHEN ?>0 THEN ? ELSE duration END
                    WHERE source=? AND path=? AND size=? AND modified=? AND progressAt<?""",
                    arrayOf(
                        next.watched,
                        next.progress,
                        next.progressAt,
                        next.duration,
                        next.duration,
                        e.source,
                        e.path,
                        e.size,
                        e.modified,
                        next.progressAt,
                    ),
                )
                count++
            }
            if (next.favoriteAt > previous.favoriteAt) {
                db.execSQL(
                    "UPDATE library SET favorite=?,favoriteAt=? WHERE source=? AND path=? AND favoriteAt<?",
                    arrayOf(
                        if (next.favorite) 1 else 0,
                        next.favoriteAt,
                        e.source,
                        e.path,
                        next.favoriteAt,
                    ),
                )
                count++
            }
        }
        db.setTransactionSuccessful()
    } finally {
        db.endTransaction()
    }
    return count
}

class WatchSync(private val m: PlayerModel) {
    private val prefs = m.getApplication<Application>().getSharedPreferences("sync", 0)
    private val secret = SavedSecret(prefs, "webdav")
    var enabled by mutableStateOf(prefs.contains("webdav"))
        private set

    var address by mutableStateOf(prefs.getString("folder", "").orEmpty())
        private set

    var user by mutableStateOf(prefs.getString("user", "").orEmpty())
        private set

    var status by mutableStateOf(if (enabled) "等待同步" else "未启用")
    var busy by mutableStateOf(false)
        private set

    var show by mutableStateOf(false)
    private var pending: Job? = null
    private var operation: Job? = null

    fun stop() {
        pending?.cancel()
        operation?.cancel()
        prefs.edit().clear().apply()
        enabled = false
        status = "未启用"
        address = ""
        user = ""
    }

    fun configure(folder: String, account: String, password: String, saved: () -> Unit) {
        if (busy) return
        val url = runCatching { syncUrl(folder) }.getOrNull()
        if (url == null || account.isBlank() || ':' in account || password.isEmpty()) {
            status = "请填写 HTTPS 目录地址、账号和密码"
            return
        }
        busy = true
        operation =
            m.viewModelScope.launch {
                try {
                    val encrypted =
                        withContext(Dispatchers.IO) { secret.encode(password, "$url|$account") }
                    address = folder.trim()
                    user = account
                    prefs
                        .edit()
                        .putString("folder", address)
                        .putString("user", user)
                        .putString("webdav", encrypted)
                        .apply()
                    enabled = true
                    saved()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    status = "保存失败，请检查设备密钥"
                    return@launch
                } finally {
                    busy = false
                }
                run()
            }
    }

    fun schedule() {
        if (!enabled) return
        pending?.cancel()
        pending =
            m.viewModelScope.launch {
                delay(1500)
                operation?.join()
                run()
            }
    }

    fun run() {
        if (busy || !enabled) return
        busy = true
        status = "正在同步…"
        operation =
            m.viewModelScope.launch {
                try {
                    val url = syncUrl(address)
                    val account = user
                    val sources = m.sources.associateBy { it.id }
                    val items = m.tools.publicEntries(m.entries).associateBy { it.key }
                    val changes =
                        withContext(Dispatchers.IO) {
                            val rows = m.db.localStates(items, sources)
                            val local = mutableMapOf<String, WatchState>()
                            for ((_, id, state) in rows) local[id] =
                                local[id]?.merge(state) ?: state
                            val auth =
                                Credentials.basic(
                                    account,
                                    secret.read("$url|$account"),
                                    Charsets.UTF_8,
                                )
                            fun checkCurrent() {
                                ensureActive()
                                if (rows.any { m.isPrivate(it.item) })
                                    throw SyncFailure("私密设置已变更，请重试")
                            }
                            checkCurrent()
                            val merged =
                                exchangeWatchState(secureClient, url, auth, local, ::checkCurrent)
                            checkCurrent()
                            m.db.applyStates(rows, merged)
                        }
                    if (changes > 0) m.reload()
                    val time =
                        java.text
                            .SimpleDateFormat("HH:mm", java.util.Locale.ROOT)
                            .format(java.util.Date())
                    status = "$time 已同步 · 本机更新 $changes 项"
                } catch (e: CancellationException) {
                    throw e
                } catch (e: SyncFailure) {
                    status = e.reason
                } catch (_: KeyUnavailable) {
                    status = "请重新输入同步密码"
                } catch (_: Exception) {
                    status = "同步失败，请检查网络、证书和数据格式。原记录已保留"
                } finally {
                    busy = false
                }
            }
    }
}
