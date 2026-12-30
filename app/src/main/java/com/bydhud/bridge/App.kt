package com.bydhud.bridge

import android.app.Application
import android.content.Context
import com.bydhud.bridge.core.Logs
import com.bydhud.bridge.core.Prefs

class App : Application() {
    private var previousHandler: Thread.UncaughtExceptionHandler? = null

    override fun onCreate() {
        super.onCreate()
        Logs.init(this)
        instance = this
        prefs = Prefs(this)

        // 全局异常兜底：只负责把堆栈写进本地日志，然后交还系统默认处理器。
        // 旧实现吞掉异常让进程"带病继续跑"，而 postDelayed 里的 startService 在
        // Android 8+ 后台会被系统直接拒绝，所谓"自愈"其实从未生效。
        // 对 HUD 这种安全相关应用，崩溃后由 START_STICKY 重启，比静默错误状态更安全。
        previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching { Logs.e("CrashGuard", "uncaught on ${thread.name}", throwable) }
            previousHandler?.uncaughtException(thread, throwable)
                ?: run {
                    android.os.Process.killProcess(android.os.Process.myPid())
                    kotlin.system.exitProcess(10)
                }
        }
    }

    companion object {
        lateinit var instance: App
            private set
        lateinit var prefs: Prefs
            private set

        fun context(): Context = instance.applicationContext
    }
}
