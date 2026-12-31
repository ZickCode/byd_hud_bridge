package com.bydhud.bridge.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import android.app.AlertDialog
import com.bydhud.bridge.App
import com.bydhud.bridge.adb.AdbRecovery
import com.bydhud.bridge.core.Logs
import com.bydhud.bridge.service.TelemetryService
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 诊断与初始化页：实机信息、ADB 恢复、FID 导出/手工覆盖、日志与预授权命令。 */
class DiagnosticsDialog(private val context: Context) {
    private var dialog: AlertDialog? = null

    /** 诊断页所有阻塞 Binder/文件操作共用一个后台线程；关闭弹窗时释放，避免每次点击泄漏一个线程。 */
    private val executor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "diag-action").apply { isDaemon = true }
    }

    fun show() {
        val svc = TelemetryService.instance
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.dp(context, 16f), Ui.dp(context, 10f), Ui.dp(context, 16f), Ui.dp(context, 10f))
        }

        root.addView(Ui.text(context, "设备信息", 15f, Ui.ACCENT, true))
        root.addView(Ui.text(context, "应用: BYD HUD Bridge v${com.bydhud.bridge.BuildConfig.VERSION_NAME} (${com.bydhud.bridge.BuildConfig.VERSION_CODE})", 13f, Ui.TEXT, true))
        root.addView(Ui.text(context, "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · ${Build.MODEL}", 13f))
        root.addView(Ui.text(context, "Build: ${Build.DISPLAY}", 12f, Ui.MUTED))
        root.addView(Ui.text(context, "Fingerprint: ${Build.FINGERPRINT}", 11f, Ui.MUTED))
        root.addView(Ui.text(context, "ADB: ${AdbRecovery.statusText()} · ${svc?.adbClient?.host ?: App.prefs.adbHost}:${svc?.adbClient?.port ?: App.prefs.adbPort}", 12f, Ui.MUTED))
        root.addView(Ui.text(context, "蓝牙: ${svc?.btLink?.diagnostic() ?: "服务未就绪"}", 11f, Ui.MUTED))
        root.addView(Ui.text(context, "ADB 公钥指纹(MD5): ${runCatching { svc?.adbClient?.keyFingerprint() }.getOrNull().orEmpty().ifBlank { "-" }}", 11f, Ui.MUTED))

        val statusView = Ui.text(context, "", 13f, Ui.MUTED)
        root.addView(statusView)

        val row1 = Ui.linear(context, false, android.view.Gravity.CENTER_VERTICAL)
        Ui.addSpaced(row1, Ui.button(context, "尝试恢复 ADB", accent = true) {
            val restoreMsg = AdbRecovery.tryRestore(force = true)
            statusView.text = "$restoreMsg；正在主动检测 ADB 授权..."
            executor.execute {
                val found = runCatching { svc?.adbClient?.autoDetectEndpoint() }.getOrNull() == true
                val diag = runCatching { svc?.adbClient?.diagnose() }.getOrNull() ?: "服务未就绪"
                Handler(Looper.getMainLooper()).post {
                    val cli = svc?.adbClient
                    val portHint = if (found && cli != null) "已自动定位 adbd 地址 ${cli.host}:${cli.port}\n" else ""
                    statusView.text = "$portHint$diag\n$restoreMsg"
                    if (diag.contains("未收到授权") || diag.contains("已投递公钥")) {
                        Toast.makeText(context, "请留意车机屏幕「允许调试」弹窗，勾「始终允许」并点允许", Toast.LENGTH_LONG).show()
                        runCatching { dialog?.dismiss() }
                    }
                }
            }
        }, 8f)
        Ui.addSpaced(row1, Ui.button(context, "导出 FID 目录") {
            statusView.text = "正在导出..."
            executor.execute {
                var text = runCatching { svc?.fidCatalog?.dumpAll(force = true)?.joinToString("\n") }.getOrNull()
                if (text.isNullOrBlank() && svc != null) {
                    // 守护进程尚未拉起时先确保启动再导出
                    runCatching { kotlinx.coroutines.runBlocking { svc.helperBootstrap.ensure(context) } }
                    text = runCatching { svc.fidCatalog.dumpAll(force = true).joinToString("\n") }.getOrNull()
                }
                val result = if (text.isNullOrBlank()) {
                    "导出失败：请先确认 ADB 在线且守护进程已启动"
                } else {
                    val name = "byd_fid_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".txt"
                    val body = "model=${Build.MODEL}\nbuild=${Build.DISPLAY}\nrelease=${Build.VERSION.RELEASE}\n\n$text"
                    exportText(context, name, body) + "（${text.lines().size} 项）"
                }
                Handler(Looper.getMainLooper()).post { statusView.text = result }
            }
        }, 8f)
        root.addView(row1)

        val rowFid = Ui.linear(context, false, android.view.Gravity.CENTER_VERTICAL)
        Ui.addSpaced(rowFid, Ui.button(context, "重新识别 FID", accent = true) {
            statusView.text = "正在重新识别 FID（批量探测，约 1~3 秒）..."
            executor.execute {
                var report = "服务未就绪"
                val cat = svc?.fidCatalog
                if (svc != null && cat != null) {
                    val helperOk = runCatching {
                        kotlinx.coroutines.runBlocking { svc.helperBootstrap.ensure(context) }
                    }.getOrNull() == true
                    report = if (!helperOk) {
                        "守护进程未启动，请确认 ADB 已授权后再试。\n${svc.helperBootstrap.daemonLog().takeLast(600)}"
                    } else {
                        App.prefs.fidCacheKey = ""
                        val r = runCatching { cat.resolve() }.getOrNull()
                        val head = r?.summary ?: "解析异常"
                        val readCheck = runCatching { cat.readAllForDiagnostics() }.getOrNull() ?: ""
                        val daemonTail = svc.helperBootstrap.daemonLog().takeLast(1500)
                        "$head\n\n实时读取校验:\n$readCheck\n\n识别报告:\n${cat.reportText()}\n\n守护进程日志(尾部):\n$daemonTail"
                    }
                }
                Handler(Looper.getMainLooper()).post {
                    statusView.text = report.lineSequence().take(2).joinToString("\n")
                    showText("FID 识别报告", report)
                }
            }
        }, 8f)
        Ui.addSpaced(rowFid, Ui.button(context, "测试读取") {
            statusView.text = "正在读取当前映射..."
            executor.execute {
                val txt = runCatching { svc?.fidCatalog?.readAllForDiagnostics() }.getOrNull() ?: "服务未就绪"
                Handler(Looper.getMainLooper()).post {
                    statusView.text = txt.lineSequence().take(2).joinToString(" · ")
                    showText("当前 FID 实时读取", txt)
                }
            }
        }, 8f)
        root.addView(rowFid)

        root.addView(Ui.text(
            context,
            "ADB 未授权处理：点「尝试恢复 ADB」会自动关闭本窗口并主动触发授权握手，" +
                "请立刻盯住车机屏幕的「允许调试」弹窗，勾选「始终允许」并点允许（8~18 秒内完成）；" +
                "若始终不弹窗，先在开发者选项点「撤销调试授权」或关闭再重新打开「无线调试」，再点本按钮。",
            11f, Ui.WARN
        ).apply { setPadding(0, Ui.dp(context, 4f), 0, 0) })

        val row2 = Ui.linear(context, false, android.view.Gravity.CENTER_VERTICAL)
        Ui.addSpaced(row2, Ui.button(context, "全部车辆数据") { SettingsDialog(context).show() }, 8f)
        Ui.addSpaced(row2, Ui.button(context, "守护进程日志") {
            statusView.text = "正在读取 Helper 日志..."
            executor.execute {
                val txt = runCatching { svc?.helperBootstrap?.daemonLog() }.getOrNull() ?: ""
                Handler(Looper.getMainLooper()).post { showText("Helper 日志", txt) }
            }
        }, 8f)
        Ui.addSpaced(row2, Ui.button(context, "运行日志") {
            showText("运行日志", Logs.exportForCopy())
        }, 8f)
        Ui.addSpaced(row2, Ui.button(context, "寻找 ADB 地址") {
            statusView.text = "正在扫描 ::1 / 127.0.0.1 / 局域网地址..."
            executor.execute {
                val found = runCatching { svc?.adbClient?.autoDetectEndpoint() }.getOrNull() == true
                val cli = svc?.adbClient
                Handler(Looper.getMainLooper()).post {
                    statusView.text = if (found && cli != null) {
                        "已找到 adbd 地址 ${cli.host}:${cli.port}，请回主界面留意「允许调试」弹窗并点允许"
                    } else {
                        "未找到 adbd 地址，请确认无线 ADB 已开启并保持车机联网"
                    }
                }
            }
        }, 8f)
        root.addView(row2)

        val row3 = Ui.linear(context, false, android.view.Gravity.CENTER_VERTICAL)
        val localCmd = "pm grant ${context.packageName} ${Manifest.permission.WRITE_SECURE_SETTINGS}"
        Ui.addSpaced(row3, Ui.button(context, "复制车机本地命令", accent = true) {
            copy(context, localCmd)
        }, 8f)
        Ui.addSpaced(row3, Ui.button(context, "复制电脑端命令") {
            copy(context, "adb shell $localCmd")
        }, 8f)
        Ui.addSpaced(row3, Ui.button(context, "复制诊断命令") {
            copy(context, "id; settings get global adb_enabled; settings get global adb_wifi_enabled; cat /proc/net/tcp | grep 15B3; cat /data/misc/adb/adb_keys 2>/dev/null | wc -l")
        }, 8f)
        root.addView(row3)
        root.addView(Ui.text(
            context,
            "车机本地命令（无 adb 前缀）→ 粘贴到车机无线调试/终端工具执行；\n" +
                "电脑端命令（带 adb 前缀）→ 在电脑连接车机 Wi-Fi 后执行，不能在车机上运行（车机没有 adb 程序）。\n" +
                "验证：上方 ADB 状态行显示 WRITE_SECURE_SETTINGS=已授予 即成功。\n" +
                "复制诊断命令 → 粘贴到车机无线调试工具执行，把输出发我即可定位端口/授权状态（15B3 即 5555 端口）。",
            11f, Ui.MUTED
        ).apply { setPadding(0, Ui.dp(context, 4f), 0, 0) })

        root.addView(Ui.text(context, "", 6f))
        root.addView(Ui.text(context, "手工 FID 覆盖（自动探测失败时填写）", 14f, Ui.TEXT, true))
        root.addView(Ui.text(
            context,
            "格式：speed=设备号:FID:交易码:解码器;gear=...;soc=...;range=...（只需填未命中的字段，其余保持自动）\n" +
                "交易码 5=读整数, 7=读浮点位；解码器 raw/div10/div100/float_bits；FID 写十进制或 0x 十六进制均可\n" +
                "已知符号：speed=Speed.SPEED_AUTO_SPEED (1013/7/float_bits)；gear=Gearbox.GEARBOX_AUTO_MODE_TYPE (1011/5/raw)\n" +
                "soc=Statistic.STATISTIC_ELEC_PERCENTAGE (1014/7/float_bits)；range=Statistic.STATISTIC_ELEC_DRIVING_RANGE (1014/5/raw)\n" +
                "例：speed=1013:-1807745016:7:float_bits;soc=1014:1246777400:7:float_bits\n" +
                "先点「重新识别 FID」看识别报告，再到 Download 里的目录文件按符号名查 FID 数值",
            11f, Ui.MUTED
        ))
        val edit = Ui.edit(context, "留空表示全自动探测", App.prefs.manualFid)
        root.addView(edit)
        root.addView(Ui.button(context, "保存覆盖并重启服务") {
            App.prefs.manualFid = edit.text.toString().trim()
            App.prefs.fidCacheKey = ""
            svc?.stopSelf()
            Handler(Looper.getMainLooper()).postDelayed({
                TelemetryService.start(context)
                Toast.makeText(context, "已保存并重启采样服务", Toast.LENGTH_SHORT).show()
            }, 350)
        })

        dialog = Ui.showDialog(AlertDialog.Builder(context, com.bydhud.bridge.core.ThemeManager.dialogTheme())
            .setTitle("诊断与车机初始化 · v${com.bydhud.bridge.BuildConfig.VERSION_NAME}")
            .setView(ScrollView(context).apply { addView(root) })
            .setPositiveButton("关闭", null))
        dialog?.setOnDismissListener { executor.shutdown() }
    }

    /**
     * 导出文本：优先写 Download（Android 10+ 用 MediaStore，不需要存储权限），
     * 失败时退回应用外部私有目录（任何系统都不需要权限）。
     * 旧实现直接 File 写 public Download：minSdk 28 下 Android 9 需要 WRITE_SECURE_SETTINGS
     * 之外的 WRITE_EXTERNAL_STORAGE（未声明，必然失败），Android 11+ 也不保证成功。
     */
    private fun exportText(ctx: Context, name: String, body: String): String = try {
        if (Build.VERSION.SDK_INT >= 29) {
            val values = android.content.ContentValues().apply {
                put(android.provider.MediaStore.Downloads.DISPLAY_NAME, name)
                put(android.provider.MediaStore.Downloads.MIME_TYPE, "text/plain")
                put(android.provider.MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            }
            val uri = ctx.contentResolver.insert(
                android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values
            ) ?: throw java.io.IOException("MediaStore insert 返回空")
            ctx.contentResolver.openOutputStream(uri)?.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                ?: throw java.io.IOException("openOutputStream 返回空")
            "已导出到 Download/$name"
        } else {
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            dir.mkdirs()
            File(dir, name).writeText(body)
            "已导出到 Download/$name"
        }
    } catch (e: Exception) {
        runCatching {
            val dir = ctx.getExternalFilesDir(null) ?: ctx.filesDir
            dir.mkdirs()
            File(dir, name).writeText(body)
        }.onFailure { Logs.w("Diag", "export fallback failed: ${it.message}") }
        "已导出到应用目录/$name（Download 写入失败：${e.javaClass.simpleName}）"
    }

    private fun copy(ctx: Context, cmd: String) {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("cmd", cmd))
        Toast.makeText(ctx, "已复制：$cmd", Toast.LENGTH_LONG).show()
    }

    private fun showText(title: String, content: String) {
        val body = content.ifBlank { "（空）" }
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.dp(context, 12f), Ui.dp(context, 8f), Ui.dp(context, 12f), Ui.dp(context, 8f))
        }
        box.addView(Ui.text(context, body, 11f, Ui.MUTED))
        val copyText = buildString {
            if (body.contains("BYD HUD Bridge v").not()) {
                appendLine("BYD HUD Bridge v${com.bydhud.bridge.BuildConfig.VERSION_NAME} (${com.bydhud.bridge.BuildConfig.VERSION_CODE})")
                appendLine("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · ${Build.MODEL}")
                appendLine("")
            }
            append(body)
        }
        Ui.showDialog(AlertDialog.Builder(context, com.bydhud.bridge.core.ThemeManager.dialogTheme())
            .setTitle("$title · v${com.bydhud.bridge.BuildConfig.VERSION_NAME}")
            .setView(ScrollView(context).apply { addView(box) })
            .setPositiveButton("复制全部") { _, _ ->
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText(title, copyText))
                Toast.makeText(
                    context,
                    "已复制 $title（${copyText.lines().size} 行），可直接粘贴发送",
                    Toast.LENGTH_LONG
                ).show()
            }
            .setNegativeButton("关闭", null))
    }
}
