package com.hjst.gather.service;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import com.elvishew.xlog.XLog;
import com.hjst.gather.App;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * 码表端：蓝牙 SPP（Serial Port Profile，经典蓝牙串口）通知接收服务，进程内单例。
 *
 * <h2>角色与数据方向</h2>
 * <p>码表是 <b>SPP 服务端</b>：只负责"开监听 → 接受一条连接 → 逐行读报文 → 回调通知"。
 * 手机/采集器 App 是 <b>客户端</b>：主动连接本服务，并始终按
 * "客户端写 → 码表读" 的单向通道推送来电、短信提醒。业务层没有 ACK ——
 * 写成功只代表字节交给了蓝牙协议栈，不代表码表 UI 已展示（链路真假死可用 PING/PONG 保活弥补）。</p>
 *
 * <h2>行式文本协议（以客户端实现为权威，UTF-8 编码）</h2>
 * <p>分帧规则：一条报文 = 一行文本，<b>必须以 \n 或 \r\n 结尾</b>。服务端用
 * {@link BufferedReader#readLine()} 阻塞取行；readLine 以行终止符为边界，客户端若漏发
 * 行尾符，报文会一直滞留在服务端缓冲区"看似离线不收"，这是对接时最常见的坑。</p>
 * <ul>
 *     <li><b>来电</b>：{@code CALL|num=13800138000}
 *         —— 号码取 "num=" 之后的全部内容；空号码视为非法报文，仅记日志丢弃。</li>
 *     <li><b>短信</b>：{@code SMS|sender=发送方|content=正文}
 *         —— sender 取 "sender=" 到下一个 '|' 为止；正文取 "content=" 之后的<b>全部</b>内容，
 *         因此正文中允许出现 '|' 而不被截断（旧版按 split 下标取值会截断，已修复）。
 *         正文中<b>不允许出现换行</b>：\n 会被当作帧边界把一条短信拆成多条报文，
 *         协议约定由发送端在发出前把 \n/\r 替换为空格。</li>
 *     <li><b>保活</b>：{@code PING} —— 服务端原路回写 {@code PONG\n}，不进业务回调。
 *         客户端可周期发送 PING：若在约定超时内收不到 PONG，说明链路已假死
 *         （蓝牙"连接还在但数据不通"），应主动断开重连。</li>
 * </ul>
 *
 * <h2>对外通知方式：回调接口（取代旧版"外部传 Handler + 魔数 what"）</h2>
 * <p>调用方实现 {@link OnNotifyListener} 并通过 {@link #setListener} 注册。
 * 相比 Handler 方案的优势：契约有类型（不再依赖 2001~2004 魔数与 obj 字符串再解析）、
 * 短信的"发送方|正文"由本类解析完成后分参传递。本类<b>内部自持主线程 Handler</b>，
 * 所有回调均已切换到主线程执行，实现方 UI 操作零线程模型负担。</p>
 * <p><b>泄漏纪律（必须遵守）</b>：单例持有 listener 引用，若 listener 是 Activity/Fragment，
 * 必须在其 {@code onDestroy} 中调用 {@code setListener(null)} 注销，否则整页被单例滞留无法回收。
 * 注册时机建议：{@code onCreate/onResume} 注册、{@code onDestroy} 注销。</p>
 *
 * <h2>连接模型</h2>
 * <p>单连接模型：同一时刻只保留最新的一条客户端连接，新连接接入时会先关闭旧连接
 * （防止上一台手机残留的僵尸链路占住码表）。accept 因异常退出且总开关仍打开时，
 * 延迟 {@link #ACCEPT_RETRY_DELAY_MS} 自动重新监听，实现链路自愈；人为 stopServer
 * 则不再重拉，也不会回调 onDisconnect，以便区分"链路故障"与"用户关闭"。</p>
 *
 * <p>注意：本文件为码表设备的参考代码拷贝，不属于采集器（本工程）功能，勿在采集器侧引用。</p>
 */
public class BluetoothNotifyServerManager {
    private static final String TAG = "BT_NOTIFY_SERVER";

    /**
     * 对外通知契约：由使用本服务的页面/控制器实现。
     *
     * <p>线程约定：所有方法都在<b>主线程</b>被调用（本类内部完成蓝牙线程→主线程的切换），
     * 实现方可直接操作 View。各方法与旧版 Handler what 的对应关系：
     * onConnect=2001、onDisconnect=2002、onRecvCall=2003、onRecvSms=2004。</p>
     */
    public interface OnNotifyListener {
        /**
         * 客户端连接建立。
         *
         * @param address 对端蓝牙 MAC 地址（供 UI 展示"已连接：xx:xx:..."）
         */
        void onConnect(String address);

        /** 链路故障断开（对端关闭/读异常）。人为 stopServer 不会触发本回调 */
        void onDisconnect();

        /**
         * 收到来电提醒。
         *
         * @param number 主叫号码（已保证非空）
         */
        void onRecvCall(String number);

        /**
         * 收到短信提醒。
         *
         * @param sender  发送方号码/名称
         * @param content 短信正文（可含 '|'，不会再被截断；调用方无需再自行切分）
         */
        void onRecvSms(String sender, String content);
    }

    /**
     * SPP 标准串口服务 UUID（Bluetooth SIG 官方分配的 00001101 = Serial Port Profile）。
     * 使用标准 UUID 的好处：客户端无需知道码表自定义的服务记录，
     * createRfcommSocketToServiceRecord(同一UUID) 即可命中 listenUsingRfcommWithServiceRecord
     * 注册的通道；两端必须使用完全相同的 UUID，否则永远连不上。
     */
    private static final UUID SPP_UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");

    /** 服务记录名称：仅出现在蓝牙设备"已注册服务"列表里，不参与连接匹配，改名不影响对接 */
    private static final String SPP_NAME = "BicycleNotifySPP";

    /**
     * accept/listen 异常退出后的自动重试间隔（毫秒）。
     * 之所以延迟而不是立刻 while 重开：蓝牙射频/协议栈短暂异常时（对端关机、天线抖动），
     * 立即重试大概率再次抛异常，会形成忙循环空耗 CPU；3 秒给协议栈留出恢复窗口。
     */
    private static final long ACCEPT_RETRY_DELAY_MS = 3000L;

    /** 进程内单例：整个码表只应存在一个 SPP 监听（RFCOMM 服务记录也仅一份） */
    private static BluetoothNotifyServerManager instance;

    /** 系统蓝牙适配器：getDefaultAdapter 在无蓝牙硬件设备上返回 null，全流程判空 */
    private final BluetoothAdapter bluetoothAdapter;

    /**
     * 当前监听线程：由 startServer 拉起、stopServer/异常退出后置死，可被重试逻辑重建。
     * volatile：主线程（start/stop）写、AcceptThread 重试路径读，需保证跨线程可见
     */
    private volatile AcceptThread acceptThread;

    /**
     * 当前唯一业务连接线程：新客户端接入时旧线程被 cancel（单连接模型）。
     * volatile：由 AcceptThread 线程赋值，主线程 stopServer 需读到最新引用才能
     * 准确 cancel 当前连接；旧版无 volatile 时可能读到 stale null，导致关开关后
     * 读线程仍阻塞在 readLine 上“关而不断”
     */
    private volatile ConnectedThread connectedThread;

    /**
     * 内部主线程 Handler：承担两件事 ——
     * ① 把蓝牙线程产生的回调 post 到主线程执行（对外承诺的线程模型）；
     * ② scheduleAcceptRetry 的"延迟重开监听"定时。
     * 与调用方生命周期无关，故不随页面销毁置空，无泄漏风险。
     */
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    /**
     * 当前通知接收者。volatile：蓝牙线程读、主线程写（setListener），需保证跨线程可见。
     * 单例持有页面引用是既定设计，代价由"onDestroy 必须置 null"的纪律兜底（见类头文档）。
     */
    private volatile OnNotifyListener listener;

    /**
     * 设置页总开关。volatile：本字段在主线程（start/stopServer）与
     * accept/读线程（循环条件、断开判定）之间跨线程读写，必须保证可见性。
     */
    private volatile boolean enableSwitch = false;

    /** 监听线程存活标记。volatile 理由同上；startServer 以它决定"要不要重拉监听" */
    private volatile boolean isAcceptThreadAlive = false;

    /**
     * 私有构造：只允许经 {@link #getInstance} 创建。
     * 当前仅初始化蓝牙适配器，不保存任何 Context 引用（从根源上杜绝 Activity 泄漏）。
     */
    private BluetoothNotifyServerManager() {
        bluetoothAdapter = BluetoothAdapter.getDefaultAdapter();
    }

    /**
     * 获取单例（线程安全）。
     *
     * <p>不再接收外部 Handler：分发目标由 {@link #setListener} 决定，
     * 页面重建后重新 setListener 即可完成“换绑”，不存在旧版 Handler 固化的问题。</p>
     *
     * @param context 调用方上下文；当前实现未使用（保留仅为接口签名兼容），内部不持有引用
     * @return 全局唯一实例
     */
    public static synchronized BluetoothNotifyServerManager getInstance(Context context) {
        if (instance == null) {
            instance = new BluetoothNotifyServerManager();
            XLog.i(TAG, "单例首次创建：蓝牙适配器=" +
                    (instance.bluetoothAdapter == null ? "无(设备不支持蓝牙!)" : "可用"));
        }
        return instance;
    }

    /**
     * 注册/注销通知回调。
     *
     * <p>传 null 即注销。<b>纪律</b>：listener 若是 Activity/Fragment，必须在其
     * onDestroy 置 null，否则被单例强引用导致整页泄漏；同一页面 onResume 重复注册
     * 是安全的（覆盖旧值）。</p>
     *
     * @param listener 回调实现，null 表示注销
     */
    public synchronized void setListener(OnNotifyListener listener) {
        XLog.i(TAG, "setListener：" + (listener == null
                ? "注销回调（页面 onDestroy 应执行此步）"
                : "注册回调 -> " + listener.getClass().getName()));
        this.listener = listener;
    }

    /**
     * 打开提醒服务（设置页开关调用，可重复调用、幂等）。
     *
     * <p>修复点：旧版写在 {@code if(!enableSwitch)} 里 —— 一旦 accept 因异常死亡而
     * enableSwitch 仍为 true，用户再点开关会被短路，监听永远无法恢复。现在只要
     * "监听线程不在存活"就重拉，与开关历史状态无关。</p>
     */
    public synchronized void startServer() {
        XLog.i(TAG, "startServer 调用：当前开关=" + enableSwitch + "，监听存活=" + isAcceptThreadAlive);
        Toast.makeText(App.getContext(), "测试Toast", Toast.LENGTH_SHORT).show();
        if (bluetoothAdapter == null || !bluetoothAdapter.isEnabled()) {
            // 蓝牙未开：直接回调"断开"状态给 UI，让开关显示为未就绪，由用户开启蓝牙后重进
            XLog.e(TAG, "蓝牙未开启，无法启动SPP服务（原因：" +
                    (bluetoothAdapter == null ? "设备无蓝牙硬件" : "蓝牙开关未打开") + "）");
            dispatchDisconnect();
            return;
        }
        enableSwitch = true;
        if (!isAcceptThreadAlive) {
            XLog.i(TAG, "startServer：监听线程不存活，拉起 AcceptThread");
            acceptThread = new AcceptThread();
            acceptThread.start();
        } else {
            XLog.d(TAG, "startServer：监听线程已存活，跳过重复拉起");
        }
    }

    /**
     * 关闭提醒服务（设置页开关调用）：停监听 + 断现有连接 + 复位存活标记。
     *
     * <p>顺序讲究：先把 enableSwitch 置 false，再 cancel 线程。读线程退出循环时
     * 据此判断"是人为停止"，不会再回调 onDisconnect。</p>
     */
    public synchronized void stopServer() {
        XLog.i(TAG, "stopServer 调用：监听中=" + (acceptThread != null) + "，活动连接=" + (connectedThread != null));
        enableSwitch = false;
        if (acceptThread != null) {
            acceptThread.cancel();
            acceptThread = null;
        }
        if (connectedThread != null) {
            connectedThread.cancel();
            connectedThread = null;
        }
        isAcceptThreadAlive = false;
        XLog.i(TAG, "stopServer 完成：监听与连接均已停止，后续不再回调 onDisconnect");
    }

    /**
     * 重试定时点回调：重新拉起监听。
     *
     * <p>【关键一致性】必须与 startServer/stopServer 同一把锁（实例方法锁）：
     * 到点后在锁内二次确认“开关开着且无存活监听”双条件，杜绝与手动开关竞争出
     * 两个 AcceptThread。旧版此处误用类锁（Class 对象），与实例锁互不互斥，等于没锁。</p>
     * <p>蓝牙此刻已被用户关闭则放弃本轮重试并记日志，避免每 3 秒空转失败；
     * 重新开启蓝牙后由用户/页面再次 startServer。</p>
     */
    private synchronized void restartAcceptIfNeeded() {
        if (!enableSwitch || isAcceptThreadAlive) {
            XLog.d(TAG, "restartAcceptIfNeeded：条件不满足跳过（开关=" + enableSwitch
                    + "，监听存活=" + isAcceptThreadAlive + "）");
            return;
        }
        if (bluetoothAdapter == null || !bluetoothAdapter.isEnabled()) {
            XLog.e(TAG, "重试监听时发现蓝牙未开启，放弃本次自动重启");
            return;
        }
        XLog.d(TAG, "自动重新拉起 AcceptThread");
        acceptThread = new AcceptThread();
        acceptThread.start();
    }

    /**
     * 安全获取对端 MAC：Android 12+ 该调用需 BLUETOOTH_CONNECT 运行时权限，
     * 授权缺失时仅降级为 "unknown" 日志信息，绝不让 SecurityException 击毙监听线程。
     */
    @SuppressLint("MissingPermission")   // 已在方法内 catch SecurityException，权限缺失仅影响日志内容
    private String safeRemoteAddress(BluetoothSocket socket) {
        try {
            return socket.getRemoteDevice().getAddress();
        } catch (SecurityException e) {
            XLog.e(TAG, "无蓝牙权限读取对端地址失败：" + e.getMessage());
            return "unknown";
        }
    }

    // ==================== 回调分发（全部经主线程，蓝牙线程不得直接摸 listener 之外的 UI） ====================

    /**
     * 分发"连接建立"。地址在蓝牙线程先行取好（getAddress 属蓝牙调用），
     * 再 post 主线程 —— 保证回调体里只剩纯 UI 逻辑。
     */
    private void dispatchConnect(final String address) {
        mainHandler.post(() -> {
            // 执行时刻再读 listener：页面可能已在 post 排队期间注销，判空即静默丢弃
            OnNotifyListener l = listener;
            if (l != null) {
                XLog.i(TAG, "主线程回调 onConnect：" + address);
                l.onConnect(address);
            } else {
                XLog.w(TAG, "listener 未注册/已注销，丢弃 onConnect 回调");
            }
        });
    }

    /** 分发"链路故障断开"（含蓝牙未开启时的启动失败反馈） */
    private void dispatchDisconnect() {
        mainHandler.post(() -> {
            OnNotifyListener l = listener;
            if (l != null) {
                XLog.i(TAG, "主线程回调 onDisconnect");
                l.onDisconnect();
            } else {
                XLog.w(TAG, "listener 未注册/已注销，丢弃 onDisconnect 回调");
            }
        });
    }

    /** 分发来电提醒，number 已由 parseMsg 保证非空 */
    private void dispatchCall(final String number) {
        mainHandler.post(() -> {
            OnNotifyListener l = listener;
            if (l != null) {
                XLog.i(TAG, "主线程回调 onRecvCall：" + number);
                l.onRecvCall(number);
                Toast.makeText(App.getContext(), "收到来电：" + number, Toast.LENGTH_SHORT).show();
            } else {
                XLog.w(TAG, "listener 未注册/已注销，丢弃 onRecvCall 回调：" + number);
            }
        });
    }

    /** 分发短信提醒，sender/content 已由 parseMsg 解析完成，调用方拿到即成品 */
    private void dispatchSms(final String sender, final String content) {
        mainHandler.post(() -> {
            OnNotifyListener l = listener;
            if (l != null) {
                XLog.i(TAG, "主线程回调 onRecvSms：发送方=" + sender);
                l.onRecvSms(sender, content);
                Toast.makeText(App.getContext(), "收到信息发送方=" + sender + "内容：" + content, Toast.LENGTH_SHORT).show();
            } else {
                XLog.w(TAG, "listener 未注册/已注销，丢弃 onRecvSms 回调：发送方=" + sender
                        + "，正文(" + content.length() + "字符)");
            }
        });
    }

    /**
     * 等待客户端接入的监听线程（服务端角色的核心）。
     *
     * <p>生命周期：构造时创建 BluetoothServerSocket（注册 RFCOMM 服务记录）→
     * run 中 accept() 无限阻塞 → accept 抛 IOException 意味着"被 cancel 或蓝牙关闭"，
     * 退出循环并释放服务记录 → 若开关仍开着则调度自动重试（链路自愈入口）。</p>
     *
     * <p>单连接策略：每次接受新连接前 cancel 旧的 ConnectedThread，保证任意时刻
     * 只有一条活动业务链路，防止换手机/双端残留时两条链路交错写入 UI。</p>
     */
    private class AcceptThread extends Thread {

        /** 监听用服务套接字；listen 失败时为 null，run 里先行判空保护 */
        private final BluetoothServerSocket serverSocket;

        @SuppressLint("MissingPermission")   // 经典蓝牙服务端在 targetSdk 授权模型下由调用页保证权限
        public AcceptThread() {
            BluetoothServerSocket tmp = null;
            try {
                // 以标准 SPP UUID 注册服务记录并打开 RFCOMM 监听，客户端按同一 UUID 即可命中
                tmp = bluetoothAdapter.listenUsingRfcommWithServiceRecord(SPP_NAME, SPP_UUID);
                XLog.d(TAG, "listen rfcomm 创建成功, name:" + SPP_NAME + ", uuid:" + SPP_UUID);
            } catch (IOException e) {
                // 常见原因：蓝牙刚开未就绪 / 上一实例的服务记录未释放干净；不抛出，交给重试逻辑
                XLog.e(TAG, "listen rfcomm fail", e);
            }
            serverSocket = tmp;
            isAcceptThreadAlive = true;
        }

        @SuppressLint("MissingPermission")   // getRemoteDevice().getAddress() 在 Android 12+ 需 BLUETOOTH_CONNECT
        @Override
        public void run() {
            // listen 创建失败：本线程无事可做，标记不存活并延迟重试（蓝牙暂时不可用可自愈）
            if (serverSocket == null) {
                XLog.e(TAG, "serverSocket == null，本次监听启动失败，稍后重试");
                isAcceptThreadAlive = false;
                scheduleAcceptRetry();
                return;
            }
            BluetoothSocket socket;
            while (enableSwitch && !isInterrupted()) {
                socket = null;
                try {
                    XLog.d(TAG, "accept 开始阻塞，等待客户端连接");
                    socket = serverSocket.accept();   // 无限阻塞；cancel() 关闭 socket 时抛 IOException 唤醒
                } catch (IOException e) {
                    XLog.e(TAG, "accept阻塞被关闭：" + e.getMessage());
                    break;                            // 被 cancel/蓝牙关闭/射频异常，统一走退出收尾
                }
                if (socket != null) {
                    // 单连接模型：先关闭上一个连接，避免僵尸链路同时向 UI 写数据
                    if (connectedThread != null) {
                        XLog.i(TAG, "新客户端接入：取消并关闭上一条连接线程");
                        connectedThread.cancel();
                    }
                    String address = safeRemoteAddress(socket);
                    XLog.d(TAG, "收到客户端连接：" + address);
                    connectedThread = new ConnectedThread(socket);
                    connectedThread.start();
                    dispatchConnect(address);
                }
            }
            isAcceptThreadAlive = false;
            closeServerSocketQuietly();
            // 自愈：异常退出且总开关仍开着（说明不是用户停止）→ 延迟重新拉起监听。
            // 旧版此处直接卡死：enableSwitch=true 导致 startServer 短路，永远无法恢复。
            XLog.i(TAG, "AcceptThread 退出：开关=" + enableSwitch + (enableSwitch
                    ? "，" + ACCEPT_RETRY_DELAY_MS + "ms 后调度重新监听"
                    : "（人为 stopServer，不再重试）"));
            if (enableSwitch) {
                scheduleAcceptRetry();
            }
        }

        /**
         * 调度延迟重开监听。
         *
         * <p>借内部 mainHandler postDelayed 实现“定时”，避免为一次重试专门起线程；
         * 真正的重启动作收敛到 {@link #restartAcceptIfNeeded()}，在实例锁内二次确认，
         * 确保与手动 start/stop 串行。</p>
         */
        private void scheduleAcceptRetry() {
            mainHandler.postDelayed(BluetoothNotifyServerManager.this::restartAcceptIfNeeded,
                    ACCEPT_RETRY_DELAY_MS);
        }

        /** 静默关闭服务套接字：close 会使阻塞中的 accept 抛 IOException，是唤醒本线程的唯一手段 */
        private void closeServerSocketQuietly() {
            try {
                if (serverSocket != null) {
                    serverSocket.close();
                }
            } catch (IOException e) {
                XLog.e(TAG, "accept 被关闭/异常  " + e.getMessage());
            }
        }

        /** 请求停止监听：关 socket 唤醒 accept 阻塞 + interrupt 双保险 */
        public void cancel() {
            closeServerSocketQuietly();
            interrupt();
        }
    }

    /**
     * 已建立连接后的读取线程：本服务的业务主体，"收到提醒消息"全靠它。
     *
     * <p>工作模型：run() 里 while 循环 readLine() 阻塞读取，收到整行即调
     * {@link #parseMsg(String)} 分发；任何退出路径（对端断开 / 读异常 / 被 cancel /
     * 开关关闭）都会收敛到统一的收尾：按需回调断开 + 释放流与 socket。</p>
     *
     * <p>writer 只用于回 PONG 保活响应，正常业务方向始终是"客户端 → 码表"；
     * 输出流创建失败不影响提醒接收（仅保活能力降级）。</p>
     */
    private class ConnectedThread extends Thread {

        /** 已连接的业务数据通道 */
        private final BluetoothSocket socket;

        /** 按 UTF-8 逐行解码输入流的读取器；构造失败为 null，run 判空直接退出 */
        private BufferedReader reader;

        /** 仅用于回写 PONG；null 时保活探测静默不可用 */
        private OutputStream writer;

        /** 本线程运行标志。volatile：cancel()（主线程）与读循环（本线程）跨线程交互 */
        private volatile boolean isConnectedRunning = true;

        ConnectedThread(BluetoothSocket sock) {
            socket = sock;
            BufferedReader tmpReader = null;
            OutputStream tmpWriter = null;
            try {
                tmpReader = new BufferedReader(
                        new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                tmpWriter = socket.getOutputStream();
                XLog.d(TAG, "输入/输出流创建成功");
            } catch (IOException e) {
                XLog.e(TAG, "读取流初始化失败，连接断开  " + e.getMessage());
                // 流都拿不到的链路没有保留价值：立即关闭 socket，让客户端能感知失败并重连
                try {
                    sock.close();
                } catch (IOException ex) {
                    ex.printStackTrace();
                }
            }
            reader = tmpReader;
            writer = tmpWriter;
            XLog.i(TAG, "ConnectedThread 创建：对端=" + safeRemoteAddress(sock)
                    + "，输入流=" + (tmpReader != null ? "就绪" : "失败!")
                    + "，输出流(PONG)=" + (tmpWriter != null ? "就绪" : "不可用，保活降级"));
        }

        @Override
        public void run() {
            XLog.d(TAG, "开始...  reader = " + reader + ",  isConnectedRunning = " + isConnectedRunning
                    + ",  enableSwitch = " + enableSwitch + ",  isInterrupted = " + isInterrupted());
            // 流打开失败直接退出，防止空指针
            if (reader == null) {
                XLog.e(TAG, "reader == null，直接退出读写线程");
                if (enableSwitch) {
                    // 仅在"非人为停止"时提示断开：人为关开关走 stopServer，UI 状态由开关自身收敛
                    dispatchDisconnect();
                }
                return;
            }
            String line;
            while (isConnectedRunning && enableSwitch && !isInterrupted()) {
                try {
                    // readLine 阻塞直到攒满一个完整行（\n / \r\n）：
                    // 协议要求客户端每帧必须带行尾符，否则本行永远"读不出来"
                    XLog.d(TAG, "阻塞循环读取消息");
                    line = reader.readLine();
                    if (line == null) {
                        // readLine 返回 null = 输入流 EOF = 客户端正常关闭了连接
                        XLog.d(TAG, "readLine返回null，对端断开连接");
                        break;
                    }
                    if (line.trim().isEmpty()) {
                        XLog.d(TAG, "忽略空帧（客户端心跳占位或粘包残留）");
                        continue;   // 容忍空行/纯 \r 帧，不计为"未知报文"刷屏
                    }
                    XLog.d(TAG, "收到一行报文：" + line);
                    if ("PING".equals(line.trim())) {
                        XLog.i(TAG, "命中 PING 保活帧，回 PONG 不进业务分发");
                        replyPong();    // 保活探测：原样回 PONG 行，不进业务分发
                        continue;
                    }
                    parseMsg(line);
                } catch (IOException e) {
                    // 读异常：对端异常断电/超出射频范围时最常见，视为链路失效
                    XLog.e(TAG, "读取报文异常：" + e.getMessage());
                    break;
                }
            }
            isConnectedRunning = false;
            releaseResource();
            // 断开回调的双重过滤（顺序也重要：先释放资源再做判定，缩小与替换竞态的窗口）：
            // ① enableSwitch==false：用户关总开关导致的人为停止，UI 状态由开关自身收敛；
            // ② connectedThread != this：本线程是被“新连接踢掉”的旧链路（单连接替换），
            //    此时新链路刚回调过 onConnect，若再补一刀 onDisconnect，
            //    UI 会在新连接建立后被错误显示为“已断开”——这是旧实现的真实竞态 bug。
            if (enableSwitch && connectedThread == this) {
                XLog.i(TAG, "读线程退出判定：链路故障 → 通知 UI onDisconnect");
                dispatchDisconnect();
            } else {
                XLog.i(TAG, "读线程退出判定：不补发断开回调（人为停止=" + !enableSwitch
                        + "，已被新连接顶替=" + (connectedThread != this) + "）");
            }
        }

        /**
         * 回写 PONG 行响应保活探测。
         * 写失败说明链路已死（对端不存在）：置停止标志；本方法运行在读线程自身，
         * 下一次 while 条件检查即退出，收尾的 releaseResource 会关闭 socket 完成收敛。
         */
        private void replyPong() {
            if (writer == null) return;
            try {
                writer.write("PONG\n".getBytes(StandardCharsets.UTF_8));
                writer.flush();
                XLog.d(TAG, "PONG 已回写客户端");
            } catch (IOException e) {
                XLog.e(TAG, "回写PONG失败，链路已断开：" + e.getMessage());
                isConnectedRunning = false;
            }
        }

        /** 释放顺序：先流后 socket；close socket 同时会使阻塞的 readLine 立即抛异常退出 */
        private void releaseResource() {
            try {
                if (reader != null) {
                    reader.close();
                }
                if (writer != null) {
                    writer.close();
                }
                if (socket != null) {
                    socket.close();
                }
            } catch (IOException e) {
                XLog.e(TAG, "释放socket流异常", e);
            }
        }

        /**
         * 解析并分发业务报文（协议定义以客户端实现为权威，见类头文档）。
         *
         * <p>解析策略全部基于 indexOf/substring"取到行尾"，而不是 split 下标：
         * <ul>
         *     <li>CALL：'num=' 之后的全部内容为号码（号码本身不含 '|'，直接 trim 即可）；</li>
         *     <li>SMS：sender 到下一个 '|' 截止；content 之后的全部内容为正文 ——
         *     这样正文含 '|' 时不再被截断（旧版 split("\\|") 取 [2] 的缺陷）。</li>
         * </ul>
         * 所有格式异常只记日志并丢弃该帧，不影响后续报文接收；正文含换行的短信
         * 会被拆帧，协议约定由发送端在发出前清洗（\n/\r → 空格）。</p>
         *
         * @param data readLine 得到的一整行报文（已去除行尾符，非空）
         */
        private void parseMsg(String data) {
            if (data.startsWith("CALL|")) {
                // 取 "CALL|" 之后的字段区，定位 "num=" 后全部内容为号码
                String body = data.substring("CALL|".length());
                int idx = body.indexOf("num=");
                String num = idx >= 0 ? body.substring(idx + 4).trim() : "";
                if (num.isEmpty()) {
                    XLog.e(TAG, "CALL报文格式异常（缺少号码）：" + data);
                    return;   // 丢弃该帧，链路保持
                }
                XLog.i(TAG, "CALL 解析成功：号码=" + num + "，原文=[" + data + "]");
                dispatchCall(num);
            } else if (data.startsWith("SMS|")) {
                int senderIdx = data.indexOf("sender=");
                int contentIdx = data.indexOf("content=");
                // 两个字段都必须存在，且按协议顺序 sender 在 content 之前
                if (senderIdx < 0 || contentIdx < 0 || contentIdx <= senderIdx) {
                    XLog.e(TAG, "SMS报文格式异常，缺少字段：" + data);
                    return;
                }
                // sender：从 "sender=" 之后取到下一个 '|'（或行尾，容错缺 content 的旧包）
                String afterSender = data.substring(senderIdx + "sender=".length());
                int bar = afterSender.indexOf('|');
                String sender = (bar >= 0 ? afterSender.substring(0, bar) : afterSender).trim();
                // content："content=" 之后全部内容即正文，天然保留正文中的 '|'
                String content = data.substring(contentIdx + "content=".length()).trim();
                if (sender.isEmpty() && content.isEmpty()) {
                    XLog.e(TAG, "SMS报文字段为空：" + data);
                    return;
                }
                XLog.i(TAG, "SMS 解析成功：发送方=[" + sender + "]，正文(" + content.length()
                        + "字符)=[" + content + "]");
                dispatchSms(sender, content);   // 分参直传，调用方不再需要拆 "sender|content" 字符串
            } else {
                // 未知前缀：可能是协议外调试字符或拆帧残留，记录原文便于对端排查
                XLog.w(TAG, "未知报文类型：" + data);
            }
        }

        /**
         * 请求停止本连接：置标志 + interrupt + close socket。
         * close socket 是关键一步 —— readLine 的阻塞只能靠流/链路关闭来打断，
         * 单纯 interrupt() 对底层 native 阻塞无效，会出现"线程 cancel 了但还挂着"。
         */
        public void cancel() {
            isConnectedRunning = false;
            interrupt();
            releaseResource();
        }
    }
}
