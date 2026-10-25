package com.hjst.gather;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

import com.elvishew.xlog.XLog;

import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;

/**
 * WebSocket 长连接前台服务。
 *
 * <p>职责：作为整 App 与云端（{@value #WS_URL}）之间唯一的常驻双向通道，负责连接的建立、
 * 保活、断线重连，并把收发的消息以静态监听器的形式分发给前台页面（如长连接测试页、
 * 小灯控制页）。页面本身不持有 WebSocket，只需通过本类的静态方法收发消息、查询状态。</p>
 *
 * <p>核心设计：</p>
 * <ol>
 *     <li><b>前台服务保活</b>：{@code onCreate} 里立刻升级为带常驻通知的前台服务，
 *     规避 Android 8+ 的后台限制与低内存查杀。</li>
 *     <li><b>双层心跳</b>：OkHttp 自带的 {@code pingInterval}（协议层 ping/pong 控制帧）
 *     负责探活与保活；额外的定时文本心跳（{@value #HEARTBEAT_MESSAGE}）用于满足部分
 *     服务端"必须周期性收到业务包"的保活要求。两者互补。</li>
 *     <li><b>指数退避重连</b>：连接失败或被关闭后统一走 {@link #handleDisconnect()}，
 *     重连间隔 2s→4s→8s… 封顶 32s，连接成功后计数归零，避免网络长时间不可用时高频空连。
 *     用户回到前台页面时可经 {@link #reconnectNow()} 跳过剩余等待立即重连。</li>
 *     <li><b>单实例</b>：通过静态 {@code instance} 暴露自身，供静态方法 {@code sendMessage}
 *     等访问当前活动连接。</li>
 * </ol>
 *
 * <p>线程说明：OkHttp 的 {@link WebSocketListener} 回调运行在 OkHttp 内部线程，
 * 所有对外分发（连接状态、消息）都通过 {@code mainHandler} 切回主线程，页面可直接操作 UI。</p>
 */
public class HjService extends Service {

    private static final String TAG = "HjService";

    /** WebSocket 服务器地址，公开供页面展示与统一引用 */
    public static final String WS_URL = "ws://120.24.169.197:8081/";

    /** 协议层 ping 帧发送间隔（秒）：由 OkHttp 自动收发控制帧，主要用于探测死链 */
    private static final long PING_INTERVAL_SECONDS = 10;
    /** 文本业务心跳发送间隔（秒）：向服务端发送可读心跳包，防止服务端因长时间无业务包而断开 */
    private static final long HEARTBEAT_PERIOD_SECONDS = 10;
    /** 文本心跳内容，如服务端约定的心跳字段不同，改此常量即可 */
    private static final String HEARTBEAT_MESSAGE = "ping";

    /** 重连基础间隔（毫秒）：实际间隔 = 该值 × 2^失败次数，封顶 {@link #MAX_RECONNECT_DELAY_MS} */
    private static final long RECONNECT_DELAY_MS = 2_000;
    /** 重连间隔上限（毫秒）：指数退避的最大等待，避免长时间断网时重连间隔无限增大 */
    private static final long MAX_RECONNECT_DELAY_MS = 32_000;

    /** 前台服务通知的 notifId 与渠道号，与其它服务错开避免相互覆盖 */
    private static final int NOTIFICATION_ID = 1002;
    private static final String CHANNEL_ID = "hj_service_websocket";

    /**
     * 连接状态变化回调。服务连接成功/断开时在主线程触发，供页面刷新"已连接/连接中/未连接"等 UI。
     */
    public interface OnConnectionStateListener {
        /**
         * @param connected true=通道已建立可收发；false=已断开或正在重连
         */
        void onConnectionStateChanged(boolean connected);
    }

    /**
     * 消息收发回调。用于测试页展示原始报文、控制页解析业务下行（如小灯状态）。
     * 两个方法均在主线程触发。
     */
    public interface OnMessageListener {
        /**
         * 收到服务端下行消息（原始文本，未做业务解析）。
         * @param text 服务端发来的文本内容
         */
        void onMessageReceived(String text);

        /**
         * 本地发出的上行消息回调（包含手动发送的指令与自动心跳）。
         * @param text 实际写入发送队列的文本内容
         */
        void onMessageSent(String text);
    }

    // 监听器声明为 static + volatile：由页面注册，OkHttp 子线程读取，需保证可见性；
    // 同一时刻仅有一个前台 Fragment（MainActivity 用 replace 加载），故单引用即可。
    private static volatile OnConnectionStateListener stateListener;
    private static volatile OnMessageListener messageListener;

    private OkHttpClient okHttpClient;
    private WebSocket webSocket;
    /** 手动关闭标记：服务 onDestroy 时置 true，阻止断线回调再触发重连（区分"主动停"与"意外断"） */
    private volatile boolean manualClose = false;
    /** 当前通道是否可用（握手成功且未关闭）；volatile 因主线程读、OkHttp 线程写 */
    private volatile boolean connected = false;
    /** 是否有一次握手在途（已发起、尚未成功/失败）；用于避免外部"催连"打断正在建立的链路 */
    private volatile boolean connecting = false;
    /** 连续失败次数，用于计算指数退避重连间隔；连接成功后清零 */
    private volatile int reconnectAttempts = 0;

    /** 主线程 Handler：承载心跳、重连延时任务，以及把回调切回主线程分发 */
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    /**
     * 文本心跳定时任务：每 {@link #HEARTBEAT_PERIOD_SECONDS} 秒执行一次。
     * 仅在已连接时真正发送；无论是否发送都会重新排队，保持固定节拍。
     */
    private final Runnable heartbeatRunnable = new Runnable() {
        @Override
        public void run() {
            if (connected && webSocket != null) {
                boolean sent = webSocket.send(HEARTBEAT_MESSAGE);
                // 发送成功才回调，避免页面记录未真正发出的消息
                if (sent) notifyMessageSent(HEARTBEAT_MESSAGE);
                XLog.d(TAG + ", 发送心跳: ping, 结果=" + (sent ? "成功" : "失败"));
            }
            mainHandler.postDelayed(this, HEARTBEAT_PERIOD_SECONDS * 1000);
        }
    };

    /** 重连任务：到点后直接复用 connect() 重新发起握手 */
    private final Runnable reconnectRunnable = this::connect;

    /**
     * 启动长连接服务（幂等）。使用 {@code startForegroundService} 以兼容 Android 8+ 后台启动限制。
     * @param context 任意上下文（Application/Activity/Fragment 均可）
     */
    public static void start(Context context) {
        context.startForegroundService(new Intent(context, HjService.class));
    }

    /**
     * 停止长连接服务。会触发 {@link #onDestroy()} 置 {@code manualClose}，
     * 从而优雅关闭连接且不再重连。
     * @param context 任意上下文
     */
    public static void stop(Context context) {
        context.stopService(new Intent(context, HjService.class));
    }

    /**
     * 注册/注销连接状态监听。传 null 注销。页面应在 onResume 注册、onPause/ onDestroyView 注销。
     */
    public static void setOnConnectionStateListener(@Nullable OnConnectionStateListener listener) {
        stateListener = listener;
    }

    /**
     * 注册/注销消息收发监听。传 null 注销。用法同连接状态监听。
     */
    public static void setOnMessageListener(@Nullable OnMessageListener listener) {
        messageListener = listener;
    }

    /**
     * 当前通道是否可用。服务未启动时返回 false。
     */
    public static boolean isConnected() {
        return instance != null && instance.connected;
    }

    /**
     * 长连接服务是否处于运行生命周期内（已创建且未销毁），用于页面区分"未启动"与"启动中/连接中"。
     */
    public static boolean isRunning() {
        return instance != null;
    }

    /**
     * 催一次立即重连：用于用户回到前台页面时，跳过指数退避剩余的等待时间。
     *
     * <p>断线重连按 2s→4s→…→32s 退避，若恰好在长时间等待中进入控制页，界面会停在
     * "连接中…"很久。本方法在主线程判定：服务在跑、非主动停止、当前既未连接也没有握手在途时，
     * 取消未到点的重连定时任务并立刻连一次；否则什么都不做，避免打断正在建立的链路。</p>
     */
    public static void reconnectNow() {
        HjService service = instance;
        if (service == null || service.manualClose) return;
        service.mainHandler.post(() -> {
            HjService s = instance;
            if (s == null || s.manualClose) return;
            if (s.connected || s.connecting) return;          // 已连通或握手在途，无需干预
            XLog.d(TAG + ", 页面回到前台，跳过退避立即重连");
            s.mainHandler.removeCallbacks(s.reconnectRunnable); // 撤销未到点的定时重连，避免连两次
            s.reconnectAttempts = 0;                            // 视为新一轮主动连接，退避重新从最短间隔起算
            s.connect();
        });
    }

    /** 单实例引用，onCreate 赋值、onDestroy 清空，静态方法据此访问当前连接 */
    private static HjService instance;

    /** 不提供绑定能力，纯启动式前台服务 */
    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        manualClose = false;
        // 必须在发起任何后台工作前先升级前台服务，否则 Android 8+ 可能在后台直接杀掉进程
        startAsForegroundService();

        // readTimeout=0：WebSocket 是长连接，不能因"长时间没有下行数据"而判定读取超时；
        // pingInterval：由 OkHttp 周期发送控制帧，配合下面的文本心跳共同维持链路
        okHttpClient = new OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.SECONDS)
                .writeTimeout(10, TimeUnit.SECONDS)
                .pingInterval(PING_INTERVAL_SECONDS, TimeUnit.SECONDS)
                .build();

        connect();
        mainHandler.postDelayed(heartbeatRunnable, HEARTBEAT_PERIOD_SECONDS * 1000);
        XLog.d(TAG + ", 服务已创建，开始连接: " + WS_URL);
    }

    @Override
    public int onStartCommand(@Nullable Intent intent, int flags, int startId) {
        // START_STICKY：进程被系统回收后，系统在资源允许时会重建服务，配合重连机制尽量维持长连接
        return START_STICKY;
    }

    /**
     * 发起一次 WebSocket 握手。
     *
     * <p>先取消上一条仍在握手中/旧连接的 WebSocket，避免重连时连接对象泄漏或并存。
     * 所有连接生命周期事件都在匿名 {@link WebSocketListener} 内处理。</p>
     *
     * <p><b>陈旧回调防护</b>：{@code cancel()} 旧连接后，OkHttp 仍会在其线程上回调
     * {@code onClosed/onFailure}。这类"属于上一条连接"的事件若不加区分，会把刚建立的新连接
     * 误判为断线并立即再连一次，故每个生命周期回调先用 {@code HjService.this.webSocket != webSocket}
     * 判断是否已被新连接取代，是则忽略。</p>
     */
    private void connect() {
        if (manualClose) return;                 // 服务已主动停止，不再重连
        if (webSocket != null) {                 // 取消上一条连接，防止泄漏
            webSocket.cancel();
            webSocket = null;
        }
        connected = false;                        // 新连接建立前先置为未连接
        connecting = true;                        // 标记握手在途，直至 onOpen/onClosed/onFailure
        Request request = new Request.Builder().url(WS_URL).build();
        webSocket = okHttpClient.newWebSocket(request, new WebSocketListener() {
            @Override
            public void onOpen(@NonNull WebSocket webSocket, @NonNull Response response) {
                if (HjService.this.webSocket != webSocket) return;   // 已被更新的连接取代，忽略
                webSocket.send("{\"role\":\"APP\"}");
                // 握手成功，链路可用
                XLog.d(TAG + ", 连接成功: " + WS_URL);
                connecting = false;
                connected = true;
                reconnectAttempts = 0;            // 成功后重置退避计数
                notifyState(true);
            }

            @Override
            public void onMessage(@NonNull WebSocket webSocket, @NonNull String text) {
                // 收到服务端文本下行：原样分发给页面，业务解析交由页面自行处理
                XLog.d(TAG + ", 收到消息: " + text);
                notifyMessageReceived(text);
                // 若要在此集中处理业务（如小灯状态），可解析后走专门回调
            }

            @Override
            public void onMessage(@NonNull WebSocket webSocket, @NonNull ByteString bytes) {
                // 二进制下行暂只记录长度；如需处理可转 Hex/JSON 后再分发
                XLog.d(TAG + ", 收到二进制消息, 字节数=" + bytes.size());
            }

            @Override
            public void onClosing(@NonNull WebSocket webSocket, int code, @NonNull String reason) {
                // 服务端发起关闭：回一个 Close(1000) 完成标准四次挥手，随后 onClosed 触发
                XLog.d(TAG + ", 服务端关闭连接中: code=" + code + ", reason=" + reason);
                webSocket.close(1000, null);
            }

            @Override
            public void onClosed(@NonNull WebSocket webSocket, int code, @NonNull String reason) {
                if (HjService.this.webSocket != webSocket) return;   // 旧连接的关闭，与当前链路无关
                // 关闭完成：视为断线，进入统一重连调度
                XLog.d(TAG + ", 连接已关闭: code=" + code + ", reason=" + reason);
                connecting = false;
                handleDisconnect();
            }

            @Override
            public void onFailure(@NonNull WebSocket webSocket, @NonNull Throwable t, @Nullable Response response) {
                if (HjService.this.webSocket != webSocket) {
                    // 多为重连时主动 cancel() 上一条连接产生的"已取消"回调，不代表当前链路故障
                    XLog.d(TAG + ", 忽略已废弃连接的失败回调: " + t.getMessage());
                    return;
                }
                // 连接失败/异常：同样交给重连调度（网络不可用时会被反复退避重试）
                XLog.e(TAG + ", 连接失败: " + t.getMessage());
                connecting = false;
                handleDisconnect();
            }
        });
    }

    /**
     * 断线统一处理：更新状态、通知页面，并按指数退避安排下一次重连。
     *
     * <p>退避算法：{@code delay = min(RECONNECT_DELAY_MS × 2^min(attempts,4), MAX)}，
     * 即 2s、4s、8s、16s、32s 后封顶 32s。重复调度前先 removeCallbacks 去重。</p>
     */
    private void handleDisconnect() {
        if (manualClose) return;                 // 主动停止不重连
        connected = false;
        notifyState(false);

        long delay = Math.min(RECONNECT_DELAY_MS * (1L << Math.min(reconnectAttempts, 4)),
                MAX_RECONNECT_DELAY_MS);
        reconnectAttempts++;
        XLog.d(TAG + ", 将在 " + delay / 1000 + " 秒后重连（第 " + reconnectAttempts + " 次）");
        mainHandler.removeCallbacks(reconnectRunnable);
        mainHandler.postDelayed(reconnectRunnable, delay);
    }

    /** 把连接状态切主线程分发给已注册的监听器 */
    private void notifyState(boolean state) {
        OnConnectionStateListener listener = stateListener;
        if (listener != null) {
            mainHandler.post(() -> listener.onConnectionStateChanged(state));
        }
    }

    /**
     * 把下行消息切主线程分发给监听器。
     * 静态方法且需从 {@code instance} 取主线程 Handler，故对 listener/instance 双重判空。
     */
    private static void notifyMessageReceived(String text) {
        OnMessageListener listener = messageListener;
        HjService service = instance;
        if (listener != null && service != null) {
            service.mainHandler.post(() -> listener.onMessageReceived(text));
        }
    }

    /** 把上行发送事件切主线程分发给监听器（供页面回显"已发出"的消息） */
    private static void notifyMessageSent(String text) {
        OnMessageListener listener = messageListener;
        HjService service = instance;
        if (listener != null && service != null) {
            service.mainHandler.post(() -> listener.onMessageSent(text));
        }
    }

    /**
     * 向服务端发送一条文本消息（页面上行指令的唯一出口）。
     *
     * @param text 待发送文本（如控制指令 JSON）
     * @return true=已成功写入 OkHttp 发送队列并触发发送回调；
     *         false=服务未启动/未连接/连接不可用。注意 true 仅代表"入队成功"，
     *         不代表服务端已收到（端到端确认需依赖业务回传）。
     */
    public static boolean sendMessage(String text) {
        HjService service = instance;
        if (service == null || !service.connected || service.webSocket == null) {
            XLog.e(TAG + ", 发送失败：连接不可用");
            return false;
        }
        boolean sent = service.webSocket.send(text);
        if (sent) notifyMessageSent(text);
        return sent;
    }

    /**
     * 升级为前台服务：创建低优先级通知渠道并 startForeground。
     * Android 14(API 34)+ 必须声明 {@code FOREGROUND_SERVICE_TYPE_DATA_SYNC} 类型，
     * 否则抛异常；故按版本分支分别调用。点击通知回到 MainActivity。
     */
    private void startAsForegroundService() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "长连接服务", NotificationManager.IMPORTANCE_LOW);
            channel.setShowBadge(false);
            getSystemService(NotificationManager.class).createNotificationChannel(channel);
        }

        Intent tapIntent = new Intent(this, MainActivity.class);
        PendingIntent contentIntent = PendingIntent.getActivity(
                this, 0, tapIntent, PendingIntent.FLAG_IMMUTABLE);

        Notification notification = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(getString(R.string.app_name))
                .setContentText("长连接服务运行中")
                .setContentIntent(contentIntent)
                .setOngoing(true)                              // 常驻不可滑动清除
                .setPriority(NotificationCompat.PRIORITY_LOW)  // 低打扰
                .build();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        manualClose = true;                 // 关键：置位后断线回调不再触发重连
        instance = null;                    // 释放单实例引用，避免静态持有已销毁服务
        mainHandler.removeCallbacks(heartbeatRunnable);
        mainHandler.removeCallbacks(reconnectRunnable);
        if (webSocket != null) {
            // 发送标准关闭帧(1000=正常关闭)，优雅断开
            webSocket.close(1000, "service destroy");
            webSocket = null;
        }
        connected = false;
        connecting = false;
        notifyState(false);
        XLog.d(TAG + ", 服务已停止，连接已关闭");
    }
}
