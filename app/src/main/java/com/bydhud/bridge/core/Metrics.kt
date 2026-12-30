package com.bydhud.bridge.core

import com.bydhud.bridge.adb.Decoder
import com.bydhud.bridge.adb.HelperProtocol
import java.util.Locale

/**
 * 一项可从 autoservice 读取的车辆数据字段。
 *
 *  - [symbols]：固件 FID 目录里的符号名（按优先级），运行时从守护进程导出的目录中查找真实 fid；
 *  - [device]/[fid]：符号没在目录里找到时的兜底常量（来自同代固件验证表）；
 *  - [decoder]/[scale]/[offset]：解码方式：value = decoder.decode(raw) * scale + offset。
 */
data class MetricDef(
    val key: String,
    val label: String,
    val unit: String,
    val category: String,
    val symbols: List<String>,
    val device: Int,
    val fid: Int,
    val txCode: Int = HelperProtocol.AUTO_TX_GET_INT,
    val decoder: Decoder = Decoder.RAW,
    val scale: Float = 1f,
    val offset: Float = 0f,
    val min: Float,
    val max: Float,
    val decimals: Int = 0
) {
    fun value(raw: Int): Float = decoder.decode(raw) * scale + offset

    fun plausible(v: Float): Boolean = v.isFinite() && v >= min && v <= max

    fun format(v: Float): String = when (decimals) {
        0 -> String.format(Locale.US, "%.0f", v)
        1 -> String.format(Locale.US, "%.1f", v)
        2 -> String.format(Locale.US, "%.2f", v)
        else -> String.format(Locale.US, "%.3f", v)
    }
}

/** 全部可从 ADB / autoservice 读取的车辆信息字段库（首页勾选与「全部数据」列表共用）。 */
object MetricLibrary {
    private const val F = HelperProtocol.AUTO_TX_GET_FLOAT_BITS
    private const val I = HelperProtocol.AUTO_TX_GET_INT

    val ALL: List<MetricDef> = listOf(
        // ── 行驶 ──
        MetricDef(
            "mileage", "总里程", "km", "行驶",
            listOf("Statistic.STATISTIC_TOTAL_MILEAGE"), 1014, 1246765072,
            // 实测 raw=259031，车机显示 25903 km：该 FID 单位是 0.1 km
            I, Decoder.DIV10, 1f, 0f, 0f, 999999f
        ),
        MetricDef(
            "power", "发动机功率", "kW", "行驶",
            listOf("Engine.ENGINE_POWER"), 1012, 339738656,
            I, Decoder.RAW, 1f, 0f, 0f, 600f
        ),
        MetricDef(
            "accelPedal", "加速踏板", "%", "行驶",
            listOf("Speed.SPEED_ACCELERATOR_S"), 1013, 874512392,
            I, Decoder.RAW, 1f, 0f, 0f, 100f
        ),
        MetricDef(
            "brakePedal", "刹车踏板", "%", "行驶",
            listOf("Speed.SPEED_BRAKE_S"), 1013, 874512400,
            I, Decoder.RAW, 1f, 0f, 0f, 100f
        ),
        MetricDef(
            "powerState", "车辆电源状态", "", "行驶",
            listOf("Setting.SET_VEHICLE_STATE"), 1023, 315621408,
            I, Decoder.RAW, 1f, 0f, 0f, 20f
        ),
        // ── 电池 ──
        MetricDef(
            "batteryRemainKwh", "电池剩余电量", "kWh", "电池",
            listOf("Power.POWER_BATTERY_REMAIN_ELECTRICITY"), 1005, 882901008,
            F, Decoder.FLOAT_BITS, 1f, 0f, 0f, 200f, 2
        ),
        MetricDef(
            "soh", "电池健康度", "%", "电池",
            listOf("Statistic.STATISTIC_BATTERY_HEALTHY_INDEX"), 1014, 1145045032,
            I, Decoder.RAW, 1f, 0f, 0f, 100f
        ),
        MetricDef(
            "maxCellVoltage", "最高单体电压", "V", "电池",
            listOf("Statistic.STATISTIC_HIGHEST_BATTERY_VOLTAGE"), 1014, 1147142192,
            I, Decoder.RAW, 0.001f, 0f, 0f, 6f, 3
        ),
        MetricDef(
            "minCellVoltage", "最低单体电压", "V", "电池",
            listOf("Statistic.STATISTIC_LOWEST_BATTERY_VOLTAGE"), 1014, 1147142160,
            I, Decoder.RAW, 0.001f, 0f, 0f, 6f, 3
        ),
        MetricDef(
            "maxBatTemp", "电池最高温度", "℃", "电池",
            listOf("Statistic.STATISTIC_HIGHEST_BATTERY_TEMP"), 1014, 1148190752,
            I, Decoder.RAW, 1f, -40f, -40f, 120f
        ),
        MetricDef(
            "minBatTemp", "电池最低温度", "℃", "电池",
            listOf("Statistic.STATISTIC_LOWEST_BATTERY_TEMP"), 1014, 1148190736,
            I, Decoder.RAW, 1f, -40f, -40f, 120f
        ),
        MetricDef(
            "totalElecConsumption", "累计电耗", "kWh", "电池",
            listOf("Statistic.STATISTIC_TOTAL_ELEC_CONSUMPTION"), 1014, 1032871984,
            F, Decoder.FLOAT_BITS, 1f, 0f, 0f, 99999f, 1
        ),
        MetricDef(
            "avgElecConsumption", "百公里电耗", "kWh/100km", "电池",
            listOf("Statistic.STATISTIC_TOTAL_ELEC_CON_PHM"), 1014, 1246761008,
            F, Decoder.FLOAT_BITS, 1f, 0f, 0f, 100f, 1
        ),
        MetricDef(
            "maxChargePower", "最大充电功率", "kW", "电池",
            listOf("Statistic.STATISTIC_MAX_CHARGE_POWER_ALLOW"), 1014, 877658136,
            I, Decoder.RAW, 0.1f, 0f, 0f, 300f, 1
        ),
        // ── 电机 ──
        MetricDef(
            "motorRpmFront", "前电机转速", "rpm", "电机",
            listOf("Engine.ENGINE_FRONT_MOTOR_SPEED"), 1012, 1141899272,
            I, Decoder.RAW, 1f, 0f, 0f, 20000f
        ),
        MetricDef(
            "motorRpmRear", "后电机转速", "rpm", "电机",
            listOf("Engine.ENGINE_REAR_MOTOR_SPEED"), 1012, 621805576,
            I, Decoder.RAW, 1f, 0f, 0f, 20000f
        ),
        MetricDef(
            "motorCurrentFront", "前电机电流", "A", "电机",
            listOf("Charging.CHARGING_DRIVER_MOTOR_CURRENT"), 1009, 1186988040,
            F, Decoder.FLOAT_BITS, 1f, 0f, -500f, 500f, 1
        ),
        MetricDef(
            "motorCurrentRear", "后电机电流", "A", "电机",
            listOf("Charging.CHARGING_REAR_DRIVER_MOTOR_CURRENT"), 1009, 1186988056,
            F, Decoder.FLOAT_BITS, 1f, 0f, -500f, 500f, 1
        ),
        MetricDef(
            "motorTempFront", "前电机温度", "℃", "电机",
            listOf("Gb.GB_FRONT_MOTOR_TEMP"), 1039, 1154482192,
            I, Decoder.RAW, 1f, 0f, -40f, 200f
        ),
        MetricDef(
            "motorTempRear", "后电机温度", "℃", "电机",
            listOf("Gb.GB_TREAR_MOTOR_TEMP"), 1039, 1155530768,
            I, Decoder.RAW, 1f, 0f, -40f, 200f
        ),
        // ── 充电 ──
        MetricDef(
            "chargeGunState", "充电枪连接状态", "", "充电",
            listOf("Charging.CHARGING_GUN_CONNECT_STATE"), 1009, 876609586,
            I, Decoder.RAW, 1f, 0f, 0f, 5f
        ),
        MetricDef(
            "bmsState", "电池充电状态", "", "充电",
            listOf("Charging.CHARGING_BATTERRY_DEVICE_STATE"), 1009, 876609560,
            I, Decoder.RAW, 1f, 0f, 0f, 20f
        ),
        // ── 空调 ──
        MetricDef(
            "acPower", "空调开关状态", "", "空调",
            listOf("Ac.AC_POWER_STATE"), 1000, 1077936144,
            I, Decoder.RAW, 1f, 0f, 0f, 2f
        ),
        MetricDef(
            "acTemp", "空调设定温度", "℃", "空调",
            listOf("Ac.AC_TEMP_MAIN"), 1000, 1077936168,
            I, Decoder.RAW, 1f, 0f, -20f, 50f
        ),
        MetricDef(
            "insideTemp", "车内温度", "℃", "空调",
            listOf("Ac.AC_TEMP_INSIDE"), 1000, 1031798832,
            I, Decoder.RAW, 1f, 0f, -40f, 80f
        ),
        MetricDef(
            "exteriorTemp", "车外温度", "℃", "空调",
            listOf("Ac.AC_TEMP_OUT"), 1000, 1077936184,
            I, Decoder.RAW, 1f, 0f, -40f, 80f
        ),
        MetricDef(
            "fanLevel", "空调风量", "档", "空调",
            listOf("Ac.AC_WIND_LEVEL"), 1000, 1077936156,
            I, Decoder.RAW, 1f, 0f, 0f, 8f
        ),
        // ── 车身 ──
        MetricDef(
            "doorFL", "左前门状态", "", "车身",
            listOf("Bodywork.BODYWORK_LEFT_HAND_FRONT_DOOR"), 1001, 692060168,
            I, Decoder.RAW, 1f, 0f, 0f, 5f
        ),
        MetricDef(
            "doorFR", "右前门状态", "", "车身",
            listOf("Bodywork.BODYWORK_RIGHT_HAND_FRONT_DOOR"), 1001, 692060170,
            I, Decoder.RAW, 1f, 0f, 0f, 5f
        ),
        MetricDef(
            "doorRL", "左后门状态", "", "车身",
            listOf("Bodywork.BODYWORK_LEFT_HAND_REAR_DOOR"), 1001, 692060172,
            I, Decoder.RAW, 1f, 0f, 0f, 5f
        ),
        MetricDef(
            "doorRR", "右后门状态", "", "车身",
            listOf("Bodywork.BODYWORK_RIGHT_HAND_REAR_DOOR"), 1001, 692060174,
            I, Decoder.RAW, 1f, 0f, 0f, 5f
        ),
        MetricDef(
            "hood", "引擎盖状态", "", "车身",
            listOf("Bodywork.BODYWORK_HOOD"), 1001, 692060188,
            I, Decoder.RAW, 1f, 0f, 0f, 5f
        ),
        MetricDef(
            "trunk", "后备箱状态", "", "车身",
            listOf("Bodywork.BODYWORK_BACKDOOR_CURRENT_POSITION"), 1001, 1074790416,
            I, Decoder.RAW, 1f, 0f, 0f, 5f
        ),
        MetricDef(
            "sunroof", "天窗开度", "%", "车身",
            listOf("Bodywork.BODYWORK_MOON_ROOF_OPEN_PERCENT"), 1001, 1101004808,
            I, Decoder.RAW, 1f, 0f, 0f, 100f
        ),
        MetricDef(
            "windowFL", "左前车窗", "%", "车身",
            listOf("Bodywork.BODYWORK_WINDOW_LEFT_FRONT_PERCENT"), 1001, 947912728,
            I, Decoder.RAW, 1f, 0f, 0f, 100f
        ),
        MetricDef(
            "windowFR", "右前车窗", "%", "车身",
            listOf("Bodywork.BODYWORK_WINDOW_RIGHT_FRONT_PERCENT"), 1001, 1267728400,
            I, Decoder.RAW, 1f, 0f, 0f, 100f
        ),
        // ── 轮胎 ──
        MetricDef(
            "tirePressFL", "左前胎压", "kPa", "轮胎",
            listOf("Tyre.TYRE_PRESSURE_VALUE_LEFT_FRONT", "Instrument.INSTRUMENT_2IN1_LF_TYRE_PRESSURE"), 1016, -1728052956,
            I, Decoder.RAW, 1f, 0f, 50f, 450f
        ),
        MetricDef(
            "tirePressFR", "右前胎压", "kPa", "轮胎",
            listOf("Tyre.TYRE_PRESSURE_VALUE_RIGHT_FRONT", "Instrument.INSTRUMENT_2IN1_RF_TYRE_PRESSURE"), 1016, -1728052952,
            I, Decoder.RAW, 1f, 0f, 50f, 450f
        ),
        MetricDef(
            "tirePressRL", "左后胎压", "kPa", "轮胎",
            listOf("Tyre.TYRE_PRESSURE_VALUE_LEFT_REAR", "Instrument.INSTRUMENT_2IN1_LB_TYRE_PRESSURE"), 1016, -1728052948,
            I, Decoder.RAW, 1f, 0f, 50f, 450f
        ),
        MetricDef(
            "tirePressRR", "右后胎压", "kPa", "轮胎",
            listOf("Tyre.TYRE_PRESSURE_VALUE_RIGHT_REAR", "Instrument.INSTRUMENT_2IN1_RB_TYRE_PRESSURE"), 1016, -1728052944,
            I, Decoder.RAW, 1f, 0f, 50f, 450f
        ),
        MetricDef(
            "tireTempFL", "左前胎温", "℃", "轮胎",
            listOf("Instrument.INSTRUMENT_2IN1_LF_TYRE_TEMPERATURE"), 1007, 1246797848,
            I, Decoder.RAW, 1f, 0f, -40f, 100f
        ),
        MetricDef(
            "tireTempFR", "右前胎温", "℃", "轮胎",
            listOf("Instrument.INSTRUMENT_2IN1_RF_TYRE_TEMPERATURE"), 1007, 1246797860,
            I, Decoder.RAW, 1f, 0f, -40f, 100f
        ),
        // ── 灯光 / 安全 ──
        MetricDef(
            "lowBeam", "近光灯", "", "灯光",
            listOf("Light.LIGHT_LOW_BEAM_LIGHT"), 1004, 950009866,
            I, Decoder.RAW, 1f, 0f, 0f, 2f
        ),
        MetricDef(
            "highBeam", "远光灯", "", "灯光",
            listOf("Light.LIGHT_HIGH_BEAM_LIGHT"), 1004, 950009868,
            I, Decoder.RAW, 1f, 0f, 0f, 2f
        ),
        MetricDef(
            "turnSignal", "转向灯", "", "灯光",
            listOf("Light.LIGHT_TURN_SIGNAL_LIGHT"), 1004, 950009900,
            I, Decoder.RAW, 1f, 0f, 0f, 8f
        ),
        MetricDef(
            "seatbeltDriver", "主驾安全带", "", "安全",
            listOf("Instrument.INSTRUMENT_DD_MAIN_SAFETYBELT_STATE"), 1007, 692060184,
            I, Decoder.RAW, 1f, 0f, 0f, 3f
        )
    )

    val byKey: Map<String, MetricDef> = ALL.associateBy { it.key }

    val categories: List<String> = ALL.map { it.category }.distinct()

    fun parseSelection(csv: String): List<String> =
        csv.split(',').map { it.trim() }.filter { it.isNotEmpty() && byKey.containsKey(it) }.distinct()
}
