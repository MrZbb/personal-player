package app.yingliu.player

import android.app.Application
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.util.UUID
import kotlinx.coroutines.*
import org.videolan.libvlc.LibVLC

enum class Page(val label: String) {
    Home("首页"),
    Library("影视库"),
    Discover("发现"),
    Files("文件"),
    Favorites("收藏"),
    Settings("设置"),
    History("播放记录"),
    Search("搜索"),
}

data class Location(val source: Source, val path: String)

data class VideoDeletion(val source: Source, val video: Entry)

data class PlayRequest(
    val item: Entry,
    val source: Source,
    val queue: List<Entry>,
    val start: Long,
    val token: String = UUID.randomUUID().toString(),
    val startPaused: Boolean = false,
    val engine: VideoEngine = VideoEngine.VLC,
    val tried: Set<VideoEngine> = emptySet(),
)

class PlayerModel(app: Application) : AndroidViewModel(app) {
    val db = LibraryDb(app)
    internal val art = Art(app)
    private val embyWriter = Dispatchers.IO.limitedParallelism(1)
    private var lastEmbyTry = 0L
    private val updatingEmby = mutableSetOf<String>()
    private val embyQueued = mutableSetOf<String>()
    private val prefs = app.getSharedPreferences("settings", 0)
    internal val gate = AppGate(prefs)
    internal val updates = AppUpdates(this, prefs)
    private val writer = Dispatchers.IO.limitedParallelism(1)
    var page by mutableStateOf(Page.Home)
    var prior = Page.Home
    var initialized by mutableStateOf(false)
    var sources by mutableStateOf(emptyList<Source>())
    var allEntries by mutableStateOf(emptyList<Entry>())
        private set

    val tools = LibraryTools(this)
    internal val discovery = Discovery(app.getSharedPreferences("library-tools", 0))
    val entries by derivedStateOf { tools.visible(allEntries) }
    val downloads = Downloads(this)
    val catalog = OnlineCatalog(this)
    val onlineSubs = OnlineSubtitles(this)
    val sync = WatchSync(this)
    var castTarget by mutableStateOf<CastTarget?>(null)
    var automaticScan by mutableStateOf(prefs.getBoolean("automaticScan", false))
    var refreshRoots by
        mutableStateOf(prefs.getStringSet("refreshRoots", emptySet()).orEmpty().toSet())
        private set

    var backgroundScan by mutableStateOf(false)
        private set

    private var lastScan = 0L
    private var lastSync = 0L

    fun isPrivate(e: Entry) = tools.isPrivate(e)

    fun cast(e: Entry, start: Long) {
        if (!isPrivate(e) && !e.folder) {
            stopScan()
            thumbJob?.cancel()
            val queue = queueForVideo(e)
            castTarget = CastTarget(e, start, queue)
        }
    }

    var location by mutableStateOf<Location?>(null)
    internal var focus by mutableStateOf<List<FocusPage>>(emptyList())
        private set
    var detailId: String?
        get() = (focus.lastOrNull() as? FocusPage.Film)?.key
        set(id) {
            focus = if (id == null) emptyList() else listOf(FocusPage.Film(id))
        }

    internal fun inspect(target: FocusPage) {
        val at = focus.indexOf(target)
        focus = if (at >= 0) focus.take(at + 1) else (focus + target).takeLast(16)
    }
    var playing by mutableStateOf<PlayRequest?>(null)
    var pendingDeletion by mutableStateOf<VideoDeletion?>(null)
        private set

    var deleting by mutableStateOf(false)
        private set

    var loading by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var addDialog by mutableStateOf(false)
    var editing by mutableStateOf<Source?>(null)
    var lan by mutableStateOf(LanState())
    var discoveryRequest by mutableIntStateOf(0)
        private set

    var pickingDevice by mutableStateOf(false)
    var suggestedDevice by mutableStateOf<LanDevice?>(null)
        private set

    var connecting by mutableStateOf(false)
    var formError by mutableStateOf<String?>(null)
    var needsSharePath by mutableStateOf(false)
        private set

    var scanning by mutableStateOf<String?>(null)
    var notice by mutableStateOf<String?>(null)
    var online by mutableStateOf(emptySet<String>())
    var grid by mutableStateOf(prefs.getBoolean("grid", true))
    var sort by
        mutableStateOf(
            Sort.entries.firstOrNull { it.name == prefs.getString("sort", "Name") } ?: Sort.Name
        )
    var resume by mutableStateOf(prefs.getBoolean("resume", true))
    var auto by mutableStateOf(prefs.getBoolean("auto", true))
    var playMode by
        mutableStateOf(
            PlayMode.fromId(prefs.getString("playMode", null), prefs.getBoolean("auto", true))
        )
    var personalized by mutableStateOf(prefs.getBoolean("personalized", true))
    var primaryEngine by mutableStateOf(VideoEngine.read(prefs.getString("engine", null)))
    var autoFallback by mutableStateOf(prefs.getBoolean("autoFallback", true))
    var hw by mutableStateOf(prefs.getBoolean("hw", true))
    var times by mutableStateOf(prefs.getBoolean("times", true))
    var boostRate by mutableFloatStateOf(prefs.getFloat("boostRate", 2f).coerceIn(2f, 5f))
    var volumeBoost by mutableStateOf(prefs.getBoolean("volumeBoost", true))
    var seekSeconds by
        mutableIntStateOf(prefs.getInt("seekSeconds", 10).takeIf { it in seekSteps } ?: 10)
    var doubleTapSeek by mutableStateOf(prefs.getBoolean("doubleTapSeek", false))
    var backgroundAudio by mutableStateOf(prefs.getBoolean("backgroundAudio", false))
    var autoPip by mutableStateOf(prefs.getBoolean("autoPip", false))
    var bufferPreset by
        mutableStateOf(BufferPreset.fromId(prefs.getInt("bufferPreset", BufferPreset.SMOOTH.id)))
    var preferredSubLang by mutableStateOf(prefs.getString("preferredSubLang", "zh").orEmpty())
    var preferredAudioLang by mutableStateOf(prefs.getString("preferredAudioLang", "").orEmpty())
    var subSize by mutableIntStateOf(prefs.getInt("subSize", 1))
    var category by mutableIntStateOf(0)
    var query by mutableStateOf("")
    private var browseJob: Job? = null
    private var scanJob: Job? = null
    private var connectJob: Job? = null
    private var thumbJob: Job? = null
    private var rev = 0
    private var lastIndex = 0
    // Discover CJK fonts off the UI thread while the user sets up their first share.
    private val prepareFonts =
        viewModelScope.launch(Dispatchers.IO) {
            if (prefs.getInt("fontCache", 0) != LibVLC.FONT_CONFIG_VERSION)
                runCatching {
                    val lib = LibVLC(app)
                    try {
                        if (lib.buildFontCache())
                            prefs.edit().putInt("fontCache", LibVLC.FONT_CONFIG_VERSION).apply()
                    } finally {
                        lib.release()
                    }
                }
        }
    val preparingFonts
        get() = prepareFonts.isActive

    suspend fun awaitFonts() = prepareFonts.join()

    init {
        Share.initialize(app)
        viewModelScope.launch {
            reload(true)
            downloads.restore()
            updates.cleanCache()
            initialized = true
            withContext(Dispatchers.IO) { art.trim() }
        }
    }

    fun saveSettings() {
        auto = playMode != PlayMode.PAUSE
        prefs
            .edit()
            .putBoolean("personalized",personalized)
            .putBoolean("automaticScan", automaticScan)
            .putBoolean("grid", grid)
            .putString("sort", sort.name)
            .putBoolean("resume", resume)
            .putBoolean("auto", auto)
            .putString("playMode", playMode.id)
            .putString("engine", primaryEngine.name)
            .putBoolean("autoFallback", autoFallback)
            .putBoolean("hw", hw)
            .putBoolean("times", times)
            .putFloat("boostRate", boostRate)
            .putBoolean("volumeBoost", volumeBoost)
            .putInt("seekSeconds", seekSeconds)
            .putBoolean("doubleTapSeek", doubleTapSeek)
            .putBoolean("backgroundAudio", backgroundAudio)
            .putBoolean("autoPip", autoPip)
            .putInt("bufferPreset", bufferPreset.id)
            .putString("preferredSubLang", preferredSubLang)
            .putString("preferredAudioLang", preferredAudioLang)
            .putInt("subSize", subSize)
            .apply()
    }

    internal suspend fun reload(all: Boolean = false) {
        val ticket = ++rev
        val (devices, items) =
            withContext(writer) { (if (all) db.sources() else null) to db.entries() }
        if (devices != null) sources = devices
        if (ticket > lastIndex) {
            allEntries = items
            lastIndex = ticket
        }
    }

    fun nav(next: Page) {
        detailId = null
        if (next in listOf(Page.Search, Page.History) && page !in listOf(Page.Search, Page.History))
            prior = page
        if (next == Page.Search) query = ""
        page = next
        if (next == Page.Files && location == null) openFirst()
    }

    private fun openFirst() {
        sources.firstOrNull { !tools.isLocked(it, it.root) }?.let { open(it) }
    }

    fun back() {
        when {
            playing != null -> exitPlayer()
            focus.isNotEmpty() -> focus = focus.dropLast(1)
            page == Page.Files && location?.let { it.path != it.source.root } == true ->
                location?.let { open(it.source, parent(it.path)) }
            page == Page.Search || page == Page.History -> page = prior
            page == Page.Discover && discovery.shelf != Shelf.FILMS -> discovery.shelf = Shelf.FILMS
            page == Page.Discover && discovery.activeId != null -> {
                discovery.open()
                discovery.shelf = Shelf.LISTS
            }
            page == Page.Discover && discovery.rule != FilmRule() -> discovery.open()
            else -> page = Page.Home
        }
    }

    fun refreshDevices() {
        lan = LanState()
        discoveryRequest++
    }

    fun showForm(old: Source? = null, device: LanDevice? = null, manual: Boolean = false) {
        needsSharePath = false
        editing = old
        suggestedDevice = device
        pickingDevice = old == null && device == null && !manual
        if (pickingDevice && (page != Page.Files || !lan.searching)) refreshDevices()
        formError = null
        addDialog = true
    }

    fun dismissForm() {
        connectJob?.cancel()
        connecting = false
        addDialog = false
        suggestedDevice = null
        pickingDevice = false
        formError = null
    }

    fun connect(
        label: String,
        address: String,
        path: String,
        user: String,
        password: String,
        domain: String,
        port: String,
    ) {
        if (connecting) return
        needsSharePath = false
        if (user.isBlank() && password.isNotEmpty()) {
            formError = "填写密码时也请提供用户名"
            return
        }
        val old = editing
        formError = null
        val target =
            try {
                sourceFromInput(old?.id, label, address, path, user, domain, port)
            } catch (e: IllegalArgumentException) {
                formError = e.message
                return
            }
        connectExtra(target, password)
    }

    fun connectExtra(target: Source, password: String) {
        if (connecting) return
        if (tools.isLocked(target, target.root)) {
            formError = "请先在设置中解锁私密文件夹"
            return
        }
        val old = editing
        val same =
            old != null &&
                old.kind == target.kind &&
                old.host == target.host &&
                old.port == target.port &&
                old.share == target.share &&
                old.root == target.root &&
                old.user == target.user &&
                old.domain == target.domain
        if (
            old == null &&
                sources.any {
                    it.kind == target.kind &&
                        it.host.equals(target.host, target.kind != SourceKind.LOCAL) &&
                        it.port == target.port &&
                        it.share.equals(target.share, target.kind == SourceKind.SMB) &&
                        it.root == target.root &&
                        it.user == target.user &&
                        it.domain == target.domain
                }
        ) {
            formError = "此连接已添加，可以在设置中管理"
            return
        }
        if (old != null && !same) {
            formError = "更换地址、路径或账号请新建连接，以保留原有记录"
            return
        }
        connecting = true
        connectJob =
            viewModelScope.launch {
                try {
                    val files =
                        withContext(Dispatchers.IO) {
                            val pass =
                                when {
                                    target.user.isEmpty() -> ""
                                    same && password.isEmpty() -> String(db.password(old!!))
                                    target.kind == SourceKind.EMBY -> embyLogin(target, password)
                                    else -> password
                                }
                            val readAt = System.currentTimeMillis()
                            val files =
                                Share.connect(target, pass.toCharArray()).use {
                                    it.list(target.root)
                                }
                            ensureActive()
                            Share.persistAccess(target)
                            db.save(target, pass)
                            db.index(target, target.root, files, readAt = readAt)
                            files
                        }
                    reload(true)
                    addDialog = false
                    suggestedDevice = null
                    browseJob?.cancel()
                    thumbJob?.cancel()
                    online = online + target.id
                    detailId = null
                    page = Page.Files
                    location =
                        if (tools.isLocked(target, target.root)) null
                        else Location(target, target.root)
                    error = null
                    loading = false
                    if (scanning == null)
                        thumbJob = viewModelScope.launch { thumbnails(target, files) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    needsSharePath = e is ShareListUnavailable && old == null
                    formError =
                        if (e is ShareListUnavailable && old != null)
                            "服务器未提供共享列表，请新建连接并在高级设置中填写共享名称"
                        else errorText(e)
                } finally {
                    connecting = false
                }
            }
    }

    fun remove(source: Source) {
        browseJob?.cancel()
        thumbJob?.cancel()
        stopScan()
        loading = false
        error = null
        online = online - source.id
        viewModelScope.launch {
            if (source.kind == SourceKind.EMBY) {
                val secret = withContext(writer) { runCatching { db.password(source) }.getOrNull() }
                if (secret != null)
                    viewModelScope.launch(embyWriter) {
                        runCatching {
                            Share.connect(source, secret).use { (it as EmbyShare).logout() }
                        }
                    }
            }
            downloads.removeSource(source)
            tools.forgetSource(source.id)
            if (source.kind == SourceKind.EMBY)
                ignoreEmby(ignoredEmbyRoots.filterNot { it.startsWith(source.id + ":") }.toSet())
            updateRoots(refreshRoots.filterNot { it.startsWith(source.id + ":") }.toSet())
            withContext(writer) {
                db.remove(source)
                art.remove(source.id)
                Share.releaseAccess(source)
            }
            reload(true)
            location = null
            if (page == Page.Files) openFirst()
        }
    }

    fun open(source: Source, path: String = source.root) {
        if (!source.allows(path) || tools.isLocked(source, path)) return
        detailId = null
        page = Page.Files
        location = Location(source, path)
        loading = true
        error = null
        browseJob?.cancel()
        thumbJob?.cancel()
        browseJob =
            viewModelScope.launch {
                try {
                    val files =
                        withContext(Dispatchers.IO) {
                            val readAt = System.currentTimeMillis()
                            val files =
                                Share.connect(source, db.password(source)).use { it.list(path) }
                            ensureActive()
                            db.index(source, path, files, readAt = readAt)
                            files
                        }
                    reload()
                    online = online + source.id
                    if (source.kind == SourceKind.EMBY) {
                        if (
                            path.isNotEmpty() &&
                                !tools.isPrivate(source, path) &&
                                (source.id + ":" + path) !in ignoredEmbyRoots
                        ) {
                            updateRoots(addScanRoot(refreshRoots, source.id, path))
                        }
                        syncEmby(source)
                    }
                    loading = false
                    if (playing == null && scanning == null)
                        thumbJob = viewModelScope.launch { thumbnails(source, files) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    online = online - source.id
                    error =
                        if (e is ShareListUnavailable) "已登录，但服务器未提供共享列表。点「+」新建连接，在高级设置中填写共享名称"
                        else errorText(e)
                    loading = false
                }
            }
    }

    fun openDirectory(e: Entry) {
        sources
            .firstOrNull { it.id == e.source }
            ?.let { open(it, if (e.folder) e.path else parent(e.path)) }
    }

    private fun updateRoots(roots: Set<String>) {
        refreshRoots = roots
        prefs.edit().putStringSet("refreshRoots", roots).apply()
    }

    private var ignoredEmbyRoots =
        prefs.getStringSet("ignoredEmbyRoots", emptySet()).orEmpty().toSet()

    private fun ignoreEmby(roots: Set<String>) {
        ignoredEmbyRoots = roots
        prefs.edit().putStringSet("ignoredEmbyRoots", roots).apply()
    }

    fun removeRoot(key: String) {
        updateRoots(refreshRoots - key)
        if (sources.any { it.id == key.substringBefore(':') && it.kind == SourceKind.EMBY })
            ignoreEmby(ignoredEmbyRoots + key)
    }

    fun scan(source: Source, path: String = source.root) {
        if (
            scanning != null ||
                !source.allows(path) ||
                source.isServerRoot(path) ||
                tools.isLocked(source, path)
        )
            return
        startScan(listOf(Location(source, path)), automatic = false)
    }

    // Called only while the app is visible. Avoid waking devices on the LAN in the background.
    fun refreshIfDue() {
        if (!initialized || playing != null || castTarget != null || deleting || connecting) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (lastEmbyTry == 0L || now - lastEmbyTry >= 60000) {
            lastEmbyTry = now
            sources.filter { it.kind == SourceKind.EMBY }.forEach { syncEmby(it) }
        }
        if (sync.enabled && (lastSync == 0L || now - lastSync >= 300_000)) {
            lastSync = now
            sync.run()
        }
        if (
            automaticScan &&
                scanning == null &&
                !loading &&
                (lastScan == 0L || now - lastScan >= 900_000)
        )
            refreshScans()
    }

    fun refreshScans(requested: Boolean = false) {
        val roots =
            refreshRoots.mapNotNull { id ->
                val source =
                    sources.find { it.id == id.substringBefore(':') } ?: return@mapNotNull null
                val path = id.substringAfter(':')
                if (
                    !source.allows(path) ||
                        source.isServerRoot(path) ||
                        tools.isPrivate(source, path)
                )
                    null
                else Location(source, path)
            }
        if (scanning == null && roots.isNotEmpty())
            startScan(roots, automatic = true, requested = requested)
    }

    private fun startScan(roots: List<Location>, automatic: Boolean, requested: Boolean = false) {
        thumbJob?.cancel()
        backgroundScan = automatic
        lastScan = android.os.SystemClock.elapsedRealtime()
        scanning = if (automatic) "正在检查片库更新" else "正在扫描"
        scanJob =
            viewModelScope.launch {
                var count = 0
                var changed = 0
                var skipped = 0
                try {
                    for ((source, path) in roots) {
                        ensureActive()
                        try {
                            val pending = ArrayDeque<String>()
                            pending.add(path)
                            withContext(Dispatchers.IO) {
                                Share.connect(source, db.password(source)).use { share ->
                                    while (pending.isNotEmpty()) {
                                        ensureActive()
                                        val next = pending.removeFirst()
                                        if (
                                            tools.isLocked(source, next) ||
                                                (automatic && tools.isPrivate(source, next))
                                        )
                                            continue
                                        val readAt = System.currentTimeMillis()
                                        val files =
                                            try {
                                                share.list(next)
                                            } catch (e: Exception) {
                                                ensureActive()
                                                if (next == path) throw e
                                                skipped++
                                                continue
                                            }
                                        ensureActive()
                                        files
                                            .filter { it.folder }
                                            .forEach {
                                                if (it.path.count { c -> c == '/' } < 96)
                                                    pending.addLast(it.path)
                                                else skipped++
                                            }
                                        val videos =
                                            files.count { !it.folder && it.name.ext() in movieExt }
                                        val signature = directorySignature(files)
                                        count += videos
                                        if (
                                            automatic &&
                                                source.kind != SourceKind.EMBY &&
                                                db.inspected(source.id, next, signature) &&
                                                !(videos > 0 &&
                                                    files.any {
                                                        it.folder && isSubtitleSubdir(it.name)
                                                    })
                                        )
                                            continue
                                        db.index(source, next, files, signature, readAt)
                                        changed++
                                        withContext(Dispatchers.Main) {
                                            scanning =
                                                if (automatic) "正在更新 · $changed 个目录"
                                                else "扫描中 · $count 个视频"
                                            if (changed == 1 || changed % 10 == 0) reload()
                                        }
                                        if (videos > 0 && source.kind != SourceKind.EMBY) {
                                            inspectFolder(
                                                share,
                                                files,
                                                refresh = true,
                                                incremental = automatic,
                                            ) {}
                                        }
                                        ensureActive()
                                        db.markInspected(source, next, signature)
                                    }
                                }
                            }
                            online = online + source.id
                            if (!automatic && !tools.isPrivate(source, path)) {
                                if (source.kind == SourceKind.EMBY)
                                    ignoreEmby(ignoredEmbyRoots - (source.id + ":" + path))
                                updateRoots(addScanRoot(refreshRoots, source.id, path))
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            if (!automatic) throw e
                            skipped++
                        }
                    }
                    reload()
                    if (catalog.automatic && catalog.configured) {
                        catalog.fillMissing(roots.filterNot { it.source.kind == SourceKind.EMBY })
                    }
                    withContext(Dispatchers.IO) { art.trim() }
                    if (requested && changed == 0 && skipped == 0) {
                        notice = "片库已是最新"
                    } else if (!automatic || changed > 0 || skipped > 0) {
                        notice =
                            (if (automatic) "已更新 $changed 个目录" else "已索引 $count 个视频") +
                                if (skipped > 0) "，跳过 $skipped 个不可读目录" else ""
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    notice = errorText(e)
                } finally {
                    scanning = null
                    backgroundScan = false
                    if (!isActive) viewModelScope.launch { reload() }
                }
            }
    }

    fun stopScan() {
        scanJob?.cancel()
    }

    private fun needsImage(e: Entry) =
        !art.cached(e.artwork) ||
            (e.poster.isNotEmpty() && !art.cached(e.poster)) ||
            e.film.actors.any { it.image.isNotEmpty() && !art.cached(it.image) }

    private suspend fun inspectFolder(
        share: Share,
        files: List<Entry>,
        refresh: Boolean,
        incremental: Boolean = false,
        updated: suspend () -> Unit,
    ) {
        val siblings = files.filterNot { it.folder }.associateBy { it.name.lowercase() }
        val videos = files.filter { !it.folder && it.name.ext() in movieExt }
        val subtitles =
            SubtitleIndex(files) { dir ->
                if (tools.isPrivate(dir)) emptyList()
                else runCatching { share.list(dir.path) }.getOrDefault(emptyList())
            }
        for (video in videos) {
            currentCoroutineContext().ensureActive()
            val item = db.video(video.source, video.path) ?: continue
            if (!refresh && !needsImage(item)) continue
            val sidecars = item.artFiles(siblings, videos.size == 1, subtitles.forVideo(item))
            val stamp = sidecars.signature(item)
            if (incremental && !needsImage(item) && db.inspected(item.source, item.path, stamp))
                continue
            val result = art.inspect(share, item, sidecars)
            currentCoroutineContext().ensureActive()
            db.metadata(result, stamp)
            updated()
        }
    }

    private suspend fun thumbnails(source: Source, files: List<Entry>) {
        if (
            source.kind == SourceKind.EMBY || files.none { !it.folder && it.name.ext() in movieExt }
        )
            return
        val snapshot = entries
        try {
            withContext(Dispatchers.IO) {
                val keys = files.mapTo(hashSetOf()) { it.key }
                if (snapshot.none { it.key in keys && !it.folder && needsImage(it) })
                    return@withContext
                Share.connect(source, db.password(source)).use { share ->
                    var count = 0
                    inspectFolder(share, files, refresh = false) {
                        count++
                        if (count == 1 || count % 10 == 0)
                            withContext(Dispatchers.Main) { reload() }
                    }
                }
            }
            reload()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            /* Missing artwork never prevents playback. */
        }
    }

    fun requestDeletion(e: Entry) {
        if (pendingDeletion != null || playing != null || detailId != e.key) return
        val source = sources.firstOrNull { it.id == e.source } ?: return
        if (!tools.isLocked(source, e.path) && source.canDelete(e))
            pendingDeletion = VideoDeletion(source, e)
    }

    fun cancelDeletion() {
        if (!deleting) pendingDeletion = null
    }

    fun confirmDeletion() {
        val (source, video) = pendingDeletion ?: return
        if (deleting || playing != null || tools.isLocked(source, video.path)) return
        deleting = true
        viewModelScope.launch {
            var removed = false
            try {
                // Don't let a browse or scan completion reinsert the removed file.
                browseJob?.cancelAndJoin()
                loading = false
                thumbJob?.cancelAndJoin()
                scanJob?.cancelAndJoin()
                val deleted =
                    withContext(Dispatchers.IO) {
                        Share.connect(source, db.password(source)).use { share ->
                            ensureActive()
                            share.deleteVideo(video)
                            removed = true
                            withContext(NonCancellable + writer) {
                                db.deleteVideo(source, video).onEach { art.remove(it) }
                            }
                        }
                    }
                deleted.forEach { tools.forgetVideo(it) }
                detailId = null
                reload()
                notice = "已删除服务器上的视频原文件"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (removed) {
                    detailId = null
                    notice = "服务器原文件已删除，请刷新目录检查本地记录"
                } else {
                    notice = deleteErrorText(e)
                }
            } finally {
                deleting = false
                pendingDeletion = null
            }
        }
    }

    // Serialize updates, coalesce frequent progress saves, and retry after a network failure.
    private fun syncEmby(source: Source, interactive: Boolean = false) {
        if (source.kind != SourceKind.EMBY || tools.isPrivate(source, source.root)) return
        if (!updatingEmby.add(source.id)) {
            embyQueued.add(source.id)
            return
        }
        viewModelScope.launch {
            try {
                do {
                    embyQueued.remove(source.id)
                    val pending =
                        withContext(writer) { db.pendingEmby(source) }
                            .filterNot { isPrivate(it.item) }
                    if (pending.isEmpty()) continue
                    withContext(embyWriter) {
                        Share.connect(source, db.password(source)).use { share ->
                            check(share is EmbyShare)
                            for (update in pending) {
                                ensureActive()
                                if (tools.isPrivate(source, update.item.path)) continue
                                if (update.favoriteAt > 0) {
                                    share.setFavorite(update.item, update.item.favorite)
                                    db.acknowledge(update, true)
                                }
                                if (update.progressAt > 0) {
                                    share.setProgress(
                                        update.item,
                                        update.item.progress,
                                        update.item.duration,
                                        update.progressAt,
                                    )
                                    db.acknowledge(update, false)
                                }
                            }
                        }
                    }
                } while (source.id in embyQueued)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (interactive && sources.any { it.id == source.id }) notice = "已保存在本机，稍后重试同步 Emby"
            } finally {
                updatingEmby.remove(source.id)
            }
        }
    }

    fun favorite(e: Entry) {
        viewModelScope.launch {
            withContext(writer) { db.favorite(e) }
            reload()
            val source = sources.find { it.id == e.source } ?: return@launch
            if (source.kind == SourceKind.EMBY) syncEmby(source, interactive = true)
            else sync.schedule()
        }
    }

    private fun queueForVideo(e: Entry): List<Entry> {
        val queue =
            tools.queueFor(e)
                ?: when {
                    isPrivate(e) -> playbackQueue(e, entries.filter(::isPrivate), sort)
                    page == Page.Discover -> {
                        // Keep the session order even as "unwatched" loses the current item.
                        tools.publicEntries(playing?.queue ?: discovery.visibleQueue)
                    }
                    else -> playbackQueue(e, tools.publicLibrary, sort)
                }
        return queue.takeIf { videos ->
            videos.any { it.key == e.key && it.matchesRemote(e.size, e.modified) }
        } ?: listOf(e)
    }

    fun play(e: Entry, fromStart: Boolean = false) {
        if (pendingDeletion != null || gate.locked) return
        val source = sources.firstOrNull { it.id == e.source } ?: return
        thumbJob?.cancel()
        stopScan()
        if (tools.isLocked(source, e.path)) return
        val queue = queueForVideo(e)
        val start = if (resume && !fromStart && !e.completed) e.progress else 0
        playing = PlayRequest(e, source, queue, start, engine = primaryEngine)
    }

    fun remember(item: Entry, time: Long, length: Long) {
        if (isPrivate(item) || (time <= 0 && length <= 0)) return
        viewModelScope.launch {
            withContext(writer) { db.remember(item, time.coerceAtLeast(0), length) }
            sources
                .find { it.id == item.source && it.kind == SourceKind.EMBY }
                ?.let { syncEmby(it) }
            if (playing?.item?.key != item.key) reload()
        }
    }

    internal fun recordViewing(item: Entry, ms: Long) {
        if (ms <= 0 || isPrivate(item) || item.hidden || item.folder) return
        val day = java.time.LocalDate.now().toEpochDay()
        viewModelScope.launch {
            try {
                withContext(writer) { db.addViewing(item, day, ms) }
            } catch (_: android.database.sqlite.SQLiteException) {
                notice = "本次观看时长未保存，请检查设备存储空间"
            }
        }
    }

    internal suspend fun viewingDays() = withContext(writer) { db.viewingDays() }

    internal suspend fun clearViewing() {
        withContext(writer) { db.clearViewing() }
    }

    fun clearHistory() {
        viewModelScope.launch {
            withContext(writer) { db.clearHistory() }
            reload()
            sync.schedule()
        }
    }

    fun exitPlayer() {
        playing = null
        tools.endPlaylist()
        sync.schedule()
        // A suspended player has already saved and closed in ON_STOP.
        viewModelScope.launch { reload() }
    }
}
