package com.hjst.gather.wifi;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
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
 * · 成功只认「SSID 已等于目标」——Android 12+ SupplicantState 可能恒为 INVALID，
 *   COMPLETED 也不代表真正连上，故 COMPLETED 仅记日志不报成功；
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

    private final Runnable poll = new Runnable() {
        @Override
        public void run() {
            if (finished) {
                return;
            }
            if (scanner.isConnectedTo(targetSsid)) {
                finish(true, false);
            } else if (System.currentTimeMillis() > deadline) {
                finish(false, true);
            } else {
                mainHandler.postDelayed(this, POLL_INTERVAL_MS);
            }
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
        this.deadline = System.currentTimeMillis() + CONNECT_TIMEOUT_MS;

        receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                String action = intent.getAction();
                if (WifiManager.SUPPLICANT_STATE_CHANGED_ACTION.equals(action)) {
                    onSupplicantChanged(intent);
                } else if (WifiManager.NETWORK_STATE_CHANGED_ACTION.equals(action)) {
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

    private void onSupplicantChanged(Intent intent) {
        if (finished) {
            return;
        }
        SupplicantState state = intent.getParcelableExtra(WifiManager.EXTRA_NEW_STATE);
        int error = intent.getIntExtra(WifiManager.EXTRA_SUPPLICANT_ERROR, -1);
        if (state == null) {
            return;
        }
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