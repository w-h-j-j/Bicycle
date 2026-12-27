package com.hjst.gather.utils;

/**
 * 心率区间计算：三种区间类型（最大心率 %HRmax / 储备心率 Karvonen / 乳酸阈 %LTHR）的
 * bpm 换算、区间百分比与范围文案、默认上限，集中一处，供 FragmentHrZone 与后续业务复用。
 *
 * <p>换算口径（已与「恢复默认数据」后设计稿逐值核对）：
 * <ul>
 *   <li>%HRmax：bpm = round(HRmax × p%)</li>
 *   <li>Karvonen：bpm = round(HRrest + (HRmax − HRrest) × p%)，心率储备 HRR = HRmax − HRrest</li>
 *   <li>%LTHR：bpm = round(LTHR × p%)</li>
 * </ul>
 *
 * <p>6 个区间共用 5 个「上限百分比」u[0..4]：区间 0 为「&lt;u0」、区间 1..4 为「u(i-1)+1 .. u(i)」、
 * 区间 5 为「&gt;u4」；范围下界取「上一上限对应 bpm + 1」。输入越界时只做数值上下调换、不钳制，
 * 与码表展示一致（例如把 Z4 上限改到 140%，有氧区间即变 134−266、乳酸阈区变 267−171）。
 */
public final class HrZoneCalculator {

    private HrZoneCalculator() {
    }

    public static final int TYPE_MAX = 0;
    public static final int TYPE_HRR = 1;
    public static final int TYPE_LTHR = 2;

    /** 基准心率默认值 */
    public static final int DEF_MAX_HR = 190;
    public static final int DEF_REST_HR = 60;
    public static final int DEF_LTHR = 160;

    /** 每种类型 5 个区间上限的默认百分比（按类型索引取，返回引用勿改） */
    public static final int[][] DEFAULT_UPPER = {
            {50, 60, 70, 80, 90},     // %HRmax
            {59, 74, 84, 88, 95},     // %HRR（Karvonen）
            {80, 90, 95, 102, 106},   // %LTHR
    };

    /** 每种类型 6 个区间名称（储备与乳酸阈同名） */
    public static final String[][] ZONE_NAMES = {
            {"恢复区间", "热身区间", "燃脂区间", "有氧区间", "乳酸阈区", "无氧区间"},
            {"积极恢复区", "有氧耐力区", "有氧动力区", "乳酸阈区", "速度耐力区", "无氧动力区"},
            {"积极恢复区", "有氧耐力区", "有氧动力区", "乳酸阈区", "速度耐力区", "无氧动力区"},
    };

    /** Zn 上限输入框的单位后缀 */
    public static final String[] UNIT = {"% Max HR", "% HRR", "% LTHR"};

    /** 三种类型的中文名（供资料页副标题等回显） */
    public static final String[] TYPE_NAMES = {"最大心率区间", "储备心率区间", "乳酸阈心率区间"};

    /** 区间个数固定 6 */
    public static final int ZONE_COUNT = 6;

    /** 单个上限百分比 → 目标 bpm */
    public static int bpm(int type, int maxHr, int restHr, int lthr, int pct) {
        double v;
        switch (type) {
            case TYPE_HRR:
                v = restHr + (maxHr - restHr) * pct / 100.0;
                break;
            case TYPE_LTHR:
                v = lthr * pct / 100.0;
                break;
            default: // TYPE_MAX
                v = maxHr * pct / 100.0;
        }
        return (int) Math.round(v);
    }

    /** 区间百分比副标：区间 0「(<u0%)」、区间 5「(>u4%)」、其余「(u(i-1)%−u(i)%)」 */
    public static String pctLabel(int[] upper, int zone) {
        if (zone == 0) return "(<" + upper[0] + "%)";
        if (zone == ZONE_COUNT - 1) return "(>" + upper[upper.length - 1] + "%)";
        return "(" + upper[zone - 1] + "%−" + upper[zone] + "%)";
    }

    /** 区间范围值：区间 0「<b(u0)」、区间 5「>b(u4)」、其余「b(u(i-1))+1 − b(u(i))」 */
    public static String rangeLabel(int type, int maxHr, int restHr, int lthr, int[] upper, int zone) {
        if (zone == 0) return "<" + bpm(type, maxHr, restHr, lthr, upper[0]);
        if (zone == ZONE_COUNT - 1) return ">" + bpm(type, maxHr, restHr, lthr, upper[upper.length - 1]);
        int lo = bpm(type, maxHr, restHr, lthr, upper[zone - 1]) + 1;
        int hi = bpm(type, maxHr, restHr, lthr, upper[zone]);
        return lo + "−" + hi;
    }

    /** 弹窗底部基准信息行 */
    public static String baseInfo(int type, int maxHr, int restHr, int lthr) {
        switch (type) {
            case TYPE_HRR:
                return "HRR: " + (maxHr - restHr) + " bpm (" + maxHr + " − " + restHr + ")";
            case TYPE_LTHR:
                return "LTHR: " + lthr + " bpm";
            default: // TYPE_MAX
                return "Max HR: " + maxHr + " bpm";
        }
    }

    /** 某类型默认上限的副本（避免调用方改到常量表） */
    public static int[] defaultUpper(int type) {
        return DEFAULT_UPPER[type].clone();
    }
}
