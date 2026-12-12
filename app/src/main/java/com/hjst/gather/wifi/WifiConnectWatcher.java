package com.hjst.gather.wifi;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.net.wifi.SupplicantState;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.Looper;

import androidx.core.content.ContextCompat;

import com.elvishew.xlog.XLog;

/**
 * 连接终态判定器：提交成功后 watch(ssid)，三种终态回调其一。
 * <p>
 * 判定原则（上一版踩坑总结）：
 * · 成功不能只认 SSID：错密码尝试期间 WifiInfo.getSSID() 会短暂变成目标网络（实测误报「已连接」），
 *   故成功 = SSID 相等 + WiFi 链路 DetailedState.CONNECTED + 不在握手阶段 + 连续两次轮询稳定；
 * · 尝试过目标（原始 SSID 曾等于目标）且链路断开过，之后系统回落到其它已连接网络 → 判认证失败（密码错），不等超时；
 * · 认证失败靠 sawAuthAttempt 上升沿 + supplicant error=1 区分「密码错」与「普通断开」，
 *   避免用户没输错密码也被报失败；
 * · SUPPLICANT_ERROR_AUTHENTICATION_FAILED 在 SDK 中是 @hide，这里用本地常量 1；
 * · SupplicantState 无 BLOCKED/INTERNAL_FAILURE 枚举，分支用 if/else 不写 switch 兜底枚举。
 * <p>
 * 轮询 800ms + 25s 超时兜底：suggestion 路径系统可能静默不切换，超时引导去系统设置。
 */
public class WifiConnectWatcher {

    private static final String TAG = "WifiConnectWatcher";

    private static final long CONNECT_TIMEOUT_MS = 25_000L;
    private static final long POLL_INTERVAL_MS = 800L;

    /** WifiManager.SUPPLICANT_ERROR_AUTHENTICATION_FAILED（SDK @hide，本地常量） */
    private static final int SUPPLICANT_ERROR_AUTH_FAILED = 1;

    public interface Listener {
        void onConnected(String ssid);

        void onAuthFailed(String ssid);

        void onTimeout(String ssid);
    }

    private final Context appContext;
    private final WifiScanner scanner;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private String targetSsid;
    private Listener listener;
    private boolean finished = true;
    private boolean sawAuthAttempt;
    private long deadline;
    private BroadcastReceiver receiver;

    /** WiFi 链路详细状态：CONNECTED 才允许报成功，排除「尝试中 SSID 已变但未连上」的误报窗口 */
    private NetworkInfo.DetailedState wifiState = NetworkInfo.DetailedState.DISCONNECTED;
    private SupplicantState supplicantState = SupplicantState.DISCONNECTED;
    /** 连续命中成功条件的轮询次数，≥2 才报成功（防瞬态竞态） */
    private int stableHits;
    /** 尝试期间原始 SSID 曾等于目标：用于识别「被拒后回落」 */
    private boolean sawTargetSsid;
    /** 观察期间链路曾离开 CONNECTED：回落判定前提，排除「还没断开就误判失败」 */
    private boolean sawLinkDrop;
    /** 广播里 CONNECTED 那一刻的 SSID：链路真正归属的网络，堵死「SSID 已变但链路仍属旧网络」竞态 */
    private String connectedSsid;

    private final Runnable poll = new Runnable() {
        @Override
        public void run() {
            if (finished) {
                return;
            }
            String cur = scanner.getCurrentSsid();
            boolean ssidOk = targetSsid != null && targetSsid.equals(cur);
            // 原始 SSID 尝试期间就会变成目标：只标记「尝试过」，不作成功依据
            if (targetSsid != null && targetSsid.equals(scanner.getRawSsid())) {
                sawTargetSsid = true;
            }
            if (wifiState != NetworkInfo.DetailedState.CONNECTED) {
                sawLinkDrop = true;
            }
            boolean linkOk = wifiState == NetworkInfo.DetailedState.CONNECTED
                    && targetSsid != null && targetSsid.equals(connectedSsid);
            if (ssidOk && linkOk && !isHandshaking()) {
                stableHits++;
                if (stableHits >= 2) {
                    finish(true, false);
                    return;
                }
            } else {
                stableHits = 0;
                // 尝试过目标且链路断开过，系统却回落到别的已连接网络 → 认证被拒（密码错等）
                boolean fallback = sawTargetSsid && sawLinkDrop
                        && wifiState == NetworkInfo.DetailedState.CONNECTED
                        && connectedSsid != null && !connectedSsid.equals(targetSsid);
                if (fallback) {
                    finish(false, false);
                    return;
                }
                if (System.currentTimeMillis() > deadline) {
                    finish(false, true);
                    return;
                }
            }
            mainHandler.postDelayed(this, POLL_INTERVAL_MS);
        }
    };

    public WifiConnectWatcher(Context context, WifiScanner scanner) {
        this.appContext = context.getApplicationContext();
        this.scanner = scanner;
    }

    /** 开始观察目标网络；换目标时先 cancel 旧尝试，不拦截用户改连别的网络 */
    public void watch(String ssid, Listener listener) {
        cancel();
        this.targetSsid = ssid;
        this.listener = listener;
        this.finished = false;
        this.sawAuthAttempt = false;
        this.stableHits = 0;
        this.sawTargetSsid = false;
        this.sawLinkDrop = false;
        this.wifiState = queryWifiState();
        this.supplicantState = scanner.currentSupplicantState();
        this.connectedSsid = scanner.getCurrentSsid();
        this.deadline = System.currentTimeMillis() + CONNECT_TIMEOUT_MS;

        receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                String action = intent.getAction();
                if (WifiManager.SUPPLICANT_STATE_CHANGED_ACTION.equals(action)) {
                    onSupplicantChanged(intent);
                } else if (WifiManager.NETWORK_STATE_CHANGED_ACTION.equals(action)) {
                    NetworkInfo ni = intent.getParcelableExtra(WifiManager.EXTRA_NETWORK_INFO);
                    if (ni != null) {
                        wifiState = ni.getDetailedState();
                        // 只认 CONNECTED 那一刻广播自带的 SSID：链路真正归属的网络，
                        // 尝试期间 CONNECTING 广播里的目标 SSID 不能污染该值
                        if (wifiState == NetworkInfo.DetailedState.CONNECTED) {
                            android.net.wifi.WifiInfo wi =
                                    intent.getParcelableExtra(WifiManager.EXTRA_WIFI_INFO);
                            // 个别 ROM 广播不带 WifiInfo：CONNECTED 时刻链路已建立，原始 SSID 可信
                            connectedSsid = wi != null
                                    ? WifiScanner.stripQuotes(wi.getSSID())
                                    : scanner.getRawSsid();
                        }
                    }
                    // 网络状态变化立即补一次判定，缩短成功感知延迟
                    mainHandler.post(poll);
                }
            }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction(WifiManager.SUPPLICANT_STATE_CHANGED_ACTION);
        filter.addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION);
        ContextCompat.registerReceiver(appContext, receiver, filter,
                ContextCompat.RECEIVER_NOT_EXPORTED);
        mainHandler.postDelayed(poll, POLL_INTERVAL_MS);
    }

    /** 取消观察（页面销毁/换目标/终态后调用），幂等 */
    public void cancel() {
        finished = true;
        mainHandler.removeCallbacks(poll);
        if (receiver != null) {
            try {
                appContext.unregisterReceiver(receiver);
            } catch (IllegalArgumentException e) {
                // 未注册即注销：忽略
            }
            receiver = null;
        }
        listener = null;
    }

    // ==================== 内部判定 ====================

    /** 握手阶段不算成功：错密码尝试期间 SSID 可能已变但链路未建立 */
    private boolean isHandshaking() {
        return supplicantState == SupplicantState.AUTHENTICATING
                || supplicantState == SupplicantState.ASSOCIATING
                || supplicantState == SupplicantState.FOUR_WAY_HANDSHAKE
                || supplicantState == SupplicantState.GROUP_HANDSHAKE
                || supplicantState == SupplicantState.SCANNING;
    }

    /** 种子链路状态：watch 启动时广播可能尚未到达，先查一次当前 WiFi 状态 */
    @SuppressWarnings("deprecation")
    private NetworkInfo.DetailedState queryWifiState() {
        ConnectivityManager cm = (ConnectivityManager) appContext
                .getSystemService(Context.CONNECTIVITY_SERVICE);
        NetworkInfo ni = cm.getNetworkInfo(ConnectivityManager.TYPE_WIFI);
        return ni != null ? ni.getDetailedState() : NetworkInfo.DetailedState.DISCONNECTED;
    }

    private void onSupplicantChanged(Intent intent) {
        if (finished) {
            return;
        }
        SupplicantState state = intent.getParcelableExtra(WifiManager.EXTRA_NEW_STATE);
        int error = intent.getIntExtra(WifiManager.EXTRA_SUPPLICANT_ERROR, -1);
        if (state == null) {
            return;
        }
        supplicantState = state;
        if (state == SupplicantState.AUTHENTICATING
                || state == SupplicantState.ASSOCIATING
                || state == SupplicantState.FOUR_WAY_HANDSHAKE
                || state == SupplicantState.GROUP_HANDSHAKE) {
            // 进入过握手流程：之后的断开才可能是「密码错」
            sawAuthAttempt = true;
        } else if (state == SupplicantState.COMPLETED) {
            XLog.d(TAG + "   supplicant COMPLETED，等待 SSID 判定确认：" + targetSsid);
        } else if (state == SupplicantState.DISCONNECTED
                && sawAuthAttempt && error == SUPPLICANT_ERROR_AUTH_FAILED) {
            finish(false, false);
        }
    }

    /**
     * @param connected true=成功
     * @param timeout   true=超时（与认证失败互斥）
     */
    private void finish(boolean connected, boolean timeout) {
        if (finished) {
            return;
        }
        finished = true;
        mainHandler.removeCallbacks(poll);
        if (receiver != null) {
            try {
                appContext.unregisterReceiver(receiver);
            } catch (IllegalArgumentException e) {
                // 忽略
            }
            receiver = null;
        }
        Listener l = listener;
        listener = null;
        String ssid = targetSsid;
        if (l == null) {
            return;
        }
        if (connected) {
            l.onConnected(ssid);
        } else if (timeout) {
            l.onTimeout(ssid);
        } else {
            l.onAuthFailed(ssid);
        }
    }
}