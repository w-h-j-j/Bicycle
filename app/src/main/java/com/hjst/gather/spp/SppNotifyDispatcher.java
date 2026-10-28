package com.hjst.gather.spp;

import android.content.Context;

import com.elvishew.xlog.XLog;

/**
 * SPP 通知转发静态分发入口：系统广播 Receiver 与各潜在触发方共用的唯一出口。
 *
 * <p>职责收敛（沿用工程 SPP 重构经验"检查开关 -> 拉起服务 -> 发送消息"样板）：
 * 接收器只负责从 Intent 提取字段并调用本类，开关判断、报文组装/清洗、入队
 * 全部在此完成，新增消息类型时只需增加一个 forwardXxx 方法，Receiver 不膨胀。</p>
 *
 * <p>线程：可在任意线程调用（含主线程广播），内部仅做字符串组装与入队，无阻塞 IO。</p>
 */
public final class SppNotifyDispatcher {
    private static final String TAG = "SPP_NOTIFY_DISPATCH";

    /** 工具类禁止实例化 */
    private SppNotifyDispatcher() {
    }

    /**
     * 转发一条来电提醒（CALL|num=…）。
     *
     * @param context 任意 Context（内部取 applicationContext 初始化单例）
     * @param number  主叫号码；null/空串仍会组装并发出，由码表侧按协议丢弃空号帧
     */
    public static void forwardCall(Context context, String number) {
        SppNotifyManager manager = SppNotifyManager.getInstance(context.getApplicationContext());
        if (!manager.isEnabled()) {
            // 开关关闭属正常业务态（用户主动停用），降噪为 d，不打扰日志检索
            XLog.d(TAG, "转发未启用，忽略来电：" + number);
            return;
        }
        String line = SppProtocol.callLine(number);
        manager.offer(line, "来电 " + SppProtocol.sanitize(number));
    }

    /**
     * 转发一条短信提醒（SMS|sender=…|content=…）。
     *
     * <p>长短信的分段合并由接收器完成后传入整段正文；本方法只保证换行清洗与组装。</p>
     *
     * @param context 任意 Context
     * @param sender  发送方号码或名称（如 10086）
     * @param content 短信正文（可含 '|'；内部清洗换行）
     */
    public static void forwardSms(Context context, String sender, String content) {
        SppNotifyManager manager = SppNotifyManager.getInstance(context.getApplicationContext());
        if (!manager.isEnabled()) {
            XLog.d(TAG, "转发未启用，忽略短信：来自 " + sender);
            return;
        }
        String line = SppProtocol.smsLine(sender, content);
        // 摘要正文只截前 20 字符，防止 UI 记录被长短信刷屏
        String brief = SppProtocol.sanitize(content);
        if (brief.length() > 20) {
            brief = brief.substring(0, 20) + "…";
        }
        manager.offer(line, "短信 " + SppProtocol.sanitize(sender) + "：" + brief);
    }
}
