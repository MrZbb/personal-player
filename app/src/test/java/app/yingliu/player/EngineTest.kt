package app.yingliu.player

import org.junit.Assert.*
import org.junit.Test

class EngineTest {
    private val movie = Entry("a", "movie.mp4")
    private val request = PlayRequest(movie, Source("a","demo","localhost",share="demo"),listOf(movie),0)
    @Test fun fallbackTriesEachDecoderOnlyOnce() {
        for (first in VideoEngine.entries) {
            var current = request.copy(engine=first)
            val attempts = mutableSetOf(first)
            repeat(2) {
                val next = requireNotNull(current.nextEngine())
                assertTrue(attempts.add(next))
                current = current.switchTo(next,5000,false,true)
                assertEquals(5000L,current.start)
                assertEquals(request.queue,current.queue)
            }
            assertNull(current.nextEngine())
        }
    }
    @Test fun manualSwitchRetainsPauseButResetsFailureHistory() {
        val auto = request.switchTo(VideoEngine.EXO,10,false,true)
        val manual = auto.switchTo(VideoEngine.MPV,9000,true,false)
        assertTrue(manual.startPaused)
        assertNotEquals(auto.token,manual.token)
        assertEquals(VideoEngine.VLC,manual.nextEngine())
        assertEquals(VideoEngine.VLC,VideoEngine.read("retired"))
    }
}
