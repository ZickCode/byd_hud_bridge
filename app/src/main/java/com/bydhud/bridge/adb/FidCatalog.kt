package com.bydhud.bridge.adb

import android.os.Build
import android.os.SystemClock
import com.bydhud.bridge.App
import com.bydhud.bridge.BuildConfig
import com.bydhud.bridge.core.Logs
import com.bydhud.bridge.core.MetricDef
import com.bydhud.bridge.core.MetricLibrary
import com.bydhud.bridge.core.Prefs
import java.util.EnumMap

enum class VehicleField(val key: String, val include: List<String>, val exclude: List<String>, val min: Float, val max: Float) {
    SPEED(
        "speed",
        listOf("CURRENT_SPEED", "SPEED_AUTO_SPEED", "VEHICLE_SPEED", "SPEED_VALUE", "SPEED"),
        listOf("AVERAGE", "MAX", "LIMIT", "TIRE", "WHEEL", "RPM", "ENGINE", "MOTOR", "GPS", "TARGET", "CRUISE", "DELTA", "PERCENT", "UNIT", "SOURCE", "WARNING"),
        0f, 300f
    ),
    GEAR(
        "gear",
        listOf("GEARBOX_AUTO_MODE_TYPE", "GEAR_STATE", "CURRENT_GEAR", "GEAR_POSITION", "SHIFT_GEAR", "GEAR"),
        listOf("TEMP", "OIL", "RATIO", "FAULT", "SENSOR_VOLT", "LIMIT", "SPEED"),
        1f, 4f
    ),
    SOC(
        "soc",
        listOf("STATISTIC_ELEC_PERCENTAGE", "ELEC_PERCENTAGE", "BATTERY_PERCENTAGE", "ELECTRIC_PERCENTAGE", "SOC"),
        listOf("12V", "AUX", "KEY", "TARGET", "MIN", "MAX", "WARNING", "SOH", "HEALTH"),
        0f, 100f
    ),
    RANGE(
        "range",
        listOf("STATISTIC_ELEC_DRIVING_RANGE", "ELEC_DRIVING_RANGE", "DRIVING_RANGE", "REMAINING_RANGE", "ESTIMATED_RANGE", "RANGE"),
        listOf("FUEL", "TOTAL", "MAX", "TARGET", "GPS", "OIL", "CHARGE"),
        0f, 1500f
    )
}

enum class Decoder(val label: String) {
    RAW("raw"), DIV10("div10"), DIV100("div100"), FLOAT_BITS("float_bits");

    fun decode(v: Int): Float = when (this) {
        RAW -> v.toFloat()
        DIV10 -> v / 10f
        DIV100 -> v / 100f
        FLOAT_BITS -> Float.fromBits(v)
    }
}

data class FidMapping(
    val iface: String,
    val device: Int,
    val fid: Int,
    val txCode: Int,
    val decoder: Decoder,
    val symbol: String = ""
)

data class FidProbeResult(
    val mappings: Map<VehicleField, FidMapping>,
    val CatalogEntries: Int,
    val summary: String
)

/**
 * FID 目录解析 + 符号匹配 + 实车批量探测 + 缓存 + 手工覆盖。
 *
 * 关键点（与 BYDMate 在同一批 DiLink 固件上验证过的做法对齐）：
 *  - 目录来自守护进程反射 `android.hardware.bydauto.BYDAutoFeatureIds` /
 *    `BYDAutoConstants`，符号形如 `Speed.SPEED_AUTO_SPEED`，设备号来自
 *    `BYDAUTO_DEVICE_*`（Speed=1013 / Statistic=1014 / Gearbox=1011）。
 *  - 同一符号出现两次且值不同的一律丢弃，超出 Int 的值丢弃。
 *  - 候选按“首选符号 → 前缀对应设备 → 变体顺序”排序后批量探测（每候选 2 次采样），
 *    绝不再把所有设备截断成 1000~1011。
 *  - 目录完全没有符号时，仍会用 BYDMate 在 Leopard 3 上验证过的常量地址兜底探测。
 */
class FidCatalog(private val client: HelperClient) {
    @Volatile
    private var lines: List<String> = emptyList()
    @Volatile
    private var symbols: Map<String, Int> = emptyMap()
    @Volatile
    private var flatSymbols: Map<String, Int> = emptyMap()
    @Volatile
    private var deviceValues: Map<String, Int> = emptyMap()
    @Volatile
    private var serviceDesc: String = ""
    @Volatile
    private var autoFound: Boolean = false
    @Volatile
    private var lastReport: List<String> = emptyList()
    @Volatile
    var lastSummary: String = "尚未解析"
        private set

    /**
     * 已解析的 FID 映射。必须是「不可变快照 + 写时复制」：
     * 采样线程每帧都会无锁读取它，旧实现用普通 EnumMap 原地 clear()/put，
     * 诊断页在后台线程触发 resolve() 时会抛 ConcurrentModificationException，
     * 而异常发生在 startLoop() 协程里，采样循环会直接死掉（HUD 永久"暂无信息"）。
     */
    @Volatile
    private var cachedMappings: Map<VehicleField, FidMapping> = emptyMap()

    // ── 扩展车辆数据（首页可勾选显示 / 全部数据列表）──
    @Volatile
    private var metricMaps: Map<String, FidMapping> = emptyMap()
    @Volatile
    private var metricNotes: Map<String, String> = emptyMap()
    @Volatile
    private var metricResolvedOnce = false
    @Volatile
    private var lastMetricAttemptMs = 0L

    /** 从固件 FID 目录解析扩展字段的真实地址并抽样验证；只识别一次，force=true 重新识别。 */
    @Synchronized
    fun resolveMetrics(force: Boolean = false): Map<String, FidMapping> {
        if (!force && metricResolvedOnce) return metricMaps
        // 全部字段都读不到时退避 30 秒，不要每 500ms 重跑一遍 32 条批量探测。
        // 旧实现 metricResolvedOnce 只有"全成功或全失败"才为 true，部分失败会一直重试。
        val now = SystemClock.elapsedRealtime()
        if (!force && metricMaps.isEmpty() && now - lastMetricAttemptMs < 30_000L) return metricMaps
        lastMetricAttemptMs = now
        dumpAll()
        val maps = LinkedHashMap<String, FidMapping>()
        val notes = HashMap<String, String>()
        if (!force) maps.putAll(metricMaps)

        val pending = ArrayList<Pair<MetricDef, FidMapping>>()
        for (def in MetricLibrary.ALL) {
            if (maps.containsKey(def.key)) continue
            var found: FidMapping? = null
            for (sym in def.symbols) {
                val fid = findSymbolFid(sym) ?: continue
                found = FidMapping(serviceDesc, def.device, fid, def.txCode, def.decoder, sym)
                break
            }
            if (found == null) {
                // 目录里找不到该符号：退回同代固件验证过的常量地址探测一次
                found = FidMapping(serviceDesc, def.device, def.fid, def.txCode, def.decoder, "const")
            }
            pending += def to found
        }

        pending.chunked(32).forEach { chunk ->
            val specs = chunk.map { AutoReadSpec(it.second.iface, it.second.device, it.second.fid, it.second.txCode) }
            val res = runCatching { client.readBatch(specs) }.getOrNull()
            if (res == null || res.size != specs.size) {
                chunk.forEach { (def, _) -> notes[def.key] = "守护进程无响应" }
                return@forEach
            }
            chunk.forEachIndexed { i, (def, m) ->
                val (st, raw) = res[i]
                if (st < 0) {
                    notes[def.key] = "读取失败(状态码 $st)"
                    return@forEachIndexed
                }
                val v = def.value(raw)
                if (!def.plausible(v)) {
                    notes[def.key] = "返回异常(${String.format("%.2f", v)})"
                    return@forEachIndexed
                }
                maps[def.key] = m
            }
        }
        metricMaps = maps
        metricNotes = notes
        // 整批都读不到时（ADB 未就绪/守护进程未起）不锁定结果，下次自动重试
        metricResolvedOnce = maps.isNotEmpty() || notes.isEmpty()
        Logs.i("Fid", "metrics resolved ${maps.size}/${MetricLibrary.ALL.size}")
        return metricMaps
    }

    fun metricNotes(): Map<String, String> = metricNotes

    fun metricMappings(): Map<String, FidMapping> = metricMaps

    /** 批量读取指定扩展字段的当前值（未识别/暂不可读的字段不出现在结果里）。 */
    fun readMetrics(keys: Collection<String>): Map<String, Float> {
        val maps = metricMaps
        val defs = keys.mapNotNull { MetricLibrary.byKey[it] }.filter { maps.containsKey(it.key) }
        if (defs.isEmpty()) return emptyMap()
        val out = HashMap<String, Float>(defs.size)
        defs.chunked(64).forEach { chunk ->
            val specs = chunk.map { d ->
                val m = maps.getValue(d.key)
                AutoReadSpec(m.iface, m.device, m.fid, m.txCode)
            }
            val res = runCatching { client.readBatch(specs) }.getOrNull() ?: return@forEach
            if (res.size != specs.size) return@forEach
            chunk.forEachIndexed { i, d ->
                val (st, raw) = res[i]
                if (st >= 0) {
                    val v = d.value(raw)
                    if (d.plausible(v)) out[d.key] = v
                }
            }
        }
        return out
    }

    private fun findSymbolFid(symbol: String): Int? {
        symbols[symbol]?.let { return it }
        val suffix = symbol.substringAfter('.')
        symbols.entries.firstOrNull { (k, _) ->
            k.equals(symbol, true) || k.endsWith(".$suffix", true) || k.substringAfterLast('.').equals(suffix, true)
        }?.let { return it.value }
        flatSymbols[suffix.uppercase()]?.let { return it }
        return null
    }

    @Synchronized
    fun dumpAll(force: Boolean = false): List<String> {
        if (!force && lines.isNotEmpty()) return lines
        val collected = ArrayList<String>(1024)
        var index = 0
        var guard = 0
        while (guard++ < 200) {
            val chunk = client.dumpFids(index, 400) ?: break
            if (chunk.lines.isEmpty()) break
            collected += chunk.lines
            if (chunk.nextIndex <= index) break
            index = chunk.nextIndex
            if (index >= chunk.total) break
        }
        if (collected.isNotEmpty()) {
            lines = collected
            parse(collected)
        }
        return lines
    }

    private fun parse(list: List<String>) {
        val sym = LinkedHashMap<String, Int>()
        val flat = LinkedHashMap<String, Int>()
        val ambiguous = HashSet<String>()
        val dev = HashMap<String, Int>()
        var desc = ""
        val meta = HashMap<String, String>()

        for (raw in list) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            val eq = line.indexOf('=')
            if (eq <= 0) continue
            val key = line.substring(0, eq).trim()
            val value = line.substring(eq + 1).trim()
            if (key.startsWith("META.")) {
                meta[key] = value
                if (key == "META.AUTOSERVICE_DESC") desc = value
                if (key == "META.AUTOSERVICE_FOUND") autoFound = value.equals("true", ignoreCase = true)
                continue
            }
            val num = parseNumber(value) ?: continue
            when {
                key.contains("BYDAUTO_DEVICE_") -> {
                    val short = key.substringAfterLast('.').removePrefix("BYDAUTO_DEVICE_")
                    if (short.isNotEmpty()) dev[short.uppercase()] = num
                }
                else -> {
                    val k = normalizeSymbol(key) ?: continue
                    if (k.contains('.')) {
                        val prev = sym[k]
                        if (prev != null && prev != num) ambiguous += k else sym[k] = num
                    } else {
                        flat[k.uppercase()] = num
                    }
                }
            }
        }
        ambiguous.forEach { sym.remove(it) }
        symbols = sym
        flatSymbols = flat
        deviceValues = dev
        serviceDesc = desc
        if (desc.isNotBlank()) Logs.i("Fid", "autoservice iface=$desc; symbols=${sym.size} flat=${flat.size} devices=${dev.size} meta=$meta")
    }

    private fun normalizeSymbol(key: String): String? {
        var k = key
        k = k.removePrefix("android.hardware.bydauto.")
        k = k.removePrefix("BYDAutoFeatureIds.")
        k = k.removePrefix("BYDAutoConstants.")
        if (k.isEmpty() || k.contains(' ')) return null
        return k
    }

    private fun parseNumber(text: String): Int? {
        val t = text.trim()
        if (t.isEmpty()) return null
        val raw: Long? = when {
            t.startsWith("0x", true) -> t.substring(2).toLongOrNull(16)
            t.startsWith("-0x", true) -> t.substring(3).toLongOrNull(16)?.let { -it }
            t.startsWith("-") -> t.toLongOrNull()
            t.all { it.isDigit() } -> t.toLongOrNull()
            else -> t.toLongOrNull(16)
        }
        val v = raw ?: return null
        if (v < Int.MIN_VALUE || v > Int.MAX_VALUE) return null
        return v.toInt()
    }

    fun resolve(): FidProbeResult {
        val prefs: Prefs = App.prefs
        dumpAll()
        // 全程只写局部 map，最后一次性发布成不可变快照（绝不原地修改 cachedMappings）
        val next = EnumMap<VehicleField, FidMapping>(VehicleField::class.java)

        val report = ArrayList<String>(8)
        report += "目录 ${lines.size} 项 · 符号 ${symbols.size + flatSymbols.size} 个 · 设备常量 ${deviceValues.size} 个"
        report += when {
            serviceDesc.isNotBlank() -> "autoservice 接口: $serviceDesc"
            autoFound -> "autoservice 接口: 服务已找到，但 interfaceDescriptor 为空"
            else -> "autoservice 接口: 未找到（守护进程 getService(\"autoservice\") 返回空）"
        }

        // 加目录内容 hash：不同车型/固件目录行数可能相同，但符号值不同
        val cachedKey = "${Build.FINGERPRINT}|${BuildConfig.VERSION_CODE}|${lines.size}|${lines.hashCode()}"
        if (cachedKey == prefs.fidCacheKey && prefs.fidCache.isNotBlank()) {
            val loaded = parseMappingBlob(prefs.fidCache, serviceDesc)
            if (loaded.size == VehicleField.entries.size) {
                next.putAll(loaded)
                cachedMappings = next.toMap()
                val summary = "缓存命中 (4/4, 目录 ${lines.size} 项)"
                lastReport = report + "使用缓存映射"
                lastSummary = summary
                return FidProbeResult(cachedMappings, lines.size, summary)
            }
        }

        val overrides = parseManual(prefs.manualFid, serviceDesc)
        if (overrides.isNotEmpty()) {
            next.putAll(overrides)
            report += "手工覆盖: " + overrides.entries.joinToString(", ") { "${it.key.key}=dev${it.value.device}:0x${it.value.fid.toUInt().toString(16)}:${it.value.txCode}:${it.value.decoder.label}" }
        }

        for (field in VehicleField.entries) {
            if (next.containsKey(field)) continue
            val candidates = buildCandidates(field)
            val (best, detail) = probeField(field, candidates)
            if (best != null) {
                next[field] = best
                val line = "${field.key}: ${best.symbol} dev=${best.device} fid=0x${best.fid.toUInt().toString(16)} tx=${best.txCode} ${best.decoder.label} $detail"
                report += line
                Logs.i("Fid", "$line")
            } else {
                val why = when {
                    symbols.isEmpty() && flatSymbols.isEmpty() -> "目录无符号（守护进程反射失败，已仅尝试默认常量）"
                    candidates.isEmpty() -> "目录中找不到匹配符号"
                    else -> "探测 ${candidates.size} 个候选均无有效读数（车辆可能未上电）"
                } + if (detail.isNotBlank()) " $detail" else ""
                report += "${field.key}: 未命中 — $why"
                Logs.w("Fid", "${field.key} 未命中：$why")
            }
        }

        val ok = next.size
        if (ok == VehicleField.entries.size) {
            prefs.fidCacheKey = cachedKey
            prefs.fidCache = toMappingBlob(next)
        }
        val summary = "FID 命中 $ok/4（目录 ${lines.size} 项）"
        lastReport = report
        lastSummary = summary
        cachedMappings = next.toMap()
        return FidProbeResult(cachedMappings, lines.size, summary)
    }

    fun reportText(): String = buildString {
        lastReport.forEach { appendLine(it) }
    }

    fun readField(field: VehicleField): Float? {
        val m = cachedMappings[field] ?: return null
        val r = client.readAuto(m.iface, m.device, m.fid, m.txCode) ?: return null
        val (status, raw) = r
        if (status < 0) return null
        val v = m.decoder.decode(raw)
        return if (plausible(field, v)) v else null
    }

    /** 直接测试四个字段当前映射的原始返回值，用于诊断页确认链路。 */
    fun readAllForDiagnostics(): String {
        val mapped = cachedMappings
        if (mapped.isEmpty()) return "当前没有可用映射，请先点「重新识别 FID」"
        val sb = StringBuilder()
        for (field in VehicleField.entries) {
            val m = mapped[field]
            if (m == null) {
                sb.appendLine("${field.key}: 未映射")
                continue
            }
            val results = runCatching {
                client.readBatch(listOf(AutoReadSpec(m.iface, m.device, m.fid, m.txCode)))
            }.getOrNull()
            val r = results?.firstOrNull()
            if (r == null) {
                sb.appendLine("${field.key}: Helper 无响应")
            } else {
                val (st, raw) = r
                val v = m.decoder.decode(raw)
                sb.appendLine("${field.key}: status=$st raw=${raw} -> ${"%.2f".format(v)}  (dev=${m.device} fid=0x${m.fid.toUInt().toString(16)} tx=${m.txCode} ${m.decoder.label})")
            }
        }
        return sb.toString().trim()
    }

    private fun buildCandidates(field: VehicleField): List<Pair<FidMapping, Int>> {
        val out = LinkedHashMap<String, Pair<FidMapping, Int>>()
        fun add(m: FidMapping, score: Int) {
            val key = "${m.device}:${m.fid}:${m.txCode}:${m.decoder.label}"
            val prev = out[key]
            if (prev == null || score > prev.second) out[key] = m to score
        }

        val variants = variantsFor(field)
        val matched = matchingSymbols(field)
        matched.forEachIndexed { idx, (name, fid) ->
            val devices = deviceCandidatesForSymbol(name, field)
            devices.forEachIndexed { dIdx, dev ->
                variants.forEachIndexed { vIdx, (tx, dec) ->
                    var score = 100 - idx * 6 - dIdx * 12 - vIdx * 2
                    // 首选符号（固件目录里真实存在的标准字段名）权重必须压过任何非首选候选：
                    // 即使车静止读数为 0，也不能被其它名字含 SPEED/GEAR 的字段抢走。
                    if (isPreferredSymbol(field, name)) score += 50
                    add(FidMapping(serviceDesc, dev, fid, tx, dec, name), score)
                }
            }
        }

        // 兜底：目录反射失败或符号不全时，用 BYDMate 在 Leopard 3 上验证过的常量地址探测
        FALLBACK[field]?.forEachIndexed { i, m ->
            add(m.copy(iface = serviceDesc), 70 - i)
        }
        return out.values.sortedByDescending { it.second }.take(150)
    }

    private fun matchingSymbols(field: VehicleField): List<Pair<String, Int>> {
        val src: Map<String, Int> = if (symbols.isNotEmpty()) symbols else flatSymbols
        if (src.isEmpty()) return emptyList()
        val rows = ArrayList<Triple<String, Int, Int>>()
        for ((name, fid) in src) {
            val up = name.uppercase()
            if (field.exclude.any { up.contains(it) }) continue
            val incIdx = field.include.indexOfFirst { up.contains(it) }
            if (incIdx < 0) continue
            val preferred = isPreferredSymbol(field, name)
            val rank = (if (preferred) 0 else 500) + incIdx * 100 + minOf(name.length, 80)
            rows += Triple(name, fid, rank)
        }
        return rows.sortedBy { it.third }.map { it.first to it.second }
    }

    private fun isPreferredSymbol(field: VehicleField, name: String): Boolean {
        val prefs = PREFERRED[field] ?: return false
        return prefs.any { name.equals(it, ignoreCase = true) || name.endsWith(".$it", ignoreCase = true) || name.equals(it.substringAfter('.'), ignoreCase = true) }
    }

    private fun deviceCandidatesForSymbol(symbol: String, field: VehicleField): List<Int> {
        val out = ArrayList<Int>(4)
        val prefix = symbol.substringBefore('.', "").uppercase()
        if (prefix.isNotEmpty()) {
            val devName = PREFIX_DEVICE[prefix] ?: prefix
            val d = deviceValues[devName] ?: DEFAULT_DEVICES[devName]
            if (d != null) out += d
        }
        val fieldDefault = DEFAULT_FIELD_DEVICE[field]
        if (fieldDefault != null) out += fieldDefault
        // 再补两个最可能的设备，避免前缀异常时完全探不到（统计/车速模块）
        out += listOf(1014, 1013)
        return out.distinct().take(4)
    }

    private fun variantsFor(field: VehicleField): List<Pair<Int, Decoder>> = when (field) {
        VehicleField.SPEED -> listOf(
            HelperProtocol.AUTO_TX_GET_FLOAT_BITS to Decoder.FLOAT_BITS,
            HelperProtocol.AUTO_TX_GET_INT to Decoder.RAW,
            HelperProtocol.AUTO_TX_GET_INT to Decoder.DIV10,
            HelperProtocol.AUTO_TX_GET_INT to Decoder.DIV100,
            HelperProtocol.AUTO_TX_GET_FLOAT_BITS to Decoder.RAW,
            HelperProtocol.AUTO_TX_GET_INT to Decoder.FLOAT_BITS
        )
        VehicleField.GEAR -> listOf(
            HelperProtocol.AUTO_TX_GET_INT to Decoder.RAW,
            HelperProtocol.AUTO_TX_GET_INT to Decoder.DIV10,
            HelperProtocol.AUTO_TX_GET_FLOAT_BITS to Decoder.FLOAT_BITS,
            HelperProtocol.AUTO_TX_GET_FLOAT_BITS to Decoder.RAW
        )
        VehicleField.SOC -> listOf(
            HelperProtocol.AUTO_TX_GET_FLOAT_BITS to Decoder.FLOAT_BITS,
            HelperProtocol.AUTO_TX_GET_INT to Decoder.RAW,
            HelperProtocol.AUTO_TX_GET_INT to Decoder.DIV10,
            HelperProtocol.AUTO_TX_GET_INT to Decoder.DIV100,
            HelperProtocol.AUTO_TX_GET_FLOAT_BITS to Decoder.RAW
        )
        VehicleField.RANGE -> listOf(
            HelperProtocol.AUTO_TX_GET_INT to Decoder.RAW,
            HelperProtocol.AUTO_TX_GET_INT to Decoder.DIV10,
            HelperProtocol.AUTO_TX_GET_INT to Decoder.DIV100,
            HelperProtocol.AUTO_TX_GET_FLOAT_BITS to Decoder.FLOAT_BITS,
            HelperProtocol.AUTO_TX_GET_FLOAT_BITS to Decoder.RAW,
            HelperProtocol.AUTO_TX_GET_INT to Decoder.FLOAT_BITS
        )
    }

    private fun probeField(field: VehicleField, cands: List<Pair<FidMapping, Int>>): Pair<FidMapping?, String> {
        if (cands.isEmpty()) return null to ""
        var best: FidMapping? = null
        var bestScore = Int.MIN_VALUE
        var bestSamples = ""
        var tried = 0
        val seenStatus = LinkedHashSet<Int>()
        var demo = ""
        for (batch in cands.chunked(12)) {
            val specs = ArrayList<AutoReadSpec>(batch.size * 2)
            batch.forEach { (m, _) ->
                repeat(2) { specs += AutoReadSpec(m.iface, m.device, m.fid, m.txCode) }
            }
            val res = client.readBatch(specs) ?: return best to "（Helper 无响应，已试 $tried 个候选）"
            if (res.size != specs.size) return best to "（Helper 返回长度异常，已试 $tried 个候选）"
            batch.forEachIndexed { i, (m, base) ->
                tried++
                val r1 = res[i * 2]
                val r2 = res[i * 2 + 1]
                seenStatus += r1.first
                seenStatus += r2.first
                if (demo.isEmpty()) {
                    demo = "dev=${m.device} fid=0x${m.fid.toUInt().toString(16)} tx=${m.txCode}: status=${r1.first}/${r2.first} raw=${r1.second}/${r2.second}"
                }
                if (r1.first < 0 || r2.first < 0) return@forEachIndexed
                val v1 = m.decoder.decode(r1.second)
                val v2 = m.decoder.decode(r2.second)
                if (!plausible(field, v1) || !plausible(field, v2)) return@forEachIndexed
                if (field == VehicleField.GEAR && (v1 != kotlin.math.floor(v1) || v1 < 1f || v1 > 4f)) return@forEachIndexed
                var score = base
                val nonzero = v1 > 0.01f || v2 > 0.01f
                if (nonzero) score += 25
                if (kotlin.math.abs(v1 - v2) <= tolerance(field)) score += 4
                if (score > bestScore) {
                    bestScore = score
                    best = m
                    bestSamples = "样本=$v1,$v2"
                }
            }
            // 首选符号 + 首选设备 + 首个变体 + 非零 + 稳定：已经足够可信，提前结束
            if (bestScore >= 142) break
        }
        if (best != null) return best to "($bestSamples)"
        val codes = seenStatus.take(6).joinToString(",")
        return null to "（已试 $tried 个；状态码=$codes；首例 $demo）"
    }

    private fun tolerance(field: VehicleField): Float = when (field) {
        VehicleField.SPEED -> 5f
        VehicleField.GEAR -> 0.5f
        VehicleField.SOC -> 1f
        VehicleField.RANGE -> 2f
    }

    private fun plausible(field: VehicleField, v: Float): Boolean {
        return v.isFinite() && v >= field.min && v <= field.max
    }

    fun dumpText(): String = lines.joinToString("\n")

    /** 直接返回不可变快照：调用方每帧调用，不能再每帧 toMap() 分配新 Map。 */
    fun mappingsOrEmpty(): Map<VehicleField, FidMapping> = cachedMappings

    companion object {
        private const val DEFAULT_IFACE = ""

        val PREFIX_DEVICE: Map<String, String> = mapOf(
            "AC" to "AC",
            "ADAS" to "ADAS",
            "BODYWORK" to "BODYWORK",
            "CHARGING" to "CHARGING",
            "DOOR" to "DOOR_LOCK",
            "ENERGY" to "ENERGY",
            "ENGINE" to "ENGINE",
            "GB" to "GB",
            "GEARBOX" to "GEARBOX",
            "INSTRUMENT" to "INSTRUMENT",
            "LIGHT" to "LIGHT",
            "OTA" to "OTA",
            "POWER" to "POWER",
            "SAFETY" to "SAFETY_BELT",
            "SENSOR" to "SENSOR",
            "SETTING" to "SETTING",
            "SPEED" to "SPEED",
            "STATISTIC" to "STATISTIC",
            "TYRE" to "TYRE",
            "WIPER" to "WIPER"
        )

        /** BYD 设备号在多数固件稳定；目录里没带 BYDAUTO_DEVICE_* 常量时兜底 */
        val DEFAULT_DEVICES: Map<String, Int> = mapOf(
            "AC" to 1000,
            "BODYWORK" to 1001,
            "ENERGY" to 1006,
            "CHARGING" to 1009,
            "GEARBOX" to 1011,
            "ENGINE" to 1012,
            "SPEED" to 1013,
            "STATISTIC" to 1014
        )

        private val DEFAULT_FIELD_DEVICE: Map<VehicleField, Int> = mapOf(
            VehicleField.SPEED to 1013,
            VehicleField.GEAR to 1011,
            VehicleField.SOC to 1014,
            VehicleField.RANGE to 1014
        )

        /** 与 BYDMate FidMap 对齐的优先符号（去掉 BYDAutoFeatureIds. 根前缀后的写法） */
        private val PREFERRED: Map<VehicleField, List<String>> = mapOf(
            VehicleField.SPEED to listOf("Speed.SPEED_AUTO_SPEED", "SPEED_AUTO_SPEED"),
            VehicleField.GEAR to listOf("Gearbox.GEARBOX_AUTO_MODE_TYPE", "GEARBOX_AUTO_MODE_TYPE"),
            VehicleField.SOC to listOf("Statistic.STATISTIC_ELEC_PERCENTAGE", "STATISTIC_ELEC_PERCENTAGE"),
            VehicleField.RANGE to listOf("Statistic.STATISTIC_ELEC_DRIVING_RANGE", "STATISTIC_ELEC_DRIVING_RANGE")
        )

        /** 目录反射完全失败时的兜底常量（Leopard 3 验证值，各固件由 clinit 计算，探测可拒绝错误项） */
        private val FALLBACK: Map<VehicleField, List<FidMapping>> = mapOf(
            VehicleField.SPEED to listOf(
                FidMapping(DEFAULT_IFACE, 1013, -1807745016, HelperProtocol.AUTO_TX_GET_FLOAT_BITS, Decoder.FLOAT_BITS, "const.Speed.SPEED_AUTO_SPEED")
            ),
            VehicleField.GEAR to listOf(
                FidMapping(DEFAULT_IFACE, 1011, 555745336, HelperProtocol.AUTO_TX_GET_INT, Decoder.RAW, "const.Gearbox.GEARBOX_AUTO_MODE_TYPE")
            ),
            VehicleField.SOC to listOf(
                FidMapping(DEFAULT_IFACE, 1014, 1246777400, HelperProtocol.AUTO_TX_GET_FLOAT_BITS, Decoder.FLOAT_BITS, "const.Statistic.STATISTIC_ELEC_PERCENTAGE")
            ),
            VehicleField.RANGE to listOf(
                FidMapping(DEFAULT_IFACE, 1014, 1246765118, HelperProtocol.AUTO_TX_GET_INT, Decoder.RAW, "const.Statistic.STATISTIC_ELEC_DRIVING_RANGE")
            )
        )

        fun parseManual(text: String, iface: String = DEFAULT_IFACE): Map<VehicleField, FidMapping> {
            if (text.isBlank()) return emptyMap()
            val map = EnumMap<VehicleField, FidMapping>(VehicleField::class.java)
            text.split(';').map { it.trim() }.filter { it.isNotEmpty() }.forEach { entry ->
                val kv = entry.split('=', limit = 2)
                if (kv.size != 2) return@forEach
                val field = VehicleField.entries.firstOrNull { it.key.equals(kv[0].trim(), true) } ?: return@forEach
                val parts = kv[1].split(':')
                if (parts.size < 3) return@forEach
                val dev = parts[0].trim().toIntOrNull() ?: return@forEach
                val fidStr = parts[1].trim()
                val fid = when {
                    fidStr.startsWith("0x", true) -> fidStr.substring(2).toLongOrNull(16)?.toInt()
                    fidStr.startsWith("-0x", true) -> fidStr.substring(3).toLongOrNull(16)?.let { -it }?.toInt()
                    fidStr.startsWith("-") -> fidStr.toIntOrNull()
                    fidStr.all { it.isDigit() } -> fidStr.toIntOrNull()
                    else -> fidStr.toLongOrNull(16)?.toInt()
                } ?: return@forEach
                val tx = parts.getOrNull(2)?.trim()?.toIntOrNull() ?: HelperProtocol.AUTO_TX_GET_INT
                val dec = parts.getOrNull(3)?.trim()?.let { s -> Decoder.entries.firstOrNull { it.label == s } } ?: Decoder.RAW
                map[field] = FidMapping(iface, dev, fid, tx, dec, "manual")
            }
            return map
        }

        fun toMappingBlob(mappings: Map<VehicleField, FidMapping>): String =
            mappings.entries.joinToString(";") { (f, m) ->
                "${f.key}=${m.device}:0x${m.fid.toUInt().toString(16)}:${m.txCode}:${m.decoder.label}"
            }

        fun parseMappingBlob(blob: String, iface: String = DEFAULT_IFACE): Map<VehicleField, FidMapping> =
            parseManual(blob, iface)
    }
}
