package com.hjst.gather.sensor;

import java.util.Locale;
import java.util.UUID;

/**
 * BLE 标准传感器协议的字节解析与换算，当前覆盖三种 Profile：
 *
 * <ul>
 *     <li><b>CSC</b>（Cycling Speed and Cadence，服务 0x1816）：测量特征 0x2A5B(notify)，
 *     帧 = [flags] + (uint32 轮圈累计 + uint16 轮圈事件时间)? + (uint16 曲柄累计 + uint16 曲柄事件时间)?，
 *     事件时间单位 1/1024s，速度/踏频靠相邻帧差值换算；</li>
 *     <li><b>HRS</b>（Heart Rate Service，服务 0x180D）：测量特征 0x2A37(notify)，
 *     帧 = [flags] + hr(uint8 或 uint16，flags bit0 决定) + (uint16 能量消耗)? + (uint16 RR 间期)*，
 *     心率是瞬时值，直接读取；</li>
 *     <li><b>CP</b>（Cycling Power Service，服务 0x1818）：测量特征 0x2A63(notify)，
 *     帧 = uint16 flags + sint16 瞬时功率 + (uint32 轮圈累计 + uint16 轮圈事件时间)?
 *     + (uint16 曲柄累计 + uint16 曲柄事件时间)? + 力矩字段?，功率是瞬时值直接读，
 *     踏频仍按曲柄相邻帧差值换算。</li>
 * </ul>
 *
 * <p><b>新增传感器类型</b>：在此补一组 16bit UUID 常量与一个 parseXxx 方法，
 * 再到 {@link SensorType} 追加枚举项即可——Manager 的识别与订阅是遍历枚举表做的，不用改。</p>
 */
public final class SensorCodec {

    /** CSC 服务的 16bit 短 UUID 与测量特征 */
    public static final int UUID16_CSC_SERVICE = 0x1816;
    public static final int UUID16_CSC_MEASUREMENT = 0x2A5B;
    /** HRS 服务的 16bit 短 UUID 与测量特征 */
    public static final int UUID16_HR_SERVICE = 0x180D;
    public static final int UUID16_HR_MEASUREMENT = 0x2A37;
    /** CP（功率）服务的 16bit 短 UUID 与测量特征 */
    public static final int UUID16_CP_SERVICE = 0x1818;
    public static final int UUID16_CP_MEASUREMENT = 0x2A63;

    /** BLE 标准基础 UUID 模板：16bit 短 UUID 展开成 128bit 用 */
    private static final String UUID_BASE = "0000%04X-0000-1000-8000-00805F9B34FB";

    /** CSC 事件时间计数频率：规范固定 1024Hz */
    private static final double EVENT_HZ = 1024.0;

    private static final char[] HEX_CHARS = "0123456789ABCDEF".toCharArray();

    private SensorCodec() {
    }

    /** 16bit 短 UUID → 完整 128bit UUID */
    public static UUID uuid16(int shortUuid) {
        return UUID.fromString(String.format(Locale.US, UUID_BASE, shortUuid));
    }

    /** UUID → 短写（00002A5B-… 只显示 2A5B），非标准基础 UUID 原样返回 */
    public static String shortUuid(UUID uuid) {
        if (uuid == null) {
            return "null";
        }
        String s = uuid.toString().toUpperCase(Locale.US);
        if (s.startsWith("0000") && s.endsWith("-0000-1000-8000-00805F9B34FB")) {
            return s.substring(4, 8);
        }
        return s;
    }

    /** 字节数组 → 空格分隔大写十六进制，便于人读 */
    public static String hex(byte[] data) {
        if (data == null || data.length == 0) {
            return "";
        }
        StringBuilder sb = new StringBuilder(data.length * 3);
        for (int i = 0; i < data.length; i++) {
            if (i > 0) {
                sb.append(' ');
            }
            sb.append(HEX_CHARS[(data[i] >> 4) & 0xF]).append(HEX_CHARS[data[i] & 0xF]);
        }
        return sb.toString();
    }

    // ==================== CSC ====================

    /**
     * 解析 CSC Measurement（0x2A5B）帧 → 原始累计计数。
     *
     * @return 帧长与 flags 声明不符时返回 null（残帧/私有格式，调用方按原文上屏）
     */
    public static SensorReading parseCsc(byte[] raw) {
        if (raw == null || raw.length < 1) {
            return null;
        }
        int flags = raw[0] & 0xFF;
        boolean hasWheel = (flags & 0x01) != 0;
        boolean hasCrank = (flags & 0x02) != 0;
        int need = 1 + (hasWheel ? 6 : 0) + (hasCrank ? 4 : 0);
        if (raw.length < need) {
            return null;
        }
        SensorReading r = new SensorReading();
        r.type = SensorType.CSC;
        r.hasWheel = hasWheel;
        r.hasCrank = hasCrank;
        r.rawHex = hex(raw);
        int off = 1;
        if (hasWheel) {
            r.wheelRevs = u32(raw, off);
            r.wheelEventTime = u16(raw, off + 4);
            off += 6;
        }
        if (hasCrank) {
            r.crankRevs = u16(raw, off);
            r.crankEventTime = u16(raw, off + 2);
        }
        return r;
    }

    /**
     * 由相邻两帧差值换算速度/踏频并回填 cur，返回本帧新增里程（米）。
     *
     * <p>三个协议细节：计数回绕按无符号模运算；首帧无 prev 只建基线；
     * <b>事件时间差为 0 是重复帧＝静置重发</b>（迈金静止时会周期重发最后一帧，
     * 计数与事件时间都不变），此时速度/踏频必须归 0 而非沿用上一帧换算值，
     * 否则列表会永远停在最后一次运动的速度上。</p>
     *
     * @param wheelCircumMm 轮周长（毫米），速度换算的唯一标定参数
     */
    public static double deriveCsc(SensorReading prev, SensorReading cur, int wheelCircumMm) {
        double distDeltaM = 0;
        double circM = wheelCircumMm / 1000.0;
        // 迈金静止时省略对应字段（flags 不带该位）：无字段＝无新事件＝该通道 0，
        // 不能留 null 让页面显示 "--"（用户静置期望看到 0）
        if (!cur.hasWheel) {
            cur.speedKmh = 0f;
        }
        if (!cur.hasCrank) {
            cur.cadenceRpm = 0f;
        }
        if (prev != null && cur.hasWheel && prev.hasWheel) {
            long dRev = (cur.wheelRevs - prev.wheelRevs) & 0xFFFFFFFFL;
            int dt = (cur.wheelEventTime - prev.wheelEventTime) & 0xFFFF;
            distDeltaM = dRev * circM;
            if (dt > 0) {
                // m/s → km/h：×3.6；dt 为 1/1024s 计数，先换算成秒
                cur.speedKmh = (float) (dRev * circM * EVENT_HZ / dt * 3.6);
            } else {
                // 重复帧：无新轮圈事件＝静止
                cur.speedKmh = 0f;
            }
        }
        if (prev != null && cur.hasCrank && prev.hasCrank) {
            int dRev = (cur.crankRevs - prev.crankRevs) & 0xFFFF;
            int dt = (cur.crankEventTime - prev.crankEventTime) & 0xFFFF;
            if (dt > 0) {
                cur.cadenceRpm = (float) (dRev * 60.0 * EVENT_HZ / dt);
            } else {
                cur.cadenceRpm = 0f;
            }
        }
        return distDeltaM;
    }

    // ==================== HRS ====================

    /**
     * 解析 Heart Rate Measurement（0x2A37）帧 → 瞬时心率。
     *
     * <p>SIG 规范 flags：bit0=心率值 uint16（否则 uint8）；bit1=接触状态（1=皮肤接触）；
     * bit2=带能量消耗字段；bit3=带 RR 间期。能量/RR 都在心率之后，本模块不用、无需跳偏移。
     * 心率 0 视为未佩戴/电极未接触（迈金丢接触时 flags bit1 清 0 且 hr 报 0），返回 null 值。</p>
     */
    public static SensorReading parseHr(byte[] raw) {
        if (raw == null || raw.length < 2) {
            return null;
        }
        int flags = raw[0] & 0xFF;
        boolean wide = (flags & 0x01) != 0;
        int need = 1 + (wide ? 2 : 1);
        if (raw.length < need) {
            return null;
        }
        SensorReading r = new SensorReading();
        r.type = SensorType.HR;
        r.rawHex = hex(raw);
        int hr = wide ? u16(raw, 1) : (raw[1] & 0xFF);
        r.hrBpm = hr > 0 ? hr : null;
        return r;
    }

    // ==================== CP（功率） ====================

    /**
     * 解析 Cycling Power Measurement（0x2A63）帧 → 瞬时功率 + 累计计数。
     *
     * <p>SIG 规范 flags（uint16 小端）：bit0=带轮圈累计，bit1=带曲柄累计，
     * bit2=带第一秒力矩，bit3=带平均力矩，bit4=带瞬时摩擦力矩，bit5~7=数据来源。
     * 紧跟 flags 的 <b>sint16 瞬时功率必带</b>（瓦，负值表示反向发力），
     * 其余字段都在功率之后按 flags 追加，故只按 bit0/bit1 跳偏移，力矩字段整段忽略。</p>
     *
     * @return 帧长与 flags 声明不符时返回 null（残帧/私有格式，调用方按原文上屏）
     */
    public static SensorReading parsePower(byte[] raw) {
        if (raw == null || raw.length < 4) {
            return null;
        }
        int flags = u16(raw, 0);
        boolean hasWheel = (flags & 0x01) != 0;
        boolean hasCrank = (flags & 0x02) != 0;
        int need = 4 + (hasWheel ? 6 : 0) + (hasCrank ? 4 : 0);
        if (raw.length < need) {
            return null;
        }
        SensorReading r = new SensorReading();
        r.type = SensorType.POWER;
        r.rawHex = hex(raw);
        // u16 取回的是无符号位模式，功率是有符号量，必须先过 short 再转 int 装进字段
        r.powerW = (int) (short) u16(raw, 2);
        r.hasWheel = hasWheel;
        r.hasCrank = hasCrank;
        int off = 4;
        if (hasWheel) {
            r.wheelRevs = u32(raw, off);
            r.wheelEventTime = u16(raw, off + 4);
            off += 6;
        }
        if (hasCrank) {
            r.crankRevs = u16(raw, off);
            r.crankEventTime = u16(raw, off + 2);
        }
        return r;
    }

    /**
     * 由 CP 帧换算踏频并回填 cur.cadenceRpm。
     *
     * <p>CP 的曲柄事件时间与 CSC 同为 1/1024s，差值口径一致；
     * 无曲柄字段＝本帧无新事件＝归 0，重复帧（事件时间差 0）同样归 0，
     * 与 {@link #deriveCsc} 保持同一套停发语义。</p>
     */
    public static void derivePower(SensorReading prev, SensorReading cur) {
        if (!cur.hasCrank) {
            cur.cadenceRpm = 0f;
            return;
        }
        if (prev != null && prev.hasCrank) {
            int dRev = (cur.crankRevs - prev.crankRevs) & 0xFFFF;
            int dt = (cur.crankEventTime - prev.crankEventTime) & 0xFFFF;
            cur.cadenceRpm = dt > 0 ? (float) (dRev * 60.0 * EVENT_HZ / dt) : 0f;
        }
    }

    /** 小端 uint16 */
    private static int u16(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    /** 小端 uint32，用 long 承载避免符号位 */
    private static long u32(byte[] b, int off) {
        return (b[off] & 0xFFL) | ((b[off + 1] & 0xFFL) << 8)
                | ((b[off + 2] & 0xFFL) << 16) | ((b[off + 3] & 0xFFL) << 24);
    }
}