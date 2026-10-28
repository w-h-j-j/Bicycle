package com.hjst.gather.spp;

import java.util.UUID;

/**
 * SPP 通知转发协议（客户端侧唯一定义处，与码表端 BluetoothNotifyServerManager 严格对齐）。
 *
 * <h2>协议要点（修改任何一条都必须同步码表端，否则链路静默失联）</h2>
 * <ul>
 *     <li><b>通道</b>：经典蓝牙 SPP（RFCOMM），标准串口服务 UUID
 *         {@code 00001101-0000-1000-8000-00805F9B34FB}。码表为服务端 listen，
 *         本 App 为客户端 connect。</li>
 *     <li><b>分帧</b>：UTF-8 纯文本，一条报文 = 一行，<b>必须以 \n 结尾</b>。
 *         码表用 BufferedReader.readLine() 按行取帧，缺行尾符报文永远"读不出"。</li>
 *     <li><b>来电</b>：{@code CALL|num=号码}；<b>短信</b>：{@code SMS|sender=发送方|content=正文}。</li>
 *     <li><b>正文含 '|' 合法</b>（码表按 "content= 之后全部" 解析），但<b>禁止含换行</b>：
 *         换行会拆帧，故发送前必须经 {@link #sanitize} 清洗为空格 —— 这是客户端的发送纪律。</li>
 *     <li><b>保活</b>：客户端发 {@code PING}，码表回 {@code PONG\n}；业务方向仍单向无 ACK。</li>
 * </ul>
 *
 * <p>本类为纯静态工具，无状态、线程安全，可被任意线程直接调用。</p>
 */
public final class SppProtocol {

    /**
     * SPP 标准串口服务 UUID：必须与码表端 listenUsingRfcommWithServiceRecord 使用同一值。
     * 两端不一致时表现为"永远连不上"且不抛业务异常，排查成本极高，严禁改动。
     */
    public static final UUID SPP_UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");

    /** 帧终止符：码表 readLine 的分帧边界，每条报文写出前必须拼接 */
    public static final String FRAME_END = "\n";

    /** 保活探测行（客户端 → 码表），码表收到后原路回 PONG 行 */
    public static final String PING = "PING";

    /** 保活响应行（码表 → 客户端），读线程据此刷新"最近收包时间" */
    public static final String PONG = "PONG";

    /** 来电报文前缀，码表按 startsWith 路由 */
    public static final String PREFIX_CALL = "CALL|";

    /** 短信报文前缀 */
    public static final String PREFIX_SMS = "SMS|";

    /** 工具类禁止实例化 */
    private SppProtocol() {
    }

    /**
     * 组装来电报文：CALL|num=号码\n
     *
     * @param number 主叫号码（null 会被清洗为空串，码表侧空号将被丢弃）
     * @return 可直接写出的完整一帧
     */
    public static String callLine(String number) {
        return PREFIX_CALL + "num=" + sanitize(number) + FRAME_END;
    }

    /**
     * 组装短信报文：SMS|sender=发送方|content=正文\n
     *
     * <p>正文只清洗换行（协议允许正文含 '|'，码表按 content= 之后全量取值不再截断）。</p>
     *
     * @param sender  发送方号码或名称
     * @param content 短信正文
     * @return 可直接写出的完整一帧
     */
    public static String smsLine(String sender, String content) {
        return PREFIX_SMS + "sender=" + sanitize(sender)
                + "|content=" + sanitize(content) + FRAME_END;
    }

    /**
     * 字段清洗：换行符（\r、\n）替换为空格并 trim。
     *
     * <p>为什么必须做：本协议以行为帧边界，字段内嵌 \n 会把一条报文拆成两帧，
     * 第二帧在码表侧成为"未知报文"，正文被无声丢失；清洗责任在发送端（客户端），
     * 码表端不做二次防御。</p>
     *
     * @param src 原始字段值，可为 null
     * @return 清洗后可安全拼入报文的字段值，null 输入返回空串
     */
    public static String sanitize(String src) {
        if (src == null) {
            return "";
        }
        return src.replace("\r", " ").replace("\n", " ").trim();
    }
}
