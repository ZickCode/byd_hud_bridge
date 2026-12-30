package com.bydhud.bridge.core

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 轻量本地日志：写入 filesDir/logs/app.log，保留最近 512 KB，绝不因日志失败影响主流程。 */
object Logs {
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    private var logFile: File? = null
    private val lock = Any()

    fun init(context: Context) {
        runCatching {
            val dir = File(context.filesDir, "logs").apply { mkdirs() }
            logFile = File(dir, "app.log")
        }
    }

    fun d(tag: String, msg: String) = write("D", tag, msg)
    fun i(tag: String, msg: String) = write("I", tag, msg)
    fun w(tag: String, msg: String) = write("W", tag, msg)
    fun e(tag: String, msg: String, t: Throwable? = null) {
        write("E", tag, msg + (t?.let { " | ${it.javaClass.simpleName}: ${it.message}" } ?: ""))
        t?.stackTrace?.take(12)?.forEach { write("E", tag, "  at $it") }
    }

    private fun write(level: String, tag: String, msg: String) {
        runCatching {
            synchronized(lock) {
                val f = logFile ?: return
                if (f.length() > 512 * 1024) {
                    val backup = File(f.parentFile, "app.prev.log")
                    f.renameTo(backup)
                }
                f.appendText("${fmt.format(Date())} $level/$tag: $msg\n")
            }
        }
    }

    fun readTail(maxChars: Int = 6000): String = runCatching {
        val f = logFile ?: return ""
        val text = f.readText()
        if (text.length <= maxChars) text else text.takeLast(maxChars)
    }.getOrDefault("")

    /** 运行日志 + 版本/设备头信息（供一键复制反馈问题用）。 */
    fun exportForCopy(maxChars: Int = 12000): String = buildString {
        appendLine("BYD HUD Bridge v${com.bydhud.bridge.BuildConfig.VERSION_NAME} (code ${com.bydhud.bridge.BuildConfig.VERSION_CODE})")
        appendLine("Android ${android.os.Build.VERSION.RELEASE} (API ${android.os.Build.VERSION.SDK_INT}) · ${android.os.Build.MODEL}")
        appendLine("Build: ${android.os.Build.DISPLAY}")
        appendLine("---- 运行日志 ----")
        append(readTail(maxChars))
    }
}
