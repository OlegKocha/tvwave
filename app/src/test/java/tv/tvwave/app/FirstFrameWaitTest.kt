package tv.tvwave.app

import org.junit.Assert.*
import org.junit.Test

class FirstFrameWaitTest {
    @Test fun noFramesReportsOnceThenEndsWhenDecoderAdvances() {
        val events = mutableListOf<String>()
        val wait = FirstFrameWait()
        for (i in 0L..30L) wait.observe(i*50,true,false,120+i*50,events::add)
        assertEquals(listOf("firstFrameWait=start durationMs=1000 audioAdvanceMs=1000"),events)
        wait.observe(1550,true,true,1670,events::add)
        assertEquals("firstFrameWait=end durationMs=1550",events.last())
    }

    @Test fun pauseBufferingAndFreshStartDoNotCountAsReadyTime() {
        val events = mutableListOf<String>()
        val wait = FirstFrameWait()
        wait.observe(0,true,false,null,events::add)
        wait.observe(900,false,false,null,events::add)
        wait.observe(8000,true,false,null,events::add)
        wait.observe(8010,true,true,null,events::add)
        assertTrue(events.isEmpty())
        wait.observe(9000,true,false,null,events::add)
        wait.observe(10000,true,false,null,events::add)
        assertTrue(events.single().contains("audioAdvanceMs=unknown"))
    }
}
