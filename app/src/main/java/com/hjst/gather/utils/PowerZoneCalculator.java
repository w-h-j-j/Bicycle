package com.hjst.gather.utils;

/**
 * 功率区间计算：基于功能阈值功率 FTP 的 7 区间（Coggan / TrainingPeaks 惯例）。
 *
 * <p>换算口径：watt = round(FTP × p%)。7 个区间共用 6 个「上限百分比」u[0..5]：
 * 区间 0 为「&lt;u0」、区间 1..5 为「上一上限 watt + 1 .. 本上限 watt」、区间 6 为「&gt;u5」。
 * 输入越界只做数值上下调换、不钳制（与心率区间页一致，便于用户看到自己的输入效果）。
 *
 * <p>默认上限（%FTP）：56 / 76 / 91 / 106 / 121 / 150，对应恢复 / 耐力 / 节奏 / 乳酸阈 / VO2max / 无氧 / 神经肌肉。
 */
public final class PowerZoneCalculator {

    private PowerZoneCalculator() {
    }

    public static final int DEF_FTP = 250;

    /** 6 个区间上限的默认百分比（%FTP） */
    public static final int[] DEFAULT_UPPER = {56, 76, 91, 106, 121, 150};

    /** 7 个区间名称 */
    public static final String[] ZONE_NAMES = {
            "恢复区间", "耐力区间", "节奏区间", "乳酸阈区间", "VO2max 区间", "无氧区间", "神经肌肉区间",
    };

    /** Zn 上限输入框的单位后缀 */
    public static final String UNIT = "% FTP";

    /** 区间个数固定 7 */
    public static final int ZONE_COUNT = 7;

    /** 单个上限百分比 → 目标瓦特 */
    public static int watt(int ftp, int pct) {
        return (int) Math.round(ftp * pct / 100.0);
    }

    /** 区间百分比副标：区间 0「(<u0%)」、区间 6「(>u5%)」、其余「(u(i-1)%−u(i)%)」 */
    public static String pctLabel(int[] upper, int zone) {
        if (zone == 0) return "(<" + upper[0] + "%)";
        if (zone == ZONE_COUNT - 1) return "(>" + upper[upper.length - 1] + "%)";
        return "(" + upper[zone - 1] + "%−" + upper[zone] + "%)";
    }

    /** 区间范围值：区间 0「<w(u0)」、区间 6「>w(u5)」、其余「w(u(i-1))+1 − w(u(i))」 */
    public static String rangeLabel(int ftp, int[] upper, int zone) {
        if (zone == 0) return "<" + watt(ftp, upper[0]);
        if (zone == ZONE_COUNT - 1) return ">" + watt(ftp, upper[upper.length - 1]);
        int lo = watt(ftp, upper[zone - 1]) + 1;
        int hi = watt(ftp, upper[zone]);
        return lo + "−" + hi;
    }

    /** 弹窗底部基准信息行 */
    public static String baseInfo(int ftp) {
        return "FTP: " + ftp + " W";
    }

    public static int[] defaultUpper() {
        return DEFAULT_UPPER.clone();
    }
}
