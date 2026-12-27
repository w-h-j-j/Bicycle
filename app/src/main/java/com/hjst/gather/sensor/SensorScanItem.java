package com.hjst.gather.sensor;

/**
 * 搜索页扫描列表里的一台 BLE 设备条目。
 *
 * <p>{@link #type} 由广播里的服务 UUID 按 {@link SensorType} 表识别（0x1816→CSC、
 * 0x180D→HR、0x1818→功率），识别不出类型的设备不进搜索列表。
 * 新增传感器类型只需在 {@link SensorType} 追加一行，本页无需改动。</p>
 */
public class SensorScanItem {

    /** 大写 MAC 地址，唯一键 */
    public String address;
    /** 广播名（取到过一次就保留） */
    public String name;
    /** 识别出的传感器类型，null 表示广播里没有已知服务 UUID */
    public SensorType type;
    /** 最近一次广播信号强度 dBm */
    public int rssi;
    /** 是否可连接 */
    public boolean connectable;
    /** 最近一次见到广播的时刻（elapsedRealtime 毫秒） */
    public long lastSeenMs;
    /** 累计收到的广播帧数 */
    public int seenCount;

    public String title() {
        return name == null || name.isEmpty() ? "未命名设备" : name;
    }

    public String rssiText() {
        return rssi + " dBm";
    }

    /** 行内元信息：类型 + 广播计数 + 可连接性 */
    public String metaText() {
        StringBuilder sb = new StringBuilder();
        if (type != null) {
            sb.append(type.label).append(" · ");
        }
        sb.append("广播 ").append(seenCount).append(" 帧");
        sb.append(connectable ? " · 可连接" : " · 仅广播");
        return sb.toString();
    }
}