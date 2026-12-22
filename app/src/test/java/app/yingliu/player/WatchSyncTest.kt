package app.yingliu.player

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class WatchSyncTest {
    private val id = identifier("fixture")
    private val left = WatchState(100, 100, 10, 50, 101, true)
    private val right = WatchState(150, 150, 33, 50, 50, false)

    private fun doc(record: WatchState) =
        JSONObject()
            .put("yingliu", 1)
            .put("records", JSONObject().put(id, record.json()))
            .toString()

    @Test
    fun syncKeysAreIndependentOfLocalSourceId() {
        val root = sourceFromInput("a", "电脑", "nas", "", "test", "")
        val direct = sourceFromInput("b", "NAS", "NAS/media", "", "test", "")
        val movie = Entry("a", "media/movie.mkv", size = 200)
        val name = syncId(root, movie)
        assertEquals(name, syncId(direct, movie.copy(source = "b", path = "movie.mkv")))
        assertNotEquals(name, syncId(root, movie.copy(size = 201)))
        assertNotEquals(name, syncId(root.copy(user = "other"), movie))
        assertFalse(name.contains("movie"))
    }

    @Test
    fun rejectUnsafeDestinations() {
        listOf(
                "http://192.168.1.1/",
                "https://u:p@nas/dav/",
                "https://nas/dav?q=1",
                "file:///tmp/foo",
                "https://nas/#bad",
            )
            .forEach { assertThrows(IllegalArgumentException::class.java) { syncUrl(it) } }
        assertEquals(
            "https://nas/dav/yingliu-progress-v1.json",
            syncUrl("https://nas/dav/").toString(),
        )
        assertEquals(syncUrl("https://nas/dav"), syncUrl("https://nas/dav/"))
    }

    @Test
    fun progressAndFavoriteMergeIndependently() {
        assertEquals(right.copy(favoriteAt = 101, favorite = true), left.merge(right))
        assertEquals(right.merge(left), left.merge(right))
        val cleared = WatchState(progressAt = 160, favoriteAt = 180)
        assertEquals(cleared, left.merge(right).merge(cleared))
        assertEquals(cleared, WatchState.parse(cleared.json()))
        assertThrows(IllegalArgumentException::class.java) {
            WatchState.parse(right.json().put("position", -1))
        }
    }

    @Test
    fun firstWriteDoesNotReplaceExistingData() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(404))
            server.enqueue(MockResponse().setResponseCode(201))
            exchangeWatchState(OkHttpClient(), server.url("/sync"), "fixture", mapOf(id to left))
            assertEquals("GET", server.takeRequest().method)
            val put = server.takeRequest()
            assertEquals("PUT", put.method)
            assertEquals("*", put.getHeader("If-None-Match"))
            assertEquals(
                left,
                WatchState.parse(
                    JSONObject(put.body.readUtf8()).getJSONObject("records").getJSONObject(id)
                ),
            )
        }
    }

    @Test
    fun concurrentWritesRefetchBeforeRetrying() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setHeader("ETag", "\"1\"").setBody(doc(WatchState())))
            server.enqueue(MockResponse().setResponseCode(412))
            server.enqueue(MockResponse().setHeader("ETag", "\"2\"").setBody(doc(right)))
            server.enqueue(MockResponse().setResponseCode(204))
            val merged =
                exchangeWatchState(
                    OkHttpClient(),
                    server.url("/sync"),
                    "fixture",
                    mapOf(id to left),
                )
            assertEquals(left.merge(right), merged[id])
            assertEquals("GET", server.takeRequest().method)
            assertEquals("\"1\"", server.takeRequest().getHeader("If-Match"))
            assertEquals("GET", server.takeRequest().method)
            assertEquals("\"2\"", server.takeRequest().getHeader("If-Match"))
        }
    }

    @Test
    fun corruptOrUnversionedDataIsNeverOverwritten() {
        MockWebServer().use { server ->
            val url = server.url("/sync")
            server.enqueue(MockResponse().setBody(doc(right)))
            assertThrows(SyncFailure::class.java) {
                exchangeWatchState(OkHttpClient(), url, "fixture", mapOf(id to left))
            }
            server.enqueue(MockResponse().setHeader("ETag", "\"e\"").setBody("""{"yingliu":2}"""))
            assertThrows(IllegalArgumentException::class.java) {
                exchangeWatchState(OkHttpClient(), url, "fixture", mapOf(id to left))
            }
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun weakOrInvalidEtagCannotAuthorizeReplacement() {
        MockWebServer().use { server ->
            for (tag in listOf("W/\"1\"", "*", "invalid", "\"a\", \"b\"")) {
                server.enqueue(MockResponse().setHeader("ETag", tag).setBody(doc(right)))
                assertThrows(SyncFailure::class.java) {
                    exchangeWatchState(
                        OkHttpClient(),
                        server.url("/sync"),
                        "fixture",
                        mapOf(id to left),
                    )
                }
                assertEquals("GET", server.takeRequest().method)
            }
            assertEquals(4, server.requestCount)
        }
    }
}
