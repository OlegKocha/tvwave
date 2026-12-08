package tv.tvwave.app

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseLockedException
import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Configurator
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class GuideDatabaseTest {
    @Test fun activityStartsWithItsSavedGuideAfterTheWriterReleasesTheDatabase() {
        TvFixture.seed()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(instrumentation)
        val automation = Configurator.getInstance()
        val idle = automation.waitForIdleTimeout
        automation.waitForIdleTimeout = 0
        try {
            Repository(instrumentation.targetContext).use { writer ->
                val db = writer.writableDatabase
                db.disableWriteAheadLogging()
                db.beginTransaction()
                try {
                    val ctx = instrumentation.targetContext
                    ctx.startActivity(Intent(ctx,MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                    assertTrue("The activity should draw while SQLite is busy",
                        device.wait(Until.hasObject(By.res("app-loading")),8_000))
                } finally { db.endTransaction() }
                assertTrue("The saved schedule should open after the writer releases SQLite",
                    device.wait(Until.hasObject(By.res("guide-programme-title").text("Тестовая передача 1")),12_000))
            }
        } finally { automation.waitForIdleTimeout = idle }
    }

    @Test fun statusRetriesAfterAnIndependentConnectionReleasesTheGuide() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File(ctx.cacheDir,"guide-lock-regression.db")
        SQLiteDatabase.deleteDatabase(file)
        try {
            SQLiteDatabase.openOrCreateDatabase(file,null).use { writer ->
                writer.disableWriteAheadLogging()
                EpgCache.create(writer)
                val source = EpgSource("fixture","Fixture","https://example.invalid/epg")
                SQLiteDatabase.openDatabase(file.path,null,SQLiteDatabase.OPEN_READWRITE).use { reader ->
                    reader.disableWriteAheadLogging()
                    reader.rawQuery("PRAGMA busy_timeout=50", null).use { it.moveToFirst() }
                    coroutineScope {
                        val blocked = CompletableDeferred<Unit>()
                        writer.beginTransaction()
                        val reading = try {
                            writer.execSQL("INSERT INTO guide_meta VALUES (?,?,?)",arrayOf<Any>(source.id,source.url,123L))
                            async {
                                readGuide {
                                    try {
                                        EpgCache.status(reader,source)
                                    } catch (e: SQLiteDatabaseLockedException) {
                                        blocked.complete(Unit)
                                        throw e
                                    }
                                }
                            }.also {
                                withTimeout(12_000) { blocked.await() }
                                writer.setTransactionSuccessful()
                            }
                        } finally { writer.endTransaction() }
                        assertEquals(123L,withTimeout(10_000) { reading.await() }.updated)
                    }
                }
            }
        } finally { SQLiteDatabase.deleteDatabase(file) }
    }
}
