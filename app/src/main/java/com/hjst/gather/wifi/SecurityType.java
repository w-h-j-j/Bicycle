package com.hjst.gather.wifi;

/**
 * 扫描结果 capabilities 字符串归类出的加密类型。
 * 支持范围：开放网 + WEP + WPA/WPA2-PSK + WPA3-SAE；
 * 802.1X 企业网不在本模块支持范围（supported()=false），页面直接引导去系统设置。
 */
public enum SecurityType {

    OPEN("开放网络"),
    WEP("WEP"),
    WPA2_PSK("WPA/WPA2-PSK"),
    WPA3_SAE("WPA3-SAE"),
    ENTERPRISE("802.1X 企业网");

    private final String label;

    SecurityType(String label) {
        this.label = label;
    }

    /** 弹窗/列表展示用中文标签 */
    public String label() {
        return label;
    }

    /** 是否需要输入密码 */
    public boolean needPassword() {
        return this != OPEN;
    }

    /** 本模块是否支持直接连接 */
    public boolean supported() {
        return this != ENTERPRISE;
    }
}