package com.bydhud.bridge.core

import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 高频 AppState -> 固定间隔渲染。
 *
 * 采样循环以 10~100Hz 更新 StateFlow，直接 collect 会让主线程每秒被唤醒几十次、
 * 车速数字每帧 invalidate，车机 GPU/CPU 白烧；直接用 sample() 又会丢掉最后一个值
 * （车速停住时界面可能不更新）。这里做"节流 + 始终渲染最新值"。
 */
fun CoroutineScope.collectStateThrottled(
    intervalMs: Long = 250L,
    render: (AppState) -> Unit
): Job = launch {
    var lastRenderAt = 0L
    RuntimeState.state.collect {
        val now = SystemClock.elapsedRealtime()
        val wait = intervalMs - (now - lastRenderAt)
        if (wait > 0) delay(wait)
        lastRenderAt = SystemClock.elapsedRealtime()
        render(RuntimeState.state.value)
    }
}
