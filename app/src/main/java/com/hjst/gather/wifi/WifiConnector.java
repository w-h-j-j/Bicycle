package com.hjst.gather.wifi;

import android.annotation.SuppressLint;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiManager;
import android.net.wifi.WifiNetworkSuggestion;
import android.os.Build;
import android.provider.Settings;

import androidx.annotation.RequiresApi;

import com.elvishew.xlog.XLog;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * WiFi 连接提交能力层：按系统版本分流。
 * <p>
 * API ≤ 28：WifiConfiguration + addNetwork + enableNetwork + reconnect（legacy 路径）。
 * API ≥ 29：WifiNetworkSuggestion + addNetworkSuggestions（系统托管路径，
 * 是否真正切换由系统决定，故提交成功≠连接成功，终态交给 WifiConnectWatcher 判定）。
 * <p>
 * 坑点规避（上一版实测编译纠正）：
 * · WifiConfiguration 字段为复数 allowedAuthAlgorithms/allowedPairwiseCiphers/allowedGroupCiphers；
 * · WEP 密钥走 wepKeys[0] + wepTxKeyIndex，组密码用 WEP40/WEP104；
 * · Suggestion 无 setIsPersistent；setBSSID 只收 MacAddress，这里按 SSID 提交不锁 BSSID；
 * · Suggestion Builder 无 setWepKey：Q+ 的 WEP 网络无法走 suggestion，直接引导系统设置；
 * · WPA3 仅 API 30+ 有 setWpa3Passphrase，API 29 回退 setWpa2Passphrase。
 * <p>
 * submit 内部含 binder 调用，调用方须在后台线程执行（主线程直接调有 ANR 风险）。
 */
public class WifiConnector {

    private static final String TAG = "WifiConnector";

    /** 已提交的 suggestion 缓存：断开时按同一对象 remove，保证 equals 匹配 */
    private static final Map<String, WifiNetworkSuggestion> ADDED_SUGGESTIONS = new HashMap<>();

    /** 提交结果：submitted 仅代表系统受理，不代表已连上 */
    public static class Result {
        public final boolean submitted;
        public final String message;
        /** 需要引导用户去系统设置完成（企业网/系统拒绝等本模块无法闭环的场景） */
        public final boolean needSystemPanel;

        private Result(boolean submitted, String message, boolean needSystemPanel) {
            this.submitted = submitted;
            this.message = message;
            this.needSystemPanel = needSystemPanel;
        }

        public static Result ok() {
            return new Result(true, null, false);
        }

        public static Result fail(String message) {
            return new Result(false, message, false);
        }

        public static Result toSystem(String message) {
            return new Result(false, message, true);
        }
    }

    /** 提交连接请求（后台线程调用） */
    public static Result submit(Context context, String ssid, String password, SecurityType type) {
        WifiManager wm = (WifiManager) context.getApplicationContext()
                .getSystemService(Context.WIFI_SERVICE);
        if (!wm.isWifiEnabled()) {
            return Result.fail("WiFi 未开启，请先开启 WiFi");
        }
        if (type == SecurityType.ENTERPRISE) {
            return Result.toSystem("企业网(802.1X)请到系统设置连接");
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // Suggestion API 无 WEP 密钥接口（Builder 无 setWepKey），WEP 只能走系统设置
            if (type == SecurityType.WEP) {
                return Result.toSystem("WEP 网络请到系统设置连接");
            }
            return submitSuggestion(wm, ssid, password, type);
        }
        return submitLegacy(wm, ssid, password, type);
    }

    /** 断开当前连接：legacy 直接 disconnect；Q+ 额外移除对应 suggestion 触发系统断开 */
    public static void disconnect(Context context, String ssid) {
        WifiManager wm = (WifiManager) context.getApplicationContext()
                .getSystemService(Context.WIFI_SERVICE);
        try {
            wm.disconnect();
        } catch (SecurityException e) {
            XLog.e(TAG + "   disconnect 缺权限：" + e.getMessage());
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiNetworkSuggestion added;
            synchronized (ADDED_SUGGESTIONS) {
                added = ADDED_SUGGESTIONS.remove(ssid);
            }
            if (added != null) {
                wm.removeNetworkSuggestions(Collections.singletonList(added));
            }
        }
    }

    /** 拉起系统 WiFi 面板/设置页（Android 10+ 普通应用无法直接开关 WiFi 时的兜底） */
    public static void openSystemWifiSettings(Context context) {
        Intent intent;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            intent = new Intent(Settings.Panel.ACTION_WIFI);
        } else {
            intent = new Intent(Settings.ACTION_WIFI_SETTINGS);
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            context.startActivity(intent);
        } catch (ActivityNotFoundException e) {
            XLog.w(TAG + "   WiFi 面板不可用，回退系统 WiFi 设置页");
            Intent fallback = new Intent(Settings.ACTION_WIFI_SETTINGS);
            fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(fallback);
        }
    }

    /** 真开关仅 API ≤ 28 有效；高版本返回 false 由调用方走系统面板兜底 */
    public static boolean toggleWifi(WifiManager wm, boolean enable) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return false;
        }
        return wm.setWifiEnabled(enable);
    }

    // ==================== legacy 路径（API ≤ 28） ====================

    @SuppressLint("MissingPermission")
    private static Result submitLegacy(WifiManager wm, String ssid, String password, SecurityType type) {
        WifiConfiguration config = new WifiConfiguration();
        config.SSID = "\"" + ssid + "\"";
        config.allowedAuthAlgorithms.clear();
        config.allowedGroupCiphers.clear();
        config.allowedKeyManagement.clear();
        config.allowedPairwiseCiphers.clear();
        config.allowedProtocols.clear();

        switch (type) {
            case OPEN:
                config.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE);
                break;
            case WEP:
                config.wepKeys[0] = "\"" + password + "\"";
                config.wepTxKeyIndex = 0;
                config.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE);
                config.allowedAuthAlgorithms.set(WifiConfiguration.AuthAlgorithm.OPEN);
                config.allowedAuthAlgorithms.set(WifiConfiguration.AuthAlgorithm.SHARED);
                config.allowedGroupCiphers.set(WifiConfiguration.GroupCipher.WEP40);
                config.allowedGroupCiphers.set(WifiConfiguration.GroupCipher.WEP104);
                config.allowedPairwiseCiphers.set(WifiConfiguration.PairwiseCipher.TKIP);
                config.allowedPairwiseCiphers.set(WifiConfiguration.PairwiseCipher.CCMP);
                break;
            default:
                // WPA/WPA2-PSK 与 WPA3-SAE 在 legacy 路径统一按 WPA_PSK 提交
                config.preSharedKey = "\"" + password + "\"";
                config.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK);
                config.allowedAuthAlgorithms.set(WifiConfiguration.AuthAlgorithm.OPEN);
                config.allowedPairwiseCiphers.set(WifiConfiguration.PairwiseCipher.TKIP);
                config.allowedPairwiseCiphers.set(WifiConfiguration.PairwiseCipher.CCMP);
                config.allowedGroupCiphers.set(WifiConfiguration.GroupCipher.TKIP);
                config.allowedGroupCiphers.set(WifiConfiguration.GroupCipher.CCMP);
                break;
        }

        // 先移除同 SSID 旧配置，避免 addNetwork 因重复返回 -1
        List<WifiConfiguration> configured = wm.getConfiguredNetworks();
        if (configured != null) {
            for (WifiConfiguration c : configured) {
                if (ssid.equals(WifiScanner.stripQuotes(c.SSID))) {
                    wm.removeNetwork(c.networkId);
                }
            }
        }
        int netId = wm.addNetwork(config);
        if (netId == -1) {
            return Result.toSystem("系统拒绝保存该网络配置");
        }
        wm.disconnect();
        boolean enabled = wm.enableNetwork(netId, true);
        wm.reconnect();
        if (!enabled) {
            return Result.toSystem("系统拒绝启用该网络");
        }
        return Result.ok();
    }

    // ==================== suggestion 路径（API ≥ 29） ====================

    @RequiresApi(Build.VERSION_CODES.Q)
    private static Result submitSuggestion(WifiManager wm, String ssid, String password, SecurityType type) {
        WifiNetworkSuggestion.Builder builder = new WifiNetworkSuggestion.Builder()
                .setSsid(ssid)
                .setIsAppInteractionRequired(true);
        switch (type) {
            case OPEN:
                break;
            case WPA3_SAE:
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    builder.setWpa3Passphrase(password);
                } else {
                    // API 29 无 WPA3 接口，回退 WPA2 passphrase 由系统协商
                    builder.setWpa2Passphrase(password);
                }
                break;
            default:
                builder.setWpa2Passphrase(password);
                break;
        }
        WifiNetworkSuggestion suggestion = builder.build();
        List<WifiNetworkSuggestion> list = Collections.singletonList(suggestion);
        // 先 remove 再 add：重复 add 同一 suggestion 会返回 STATUS_NETWORK_SUGGESTIONS_ERROR_ADD_DUPLICATE
        wm.removeNetworkSuggestions(list);
        int status = wm.addNetworkSuggestions(list);
        if (status != WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS) {
            return Result.toSystem("系统拒绝该网络建议(code=" + status + ")");
        }
        synchronized (ADDED_SUGGESTIONS) {
            ADDED_SUGGESTIONS.put(ssid, suggestion);
        }
        return Result.ok();
    }
}