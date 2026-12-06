package top.jast.miracastreceiver.util

import android.os.SystemClock
import android.util.Log

/**
 * 临时排查打点：全链路毫秒级时间戳。
 *
 * 直接使用 android.util.Log，避免依赖 Timber（release 默认没有种树，Logger 不会输出）。
 */
object ApLat {
    private val startMs = SystemClock.elapsedRealtime()

    fun mark(stage: String, detail: String = "") {
        Log.i("AP_LAT", "+${SystemClock.elapsedRealtime() - startMs}ms $stage $detail")
    }
}
