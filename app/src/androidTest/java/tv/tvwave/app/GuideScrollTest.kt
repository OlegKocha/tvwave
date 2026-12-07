package tv.tvwave.app

import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.view.KeyEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Configurator
import androidx.test.uiautomator.UiDevice
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GuideScrollTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val ctx = instrumentation.targetContext
    private val device = UiDevice.getInstance(instrumentation)
    private val missing = "В источнике нет передачи на это время"

    private fun hold(key: Int, count: Int) {
        val down = SystemClock.uptimeMillis()
        repeat(count) { index ->
            instrumentation.uiAutomation.injectInputEvent(KeyEvent(down,SystemClock.uptimeMillis(),KeyEvent.ACTION_DOWN,key,index),true)
        }
        instrumentation.uiAutomation.injectInputEvent(KeyEvent(down,SystemClock.uptimeMillis(),KeyEvent.ACTION_UP,key,0),true)
    }

    private fun clearUiCache() {
        if(Build.VERSION.SDK_INT>=33) instrumentation.uiAutomation.clearCache()
    }

    private fun waitText(text: String, title: Boolean = false) {
        val selector = if(title) By.res("guide-programme-title").text(text) else By.text(text)
        val deadline=SystemClock.uptimeMillis()+5000
        do {
            clearUiCache()
            if(device.hasObject(selector)) return
            SystemClock.sleep(40)
        } while(SystemClock.uptimeMillis()<deadline)
        val visible=device.findObjects(By.textContains("")).mapNotNull { it.text }.filter { it.isNotBlank() }.take(32)
        fail("Missing on screen: $text. Visible programmes: $visible")
    }

    @Test fun pendingViewportNeverReportsMissingInEitherDirection() {
        TvFixture.seed(rich=true)
        val config = Configurator.getInstance()
        val idle = config.waitForIdleTimeout
        config.waitForIdleTimeout=0
        try {
            Repository(ctx).use { repo ->
                repo.save(repo.load().copy(epgAutoUpdate=false))
                val db=repo.writableDatabase
                // Give channel two a real hole well outside the populated ranges used by the scroll test.
                val hour=3_600_000L
                val base=db.rawQuery("SELECT start FROM guide_programme WHERE epg='test2' AND title='Передача 0 · Канал 2'",null).use {
                    assertTrue(it.moveToFirst());it.getLong(0)
                }
                db.delete("guide_programme","epg=? AND start>=? AND start<?",arrayOf("test2",(base+30*hour).toString(),(base+36*hour).toString()))
                ctx.startActivity(Intent(ctx,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                waitText("Передача 0 · Канал 1")
                waitText("Передача 1 · Канал 2")
                hold(KeyEvent.KEYCODE_DPAD_RIGHT,1)
                fun scroll(key:Int,count:Int,slot:Int){
                    // Hold the SQLite writer to make even a fast emulator exercise the in-flight read.
                    db.beginTransaction()
                    try {
                        hold(key,count)
                        waitText("Передача $slot · Канал 1",title=true)
                        clearUiCache()
                        assertFalse("False empty at slot $slot", device.hasObject(By.text(missing)))
                    } finally {db.endTransaction()}
                    waitText("Передача $slot · Канал 2")
                }
                scroll(KeyEvent.KEYCODE_DPAD_RIGHT,12,12)
                scroll(KeyEvent.KEYCODE_DPAD_LEFT,24,-12)
                hold(KeyEvent.KEYCODE_DPAD_RIGHT,42)
                waitText("Передача 30 · Канал 1",title=true)
                waitText(missing)
                hold(KeyEvent.KEYCODE_DPAD_DOWN,1)
                waitText(missing,title=true)
                hold(KeyEvent.KEYCODE_DPAD_RIGHT,1)
                waitText("Передача 36 · Канал 2",title=true)
            }
        } finally {config.waitForIdleTimeout=idle}
    }

    @Test fun gridReadsBeyondThreeHundredShortProgrammesWithOffset() {
        TvFixture.seed()
        val minute=60_000L
        Repository(ctx).use { repo ->
            val id=repo.load().channels.first().id
            val db=repo.writableDatabase
            val base=System.currentTimeMillis()/minute*minute
            db.beginTransaction()
            try {
                db.delete("guide_programme",null,null)
                db.compileStatement("INSERT INTO guide_programme VALUES (?,'test1',?,?,?,'')").use { insert ->
                    insert.bindString(1,repo.load().sources.first().id)
                    repeat(480) { i ->
                        insert.bindLong(2,base+i*minute);insert.bindLong(3,base+(i+1)*minute)
                        insert.bindString(4,i.toString());insert.executeInsert()
                    }
                }
                db.setTransactionSuccessful()
            } finally {db.endTransaction()}
            val start=base+60*minute
            val rows=repo.gridSchedule(id,start,start+480*minute,60)
            assertEquals(480,rows.size)
            assertEquals(start,rows.first().start)
            assertEquals("479",rows.last().title)
        }
    }
}
