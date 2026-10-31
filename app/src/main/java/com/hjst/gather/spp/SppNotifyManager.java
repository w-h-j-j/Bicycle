package com.hjst.gather.spp;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import com.elvishew.xlog.XLog;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * SPP 通知转发客户端管理器（进程内单例）：码表链路的连接、收发、保活、重连全部收口于此。
 *
 * <h2>角色</h2>
 * <p>本 App 是 <b>SPP 客户端</b>，主动连接码表（服务端）；数据方向"本機写 → 码表读"，
 * 协议见 {@link SppProtocol}。与 HjService/AutoService 等既有服务<b>零耦合</b>：
 * 本类不启前台服务、不碰 WebSocket，独立生命周期，由蓝牙测试页的总开关驱动。</p>
 *
 * <h2>线程模型</h2>
 * <ul>
 *     <li><b>ConnectThread</b>（一次性）：RFCOMM 握手（connect 阻塞可达十几秒，必须离主线程）；</li>
 *     <li><b>ReadThread</b>（每连接一条）：阻塞 readLine 收码表回包（目前仅 PONG），
 *       EOF/异常即判链路失效并走统一收敛；</li>
 *     <li><b>WriterThread</b>（开关开启期间常驻）：消费 {@link #sendQueue} 串行写出，
 *       保证业务线程（广播接收在主线程）永不触碰蓝牙 IO；</li>
 *     <li><b>mainHandler</b>：保活节拍、重连定时、对外回调统一切主线程。</li>
 * </ul>
 *
 * <h2>可靠性策略（与需求决策对齐）</h2>
 * <ul>
 *     <li><b>断线缓存重发</b>：链路不可用期间的业务报文进 {@link #pendingCache}
 *       （上限 {@link #CACHE_MAX}，满则丢最旧），重连成功后按序补发；</li>
 *     <li><b>指数退避重连</b>：2s 起步倍增封顶 32s，连接成功即复位
 *       （与工程 WebSocket 重连惯例同策略，实现独立）；</li>
 *     <li><b>PING 保活</b>：空闲 ≥{@link #PING_IDLE_MS} 自动发 PING；
 *       超过 {@link #LINK_DEAD_MS} 无任何收包判定链路假死，主动拆链重连
 *       （蓝牙"socket 还在但对端没了"只能靠数据面判活）。</li>
 * </ul>
 *
 * <p><b>泄漏纪律</b>：单例持有 listener 引用，页面 onDestroyView 必须
 * {@code setListener(null)}；本类自身只存 applicationContext，不持有 Activity。</p>
 */
public class SppNotifyManager {
    private static final String TAG = "SPP_NOTIFY_CLIENT";

    /** 配置持久化：总开关 + 绑定的码表设备（MAC+名称），App 重启后自动恢复 */
    private static final String PREFS_NAME = "spp_notify";
    private static final String KEY_ENABLED = "spp_enabled";
    private static final String KEY_MAC = "spp_device_mac";
    private static final String KEY_NAME = "spp_device_name";

    /** 断线缓存上限（条）：满则丢弃最旧一条，防止长期断线内存无界增长 */
    private static final int CACHE_MAX = 50;

    /** 重连退避：初始 2s，每次失败翻倍，封顶 32s；连接成功复位 */
    private static final long RECONNECT_BASE_MS = 2000L;
    private static final long RECONNECT_MAX_MS = 32000L;

    /** 保活参数：距上次写出 ≥10s 补发 PING；距上次收包 ≥20s 判链路假死拆链 */
    private static final long PING_IDLE_MS = 10000L;
    private static final long LINK_DEAD_MS = 20000L;
    /** 保活节拍检查间隔：5 秒醒一次，兼顾及时性与功耗 */
    private static final long KEEPALIVE_TICK_MS = 5000L;

    /**
     * 对外状态/记录回调（供蓝牙测试页实现）。
     * <p>线程约定：全部方法在<b>主线程</b>执行，可直接刷 UI。</p>
     */
    public interface SppClientListener {
        /**
         * 链路状态变化。
         *
         * @param connected 当前是否已连接码表
         * @param desc      人读状态描述（如"已连接 xx:xx"、"重连中(8s后)"）
         */
        void onStateChange(boolean connected, String desc);

        /**
         * 新增一条转发记录（心跳 PING/PONG 不上屏，仅业务发送/缓存/补发）。
         *
         * @param text 记录内容（含时间与摘要）
         */
        void onRecord(String text);

        /**
         * 需要用户开启手机蓝牙：连接尝试时发现蓝牙未开即触发。
         * <p>独立于 {@link #onStateChange} 的专用信号：页面据此弹"立即开启蓝牙"
         * 系统确认框，避免靠匹配状态文案驱动交互（文案改字即断）。</p>
         */
        void onNeedEnableBluetooth();
    }

    private static SppNotifyManager instance;

    private final SharedPreferences prefs;
    private final BluetoothAdapter adapter;
    /** 主线程 Handler：定时任务载体 + 对外回调的线程保证 */
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    /** 转发总开关（volatile：广播线程读、主线程写） */
    private volatile boolean enabled = false;
    /** 握手进行中标记：防止保活/重连定时点与手动触发叠加出多条 ConnectThread */
    private volatile boolean connecting = false;

    /** 当前活动链路；socket==null 即未连接（Writer/保活以此判方向） */
    private volatile BluetoothSocket socket;
    private volatile OutputStream writer;
    private volatile BufferedReader reader;

    /** 绑定的码表设备信息（MAC 为空表示未选择，不做自动连接） */
    private volatile String deviceMac;
    private volatile String deviceName;

    /** 发送队列：业务线程只入队；WriterThread 串行消费，天然防并发写交织 */
    private final LinkedBlockingQueue<String> sendQueue = new LinkedBlockingQueue<>();
    /** 断线缓存（头部=最旧）：容量上限保护；重连后按序 flush 回队列 */
    private final ArrayDeque<String> pendingCache = new ArrayDeque<>();

    /** 常驻写线程（开关期间存活） */
    private Thread writerThread;
    private volatile boolean writerThreadAlive = false;

    /**
     * 拆链执行器（单线程）：{@code socket.close()} 及流的 close() 是<b>同步阻塞</b>调用，
     * 对端假死（掉电/超范围）时可阻塞数秒直到协议栈超时。历史上这些关闭直接在主线程
     * 执行（保活判定假死、关开关、重连、换设备），是「服务端断开后 APP 卡死(ANR)」的根因。
     * 现统一把真正的 close 动作投递到此后台线程串行执行；单线程保证多次拆链有序、不并发。
     */
    private final ExecutorService closerExecutor = Executors.newSingleThreadExecutor(
            runnable -> new Thread(runnable, "spp-closer"));

    /** 保活时间戳（毫秒）：tx=最近一次写出，rx=最近一次收到（含 PONG），假死判定用 */
    private volatile long lastTxMs = 0L;
    private volatile long lastRxMs = 0L;

    /** 当前重连退避间隔：失败翻倍、成功复位（对齐工程长连接惯例） */
    private volatile long reconnectDelayMs = RECONNECT_BASE_MS;

    /** 对外回调（volatile，页面进出时注册/注销） */
    private volatile SppClientListener listener;

    /** 保活节拍任务：自我续排，enabled 期间常驻主线程消息队列 */
    private final Runnable keepAliveTick = new Runnable() {
        @Override
        public void run() {
            if (!enabled) {
                return;     // 开关已关：不再续排，自然终止
            }
            long now = System.currentTimeMillis();
            if (socket != null) {
                // 假死判定：蓝牙链路"看起来还在"但长时间无任何收包（含 PONG）→ 主动拆链走重连
                if (now - lastRxMs > LINK_DEAD_MS) {
                    XLog.e(TAG, "超过 " + LINK_DEAD_MS + "ms 无任何收包，判定链路假死，主动拆链重连");
                    record("链路无响应，判定假死，重连中");
                    closeCurrentLink();
                    scheduleReconnect("链路假死");
                } else if (now - lastTxMs > PING_IDLE_MS) {
                    // 空闲补 PING：入队即可（Writer 串行写出），PING 不占业务记录
                    sendQueue.offer(SppProtocol.PING + SppProtocol.FRAME_END);
                    lastTxMs = now;
                    XLog.d(TAG, "空闲超 " + PING_IDLE_MS + "ms，投递 PING 保活帧");
                }
            }
            mainHandler.postDelayed(this, KEEPALIVE_TICK_MS);
        }
    };

    /** 私有构造：只存应用级对象（prefs/adapter/配置），绝不持有 Activity 引用 */
    private SppNotifyManager(Context appContext) {
        prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        adapter = BluetoothAdapter.getDefaultAdapter();
        deviceMac = prefs.getString(KEY_MAC, "");
        deviceName = prefs.getString(KEY_NAME, "");
        XLog.i(TAG, "SppNotifyManager 首次创建：蓝牙适配器=" + (adapter == null ? "无!" : "可用")
                + "，已绑定设备=[" + deviceName + " " + deviceMac + "]");
        // 持久化开关为开则立即恢复转发：进程可能被短信/来电广播冷启动，用户并未进页面，
        // 若只靠页面恢复会导致"开关开着但消息全被当未启用丢弃"
        if (prefs.getBoolean(KEY_ENABLED, false)) {
            XLog.i(TAG, "检测到持久化开关为开，自动恢复转发链路");
            setEnabled(true);
        }
    }

    /** 获取单例（线程安全）；context 仅首建时取 applicationContext，不外存 */
    public static synchronized SppNotifyManager getInstance(Context context) {
        if (instance == null) {
            instance = new SppNotifyManager(context.getApplicationContext());
        }
        return instance;
    }

    /** 注册/注销 UI 回调；页面 onDestroyView 必须传 null 注销（泄漏纪律见类头） */
    public synchronized void setListener(SppClientListener listener) {
        XLog.i(TAG, "setListener：" + (listener == null ? "注销" : "注册 -> " + listener.getClass().getName()));
        this.listener = listener;
    }

    // ==================== 对外状态查询（蓝牙测试页初始化/轮询展示用） ====================

    /** 总开关是否打开（内存态，随 start/stop 同步） */
    public boolean isEnabled() {
        return enabled;
    }

    /**
     * 读取持久化的开关值（与 isEnabled 区分：本类不自行启动，内存态初始为 false；
     * 页面 onResume 据此判断"上次退出前是开启状态"，补一次 setEnabled(true) 实现重启自恢复）。
     */
    public boolean isPersistedEnabled() {
        return prefs.getBoolean(KEY_ENABLED, false);
    }

    /** 当前链路是否连通（Writer 可写判定同口径） */
    public boolean isConnected() {
        return socket != null && socket.isConnected() && writer != null;
    }

    /** 已绑定的码表名称（未绑定返回空串，页面据此提示"请先选择设备"） */
    public String getDeviceName() {
        return deviceName == null ? "" : deviceName;
    }

    /** 已绑定的码表 MAC（未绑定返回空串） */
    public String getDeviceMac() {
        return deviceMac == null ? "" : deviceMac;
    }

    // ==================== 开关与设备绑定 ====================

    /**
     * 打开/关闭转发总开关（蓝牙测试页驱动），持久化后 App 重启自动恢复。
     *
     * @param on true=启用：启动写线程并尝试连接；false=停用：拆链、线程收敛、清缓存
     */
    public synchronized void setEnabled(boolean on) {
        XLog.i(TAG, "setEnabled：" + on + "（当前状态 enabled=" + enabled + "）");
        if (enabled == on) {
            // 同态短路：重复 setEnabled(true) 会叠加保活节拍任务，PING 频率翻倍
            XLog.d(TAG, "setEnabled：状态未变化，短路返回");
            return;
        }
        prefs.edit().putBoolean(KEY_ENABLED, on).apply();
        if (on) {
            enabled = true;
            reconnectDelayMs = RECONNECT_BASE_MS;   // 人为开启视为全新会话，退避复位
            startWriterThread();
            // 先清残留节拍再排：关-开快速切换时旧 tick 还在 pending，不清会叠加出双链，PING 翻倍
            mainHandler.removeCallbacks(keepAliveTick);
            mainHandler.postDelayed(keepAliveTick, KEEPALIVE_TICK_MS);
            attemptConnect();
        } else {
            enabled = false;
            connecting = false;
            mainHandler.removeCallbacks(keepAliveTick);   // 停掉保活节拍，避免待执行的 tick 短路空转
            closeCurrentLink();
            stopWriterThread();
            synchronized (pendingCache) {
                pendingCache.clear();               // 人为关闭后缓存不再有意义，防止误开时"过期提醒"补发
            }
            sendQueue.clear();
            notifyState(false, "转发未启用");
            XLog.i(TAG, "setEnabled(false)：链路、线程、缓存已全部收敛");
        }
    }

    /**
     * 绑定目标码表设备（页面从已配对列表选择后调用）。
     *
     * <p>换绑即链路重建：旧链路立即拆掉按新地址重连，避免"连着旧设备又等新的"歧义状态。</p>
     *
     * @param mac  设备 MAC（来自 adapter.getBondedDevices()，必为已配对）
     * @param name 设备显示名
     */
    public synchronized void bindDevice(String mac, String name) {
        XLog.i(TAG, "bindDevice：" + name + " [" + mac + "]");
        prefs.edit().putString(KEY_MAC, mac).putString(KEY_NAME, name).apply();
        deviceMac = mac;
        deviceName = name;
        if (enabled) {
            // 运行中换绑：拆旧链 + 退避复位 + 立刻连新设备
            closeCurrentLink();
            reconnectDelayMs = RECONNECT_BASE_MS;
            notifyState(false, "已切换设备，正在连接：" + name);
            attemptConnect();
        }
    }

    /** 立即重试连接（页面"重连"按钮）：跳过当前退避等待，但受 connecting 防抖保护 */
    public synchronized void reconnectNow() {
        if (!enabled) {
            XLog.d(TAG, "reconnectNow：开关未打开，忽略");
            return;
        }
        reconnectDelayMs = RECONNECT_BASE_MS;
        closeCurrentLink();
        attemptConnect();
    }

    // ==================== 业务入口（Receiver/Dispatcher 调用） ====================

    /**
     * 投递一条业务报文（由 {@link SppNotifyDispatcher} 组装后调用，可在任意线程执行）。
     *
     * <p>本方法不做 IO：只入队 + 记录。链路不可用时由 WriterThread 转入缓存重发路径。</p>
     *
     * @param line 完整一帧（含行尾符，{@link SppProtocol} 组装）
     * @param desc 人读摘要（如"来电 138xxxx"），进 UI 转发记录
     */
    public void offer(String line, String desc) {
        if (!enabled) {
            XLog.d(TAG, "offer 忽略（开关未打开）：" + desc);
            return;
        }
        sendQueue.offer(line);
        XLog.i(TAG, "报文已入队：" + desc);
        record("待发送：" + desc);
    }

    // ==================== 连接管理 ====================

    /**
     * 尝试建立到码表的 RFCOMM 连接（内部幂等防抖：开关关/未绑定/握手中/已连接 均直接返回）。
     */
    private synchronized void attemptConnect() {
        if (!enabled) return;
        if (deviceMac == null || deviceMac.isEmpty()) {
            XLog.e(TAG, "attemptConnect：尚未绑定码表设备，跳过");
            notifyState(false, "未选择码表设备");
            return;
        }
        if (connecting || isConnected()) {
            XLog.d(TAG, "attemptConnect：握手中或已连接，跳过（connecting=" + connecting
                    + "，connected=" + isConnected() + "）");
            return;
        }
        if (adapter == null || !adapter.isEnabled()) {
            XLog.e(TAG, "attemptConnect：蓝牙未开启（" + (adapter == null ? "设备无蓝牙硬件" : "开关未打")
                    + "），等待用户开启后重试");
            notifyState(false, adapter == null ? "设备无蓝牙硬件" : "手机蓝牙未开启");
            if (adapter != null) {
                dispatchNeedEnableBluetooth();   // 硬件在只是没开：通知页面弹开启引导
            }
            return;
        }
        connecting = true;
        new ConnectThread().start();
    }

    /** 一次性握手线程：connect 阻塞耗时不可控（对端可能在睡），必须独立线程执行 */
    private class ConnectThread extends Thread {
        @SuppressLint("MissingPermission")   // getRemoteDevice/createRfcomm 需 BLUETOOTH_CONNECT，已 catch SecurityException
        @Override
        public void run() {
            BluetoothSocket sock = null;
            try {
                BluetoothDevice device = adapter.getRemoteDevice(deviceMac);
                // 连接前必停扫描：discovery 期间射频争用会使 RFCOMM 握手失败率大幅上升（经典坑）
                if (adapter.isDiscovering()) {
                    adapter.cancelDiscovery();
                }
                XLog.i(TAG, "RFCOMM 握手开始：-> " + deviceName + " [" + deviceMac + "]");
                sock = device.createRfcommSocketToServiceRecord(SppProtocol.SPP_UUID);
                sock.connect();

                // 握手成功：装配读写通道，复位退避，切"已连接"状态并补发缓存
                if (!enabled) {
                    // 握手期间用户关了开关/页面退场：丢弃这条晚到的链路，不留野连接
                    XLog.i(TAG, "握手完成但开关已关闭，丢弃晚到链路并关闭 socket");
                    connecting = false;
                    closeQuietly(sock);
                    return;
                }
                if (!deviceMac.equals(device.getAddress())) {
                    // 握手期间换了绑定：旧设备链路作废，改按新地址重连
                    XLog.i(TAG, "握手完成但绑定已变更（" + device.getAddress()
                            + " -> " + deviceMac + "），丢弃旧链路并重连");
                    connecting = false;
                    closeQuietly(sock);
                    attemptConnect();
                    return;
                }
                // 握手成功：先装配读写通道，socket 最后发布（"链路可用"的判定口径）——
                // 若先赋 socket，WriterThread 会在中间窗口看到"有 socket 没 writer"，把业务帧误转缓存
                InputStream in = sock.getInputStream();
                OutputStream outTmp = sock.getOutputStream();
                BufferedReader inTmp = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
                writer = outTmp;
                reader = inTmp;
                socket = sock;
                connecting = false;
                long now = System.currentTimeMillis();
                lastTxMs = now;
                lastRxMs = now;
                reconnectDelayMs = RECONNECT_BASE_MS;
                XLog.i(TAG, "链路建立成功：" + deviceName + "，开始消费队列并补发缓存");
                notifyState(true, "已连接：" + deviceName);
                record("已连接码表 " + deviceName);
                flushPendingCache();
                new ReadThread(sock).start();
            } catch (SecurityException e) {
                // Android 12+ 缺 BLUETOOTH_CONNECT：不崩；也要退避重试 ——
                // 用户在系统弹窗授权后链路能自行恢复，不能死等手动重连
                connecting = false;
                closeQuietly(sock);
                XLog.e(TAG, "握手被权限拦截（需 BLUETOOTH_CONNECT）：" + e.getMessage());
                notifyState(false, "缺少蓝牙权限，请授权");
                scheduleReconnect("缺少蓝牙权限");
            } catch (IOException e) {
                connecting = false;
                closeQuietly(sock);
                XLog.e(TAG, "RFCOMM 握手失败：" + e.getMessage());
                scheduleReconnect("连接失败");
            }
        }
    }

    /**
     * 每连接一条的收包线程：目前码表只回 PONG，但读循环同时承担两职 ——
     * ① 数据面判活（任何收包刷新 lastRxMs）；② 感知链路死亡（EOF/IOException → 收敛重连）。
     */
    private class ReadThread extends Thread {
        private final BluetoothSocket owner;

        ReadThread(BluetoothSocket sock) {
            owner = sock;
        }

        @Override
        public void run() {
            // 把 reader 捕成局部量：closeCurrentLink() 会把字段置 null，
            // 若每轮都读字段，阻塞返回后的下一轮可能拿 null 调 readLine → NPE 不被 catch → 崩进程
            BufferedReader r = reader;
            if (r == null) {
                XLog.w(TAG, "ReadThread 启动时 reader 已被清空，直接退出");
                return;
            }
            String line;
            while (enabled && !isInterrupted() && owner == socket) {
                try {
                    line = r.readLine();
                } catch (IOException e) {
                    // 主动 closeCurrentLink()/假死拆链也走此分支：属预期收敛路径，降噪为 d
                    XLog.d(TAG, "读通道关闭：" + e.getMessage());
                    break;
                }
                if (line == null) {
                    XLog.i(TAG, "码表关闭了连接（EOF），链路失效");
                    break;
                }
                lastRxMs = System.currentTimeMillis();
                if (SppProtocol.PONG.equals(line.trim())) {
                    XLog.d(TAG, "收到 PONG，链路保活确认");
                } else {
                    // 协议外下行内容（老版本码表/调试字符）：记录原文不丢弃可见性
                    XLog.w(TAG, "收到非 PONG 下行报文（忽略）：[" + line + "]");
                }
            }
            // 仅当前活动链路失效才收敛（被替换的旧 ReadThread 静默退出即可）
            if (owner == socket && enabled) {
                closeCurrentLink();
                scheduleReconnect("对端断开");
            }
        }
    }

    /**
     * 按退避节奏调度下一次连接尝试，并把"多少秒后重试"透出给 UI（用户体感：不是死了不回）。
     */
    private void scheduleReconnect(String reason) {
        if (!enabled) {
            XLog.d(TAG, "scheduleReconnect(" + reason + ")：开关已关，不再重连");
            return;
        }
        final long delay = reconnectDelayMs;
        // 本次等待按当前值，下次翻倍封顶 —— 失败越多节奏越缓，成功即复位
        reconnectDelayMs = Math.min(reconnectDelayMs * 2, RECONNECT_MAX_MS);
        XLog.i(TAG, "因[" + reason + "]将于 " + delay + "ms 后重试连接");
        notifyState(false, reason + "，" + (delay / 1000) + "s 后重连");
        mainHandler.postDelayed(this::attemptConnect, delay);
    }

    /**
     * 关闭当前链路的所有通道并置空 —— 阻塞中的 readLine/write 随之抛异常唤醒对应线程。
     *
     * <p><b>线程纪律（ANR 修复关键）</b>：本方法可在主线程被调用（保活判定假死、
     * setEnabled(false)、reconnectNow、bindDevice）。因此这里<b>只同步置空字段</b>
     * （状态立即收敛、并发调用幂等），真正的 close（会阻塞数秒）投递到
     * {@link #closerExecutor} 后台单线程串行执行，绝不在调用线程上碰蓝牙 IO。</p>
     */
    private void closeCurrentLink() {
        BufferedReader r = reader;
        OutputStream w = writer;
        BluetoothSocket s = socket;
        // 同步置空：isConnected() 立即变 false、Writer/ReadThread 下一轮判空退出；
        // 并发重入时后续调用捕获到的都是 null，天然幂等（不会重复投递关闭）
        reader = null;
        writer = null;
        socket = null;
        if (r == null && w == null && s == null) {
            return;     // 无链路可拆（已被其它路径关闭过），直接返回
        }
        // 阻塞式拆链放后台：close 会唤醒阻塞在旧流上的 read/write 线程
        closerExecutor.execute(() -> {
            if (r != null) {
                try { r.close(); } catch (IOException ignore) { }
            }
            if (w != null) {
                try { w.close(); } catch (IOException ignore) { }
            }
            if (s != null) {
                try { s.close(); } catch (IOException e) {
                    XLog.d(TAG, "socket 关闭异常（多因已断开）：" + e.getMessage());
                }
            }
        });
    }

    /** 只关 socket 的局部工具（握手失败路径此时流尚未装配） */
    private void closeQuietly(BluetoothSocket sock) {
        if (sock != null) {
            try {
                sock.close();
            } catch (IOException ignore) {
            }
        }
    }

    // ==================== 写线程与缓存 ====================

    /** 启动常驻写线程（enabled 期间唯一消费者，重复调用防重入） */
    private void startWriterThread() {
        if (writerThreadAlive) {
            XLog.d(TAG, "startWriterThread：写线程已在运行，跳过");
            return;
        }
        writerThreadAlive = true;
        writerThread = new Thread(this::writerLoop, "spp-writer");
        writerThread.start();
        XLog.i(TAG, "写线程已启动");
    }

    /** 请求写线程退出：置死标志 + 中断（poll 阻塞 1s 一轮，最多 1s 后自然结束） */
    private void stopWriterThread() {
        writerThreadAlive = false;
        Thread t = writerThread;
        if (t != null) {
            t.interrupt();
            writerThread = null;
        }
        XLog.i(TAG, "写线程已停止（队列剩余 " + sendQueue.size() + " 条被丢弃）");
    }

    /**
     * 写线程主循环：取队列 → 链路在就写、不在就缓存。
     *
     * <p>写出对 {@link #writer} 加锁：理论上只有本线程写，锁是防未来引入旁路写点的保险。
     * PING 帧失败不缓存（心跳丢一帧无意义），业务帧失败/无链路则进缓存保序重发。</p>
     */
    private void writerLoop() {
        while (writerThreadAlive && !Thread.currentThread().isInterrupted()) {
            String line;
            try {
                line = sendQueue.poll(1, TimeUnit.SECONDS);   // 带超时轮询，让 stop 请求最多 1s 生效
            } catch (InterruptedException e) {
                break;
            }
            if (line == null) {
                continue;
            }
            boolean isPing = SppProtocol.PING.equals(line.trim());
            OutputStream w = writer;
            if (w != null && socket != null) {
                try {
                    synchronized (w) {
                        w.write(line.getBytes(StandardCharsets.UTF_8));
                        w.flush();
                    }
                    lastTxMs = System.currentTimeMillis();
                    if (!isPing) {
                        XLog.i(TAG, "已写出帧：" + line.trim());
                    }
                } catch (IOException e) {
                    XLog.e(TAG, "写出失败（" + e.getMessage() + "），链路判废，业务帧转缓存");
                    if (!isPing) {
                        cacheOffer(line, true);   // 失败帧回缓存头部，保序等补发
                        closeCurrentLink();
                        scheduleReconnect("写入失败");
                    }
                }
            } else {
                if (isPing) {
                    XLog.d(TAG, "无链路，丢弃 PING 帧（心跳无需缓存）");
                } else {
                    cacheOffer(line, false);
                }
            }
        }
        XLog.d(TAG, "writerLoop 退出");
    }

    /**
     * 业务帧入断线缓存：超上限丢最旧并记录提示（缓存语义=尽力补发，不承诺必达）。
     *
     * @param line       完整帧
     * @param toHead     true=插头部（写失败帧保原序），false=尾部追加（新产生的）
     */
    private void cacheOffer(String line, boolean toHead) {
        int size;
        boolean dropped;
        synchronized (pendingCache) {
            dropped = pendingCache.size() >= CACHE_MAX;
            if (dropped) {
                pendingCache.pollFirst();          // 满则弃最旧一条
            }
            if (toHead) {
                pendingCache.addFirst(line);
            } else {
                pendingCache.addLast(line);
            }
            size = pendingCache.size();
        }
        XLog.i(TAG, "业务帧转入断线缓存（当前 " + size + "/" + CACHE_MAX + "）"
                + (dropped ? "，已丢弃 1 条最旧缓存" : ""));
        if (dropped) {
            record("缓存已满，丢弃 1 条最旧消息");
        }
        record("链路未就绪，消息已缓存（" + size + "条待发）");
    }

    /** 重连成功后按序补发缓存（补发顺序=产生顺序，头部最旧） */
    private void flushPendingCache() {
        int flushed = 0;
        synchronized (pendingCache) {
            while (!pendingCache.isEmpty()) {
                sendQueue.offer(pendingCache.pollFirst());
                flushed++;
            }
        }
        if (flushed > 0) {
            XLog.i(TAG, "重连成功，补发断线缓存 " + flushed + " 条");
            record("重连成功，补发 " + flushed + " 条缓存消息");
        }
    }

    // ==================== 对外分发（一律切主线程，执行时刻读 listener 防注销竞态） ====================

    /** 状态变化分发：蓝牙/写线程触发，post 主线程回调页面 */
    private void notifyState(boolean connected, String desc) {
        mainHandler.post(() -> {
            SppClientListener l = listener;
            if (l != null) {
                XLog.d(TAG, "主线程回调 onStateChange：" + desc);
                l.onStateChange(connected, desc);
            }
        });
    }

    /** 蓝牙未开信号分发：无硬件（adapter==null）不弹，弹了也没用 */
    private void dispatchNeedEnableBluetooth() {
        mainHandler.post(() -> {
            SppClientListener l = listener;
            if (l != null) {
                XLog.d(TAG, "主线程回调 onNeedEnableBluetooth");
                l.onNeedEnableBluetooth();
            }
        });
    }

    /** 转发记录分发：心跳不进入（页面消息列表过滤规则），仅业务事件上屏 */
    private void record(String text) {
        XLog.i(TAG, "转发记录：" + text);
        mainHandler.post(() -> {
            SppClientListener l = listener;
            if (l != null) {
                l.onRecord(text);
            }
        });
    }
}
