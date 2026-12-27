package com.hjst.gather.sensor;

import java.util.UUID;

/**
 * 已支持的 BLE 传感器类型：每项对应一个 Bluetooth SIG 标准服务。
 *
 * <p><b>本枚举就是传感器扩展点</b>。搜索页识别（广播里的服务 UUID）、连接后订阅
 * （GATT 上的服务/测量特征）都是遍历本表完成的，所以新增一种设备只要：</p>
 * <ol>
 *     <li>在此追加一行枚举，带上它的服务与测量特征 16bit UUID；</li>
 *     <li>在 {@link SensorCodec} 补一个 parseXxx 帧解析方法；</li>
 *     <li>在 {@link SensorBleManager} 的测量分发 switch 里加一个分支。</li>
 * </ol>
 *
 * <p>注意 switch 一律带 default 分支：漏加时宁可报"未支持该类型帧"，
 * 也不能默认落到 CSC 解析上——那会把功率帧解成速度踏频且不报错。</p>
 */
public enum SensorType {

    /** 速度踏频（CSC Profile，服务 0x1816）：迈金 S3+ 等双模传感器 */
    CSC("速度踏频", SensorCodec.UUID16_CSC_SERVICE, SensorCodec.UUID16_CSC_MEASUREMENT),
    /** 心率（HRS Profile，服务 0x180D）：迈金心率带等 */
    HR("心率", SensorCodec.UUID16_HR_SERVICE, SensorCodec.UUID16_HR_MEASUREMENT),
    /** 功率（CP Profile，服务 0x1818）：迈金等曲柄/踏板功率计 */
    POWER("功率", SensorCodec.UUID16_CP_SERVICE, SensorCodec.UUID16_CP_MEASUREMENT);

    public final String label;
    /** 服务的 16bit 短 UUID（0x1816 这类） */
    public final int serviceUuid16;
    /** 测量特征的 16bit 短 UUID（0x2A5B 这类） */
    public final int measUuid16;
    /**
     * 预展开的 128bit 服务 UUID。
     *
     * <p>{@link SensorCodec#uuid16} 每次都要 String.format，而广播识别要在每帧扫描回调里
     * 拿它比对；多设备并发时每秒几十帧，必须在这里算一次存下来。</p>
     */
    public final UUID serviceUuid;
    /** 预展开的 128bit 测量特征 UUID */
    public final UUID measUuid;

    SensorType(String label, int serviceUuid16, int measUuid16) {
        this.label = label;
        this.serviceUuid16 = serviceUuid16;
        this.measUuid16 = measUuid16;
        this.serviceUuid = SensorCodec.uuid16(serviceUuid16);
        this.measUuid = SensorCodec.uuid16(measUuid16);
    }
}
