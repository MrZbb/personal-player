package app.yingliu.player

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class EmbyShareTest {
    private fun json(body: String) =
        MockResponse().setHeader("Content-Type", "application/json").setBody(body)

    private val session = """{"uid":"u1","token":"local-session"}"""

    private fun source(server: MockWebServer) =
        networkSource(SourceKind.EMBY, server.url("/prefix/emby/").toString(), user = "user")

    @Test
    fun loginAndPagedLibraryUseTokenAndStableIds() {
        MockWebServer().use { server ->
            val s = source(server)
            server.enqueue(json("""{"User":{"Id":"u1"},"AccessToken":"abc"}"""))
            server.enqueue(
                json("""{"Items":[{"Id":"3","Name":"电影"},{"Id":"1","CollectionType":"music"}]}""")
            )
            server.enqueue(
                json(
                    """{"Items":[{"Id":"6","Name":"黎明","Container":"mp4","Size":8000000000}],"TotalRecordCount":2}"""
                )
            )
            server.enqueue(
                json(
                    """{"Items":[{"Id":"7","Name":"山海","Container":"mkv"}],"TotalRecordCount":2}"""
                )
            )
            val saved = embyLogin(s, "temporary")
            assertFalse(saved.contains("temporary"))
            val token = saved.toCharArray()
            val share = Share.connect(s, token)
            assertTrue(token.all { it.code == 0 })
            assertEquals("电影", share.list("").single().display)
            val videos = share.list("3")
            assertEquals(8000000000L, videos.first().size)
            assertEquals(listOf("3/6.mp4", "3/7.mkv"), videos.map { it.path })
            val login = server.takeRequest()
            assertEquals("/prefix/emby/Users/AuthenticateByName", login.path)
            assertEquals("temporary", JSONObject(login.body.readUtf8()).getString("Pw"))
            assertNull(login.getHeader("X-Emby-Token"))
            val views = server.takeRequest()
            assertEquals("/prefix/emby/Users/u1/Views", views.path)
            assertEquals("abc", views.getHeader("X-Emby-Token"))
            assertEquals("0", server.takeRequest().requestUrl!!.queryParameter("StartIndex"))
            assertEquals("1", server.takeRequest().requestUrl!!.queryParameter("StartIndex"))
        }
    }

    @Test
    fun tiedItemsKeepUniqueOrderAcrossFullAndPartialPages() {
        MockWebServer().use { server ->
            val share = EmbyShare(source(server), session.toCharArray())
            val ids = (705 downTo 1).toList()
            for (page in ids.chunked(100)) {
                val rows =
                    page.joinToString(",") { id ->
                        """{"Id":"$id","Name":"同名","DateCreated":"2026-12-27T12:00:00Z"}"""
                    }
                server.enqueue(json("""{"Items":[$rows],"TotalRecordCount":705}"""))
            }

            assertEquals(ids.map { "3/$it.mp4" }, share.list("3").map { it.path })
            assertEquals(8, server.requestCount)
            repeat(8) { page ->
                val url = server.takeRequest().requestUrl!!
                assertEquals("DateCreated,SortName,Id", url.queryParameter("SortBy"))
                assertEquals((page * 100).toString(), url.queryParameter("StartIndex"))
            }
        }
    }

    @Test
    fun duplicateAcrossPagesStillRejectsIncompleteLibrary() {
        MockWebServer().use { server ->
            val share = EmbyShare(source(server), session.toCharArray())
            server.enqueue(json("""{"Items":[{"Id":"3"},{"Id":"2"}],"TotalRecordCount":4}"""))
            server.enqueue(json("""{"Items":[{"Id":"2"},{"Id":"1"}],"TotalRecordCount":4}"""))
            assertThrows(SourceProblem::class.java) { share.list("3") }
        }
    }

    @Test
    fun metadataAndProgressUseFiveStarsMillisecondsAndSafeKeys() {
        val film =
            embyEntry(
                "s",
                "3",
                JSONObject(
                    """{
            "Name":"海/风","Id":"6","RunTimeTicks":90000000000,"CommunityRating":8.78,
            "ProductionYear":2026,"Container":"mp4","DateCreated":"2026-01-01T00:00:00.0000000Z",
            "Studios":[{"Name":"电影社"}],"Genres":["海边","旅行"],"Overview":"晴空",
            "People":[{"Type":"Actor","Name":"演员","Id":"7","PrimaryImageTag":"a"},{"Type":"Director","Name":"导演"}],
            "TagItems":[{"Name":"编号 · DAWN-001"},{"Name":"评分 · JavDB"},{"Name":"系列 · 自然"}],
            "UserData":{"IsFavorite":true,"PlaybackPositionTicks":210000000,"LastPlayedDate":"2026-01-01T00:00:00.0000000Z"},
            "MediaStreams":[{"Type":"Video","Width":1920,"Height":1080},{"Type":"Subtitle","Language":"chi"}],
            "ImageTags":{"Primary":"cover"},"BackdropImageTags":["b"]
        }"""
                ),
            )
        assertEquals("3/6.mp4", film.path)
        assertEquals(4.39, film.film.rating, 0.00001)
        assertEquals("JavDB", film.film.ratingSource)
        assertEquals("DAWN-001", film.film.code)
        assertTrue(Score.ABOVE.includes(film.film.rating))
        assertEquals("自然", film.collectionName())
        assertEquals(2026, film.releaseYear())
        assertTrue(film.favorite)
        assertEquals(21000L, film.progress)
        assertEquals(9000000L, film.duration)
        assertEquals(1767225600000L, film.watched)
        assertEquals(Subtitles.CHINESE, film.film.subtitles)
        assertTrue(film.film.actors.single().image.startsWith("s-emby-a-7-"))
        assertTrue(film.poster.startsWith("s-emby-p-6-"))
        assertTrue(film.artwork.startsWith("s-emby-b-6-"))
        val watched =
            embyEntry(
                "s",
                "3",
                JSONObject(
                    """{"Id":"8","RunTimeTicks":120000000,"CommunityRating":8.4,"UserData":{"Played":true}}"""
                ),
            )
        assertTrue(watched.completed)
        assertFalse(Score.ABOVE.includes(watched.film.rating))
    }

    @Test
    fun rangeReadsImagesAndAccountStateStayAtOrigin() {
        MockWebServer().use { server ->
            val share = EmbyShare(source(server), session.toCharArray())
            val item = Entry("s", "3/8.mp4")
            fun chunk(at: Int, bytes: String) =
                MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Range", "bytes $at-9/10")
                    .setBody(bytes)
            server.enqueue(chunk(0, "0123456789"))
            server.enqueue(chunk(7, "789"))
            share.open(item.path).use { file ->
                assertEquals(10L, file.length)
                val out = ByteArray(6)
                file.read(out, 0, 0, 3)
                file.read(out, 7, 3, 3)
                assertEquals("012789", String(out))
            }
            val start = server.takeRequest()
            assertEquals("/prefix/emby/Videos/8/stream?Static=true", start.path)
            assertEquals("local-session", start.getHeader("X-Emby-Token"))
            assertEquals("bytes=7-", server.takeRequest().getHeader("Range"))
            repeat(4) { server.enqueue(MockResponse().setResponseCode(204)) }
            share.setFavorite(item, true)
            share.setFavorite(item, false)
            share.setProgress(item, 777L, 1200L, 1234L)
            share.setProgress(item, 1200L, 1200L, 1500L)
            assertTrue(server.takeRequest().path!!.endsWith("/FavoriteItems/8"))
            assertTrue(server.takeRequest().path!!.endsWith("/FavoriteItems/8/Delete"))
            val part = server.takeRequest()
            assertEquals("/prefix/emby/Users/u1/Items/8/UserData", part.path)
            assertEquals(7770000, JSONObject(part.body.readUtf8()).getInt("PlaybackPositionTicks"))
            val end = JSONObject(server.takeRequest().body.readUtf8())
            assertTrue(end.getBoolean("Played"))
            assertEquals(0, end.getInt("PlaybackPositionTicks"))
        }
    }

    @Test
    fun badServerResponsesDoNotReplaceLibraryOrRedirectCredentials() {
        MockWebServer().use { server ->
            val source = source(server)
            val share = EmbyShare(source, session.toCharArray())
            server.enqueue(
                MockResponse().setResponseCode(302).setHeader("Location", "https://example.invalid")
            )
            assertThrows(SourceProblem::class.java) { embyLogin(source, "private") }
            server.enqueue(MockResponse().setResponseCode(401))
            assertThrows(SourceProblem::class.java) { share.list("") }
            server.enqueue(json("""{"Items":[],"TotalRecordCount":2}"""))
            assertThrows(SourceProblem::class.java) { share.list("3") }
            assertThrows(SourceProblem::class.java) {
                embyEntry("s", "3", JSONObject("""{"Id":"../../other"}"""))
            }
            assertThrows(IllegalArgumentException::class.java) {
                networkSource(SourceKind.EMBY, "http://user:pw@example.org")
            }
            assertThrows(SourceProblem::class.java) {
                embyLogin(networkSource(SourceKind.EMBY, "http://203.0.113.10", user = "a"), "pw")
            }
            server.enqueue(MockResponse().setBody("abc"))
            assertThrows(SourceProblem::class.java) { share.open("3/8.mp4") }
            assertEquals(4, server.requestCount)
        }
    }

    @Test
    fun episodesAndDuplicatesKeepIndependentSourceIdentities() {
        val item =
            embyEntry(
                "s",
                "3",
                JSONObject(
                    """{"Type":"Episode","Name":"山风","SeriesName":"远/方","ParentIndexNumber":2,"IndexNumber":3,"Id":"4","Size":1999,"TagItems":[{"Name":"编号 · EP-123"}]}"""
                ),
            )
        assertEquals(2, item.episodeInfo()?.season)
        assertEquals(3, item.episodeInfo()?.episode)
        assertEquals("4", embyItemId(item.path))
        val dav = networkSource(SourceKind.DAV, "http://nas:5246/dav")
        val emby = networkSource(SourceKind.EMBY, "http://nas:8096", user = "abc").copy(id = "s")
        val sources = mapOf(dav.id to dav, "s" to emby)
        val old = item.copy(source = dav.id, path = "old.mp4")
        val other = old.copy(path = "other.mp4", size = 2000L)
        assertEquals(listOf(item, other), preferEmby(listOf(item, old, other), sources))
        assertEquals(listOf(old, other), preferEmby(listOf(old, other), sources))
        assertEquals(
            2,
            preferEmby(listOf(item, old), sources + ("s" to emby.copy(host = "another"))).size,
        )
    }
}
