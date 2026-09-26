package com.hjst.gather.model;

/**
 * 长连接测试页的单条消息记录。
 *
 * <p>不可变数据模型（final 字段 + 全参构造），仅承载"一条要展示在消息流里的记录"，
 * 不包含任何业务解析逻辑。适配器依据 {@link #type} 决定颜色与前缀文案。</p>
 */
public class WsMessage {

    /** 本地上行发出的消息（App → 服务端） */
    public static final int TYPE_SEND = 0;
    /** 服务端下行收到的消息（服务端 → App） */
    public static final int TYPE_RECEIVE = 1;
    /** 系统事件（如连接/断开/启动服务等非报文提示） */
    public static final int TYPE_SYSTEM = 2;

    /** 消息方向类型，取值为上面三个 TYPE_* 常量之一 */
    private final int type;
    /** 展示用时间戳（HH:mm:ss），由产生消息时的设备时间格式化而来 */
    private final String time;
    /** 消息正文：原始报文本体或系统提示文案 */
    private final String content;

    public WsMessage(int type, String time, String content) {
        this.type = type;
        this.time = time;
        this.content = content;
    }

    /** @return 方向类型（TYPE_SEND / TYPE_RECEIVE / TYPE_SYSTEM） */
    public int getType() {
        return type;
    }

    /** @return 展示时间戳 */
    public String getTime() {
        return time;
    }

    /** @return 消息正文 */
    public String getContent() {
        return content;
    }
}
