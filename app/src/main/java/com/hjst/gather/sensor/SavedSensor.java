package com.hjst.gather.sensor;

/**
 * 已保存（配对过）的传感器条目，SP 持久化的最小单元。
 *
 * <p>只存身份信息不存连接状态：连接状态是运行时事实，由
 * {@link SensorBleManager} 实时维护；列表页进入时按保存列表自动重连。</p>
 */
public class SavedSensor {

    /** 大写 MAC，唯一键 */
    public String mac;
    /** 广播名（保存时刻的名字，之后设备改名以扫描到的为准） */
    public String name;
    /** 传感器类型，决定订阅哪个测量特征 */
    public SensorType type;
    /** 保存时刻（wall clock 毫秒），列表按此排序 */
    public long savedAtMs;

    public SavedSensor() {
    }

    public SavedSensor(String mac, String name, SensorType type) {
        this.mac = mac;
        this.name = name;
        this.type = type;
        this.savedAtMs = System.currentTimeMillis();
    }
}