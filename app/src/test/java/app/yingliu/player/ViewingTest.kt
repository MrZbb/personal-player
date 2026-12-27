package app.yingliu.player

import org.junit.Assert.*
import org.junit.Test

class ViewingTest {
    @Test
    fun activeTimeFlushesOnPauseAndSkipsIdleGaps() {
        val meter = WatchMeter()
        assertEquals(0L, meter.sample(200, true))
        assertEquals(0L, meter.sample(800, true))
        assertEquals(900L, meter.sample(1100, false))
        assertEquals(0L, meter.sample(20000, false))
        assertEquals(0L, meter.sample(30100, true))
        assertEquals(300L, meter.sample(30400, false, true))
        assertEquals(0L, meter.sample(31000, false, true))
    }

    @Test
    fun flushesPeriodicallyAndBoundsStalledClock() {
        val meter = WatchMeter()
        repeat(10) { assertEquals(0L, meter.sample(it * 1000L, true)) }
        assertEquals(10000L, meter.sample(10000, true))
        assertEquals(2000L, meter.sample(80000, false))
    }

    @Test
    fun countsOnlyCurrentPublicVideosWithLocalPlayback() {
        val item =
            Entry(
                "a",
                "ocean.mp4",
                duration = 120,
                progress = 120,
                film = FilmInfo(genres = listOf("海洋", "海洋", "旅行")),
            )
        val other =
            item.copy(path = "ice.mp4", progress = 12, film = FilmInfo(genres = listOf("海洋")))
        val hidden = item.copy(path = "hidden.mp4", hidden = true)
        val report =
            viewingReport(
                listOf(item, other, hidden, item.copy(path = "imported.mp4")),
                listOf(
                    WatchDay(item.key, 8, 30),
                    WatchDay(item.key, 14, 10),
                    WatchDay(other.key, 14, 50),
                    WatchDay(other.key, 7, 40),
                    WatchDay(hidden.key, 14, 30),
                    WatchDay("missing", 14, 40),
                    WatchDay(other.key, 15, 500),
                    WatchDay(item.key, 12, 0),
                ),
                14,
            )
        assertEquals(listOf(30L, 0L, 0L, 0L, 0L, 0L, 60L), report.week)
        assertEquals(130L, report.total)
        assertEquals(3, report.days)
        assertEquals(2, report.titles)
        assertEquals(1, report.completed)
        assertEquals(listOf("海洋" to 130L, "旅行" to 40L), report.genres)
        assertEquals(0L, viewingReport(emptyList(), listOf(WatchDay(item.key, 14, 500)), 14).total)
        assertEquals("1 时 1 分", viewDuration(3660000))
        assertEquals("1 分 4 秒", viewDuration(64000))
    }
}
