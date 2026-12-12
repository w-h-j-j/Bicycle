package com.hjst.gather.wifi;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.net.wifi.ScanResult;
import android.net.wifi.SupplicantState;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.Looper;

import androidx.core.content.ContextCompat;

import com.elvishew.xlog.XLog;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * WiFi 扫描能力层：缓存快照 + 真实扫描两段式交付。
 * <p>
 * scan(cb) 先立即回调一次缓存快照（scanFinished=false，页面可先渲染不留白），
 * 再后台 startScan；收到 SCAN_RESULTS_AVAILABLE 广播或超时后回调真实结果（scanFinished=true）。
 * Android 9+ 对 startScan 有节流（2 分钟 4 次），被节流时 startScan 返回 false，
 * 此时直接以缓存快照作为终态交付，避免页面永远停在「扫描中」。
 * <p>
 * 所有回调统一切回主线程；广播注册带 RECEIVER_NOT_EXPORTED（targetSdk 34 要求）。
 */
public class WifiScanner {

    private static final String TAG = "WifiScanner";

    /** 扫描广播等待上限：超时则以当前缓存作为终态，不让转圈无限转 */
    private static final long SCAN_TIMEOUT_MS = 6000L;

    public interface ScanCallback {
        /**
         * @param scanFinished false=缓存快照（后续还有真实结果）；true=本次扫描终态
         */
        void onResult(List<WifiNetworkItem> items, boolean scanFinished);
    }

    private final Context appContext;
    private final WifiManager wifiManager;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "wifi-scanner");
        t.setDaemon(true);
        return t;
    });

    private ScanCallback pendingCallback;
    private List<WifiNetworkItem> lastItems = new ArrayList<>();
    private BroadcastReceiver scanReceiver;

    private final Runnable scanTimeout = new Runnable() {
        @Override
        public void run() {
            XLog.w(TAG + "   扫描广播超时，以缓存快照作为终态交付");
            deliver(buildItems(), true);
        }
    };

    public WifiScanner(Context context) {
        this.appContext = context.getApplicationContext();
        this.wifiManager = (WifiManager) appContext.getSystemService(Context.WIFI_SERVICE);
    }

    // ==================== 对外能力 ====================

    /** 两段式扫描：先缓存快照，再真实扫描结果 */
    public void scan(ScanCallback callback) {
        cancelPendingScan();
        pendingCallback = callback;
        // 第一段：立即渲染缓存，页面不留白
        mainHandler.post(() -> callback.onResult(buildItems(), false));
        ioExecutor.execute(() -> {
            final boolean started = tryStartScan();
            mainHandler.post(() -> {
                if (pendingCallback != callback) {
                    return; // 已被更新的扫描取代
                }
                if (!started) {
                    XLog.w(TAG + "   startScan 被节流/失败，直接交付缓存快照");
                    deliver(buildItems(), true);
                    return;
                }
                registerScanReceiver();
                mainHandler.postDelayed(scanTimeout, SCAN_TIMEOUT_MS);
            });
        });
    }

    /** 只读缓存快照（不触发 startScan），用于系统扫描广播到达时的被动刷新 */
    public void snapshot(ScanCallback callback) {
        mainHandler.post(() -> callback.onResult(buildItems(), true));
    }

    /** 当前已连接 SSID；未连接/WiFi 关闭/尝试关联中返回 null。
     *  错密码尝试期间 WifiInfo.getSSID() 会短暂变成目标网络（实测误报「已连接」卡片），
     *  故只有链路 DetailedState.CONNECTED 才认 SSID；尝试检测请用 getRawSsid() */
    public String getCurrentSsid() {
        if (queryWifiState() != NetworkInfo.DetailedState.CONNECTED) {
            return null;
        }
        return getRawSsid();
    }

    /** WifiInfo 原始 SSID（尝试期间可能是目标网络但并未连上）：仅供 Watcher 标记「尝试过」，UI 禁用 */
    public String getRawSsid() {
        WifiInfo info = wifiManager.getConnectionInfo();
        if (info == null) {
            return null;
        }
        String ssid = stripQuotes(info.getSSID());
        // Android 12+ 未连接时可能返回 "" 或 "<unknown ssid>"，一律视为未连接；
        // 不依赖 SupplicantState（高版本可能恒为 INVALID，上一版的坑）
        if (ssid == null || ssid.isEmpty() || "<unknown ssid>".equals(ssid)) {
            return null;
        }
        return ssid;
    }

    public boolean isConnectedTo(String ssid) {
        return ssid != null && ssid.equals(getCurrentSsid());
    }

    /** 当前 supplicant 状态（Watcher 种子用；高版本可能恒为 INVALID，仅作握手阶段排除依据） */
    public SupplicantState currentSupplicantState() {
        WifiInfo info = wifiManager.getConnectionInfo();
        return info != null ? info.getSupplicantState() : SupplicantState.DISCONNECTED;
    }

    /** 从最近一次扫描快照中查指定 SSID 的条目（详情弹窗用）；未扫到返回 null */
    public WifiNetworkItem findItem(String ssid) {
        if (ssid == null) {
            return null;
        }
        for (WifiNetworkItem item : lastItems) {
            if (ssid.equals(item.ssid)) {
                return item;
            }
        }
        return null;
    }

    public boolean isWifiEnabled() {
        return wifiManager.isWifiEnabled();
    }

    /** 页面销毁：取消未完成扫描、停线程 */
    public void release() {
        cancelPendingScan();
        ioExecutor.shutdownNow();
    }

    // ==================== 内部实现 ====================

    /** WiFi 链路详细状态：「真正连上」的唯一依据（SupplicantState 高版本不可靠） */
    @SuppressWarnings("deprecation")
    private NetworkInfo.DetailedState queryWifiState() {
        ConnectivityManager cm = (ConnectivityManager) appContext
                .getSystemService(Context.CONNECTIVITY_SERVICE);
        NetworkInfo ni = cm.getNetworkInfo(ConnectivityManager.TYPE_WIFI);
        return ni != null ? ni.getDetailedState() : NetworkInfo.DetailedState.DISCONNECTED;
    }

    /** startScan 包装：缺权限/节流返回 false，避免 lambda 捕获非 final 变量 */
    private boolean tryStartScan() {
        try {
            return wifiManager.startScan();
        } catch (SecurityException e) {
            XLog.e(TAG + "   startScan 缺权限：" + e.getMessage());
            return false;
        }
    }

    private void registerScanReceiver() {
        scanReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (WifiManager.SCAN_RESULTS_AVAILABLE_ACTION.equals(intent.getAction())) {
                    deliver(buildItems(), true);
                }
            }
        };
        IntentFilter filter = new IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION);
        ContextCompat.registerReceiver(appContext, scanReceiver, filter,
                ContextCompat.RECEIVER_NOT_EXPORTED);
    }

    /** 交付终态：注销广播、撤超时、清 pending，回调一次 */
    private void deliver(List<WifiNetworkItem> items, boolean finished) {
        unregisterScanReceiver();
        mainHandler.removeCallbacks(scanTimeout);
        ScanCallback cb = pendingCallback;
        pendingCallback = null;
        lastItems = items;
        if (cb != null) {
            cb.onResult(items, finished);
        }
    }

    /** 新扫描取代旧扫描：把旧回调以缓存终态结清，避免调用方悬空等待 */
    private void cancelPendingScan() {
        if (pendingCallback != null) {
            ScanCallback old = pendingCallback;
            pendingCallback = null;
            unregisterScanReceiver();
            mainHandler.removeCallbacks(scanTimeout);
            old.onResult(lastItems, true);
        } else {
            unregisterScanReceiver();
            mainHandler.removeCallbacks(scanTimeout);
        }
    }

    private void unregisterScanReceiver() {
        if (scanReceiver != null) {
            try {
                appContext.unregisterReceiver(scanReceiver);
            } catch (IllegalArgumentException e) {
                // 未注册即注销：忽略
            }
            scanReceiver = null;
        }
    }

    /** 扫描结果 → 模型：按 SSID 去重保留最强信号，已连接置顶，其余按信号降序 */
    private List<WifiNetworkItem> buildItems() {
        List<ScanResult> results;
        try {
            results = wifiManager.getScanResults();
        } catch (SecurityException e) {
            XLog.e(TAG + "   getScanResults 缺权限：" + e.getMessage());
            results = null;
        }
        Map<String, WifiNetworkItem> best = new HashMap<>();
        String currentSsid = getCurrentSsid();
        if (results != null) {
            for (ScanResult sr : results) {
                String ssid = stripQuotes(sr.SSID);
                if (ssid == null || ssid.isEmpty()) {
                    continue; // 隐藏网络不展示
                }
                int bars = wifiManager.calculateSignalLevel(sr.level, 5);
                WifiNetworkItem exist = best.get(ssid);
                if (exist != null && exist.rssi >= sr.level) {
                    continue;
                }
                best.put(ssid, new WifiNetworkItem(ssid, sr.BSSID, sr.level, bars,
                        parseSecurity(sr.capabilities), sr.capabilities,
                        ssid.equals(currentSsid)));
            }
        }
        List<WifiNetworkItem> items = new ArrayList<>(best.values());
        Collections.sort(items, new Comparator<WifiNetworkItem>() {
            @Override
            public int compare(WifiNetworkItem a, WifiNetworkItem b) {
                if (a.connected != b.connected) {
                    return a.connected ? -1 : 1;
                }
                return Integer.compare(b.rssi, a.rssi);
            }
        });
        lastItems = items;
        return items;
    }

    // ==================== 静态工具 ====================

    /** 去掉系统返回 SSID 两侧的双引号 */
    public static String stripQuotes(String ssid) {
        if (ssid == null) {
            return null;
        }
        if (ssid.length() >= 2 && ssid.startsWith("\"") && ssid.endsWith("\"")) {
            return ssid.substring(1, ssid.length() - 1);
        }
        return ssid;
    }

    /** capabilities → 加密类型；EAP 优先判定（企业网常同时带 WPA2 字样） */
    public static SecurityType parseSecurity(String capabilities) {
        if (capabilities == null) {
            return SecurityType.OPEN;
        }
        if (capabilities.contains("EAP")) {
            return SecurityType.ENTERPRISE;
        }
        if (capabilities.contains("SAE") || capabilities.contains("WPA3")) {
            return SecurityType.WPA3_SAE;
        }
        if (capabilities.contains("WPA") || capabilities.contains("RSN")) {
            return SecurityType.WPA2_PSK;
        }
        if (capabilities.contains("WEP")) {
            return SecurityType.WEP;
        }
        return SecurityType.OPEN;
    }
}