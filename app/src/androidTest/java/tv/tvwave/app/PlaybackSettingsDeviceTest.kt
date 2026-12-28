package tv.tvwave.app

import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class PlaybackSettingsDeviceTest {
    private val instrumentation=InstrumentationRegistry.getInstrumentation()
    private val device=UiDevice.getInstance(instrumentation)
    private fun open(activity:ActivityScenario<MainActivity>) {
        assertTrue(device.wait(Until.hasObject(By.res("guide")),12000))
        activity.onActivity { MainActivity::class.java.getDeclaredMethod("openPanel",String::class.java).apply{isAccessible=true}.invoke(it,"timeshift") }
        assertTrue(device.wait(Until.hasObject(By.res("timeshift-enabled").focused(true)),5000))
    }
    @Test fun diagnosticSwitchSavesTheViewingSessionToDownloads() {
        val ctx=instrumentation.targetContext
        val logger=(ctx.applicationContext as TvWaveApplication).playbackLog
        val marker="private-fixture-token"
        TvFixture.seed(media="http://10.0.2.2:8778/live.m3u8?credential=$marker",timeshift=false)
        fun waitFor(label:String, check:()->Boolean){
            val deadline=android.os.SystemClock.elapsedRealtime()+15000
            do { if(check())return;Thread.sleep(150) } while(android.os.SystemClock.elapsedRealtime()<deadline)
            fail(label)
        }
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            assertTrue(device.wait(Until.hasObject(By.res("guide")),12000))
            activity.onActivity { MainActivity::class.java.getDeclaredMethod("openPanel",String::class.java).apply{isAccessible=true}.invoke(it,"playback") }
            fun focused(key:String):Boolean{
                val until=android.os.SystemClock.elapsedRealtime()+4000
                do {
                    if(android.os.Build.VERSION.SDK_INT>=33)instrumentation.uiAutomation.clearCache()
                    if(device.hasObject(By.res(key).enabled(true).focused(true)))return true
                    Thread.sleep(80)
                } while(android.os.SystemClock.elapsedRealtime()<until)
                return false
            }
            assertTrue(focused("audio-language"))
            assertFalse(logger.active)
            device.pressDPadDown()
            assertTrue(focused("subtitles"))
            device.pressDPadDown()
            assertTrue(focused("timeshift"))
            device.pressDPadCenter()
            assertTrue(focused("timeshift-enabled"))
            assertFalse(device.hasObject(By.res("diagnostic-log").enabled(true)))
            device.pressBack()
            assertTrue("Back returns focus to Timeshift",focused("timeshift"))
            device.pressDPadDown()
            assertTrue(focused("diagnostic-log"))
            device.pressDPadCenter()
            waitFor("New log is visible in Downloads"){logger.active && logger.status.value.file!=null}
            val doc=logger.status.value.file!!
            fun contents()=ctx.contentResolver.openInputStream(doc.uri)!!.bufferedReader().use{it.readText()}
            assertTrue(contents().contains("TV Wave playback diagnostics"))
            activity.onActivity { a ->
                val state=MainActivity::class.java.getDeclaredMethod("getData").apply{isAccessible=true}.invoke(a) as AppState
                MainActivity::class.java.declaredMethods.first{it.name=="tune"&&it.parameterCount==2}.apply{isAccessible=true}.invoke(a,state.channels.first(),true)
            }
            waitFor("Recording contains actual decoded frames, network timings and frame cadence") {
                val text=contents()
                Regex("rendered=[1-9][0-9]*").containsMatchIn(text) && text.contains("segment bytes=") && Regex("framesScheduled=[1-9]").containsMatchIn(text)
            }
            activity.onActivity { a->MainActivity::class.java.getDeclaredMethod("openPanel",String::class.java).apply{isAccessible=true}.invoke(a,"playback") }
            assertTrue(device.wait(Until.hasObject(By.res("diagnostic-log").focused(true)),4000))
            device.pressDPadCenter()
            waitFor("Recording stopped and the file is closed"){logger.status.value.phase==PlaybackLog.Phase.OFF}
            val text=contents()
            assertTrue("Unexpected trailing bytes", Regex("end reason=stop omitted=[0-9]+\\z").containsMatchIn(text))
            assertFalse(text.contains('\u0000'))
            assertTrue(text.contains("end reason=stop"));assertTrue(text.contains("screenHz="));assertTrue(text.contains("timeshift=false"))
            for (field in listOf("appCpuPctOfCore", "ramAvailKiB", "heapUsedKiB", "playerAgeMs",
                "playingForMs", "decoderReuses", "avSamples", "avEstimateMs")) {
                assertTrue("Missing $field", text.contains("$field="))
            }
            assertFalse(text.contains(marker));assertFalse(text.contains("://"))
            logger.event("ignored-after-stop");assertEquals(text,contents())
            if(android.os.Build.VERSION.SDK_INT>=29){
                ctx.contentResolver.query(doc.uri,arrayOf("relative_path","is_pending",android.provider.OpenableColumns.SIZE),null,null,null)!!.use { rows ->
                    assertTrue(rows.moveToFirst());assertEquals("Download/TVWave/",rows.getString(0));assertEquals(0,rows.getInt(1))
                    assertEquals(text.toByteArray().size.toLong(),rows.getLong(2))
                }
                assertFalse(ScopedDocuments.backups(ctx.contentResolver).any{it.uri==doc.uri})
            }
            assertTrue(focused("diagnostic-log"))
            assertFalse(device.hasObject(By.res("diagnostic-log-share")))
        }
    }

    private fun assertSwitch(activity:ActivityScenario<MainActivity>,checked:Boolean){
        val deadline=android.os.SystemClock.elapsedRealtime()+1800
        do {
            if(android.os.Build.VERSION.SDK_INT>=33)instrumentation.uiAutomation.clearCache()
            val node=device.findObject(By.res("timeshift-enabled"))
            if(node!=null && node.isChecked==checked)return
            Thread.sleep(60)
        }while(android.os.SystemClock.elapsedRealtime()<deadline)
        var details=""
        activity.onActivity { a ->
            val count=MainActivity::class.java.getDeclaredField("timeshiftChange").apply{isAccessible=true}.get(a)
            val current=MainActivity::class.java.getDeclaredMethod("getTimeshiftEnabled").apply{isAccessible=true}.invoke(a)
            details="requests=$count current=$current"
        }
        val button=device.findObject(By.res("timeshift-enabled"))
        fail("Expected checked=$checked after one OK ($details, focus=${button?.isFocused}, checked=${button?.isChecked}, slider=${device.hasObject(By.res("timeshift-size"))})")
    }
    @Test fun remoteSwitchRespondsWhileProgrammeGuideHoldsStorageLock() {
        TvFixture.seed()
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            open(activity)
            assertTrue(device.findObject(By.res("timeshift-enabled")).isChecked)
            runBlocking { EpgUpdateService.stateLock.lock() }
            try {
                device.pressDPadCenter()
                assertSwitch(activity,false)
                assertFalse("Disabled Timeshift must not offer an active size slider",device.hasObject(By.res("timeshift-size").enabled(true)))
            } finally { EpgUpdateService.stateLock.unlock() }
            val deadline=android.os.SystemClock.elapsedRealtime()+8000
            while(Repository(instrumentation.targetContext).use{it.load().timeshiftEnabled} && android.os.SystemClock.elapsedRealtime()<deadline)Thread.sleep(100)
            assertFalse(Repository(instrumentation.targetContext).use{it.load().timeshiftEnabled})
            activity.recreate();open(activity)
            assertFalse(device.findObject(By.res("timeshift-enabled")).isChecked)
            device.pressDPadCenter()
            assertSwitch(activity,true)
        }
    }
}
