package com.hjst.gather.wifi;

/**
 * 周边网络不可变模型：一次扫描快照中的一条记录。
 * 注意：「连接中」是瞬态 UI 状态，存在 Adapter 里而非本模型，
 * 否则扫描刷新重建模型时会把等待态抹掉（上一版的坑）。
 */
public class WifiNetworkItem {

    public final String ssid;
    public final String bssid;
    public final int rssi;
    /** 信号格数 0~4，由 WifiManager.calculateSignalLevel(rssi, 5) 得出 */
    public final int bars;
    public final SecurityType security;
    /** 原始 capabilities，便于排查加密归类问题 */
    public final String capabilities;
    /** 是否为当前已连接网络（扫描时按 SSID 判定） */
    public final boolean connected;

    public WifiNetworkItem(String ssid, String bssid, int rssi, int bars,
                           SecurityType security, String capabilities, boolean connected) {
        this.ssid = ssid;
        this.bssid = bssid;
        this.rssi = rssi;
        this.bars = bars;
        this.security = security;
        this.capabilities = capabilities;
        this.connected = connected;
    }
}