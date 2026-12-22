package app.yingliu.player

import java.io.File
import java.io.IOException
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class CatalogTest {
    // Route the actual requests through a fixture. No lookup or account is required.
    private fun fixture(server: MockWebServer) =
        Tmdb(
            "test-token",
            File("."),
            OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val request = chain.request()
                    val url = request.url
                    require(url.isHttps)
                    when (url.host) {
                        "api.themoviedb.org" ->
                            assertEquals("Bearer test-token", request.header("Authorization"))
                        "image.tmdb.org" -> assertNull(request.header("Authorization"))
                        else -> error("Unexpected destination")
                    }
                    val local =
                        server
                            .url("/")
                            .newBuilder()
                            .encodedPath(url.encodedPath)
                            .encodedQuery(url.encodedQuery)
                            .build()
                    chain.proceed(request.newBuilder().url(local).build())
                }
                .build(),
        )

    @Test
    fun seriesSearchReadsChineseTitlesAndCreditsWhenImagesFail() {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse()
                    .setBody(
                        """{"results":[{"id":9,"name":"旅途","original_name":"Journey","first_air_date":"2023-06-01"}]}"""
                    )
            )
            server.enqueue(
                MockResponse()
                    .setBody(
                        """{"vote_average":8.6,"credits":{"cast":[{"name":"小明"}]},"overview":"一段旅程","poster_path":"/test.jpg","backdrop_path":"https://invalid/abc.jpg"}"""
                    )
            )
            server.enqueue(MockResponse().setResponseCode(404))
            val api = fixture(server)
            val q = catalogQuery(Entry("a", "剧集/旅途.S02E01.mp4"))
            val result = q.best(api.search(q))!!
            assertEquals("Journey", result.original)
            assertEquals("2023", result.year)
            val info = runBlocking { api.details(q, result, "a") }
            assertEquals("旅途", info.title)
            assertTrue(info.plot.contains("小明"))
            assertTrue(info.plot.contains("一段旅程"))
            assertTrue(info.plot.contains("8.6"))
            assertEquals("", info.poster)
            assertEquals("", info.backdrop)
            val search = server.takeRequest().requestUrl!!
            assertEquals("/3/search/tv", search.encodedPath)
            assertEquals("旅途", search.queryParameter("query"))
            assertEquals("zh-CN", search.queryParameter("language"))
            assertEquals("/3/tv/9", server.takeRequest().requestUrl!!.encodedPath)
            assertEquals("/t/p/w500/test.jpg", server.takeRequest().path)
            assertEquals(3, server.requestCount)
        }
    }

    @Test
    fun movieSearchHandlesAuthorizationFailure() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(401))
            val api = fixture(server)
            assertThrows(IOException::class.java) { api.search(CatalogQuery("测试电影", "", false)) }
            assertEquals("/3/search/movie", server.takeRequest().requestUrl!!.encodedPath)
        }
    }
}
