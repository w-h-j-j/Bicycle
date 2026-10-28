package com.hjst.gather.spp;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.telephony.TelephonyManager;

import com.elvishew.xlog.XLog;

/**
 * 来电广播接收器（Manifest 静态注册，action=android.intent.action.PHONE_STATE）。
 *
 * <p>过滤规则（与需求一致）：只转发<b>响铃（RINGING）</b>时刻的来电，
 * OFFHOOK（接听）与 IDLE（挂断）不产生报文 —— 码表侧只需"有人找你"这一件事。</p>
 *
 * <p>权限依赖：READ_PHONE_STATE（危险权限，运行时授权）。未授权时
 * EXTRA_INCOMING_NUMBER 返回 null，此处不崩溃：号码置 null 交给 Dispatcher，
 * 协议层仍会发出帧（码表按协议丢弃空号帧），同时日志明示缺权限，便于排查。</p>
 *
 * <p>线程：onReceive 运行在<b>主线程</b>，因此只允许调 {@link SppNotifyDispatcher}
 * 的入队类轻量操作，任何蓝牙 IO 都被隔离在 Manager 的后台线程里。</p>
 */
public class SppCallReceiver extends BroadcastReceiver {
    private static final String TAG = "SPP_CALL_RECEIVER";

    @Override
    public void onReceive(Context context, Intent intent) {
        // 防御：Manifest 已过滤 action，动态注册复用时仍校验一次
        if (!TelephonyManager.ACTION_PHONE_STATE_CHANGED.equals(intent.getAction())) {
            return;
        }
        String state = intent.getStringExtra(TelephonyManager.EXTRA_STATE);
        if (!TelephonyManager.EXTRA_STATE_RINGING.equals(state)) {
            // OFFHOOK/IDLE 属高频噪音，降噪为 d 不进正式日志
            XLog.d(TAG, "非响铃状态忽略：" + state);
            return;
        }
        String number = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER);
        if (number == null) {
            XLog.w(TAG, "主叫号码为 null（READ_PHONE_STATE 未授权或隐藏号码），仍尝试转发");
        }
        XLog.i(TAG, "捕获来电响铃：来自 " + number);
        SppNotifyDispatcher.forwardCall(context, number);
    }
}
