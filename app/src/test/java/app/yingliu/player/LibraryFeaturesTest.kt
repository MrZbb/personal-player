package app.yingliu.player

import org.junit.Assert.*
import org.junit.Test

class LibraryFeaturesTest {
    private fun video(path: String) = Entry("nas", path)

    private fun parse(path: String) = video(path).episodeInfo()!!

    @Test
    fun seasonalAndChineseFileNames() {
        val one = parse("剧集/山海/Season 01/山海.S01E01.2160p.mkv")
        val two = parse("剧集/山海/第二季/山海 第二季 第十二集.mp4")
        val third = parse("剧集/山海/S03/第十六话.mp4")
        val fourth = parse("剧集/山海/Season 4/02.mp4")
        assertEquals("山海", one.title)
        assertEquals(one.groupKey, two.groupKey)
        assertEquals(one.groupKey, third.groupKey)
        assertEquals(one.groupKey, fourth.groupKey)
        assertEquals(2, two.season)
        assertEquals(12, two.episode)
        assertEquals(3, third.season)
        assertEquals(16, third.episode)
        assertEquals(4, fourth.season)
        assertEquals(2, fourth.episode)
        assertEquals(123, parse("连载第一百二十三集.mp4").episode)
        assertEquals("Our Show", parse("Our.Show.Ep.04.mkv").title)
    }

    @Test
    fun ordinaryNumbersAndDifferentShowsNeverMerge() {
        for (path in
            listOf(
                "2025.mp4",
                "纪录片/01.mp4",
                "电影/高山.2160p.mp4",
                "The3.mp4",
                "E2025A.mp4",
                "Cars1/01.mkv",
            )) {
            assertNull(path, video(path).episodeInfo())
        }
        val a = video("剧集/A.S01E01.mkv")
        assertNull(a.copy(folder = true).episodeInfo())
        val first = a.episodeInfo()!!.groupKey
        assertNotEquals(first, a.copy(source = "nas2").episodeInfo()!!.groupKey)
        assertNotEquals(first, parse("其他/A.S01E02.mkv").groupKey)
        assertNotEquals(first, parse("剧集/B.S01E02.mkv").groupKey)
        assertEquals(first, parse("剧集/a.s02e01.mkv").groupKey)
    }

    @Test
    fun metadataTitlesAndArtworkStayConsistentAcrossEpisodes() {
        val first = video("Blue.Planet.S01E01.mp4").copy(title = "深海")
        val second =
            video("Blue.Planet.S01E02.mp4").copy(title = "蓝色星球 · 第1季 第2集", poster = "cover.jpg")
        val third = video("Blue.Planet.S01E03.mp4").copy(artwork = "ocean.jpg")
        val group = Series(listOf(first, second, third))
        assertEquals("蓝色星球", group.title)
        assertEquals("蓝色星球 · 第1季 第1集 · 深海", first.shortTitle(group))
        assertEquals("蓝色星球 · 第1季 第2集", second.shortTitle())
        assertEquals("蓝色星球 · 第1季 第3集", third.shortTitle(group))
        assertEquals("Blue Planet", first.showTitle())
        assertEquals(second, first.withCover(group))
        assertEquals(third, third.withCover(group))
        assertEquals("片名", video("Abc.mkv").copy(title = "片名").shortTitle())
    }

    @Test
    fun seriesQueueIgnoresFileSortAndHonorsOnlyVisibleEntries() {
        val first = video("我的剧/Season 1/EP2.mkv").copy(size = 1)
        val second = video("我的剧/Season 1/EP10.mkv").copy(size = 9)
        val third = video("我的剧/Season 2/E1.mkv").copy(size = 15)
        val files =
            listOf(
                third,
                second,
                first,
                first.copy(source = "other"),
                third.copy(folder = true),
                video("我的剧/Season 2/E2.mkv").copy(hidden = true),
                video("我的剧/Season 1/花絮.mkv"),
            )
        for (sort in Sort.entries) assertEquals(
            listOf(first, second, third),
            playbackQueue(second, files, sort),
        )
        val a = video("电影/A.mkv").copy(size = 3)
        val b = video("电影/B.mkv").copy(size = 8)
        val films = files + listOf(a, b, b.copy(source = "other"), video("电影/A/片段.mkv"))
        assertEquals(listOf(b, a), playbackQueue(a, films, Sort.Large))
        assertEquals(listOf(a, b), playbackQueue(a, films, Sort.Name))
    }

    @Test
    fun shelfOpensNextUnfinishedEpisodeOrResumesOncePerShow() {
        val first = video("山海.第1集.mp4").copy(watched = 30, duration = 100, progress = 100)
        val second = video("山海.第2集.mp4").copy(duration = 100)
        val third = video("山海.第3集.mp4")
        val single = video("单独的电影.mkv").copy(watched = 20, progress = 42)
        val entries = listOf(single, third, second, first)
        val groups = groupSeries(entries).values
        assertEquals(1, groups.size)
        assertEquals(1, groups.first().watched)
        assertEquals(listOf(second, single), continuationShelf(entries, groups))
        val partial = second.copy(watched = 40, progress = 41)
        val withPartial = listOf(first, partial, third)
        val series = groupSeries(withPartial).values
        assertEquals(listOf(partial), continuationShelf(withPartial, series))
        assertEquals(.47f, series.first().progress, .0001f)
        val ended = listOf(first, partial.copy(progress = 100))
        assertTrue(continuationShelf(ended, groupSeries(ended).values).isEmpty())
    }

    @Test
    fun damagedProtectionDoesNotRevealFiles() {
        val rule =
            readPrivacyRule("""{"key":"device/path","source":"id","path":"path","title":"目标"}""")
        assertEquals("目标", rule.title)
        assertTrue("device/path/title.mp4".underPrivacyRule(rule.key))
        assertFalse("device/elsewhere".underPrivacyRule(rule.key))
        val invalid = readPrivacyRule("{")
        assertTrue("device/path/title.mp4".underPrivacyRule(invalid.key))
        assertTrue("another/source".underPrivacyRule(invalid.key))
    }

    @Test
    fun privateFoldersBlockNestedPathsAcrossEquivalentSmbConnections() {
        val direct = sourceFromInput("a", "", "nas/Media/Private", "", "alice", "")
        val server = sourceFromInput("b", "", "NAS", "", "bob", "")
        val rule = direct.privacyKey("Private")
        assertTrue(server.privacyKey("media/PRIVATE").underPrivacyRule(rule))
        assertTrue(server.privacyKey("Media/Private/a/片.mp4").underPrivacyRule(rule))
        assertFalse(server.privacyKey("Media/Private2/片.mp4").underPrivacyRule(rule))
        assertFalse(server.privacyKey("Media").underPrivacyRule(rule))
        assertFalse(server.copy(port = 9000).privacyKey("Media/Private").underPrivacyRule(rule))
        assertFalse(
            server.copy(host = "another").privacyKey("Media/Private").underPrivacyRule(rule)
        )
    }

    @Test
    fun equivalentLocalSubtreesAndNetworksUseBoundaryAwarePaths() {
        val tree =
            Source(
                name = "local",
                host = "content://com.android.externalstorage.documents/tree/primary%3AMovies",
                share = "",
                kind = SourceKind.LOCAL,
            )
        val sub = tree.copy(host = tree.host + "%2FPrivate")
        val rule = tree.privacyKey("Private")
        assertEquals(rule, sub.privacyKey(""))
        assertTrue(sub.privacyKey("片.mp4").underPrivacyRule(rule))
        val dav =
            Source(
                name = "web",
                host = "nas",
                port = 443,
                domain = "https",
                share = "Home",
                kind = SourceKind.DAV,
            )
        assertEquals(dav.privacyKey("Secret"), dav.copy(share = "Home/Secret").privacyKey(""))
        assertNotEquals(
            dav.privacyKey("Secret"),
            dav.copy(kind = SourceKind.FTP).privacyKey("Secret"),
        )
    }

    @Test
    fun playlistsUseInsertionOrderSkipMissingAndPreventDuplicates() {
        val one = video("A.mp4")
        val two = video("B.mp4").copy(source = "another")
        val hidden = video("hidden.mp4").copy(hidden = true)
        val list =
            Playlist("id", "想看")
                .toggle(two.key)
                .toggle(one.key)
                .toggle(hidden.key)
                .toggle("missing")
        val index = listOf(one, two, hidden).associateBy { it.key }
        assertEquals(listOf(two, one), list.items(index))
        assertEquals(listOf(two), list.items(index - one.key))
        assertEquals(listOf(one), list.toggle(two.key).items(index))
        assertEquals(listOf(one, two), list.toggle(two.key).toggle(two.key).items(index))
    }
}
