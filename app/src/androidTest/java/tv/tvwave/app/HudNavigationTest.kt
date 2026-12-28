package tv.tvwave.app

import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Real HUD deadline, without Maestro's per-command idle wait or a timer override. */
@RunWith(AndroidJUnit4::class)
class HudNavigationTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val font = InstrumentationRegistry.getArguments().getString("font", "100").toInt()

    private fun View.composeRoot(): ViewRootForTest? {
        if (this is ViewRootForTest) return this
        if (this is ViewGroup) {
            for (i in 0 until childCount) getChildAt(i).composeRoot()?.let { return it }
        }
        return null
    }

    // One accessibility traversal can outlast the entire HUD on a busy TV emulator.
    // Read the rendered Compose controls together, without inspecting Activity state.
    private data class Frame(
        val tags: Set<String>,
        val focus: String?,
        val labels: List<String>,
        val preview: Boolean,
        val time: Long
    )

    private lateinit var decor: View

    private fun frame(): Frame {
        lateinit var result: Frame
        instrumentation.runOnMainSync {
            val root = checkNotNull(decor.composeRoot())
            val nodes = root.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false)
                .filter { !it.boundsInWindow.isEmpty }
            val focused = nodes.firstOrNull { it.config.getOrNull(SemanticsProperties.Focused) == true }
            result = Frame(
                nodes.mapNotNull { it.config.getOrNull(SemanticsProperties.TestTag) }.toSet(),
                focused?.config?.getOrNull(SemanticsProperties.TestTag),
                focused?.config?.getOrNull(SemanticsProperties.ContentDescription).orEmpty(),
                nodes.any { node -> node.config.getOrNull(SemanticsProperties.Text)
                    ?.any { it.text == "Смотрим · Тестовый канал 1" } == true },
                SystemClock.uptimeMillis()
            )
        }
        return result
    }

    private fun await(label: String, timeout: Long = 3000, matches: (Frame) -> Boolean): Frame {
        val deadline = SystemClock.uptimeMillis() + timeout
        while (true) {
            val current = frame()
            if (matches(current)) return current
            if (current.time >= deadline) fail("$label at $font%: $current")
            SystemClock.sleep(30)
        }
    }

    private fun key(code: Int) = instrumentation.sendKeyDownUpSync(code)

    private fun focus(id: String, description: String? = null, timeout: Long = 3000): Frame =
        await("Expected focus $id ${description.orEmpty()}", timeout) {
            it.focus == id && (description == null || description in it.labels)
        }

    @Test fun playbackFocusAndThreeSecondHide() {
        TvFixture.seed(1, font = font, rich = true)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { decor = it.window.decorView }
            await("Guide", 15000) { "guide" in it.tags }
            key(KeyEvent.KEYCODE_DPAD_DOWN)
            key(KeyEvent.KEYCODE_DPAD_UP)
            focus("guide")
            key(KeyEvent.KEYCODE_DPAD_CENTER)
            await("Channel preview", 15000) { it.preview }
            key(KeyEvent.KEYCODE_DPAD_CENTER)
            focus("player-pause", "Пауза", 15000)

            for (id in listOf("player-subtitles", "player-favourite", "player-buffer", "player-live", "player-live")) {
                key(KeyEvent.KEYCODE_DPAD_RIGHT)
                focus(id)
            }
            for (id in listOf("player-buffer", "player-favourite", "player-subtitles", "player-pause")) {
                key(KeyEvent.KEYCODE_DPAD_LEFT)
                assertFalse("Browser opened early", "channel-browser" in focus(id).tags)
            }
            key(KeyEvent.KEYCODE_DPAD_LEFT)
            await("Left edge opens browser") { "channel-browser" in it.tags }
            key(KeyEvent.KEYCODE_BACK)
            focus("player-pause")

            val start = SystemClock.uptimeMillis()
            key(KeyEvent.KEYCODE_DPAD_RIGHT)
            focus("player-subtitles")
            SystemClock.sleep((start + 1000 - SystemClock.uptimeMillis()).coerceAtLeast(0))
            val visible = frame()
            assertTrue("HUD after one second", "player-hud" in visible.tags)
            assertEquals("Focus after one second", "player-subtitles", visible.focus)
            val hidden = await("HUD hides after inactivity", 3500) {
                "player-hud" !in it.tags && "player-subtitles" !in it.tags
            }
            val elapsed = hidden.time - start
            android.util.Log.i("HudNavigationTest", "Scale $font%, last key to hidden HUD: $elapsed ms")
            assertTrue("HUD hidden after $elapsed ms", elapsed in 2900L..4500L)

            key(KeyEvent.KEYCODE_DPAD_CENTER)
            focus("player-pause", "Пауза")
            key(KeyEvent.KEYCODE_DPAD_CENTER)
            focus("player-pause", "Смотреть")
            key(KeyEvent.KEYCODE_BACK)
            await("Back hides the paused HUD") { "player-hud" !in it.tags }
            key(KeyEvent.KEYCODE_ENTER)
            focus("player-pause", "Смотреть")
            key(KeyEvent.KEYCODE_DPAD_CENTER)
            focus("player-pause", "Пауза")
        }
    }
}
