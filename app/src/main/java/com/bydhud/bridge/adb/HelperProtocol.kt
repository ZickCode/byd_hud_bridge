package com.bydhud.bridge.adb

/** App 与 shell 守护进程之间的固定交易码协议（只追加，不修改已有编号）。 */
object HelperProtocol {
    /**
     * 守护进程名（同时作为 --nice-name 与 ServiceManager 服务名）。
     * 带版本后缀：旧版本残留在 ServiceManager 里的同名 Binder 不会再阻塞新进程注册，
     * 新版 App 也能靠 VERSION 判断出"这是旧 daemon"并主动清理。
     *
     * v1.8.3 起升到 v4：v3 的守护进程行为不同（常驻广播、无空闲退出），
     * 必须强制换新，否则 App 会一直连在旧 daemon 上。
     */
    const val SERVICE_NAME = "bydhud_helper_v5"
    const val VERSION = 5
    const val BROADCAST_ACTION = "com.bydhud.bridge.HELPER_BINDER"
    const val AUTOSERVICE_NAME = "autoservice"
    const val DAEMON_LOG = "/data/local/tmp/bydhud_helper_v5.log"
    const val DAEMON_LOCK = "/data/local/tmp/bydhud_helper_v5.lock"

    /** 守护进程看门狗用：App 包名与前台服务全名 */
    const val APP_PACKAGE = "com.bydhud.bridge"
    const val APP_SERVICE = "com.bydhud.bridge.service.TelemetryService"

    const val TX_PING = 1          // reply: version:Int
    const val TX_DUMP_FIDS = 2     // data: startIndex:Int, maxLines:Int ; reply: total:Int, next:Int, lines:String
    const val TX_READ_INT = 3      // data: iface:String, device:Int, fid:Int ; reply: status:Int, value:Int (autoservice tx=5)
    const val TX_READ_FLOAT = 4    // 同上，使用 autoservice tx=7（浮点按位传输）
    const val TX_READ_BATCH = 5    // data: count:Int, [iface, device, fid, txCode]* ; reply: count:Int, [status, value]*

    const val AUTO_TX_GET_INT = 5
    const val AUTO_TX_GET_FLOAT_BITS = 7
}
