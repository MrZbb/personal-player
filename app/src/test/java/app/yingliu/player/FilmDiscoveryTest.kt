package app.yingliu.player

import java.time.LocalDate
import java.time.ZoneId
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class FilmDiscoveryTest {
    private fun xml(value: String) = parseMovie(value.trimIndent().toByteArray())

    private val today = LocalDate.of(2026, 12, 27)

    private fun added(days: Long) =
        today.minusDays(days).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()

    private val a =
        Entry(
            "dav",
            "Travel/Dawn.mp4",
            title = "晨光",
            width = 1920,
            height = 1080,
            addedAt = added(6),
            description = "清晨的海岸",
            favorite = true,
            film =
                FilmInfo(
                    "DEMO-001",
                    "Morning",
                    2026,
                    4.39,
                    "JavDB",
                    120,
                    listOf(Performer("夏禾", "avatar.jpg")),
                    listOf("远山"),
                    listOf("旅行", "纪录片"),
                    listOf("北方影业"),
                    "四季",
                    Subtitles.CHINESE,
                ),
        )
    private val b =
        a.copy(
            path = "Sea.mp4",
            title = "星海",
            favorite = false,
            addedAt = added(7),
            duration = 3600000L,
            progress = 400,
            width = 3840,
            height = 2160,
            film =
                a.film.copy(
                    code = "DEMO-002",
                    year = 2024,
                    rating = 4.2,
                    genres = listOf("纪录片"),
                    actors = listOf(Performer("林溪")),
                    subtitles = Subtitles.NONE,
                ),
        )
    private val c =
        a.copy(
            path = "Valley.mp4",
            title = "山谷",
            favorite = false,
            addedAt = added(30),
            duration = 3600001L,
            progress = 3600001L,
            film =
                a.film.copy(
                    code = "DEMO-003",
                    year = 2023,
                    rating = 4.5,
                    actors = listOf(Performer("夏禾")),
                    subtitles = Subtitles.OTHER,
                ),
        )
    private val empty = Entry("dav", "unknown.mp4")
    private val index = DiscoveryIndex(listOf(b, c, a, empty))

    private fun results(rule: FilmRule) = index.results(rule, today)

    @Test
    fun readsNestedNfoAndNormalizesRating() {
        val parsed =
            xml(
                """
            <movie><title>A &amp; B</title><originaltitle>Morning</originaltitle><plot><![CDATA[海边 <晨光>]]></plot>
            <premiered>2024-05-12</premiered><runtime>120 分钟</runtime><num>DEMO-001</num>
            <rating>9.8</rating><ratings>
            <rating name="other" max="10" default="true"><value>9.2</value></rating>
            <rating name="JavDB" max="5"><value>4.2</value><votes>200</votes></rating></ratings>
            <actor><name>夏禾</name><role>甲</role><thumb>portrait.jpg</thumb></actor>
            <actor><name>林溪</name><thumb>https://invalid.example/a.jpg</thumb></actor>
            <genre>旅行</genre><genre>纪录片</genre><tag>旅行</tag><studio>北方影业</studio>
            <set><name>四季</name><overview>其他</overview></set>
            <fileinfo><streamdetails><subtitle><language>zho</language></subtitle></streamdetails></fileinfo>
            </movie>
        """
            )
        assertEquals("A & B", parsed.title)
        assertEquals("海边 <晨光>", parsed.plot)
        val film = parsed.film
        assertEquals(2024, film.year)
        assertEquals(120, film.minutes)
        assertEquals("DEMO-001", film.code)
        assertEquals("Morning", film.original)
        assertEquals(4.2, film.rating, 0.0)
        assertEquals("JavDB", film.ratingSource)
        assertEquals(listOf("旅行", "纪录片"), film.genres)
        assertEquals(listOf("北方影业"), film.studios)
        assertEquals("四季", film.collection)
        assertEquals(Subtitles.CHINESE, film.subtitles)
        assertEquals(listOf(Performer("夏禾", "portrait.jpg"), Performer("林溪")), film.actors)
        assertEquals(film.actors, FilmInfo.actors(film.actorData()))
        assertEquals(4.2, xml("<movie><rating>8.4</rating></movie>").film.rating, 0.0)
        assertEquals(0.0, xml("<movie><rating>NaN</rating></movie>").film.rating, 0.0)
        assertEquals(0.0, xml("<movie><rating max='5'>8</rating></movie>").film.rating, 0.0)
    }

    @Test
    fun neverLoadsExternalEntitiesOrParentThumbs() {
        assertThrows(IllegalArgumentException::class.java) {
            xml(
                """<!DOCTYPE movie [<!ENTITY e SYSTEM "file:///ignored">]><movie><title>&e;</title></movie>"""
            )
        }
        val actor =
            xml("<movie><actor><name>甲</name><thumb>../file.jpg</thumb></actor></movie>")
                .film
                .actors
                .single()
        assertEquals("", actor.image)
        assertThrows(IllegalArgumentException::class.java) { parseMovie(ByteArray(1_048_577)) }
        assertThrows(IllegalArgumentException::class.java) {
            xml("<movie>".repeat(100) + "</movie>".repeat(100))
        }
    }

    @Test
    fun companionCannotReplaceMainDataOrMixUpCodes() {
        val base = FilmInfo(code = "Demo-123", rating = 4.2, actors = listOf(Performer("演员")))
        val extra =
            xml(
                    """<movie><num>DEMO-123</num><rating>10</rating><actor><name>演员</name><thumb>demo-actor-1.jpg</thumb></actor>
            <genre>自然</genre><set><name>旅途</name></set><studio>甲</studio></movie>"""
                )
                .film
        val merged = base.withCompanion(extra)
        assertEquals(4.2, merged.rating, 0.0)
        assertEquals("demo-actor-1.jpg", merged.actors.single().image)
        assertEquals("旅途", merged.collection)
        assertEquals(listOf("自然"), merged.genres)
        assertEquals(base, base.withCompanion(extra.copy(code = "DEMO-124")))
        assertEquals(FilmInfo(), FilmInfo().withCompanion(extra.copy(code = "")))
        assertEquals(
            "",
            base
                .withCompanion(extra.copy(actors = listOf(Performer("别人", "bad.jpg"))))
                .actors
                .single()
                .image,
        )
        val online = FilmInfo.online(a.film.onlineData())
        assertEquals(a.film.studios, online.studios)
        assertEquals("TMDB", online.ratingSource)
        assertEquals(listOf(Performer("夏禾")), online.actors)
    }

    @Test
    fun ruleRoundTripAndFiltersCombine() {
        val rule =
            FilmRule(
                    query = "晨光 demo-001  远山 海岸 moRniNg",
                    score = Score.ABOVE,
                    year = -1,
                    duration = LengthFilter.LONG,
                    quality = "1080P",
                    subs = Subtitles.CHINESE,
                    watched = WatchFilter.NEW,
                    added = Added.WEEK,
                    favorite = true,
                    order = FilmOrder.RATING,
                )
                .toggle(Shelf.ACTORS, "夏禾")
                .toggle(Shelf.GENRES, "旅行")
                .toggle(Shelf.GENRES, "纪录片")
                .toggle(Shelf.STUDIOS, "北方影业")
                .toggle(Shelf.SERIES, "四季")
        assertEquals(listOf(a), results(rule))
        val list = SmartList("1", "我的片单", rule)
        val data = JSONArray().put(JSONObject()).put(list.json()).toString()
        assertEquals(listOf(list), SmartList.load(data))
        assertFalse(data.contains(a.path))
        assertFalse(data.contains("avatar.jpg"))
        assertTrue(SmartList.load("bad").isEmpty())
        assertEquals(FilmRule(), FilmRule.read(FilmRule().json()))
        assertTrue(results(rule.copy(quality = "4K")).isEmpty())
        assertTrue(results(rule.copy(query = "海边 不存在")).isEmpty())
        assertEquals(listOf(a, c), results(FilmRule(query = "夏禾 四季")))
    }

    @Test
    fun publicSnapshotOnlyAndGroupingUsesAvailablePortrait() {
        val source = Source("dav", "demo", "server", share = "Media")
        val restricted = source.privacyKey("private")
        val private =
            a.copy(
                path = "private/Only.mp4",
                film =
                    FilmInfo(
                        actors = listOf(Performer("Private", "hidden.jpg")),
                        genres = listOf("Secret"),
                    ),
            )
        val notVisible =
            listOf(
                private,
                private.copy(path = "gone.mp4", hidden = true),
                private.copy(path = "folder", folder = true),
            )
        val library =
            (notVisible + listOf(c, a, b)).filterNot {
                source.privacyKey(it.path).underPrivacyRule(restricted)
            }
        val public = DiscoveryIndex(library)
        assertEquals(3, public.count(FilmRule(), today))
        assertEquals(0, public.count(FilmRule(query = "Private"), today))
        assertEquals(
            listOf(FilmGroup("夏禾", 2, "avatar.jpg"), FilmGroup("林溪", 1)),
            public.groups[Shelf.ACTORS],
        )
        assertFalse(public.groups.getValue(Shelf.GENRES).any { it.label == "Secret" })
        assertEquals(0, public.count(FilmRule().toggle(Shelf.GENRES, "Secret"), today))
        assertEquals(listOf(2026, 2024, 2023), public.years)
    }

    @Test
    fun multipleTagsRequireAllAndActorsMatchAny() {
        val both = FilmRule().toggle(Shelf.GENRES, "旅行").toggle(Shelf.GENRES, "纪录片")
        assertEquals(listOf(a, c), results(both))
        assertEquals(listOf(a, b, c), results(both.toggle(Shelf.GENRES, "旅行")))
        assertEquals(
            listOf(a, b, c),
            results(FilmRule().toggle(Shelf.ACTORS, "夏禾").toggle(Shelf.ACTORS, "林溪")),
        )
        assertEquals(FilmRule(), FilmRule().toggle(Shelf.STUDIOS, "甲").toggle(Shelf.STUDIOS, "甲"))
    }

    @Test
    fun ratingCutoffsAndUnknownValues() {
        assertEquals(listOf(a, b, c), results(FilmRule(score = Score.GOOD)))
        assertEquals(listOf(a, c), results(FilmRule(score = Score.ABOVE)))
        assertEquals(listOf(c), results(FilmRule(score = Score.TOP)))
        assertEquals(listOf(a, b), results(FilmRule(year = -1)))
        assertEquals(listOf(b), results(FilmRule(year = 2024)))
        assertEquals(listOf(b), results(FilmRule(duration = LengthFilter.SHORT)))
        assertEquals(listOf(c), results(FilmRule(duration = LengthFilter.MEDIUM)))
        assertEquals(listOf(a), results(FilmRule(duration = LengthFilter.LONG)))
        assertEquals(listOf(b), results(FilmRule(quality = "4K")))
        assertEquals(listOf(b), results(FilmRule(subs = Subtitles.NONE)))
        assertEquals(listOf(a, c), results(FilmRule(subs = Subtitles.OTHER)))
        assertEquals(listOf(empty), results(FilmRule(subs = Subtitles.UNKNOWN)))
        assertEquals(listOf(c, a, b, empty), results(FilmRule(order = FilmOrder.RATING)))
        assertEquals(listOf(a, c, b, empty), results(FilmRule(order = FilmOrder.LENGTH)))
    }

    @Test
    fun smartListTracksInsertionsProgressAndTime() {
        val rule = FilmRule(score = Score.ABOVE, watched = WatchFilter.NEW, added = Added.WEEK)
        assertEquals(listOf(a), results(rule))
        assertEquals(listOf(a, b), results(FilmRule(added = Added.MONTH)))
        assertEquals(listOf(b), results(FilmRule(watched = WatchFilter.STARTED)))
        assertEquals(listOf(c), results(FilmRule(watched = WatchFilter.FINISHED)))
        val new = a.copy(path = "new.mp4", addedAt = added(0))
        val current = DiscoveryIndex(listOf(a, new))
        assertEquals(listOf(new, a), current.results(rule, today))
        assertEquals(listOf(new), current.results(rule, today.plusDays(1)))
        assertEquals(
            listOf(a),
            DiscoveryIndex(listOf(a, new.copy(progress = 10))).results(rule, today),
        )
    }

    @Test
    fun standardSidecarsAndSubtitleFoldersInvalidateOnlyTheirOwnFilm() {
        val video = Entry("dav", "Video.mp4")
        val unrelated = Entry("dav", "Other.mp4")
        val sub = Entry("dav", "Video.chs.srt", size = 30)
        val dir = Entry("dav", "Subs", folder = true)
        val child = Entry("dav", "Subs/Video", folder = true)
        val english = Entry("dav", "Subs/Video/en.srt", size = 10)
        val entries = listOf(video, unrelated, dir, sub, sub.copy(path = "Other.fr.srt"))
        val idx = SubtitleIndex(entries) { if (it == dir) listOf(child) else listOf(english) }
        assertEquals(listOf(sub, english), idx.forVideo(video))
        assertEquals(Subtitles.CHINESE, video.externalSubtitles(idx.forVideo(video)))
        assertEquals(Subtitles.OTHER, unrelated.externalSubtitles(idx.forVideo(unrelated)))
        assertEquals(Subtitles.UNKNOWN, video.externalSubtitles(emptyList()))
        assertEquals(
            Subtitles.CHINESE,
            video.copy(path = "DEMO-123-C.mp4").externalSubtitles(emptyList()),
        )
        val files = mapOf("video.nfo" to video.copy(path = "Video.nfo"))
        fun stamp(new: Map<String, Entry> = emptyMap(), subs: List<Entry> = emptyList()) =
            video.artFiles(files + new, false, subs).signature(video)
        assertNotEquals(stamp(), stamp(subs = listOf(sub)))
        assertNotEquals(
            stamp(),
            stamp(mapOf("video.yingliu.xml" to video.copy(path = "Video.yingliu.xml"))),
        )
        assertNotEquals(
            stamp(),
            stamp(mapOf("video-actor-1.jpg" to video.copy(path = "Video-actor-1.jpg"))),
        )
        assertEquals(
            stamp(),
            stamp(mapOf("other-actor-1.jpg" to video.copy(path = "Other-actor-1.jpg"))),
        )
    }

    @Test
    fun nameFallbackAndRealDimensions() {
        val film = empty.copy(path = "Dawn.2021.4K.mkv")
        assertEquals(2021, film.releaseYear())
        assertEquals("4K", film.definition())
        assertEquals("1080P", film.copy(width = 1920, height = 1080).definition())
        assertEquals(0, empty.copy(path = "DEMO-2024.mp4").releaseYear())
        assertEquals("四季", a.collectionName())
        assertEquals("Travel", empty.copy(path = "Travel.S01E02.mp4").collectionName())
    }
}
