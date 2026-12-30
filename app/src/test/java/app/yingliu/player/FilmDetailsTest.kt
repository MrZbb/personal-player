package app.yingliu.player

import java.io.IOException
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class FilmDetailsTest {
    private fun movie(data: String, source: String = "s") =
        embyEntry(source, "1", JSONObject("""{"Id":"7",$data}"""))

    private val dual =
        movie(
            """"CommunityRating":8.4,"TagItems":[{"Name":"评分 · DMM · 4.9/5"},{"Name":"评分 · JavDB"}]"""
        )
    private val dmm = movie(""""CommunityRating":8.6,"Tags":["评分 · DMM"]""").copy(path = "1/8.mp4")
    private val javdb =
        movie(""""CommunityRating":9,"Tags":["评分 · JavDB"]""").copy(path = "1/9.mp4")

    @Test
    fun independentScoresDoNotOverrideEachOther() {
        assertEquals("JavDB", dual.film.ratingSource)
        assertEquals(mapOf("JavDB" to 4.2, "DMM" to 4.9), dual.film.ratings())
        assertEquals("DMM", dmm.film.ratingSource)
        assertEquals("Emby", movie(""""CommunityRating":9""").film.ratingSource)
        val bad =
            movie(
                """"CommunityRating":9,"Tags":["评分 · DMM", "评分 · DMM · 3/5", "评分 · JavDB · 5.5/5",
                "评分 · TMDB · 4/10","评分 · IMDb · 0/5","评分 · X · NaN/5","评分 · ../bad · 5/5"]"""
            )
        assertEquals(mapOf("DMM" to 4.5), bad.film.ratings())
        assertTrue(movie(""""Tags":["评分 · JavDB"]""").film.ratings().isEmpty())
    }

    @Test
    fun selectedSiteDrivesSortStrictThresholdAndCount() {
        val idx =
            DiscoveryIndex(
                listOf(
                    dual,
                    javdb,
                    dmm,
                    movie(""""CommunityRating":10,"Tags":["评分 · IMDb"]""").copy(hidden = true),
                )
            )
        assertEquals(listOf("DMM", "JavDB"), idx.ratingSources)
        val filter = FilmRule(order = FilmOrder.RATING, ratingSource = "DMM")
        assertEquals(listOf(dual, dmm), idx.results(filter))
        assertEquals(listOf(javdb, dual), idx.results(filter.copy(ratingSource = "JavDB")))
        assertEquals(listOf(javdb, dmm, dual), idx.results(filter.copy(ratingSource = "")))
        val strict = filter.copy(score = Score.ABOVE, ratingSource = "JavDB")
        assertEquals(listOf(javdb), idx.results(strict))
        assertEquals(1, idx.count(strict, java.time.LocalDate.now()))
        assertEquals(listOf(javdb, dual), idx.results(strict.copy(score = Score.GOOD)))
        assertEquals(listOf(dual, dmm), idx.results(filter.copy(score = Score.ABOVE)))
        assertEquals(4.9, dual.film.scoreFor("DMM"), 0.0)
        assertTrue(idx.results(filter.copy(ratingSource = "TMDB")).isEmpty())
    }

    @Test
    fun smartListsAndOldCacheStayCompatible() {
        val rule = FilmRule(ratingSource = "DMM", score = Score.ABOVE, order = FilmOrder.RATING)
        val item = SmartList("1", "分站", rule)
        assertEquals(item, SmartList.load("[${item.json()}]").single())
        assertEquals("", rule.chips().first { it.first.contains("DMM") }.second.ratingSource)
        assertEquals("", FilmRule.read(JSONObject("""{"score":"ABOVE"}""")).ratingSource)
        assertEquals(listOf(Performer("林溪", "a.jpg")), FilmInfo.actors("""[["林溪","a.jpg"]]"""))
        val cast = FilmInfo(actors = listOf(Performer("林溪", "a.jpg", "12")))
        assertEquals(cast.actors, FilmInfo.actors(cast.actorData()))
        assertEquals("12", cast.supplement(FilmInfo()).actors.single().personId)
        assertEquals(dual.film.otherRatings, FilmInfo.otherRatings(dual.film.ratingsData()))
        assertEquals(emptyMap<String, Double>(), FilmInfo.otherRatings("bad"))
        assertEquals(
            mapOf("DMM" to 4.1),
            FilmInfo.otherRatings("""{"dmm":4.1,"JavDB":6,"IMDb":-1}"""),
        )
    }

    @Test
    fun nfoAndSupplementKeepAllValidSitesWithOriginalPriority() {
        val data =
            """<movie><ratings>
            <rating name="imdb" max="10" default="true"><value>9</value></rating>
            <rating name="dmm.com"><value>4.4</value></rating>
            <rating name="JavDB" max="5"><value>4.1</value></rating>
            <rating name="DMM" max="5"><value>4.9</value></rating>
            <rating name="bad" max="oops"><value>4</value></rating>
        </ratings></movie>"""
        val film = parseMovie(data.toByteArray()).film
        val supplement =
            FilmInfo(rating = 4.3, ratingSource = "TMDB", otherRatings = mapOf("DMM" to 5.0))
        assertEquals("JavDB", film.ratingSource)
        assertEquals(4.1, film.rating, 0.0)
        assertEquals(
            mapOf("JavDB" to 4.1, "DMM" to 4.4, "IMDb" to 4.5, "TMDB" to 4.3),
            film.supplement(supplement).ratings(),
        )
        assertEquals(
            4.5,
            parseMovie("<movie><rating>9</rating></movie>".toByteArray()).film.scoreFor("NFO"),
            0.0,
        )
    }

    private fun source(server: MockWebServer) =
        networkSource(SourceKind.EMBY, server.url("/prefix").toString(), user = "user")

    private fun share(source: Source) =
        EmbyShare(source, """{"uid":"u1","token":"local-session"}""".toCharArray())

    @Test
    fun galleryDeduplicatesHeaderAndRetainsServerIndexForBothSizes() {
        MockWebServer().use { server ->
            val source = source(server)
            val share = share(source)
            val row =
                movie(
                    """"BackdropImageTags":["header","header",null,"abc","abc","","xyz"]""",
                    source.id,
                )
            val names = row.film.stills
            assertEquals(2, names.size)
            assertTrue(names.last().contains("-emby-g6-"))
            for (name in listOf(stillThumbnail(names[0]), names[0])) {
                server.enqueue(
                    MockResponse().setHeader("Content-Type", "image/jpeg").setBody("test")
                )
                share.image(name)
                val request = server.takeRequest()
                assertEquals(
                    "/prefix/emby/Items/7/Images/Backdrop/3",
                    request.requestUrl!!.encodedPath,
                )
                assertEquals(
                    if (name == names[0]) "2560" else "400",
                    request.requestUrl!!.queryParameter("MaxWidth"),
                )
                assertEquals("local-session", request.getHeader("X-Emby-Token"))
            }
            assertThrows(IOException::class.java) { share.image(names[0].replace("-g3-", "-g64-")) }
            assertThrows(IOException::class.java) {
                share.image(names[0].replace("-g3-", "-g3-../"))
            }
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun actorDetailsUseOnlyVerifiedEmbyIdentity() {
        MockWebServer().use { server ->
            val share = share(source(server))
            val actor =
                movie(""""People":[{"Name":"林溪","Id":"20","Type":"Actor"}]""").film.actors.single()
            assertEquals("20", actor.personId)
            fun reply(data: String) =
                server.enqueue(
                    MockResponse().setBody(data).setHeader("Content-Type", "application/json")
                )
            reply(
                """{"Id":"20","Name":"林溪","Type":"Person","PremiereDate":"1990-04-03T00:00:00.0000000Z",
                "ProductionLocations":["山城"],"Overview":"别名：林小溪\n身高：169 cm\n纪录片演员"}"""
            )
            assertEquals(
                ActorDetails("1990-04-03", "山城", "林小溪", "169 cm", "纪录片演员"),
                share.actorDetails(actor),
            )
            val req = server.takeRequest()
            assertEquals("/prefix/emby/Users/u1/Items/20", req.path)
            assertEquals("local-session", req.getHeader("X-Emby-Token"))
            reply("""{"Id":"20","Name":"林溪","Type":"Person","PremiereDate":"0001-01-01"}""")
            assertTrue(share.actorDetails(actor).empty)
            reply("""{"Id":"20","Name":"其他","Type":"Person"}""")
            assertThrows(SourceProblem::class.java) { share.actorDetails(actor) }
            reply("""{"Id":"20","Name":"林溪","Type":"Movie"}""")
            assertThrows(SourceProblem::class.java) { share.actorDetails(actor) }
            assertThrows(SourceProblem::class.java) {
                share.actorDetails(actor.copy(personId = "../20"))
            }
            assertEquals(4, server.requestCount)
        }
    }

    @Test
    fun hiddenAndAmbiguousActorsCannotProvideBiography() {
        val a = movie(""""People":[{"Name":"林溪","Id":"20","Type":"Actor"}]""")
        val b = a.copy(source = "second")
        val page = FocusPage.Actor("林溪")
        assertNull(actorReference(listOf(a, b), page))
        assertNull(actorReference(listOf(a.copy(hidden = true)), page))
        assertNull(actorReference(listOf(a), page.copy(source = "s", personId = "21")))
        assertEquals(
            "s",
            actorReference(listOf(a, b), page.copy(source = "s", personId = "20"))?.first,
        )
        assertEquals("s", actorReference(listOf(a, a.copy(path = "1/10.mp4")), page)?.first)
    }
}
