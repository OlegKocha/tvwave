package tv.tvwave.app

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Debug
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/** One background sampler per opt-in log. CPU 100% means one logical core. */
internal class PlaybackResources(context: Context) {
    private val memory = context.getSystemService(ActivityManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)
    private val runtime = Runtime.getRuntime()
    private var lastTime = SystemClock.elapsedRealtime()
    private var lastCpu = Process.getElapsedCpuTime()

    suspend fun collect(emit: (String) -> Unit) {
        var tick = 0
        while (currentCoroutineContext().isActive) {
            val now = SystemClock.elapsedRealtime()
            val cpu = Process.getElapsedCpuTime()
            val interval = now - lastTime
            val percent = if (tick > 0 && interval > 0 && cpu >= lastCpu) (cpu-lastCpu)*100/interval else null
            lastTime = now
            lastCpu = cpu
            val info = runCatching { ActivityManager.MemoryInfo().also { memory.getMemoryInfo(it) } }.getOrNull()
            val thermal = if (Build.VERSION.SDK_INT >= 29) runCatching { power.currentThermalStatus }.getOrNull() else null
            val pss = if (tick % 3 == 0) runCatching { Debug.getPss() }.getOrNull()?.takeIf { it > 0 } else null
            emit("resources intervalMs=$interval appCpuPctOfCore=${percent ?: "unknown"} cores=${runtime.availableProcessors()} " +
                "heapUsedKiB=${(runtime.totalMemory()-runtime.freeMemory())/1024} heapLimitKiB=${runtime.maxMemory()/1024} " +
                "nativeAllocatedKiB=${Debug.getNativeHeapAllocatedSize()/1024} " +
                (if (pss != null) "appPssKiB=$pss " else "") +
                "ramAvailKiB=${info?.availMem?.div(1024)} ramTotalKiB=${info?.totalMem?.div(1024)} " +
                "lowMemory=${info?.lowMemory} thermalStatus=${thermal ?: "unknown"}")
            tick++
            delay(5_000)
        }
    }
}
