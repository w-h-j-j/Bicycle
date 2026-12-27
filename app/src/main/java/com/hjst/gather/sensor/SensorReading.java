package com.hjst.gather.sensor;

import java.util.Locale;

/**
 * 一帧传感器测量数据的解析结果，按 {@link #type} 区分有效字段。
 *
 * <p>CSC 帧携带累计计数（轮圈/曲柄转数 + 1/1024s 事件时间），速度/踏频由相邻两帧
 * 差值换算（{@link SensorCodec#deriveCsc}）；HR 帧直接携带瞬时 bpm；
 * CP 帧携带瞬时功率，曲柄字段与 CSC 同口径，踏频仍按差值换算。
 * 页面停发归零、列表实时值都依赖 {@link #timestampMs}。</p>
 */
public class SensorReading {

    public SensorType type;

    // ---- CSC 字段 ----
    public boolean hasWheel;
    public boolean hasCrank;
    /** 累计轮圈转数（uint32 无符号） */
    public long wheelRevs;
    /** 轮圈事件时间，1/1024s（uint16） */
    public int wheelEventTime;
    /** 累计曲柄转数（uint16） */
    public int crankRevs;
    /** 曲柄事件时间，1/1024s（uint16） */
    public int crankEventTime;
    /** 换算速度 km/h，首帧/无轮圈数据时为 null */
    public Float speedKmh;
    /** 换算踏频 rpm，首帧/无曲柄数据时为 null */
    public Float cadenceRpm;
    /** 本链路累计里程（米） */
    public double distanceM;

    // ---- HR 字段 ----
    /** 瞬时心率 bpm */
    public Integer hrBpm;

    // ---- CP 字段 ----
    /** 瞬时功率瓦（可为负，表示反向发力） */
    public Integer powerW;

    /** 收到本帧的本机时刻（elapsedRealtime 毫秒） */
    public long timestampMs;
    /** 原始帧十六进制，日志核对协议用 */
    public String rawHex;

    /** 一行摘要：日志用。按 type 分发，default 不落到任何已知格式上 */
    public String summary() {
        if (type == null) {
            return "未知类型帧";
        }
        switch (type) {
            case HR:
                return "心率 " + (hrBpm == null ? "--" : hrBpm) + " bpm";
            case POWER:
                StringBuilder pw = new StringBuilder();
                pw.append("功率 ").append(powerW == null ? "--" : powerW).append(" W");
                if (cadenceRpm != null) {
                    pw.append(String.format(Locale.US, "  踏频 %.0f rpm", cadenceRpm));
                }
                return pw.toString();
            case CSC:
                return cscSummary();
            default:
                return "未支持的类型 " + type.name();
        }
    }

    private String cscSummary() {
        StringBuilder sb = new StringBuilder();
        if (speedKmh != null) {
            sb.append(String.format(Locale.US, "速度 %.1f km/h", speedKmh));
        }
        if (cadenceRpm != null) {
            if (sb.length() > 0) {
                sb.append("  ");
            }
            sb.append(String.format(Locale.US, "踏频 %.0f rpm", cadenceRpm));
        }
        if (sb.length() == 0) {
            sb.append("（本帧无增量）");
        }
        sb.append(String.format(Locale.US, "  里程 %.1f m", distanceM));
        return sb.toString();
    }

    /** 列表行实时值文案：各类型显示自己的主值；无数据返回占位 */
    public String liveText() {
        if (type == null) {
            return "--";
        }
        switch (type) {
            case HR:
                return hrBpm == null ? "-- bpm" : hrBpm + " bpm";
            case POWER:
                String cad = cadenceRpm == null ? "--" : String.format(Locale.US, "%.0f", cadenceRpm);
                return (powerW == null ? "--" : powerW) + " W · " + cad + " rpm";
            case CSC:
                String speed = speedKmh == null ? "--" : String.format(Locale.US, "%.1f", speedKmh);
                String crank = cadenceRpm == null ? "--" : String.format(Locale.US, "%.0f", cadenceRpm);
                return speed + " km/h · " + crank + " rpm";
            default:
                return "--";
        }
    }

    /** 该类型链路断开/读数停发时的占位文案（静置归 0 还是归 -- 因类型而异） */
    public static String idleText(SensorType type) {
        if (type == null) {
            return "--";
        }
        switch (type) {
            case HR:
                return "-- bpm";
            case POWER:
                return "0 W · 0 rpm";
            case CSC:
            default:
                return "0.0 km/h · 0 rpm";
        }
    }
}