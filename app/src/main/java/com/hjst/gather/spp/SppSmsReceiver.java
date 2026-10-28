package com.hjst.gather.spp;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.provider.Telephony;
import android.telephony.SmsMessage;

import com.elvishew.xlog.XLog;

/**
 * 短信广播接收器（Manifest 静态注册，action=android.intent.action.SMS_RECEIVED）。
 *
 * <p>长短信处理：运营商把超长短信拆成多条 PDU 分段下发（同 originateAddress、
 * 时间戳相近），这里按系统推荐用 {@link Telephony.Sms.Intents#getMessagesFromIntent}
 * 取出分段数组后<b>按序拼接正文</b>，只转发一条合并后的完整报文 —— 否则码表
 * 会被同一短信刷屏。</p>
 *
 * <p>权限依赖：RECEIVE_SMS（普通权限，Manifest 声明即生效，无运行时申请）。
 * 正文中的换行由协议层 {@link SppProtocol#sanitize} 统一清洗为空格。</p>
 *
 * <p>线程：onReceive 在<b>主线程</b>，仅做解析与入队，无阻塞 IO。</p>
 */
public class SppSmsReceiver extends BroadcastReceiver {
    private static final String TAG = "SPP_SMS_RECEIVER";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (!Telephony.Sms.Intents.SMS_RECEIVED_ACTION.equals(intent.getAction())) {
            return;
        }
        SmsMessage[] msgs = Telephony.Sms.Intents.getMessagesFromIntent(intent);
        if (msgs == null || msgs.length == 0) {
            XLog.w(TAG, "SMS_RECEIVED 广播不含消息体，忽略");
            return;
        }
        // 分段合并：发送方取首段（各段一致），正文按分段顺序拼接
        StringBuilder body = new StringBuilder();
        String sender = null;
        for (SmsMessage msg : msgs) {
            if (sender == null) {
                sender = msg.getOriginatingAddress();
            }
            String part = msg.getMessageBody();
            if (part != null) {
                body.append(part);
            }
        }
        if (sender == null || body.length() == 0) {
            XLog.w(TAG, "短信缺少发送方或正文，忽略（sender=" + sender + "）");
            return;
        }
        XLog.i(TAG, "捕获短信：来自 " + sender + "，正文 " + body.length() + " 字符（"
                + msgs.length + " 段合并）");
        SppNotifyDispatcher.forwardSms(context, sender, body.toString());
    }
}
