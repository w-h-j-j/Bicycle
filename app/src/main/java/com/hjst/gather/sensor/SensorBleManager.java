package com.hjst.gather.sensor;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.os.SystemClock;
import android.text.TextUtils;

import androidx.core.content.ContextCompat;

import com.elvishew.xlog.XLog;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 多传感器 BLE 管理器 —— 扫描 + 多路并发 GATT 连接 + CSC/HRS/CP 数据解析上报 + SP 保存自动重连。
 *
 * <p><b>多路并发的三个硬坑（本类的设计出发点）</b>：</p>
 * <ol>
 *     <li>同一时刻发起多个 connectGatt 极易集体返回 status=133（栈资源/时序问题），
 *     因此连接请求进 {@link #connectQueue} 串行泵，每路错峰 {@link #CONNECT_STAGGER_MS}，
 *     且一路要占住泵直到订阅完成（READY）才放行——连上就放行会让下一路的 connectGatt
 *     撞上本路的服务发现/写特征，正是 133 的典型成因；各路 READY 之后收数据完全并行；</li>
 *     <li>只 disconnect 不 close 会泄漏 GATT 槽位（常见上限 7 路），几轮之后一路都连不上，
 *     因此断开统一在单线程池 {@code sensor-ble-io} 里 disconnect+close 成对执行，
 *     绝不放主线程（同步拆链有 ANR 风险）；</li>
 *     <li>GATT 与扫描回调都由 binder 线程池投递，而链路状态机全是普通集合，
 *     所以每个回调第一步都是 {@code mainHandler.post} 把整段处理挪回主线程
 *     （单设备时 binder 常复用同一根线程，这条竞态看不出来，多设备立刻现形）。</li>
 * </ol>
 *
 * <p><b>一只设备没电不得拖死另一只</b>（真实场景：心率带没电 + 速度踏频正常，
 * 后续还会并上功率计，最多 7 路同时在线）：
 * ① 串行泵按"最近见过广播"排序，永不广播的设备自然排到最后；
 * ② 只在"确实见过广播且已过期"时才用 5s 快速失败，冷启动没记录时按全程超时等，
 * 不把活设备误掐；③ 进入列表页先扫一轮再决定连接顺序，避免没电的那一路顶在前面；
 * ④ CONNECTED 之后仍留着看门狗守订阅，不会卡在"已连接"白占名额；
 * ⑤ GATT 回调一律收敛主线程，一路的 133/掉线踩不坏另一路的状态；
 * ⑥ 槽位按实际占用计数，连不上的条目不占额度。各路 READY 之后收数据完全并行。</p>
 *
 * <p><b>一路设备的完整生命周期</b>：connect → 串行泵取（优先最近见过广播的）→ doConnect
 * → 建链超时看门狗（醒着的 12s / 没广播的 5s 快速失败）→ CONNECTED 后看门狗改挂 8s 守到
 * READY → 服务发现（按 {@link SensorType} 表匹配，已保存的类型优先）→ 写 CCCD → READY
 * → 通知帧解析上报。任一环失败或被超时都走 onConnectFailed → 指数退避 + 补连扫描。</p>
 *
 * <p><b>保存与自动重连</b>：搜索页点行连接即 {@link #saveSensor} 落 SP；
 * 列表页进入调 {@link #autoConnectSaved()} 把保存过的设备全部连上；
 * 意外断线按指数退避 2s→32s 自动重连，手动断开/删除则摘除不再重连。</p>
 *
 * <p><b>蓝牙开关自愈</b>：低端平台（如 MT6761/Android 8.1 的 MTK BLE 栈）在蓝牙被关闭时
 * 常常不回 {@code onConnectionStateChange}，链路会永久僵在 CONNECTING/SUBSCRIBING/READY，
 * 退避重连又在"蓝牙未开启"处直接返回，表现为关蓝牙再开之后传感器再也不上数、
 * 必须手动扫一次才复活。故本类常驻监听 {@link BluetoothAdapter#ACTION_STATE_CHANGED}：
 * 关闭时复位全部链路并丢弃 scanner，打开时先扫一轮再按"业务想连 + 保存列表"双路自动补连。</p>
 *
 * <p><b>回调多播</b>：{@link Listener} 是一张表而不是一个槽，列表页、搜索页、资料页可以同时在册，
 * 同一帧逐家各派一次。因此页面必须自己负责在册与摘除（{@code onDestroyView} 里
 * {@link #removeListener(Listener)}，重新可见时再 {@link #setListener(Listener)}）——
 * 别指望"下一个页面注册会把我顶掉"，那种写法现在等于把已销毁页面留在表里收数据。</p>
 *
 * <p><b>线程模型</b>：公开方法须主线程调用；GATT/扫描/蓝牙状态回调一律先切主线程再动状态机；
 * 对外回调同样在主线程。</p>
 */
public class SensorBleManager {

    private static final String TAG = "SENSOR_BLE";

    /** 链路状态机 */
    public static final int STATE_DISCONNECTED = 0;
    public static final int STATE_CONNECTING = 1;
    public static final int STATE_CONNECTED = 2;
    public static final int STATE_SUBSCRIBING = 3;
    public static final int STATE_READY = 4;

    /** 客户端特征配置描述符：订阅 notify 必须写它，只调 setCharacteristicNotification 不生效 */
    private static final UUID UUID_CCCD = SensorCodec.uuid16(0x2902);

    /** 单路建链全程超时：底层不回调时链路会永远挂着，必须自己掐掉，否则串行泵被卡死 */
    private static final long CONNECT_TIMEOUT_MS = 12_000L;
    /**
     * 对端近期没出现过广播时的建链超时。
     *
     * <p>串行泵只有一路握手名额，而没电/没醒的设备 connectGatt 必然挂满全程才失败。
     * 实测场景就是"心率带没电 + 速度踏频正常"：让几乎不可能成的请求占满 12s，
     * 同队列里活着的设备就得干等。对端不广播时 5s 内也不会有回调，快速失败后
     * 照常进退避，最终结果不变，但把活设备的等待时间压掉一大半。</p>
     */
    private static final long STALE_CONNECT_TIMEOUT_MS = 5_000L;
    /** 判定"对端醒着"的广播新鲜度窗口 */
    private static final long ADV_FRESH_MS = 12_000L;
    /**
     * 收到测量帧时刷新"醒着"记录的最小间隔。
     *
     * <p>能推数据是比广播更强的存活证据。不刷新的话，链路连着的时候补连扫描早停了，
     * advSeenMs 里的时间戳会一路老化到超过 {@link #ADV_FRESH_MS}，这台活设备一旦掉线
     * 反被泵判成"睡着"而走 5s 快速失败，白白多退避一轮。</p>
     */
    private static final long ADV_ALIVE_REFRESH_MS = 5_000L;
    /**
     * 链路从握手成功到订阅完成（READY）的超时。
     *
     * <p>原实现在 CONNECTED 处就把看门狗取消了，可 discoverServices / writeDescriptor
     * 在低端栈上不回调是常态——那一之后链路会永久停在"已连接"却一帧数据都收不到，
     * 既不重试也不报错，UI 还显示已连接。多设备并发时撞上的概率成倍上升，必须补这道闸。</p>
     */
    private static final long READY_TIMEOUT_MS = 8_000L;
    /** 两路连接之间的错峰间隔：见类注释坑 1 */
    private static final long CONNECT_STAGGER_MS = 900L;
    /** 断线重连退避起点与封顶：与长连接、SPP 模块同口径，指数翻倍 */
    private static final long RECONNECT_BASE_MS = 2_000L;
    private static final long RECONNECT_MAX_MS = 32_000L;
    /** 扫描结果合并上屏节流 */
    private static final long SCAN_FLUSH_MS = 300L;
    /** 扫描自动停止：忘了关会持续耗电，且扫描与连接抢同一射频会压低连接成功率 */
    private static final long SCAN_AUTO_STOP_MS = 15_000L;
    /**
     * 补连窗口扫描：链路断着时，设备是否醒着无从得知，盲连只能等 12s 看门狗掐超时，
     * 一轮退避下来常常全部空转；而"扫描见到广播→撤销退避立即重连"才是真正抢回建链时机的路径。
     * 故在退避等待期自己短扫一下。实测（MT6761/Android 8.1）：连上的瞬间总是扫描先见到广播那一刻。
     */
    private static final long BURST_SCAN_MS = 6_000L;
    /** 两次补连扫描的最小间隔：连着扫太费电，骑行中链路是活的也不会触发 */
    private static final long BURST_SCAN_GAP_MS = 20_000L;
    /** 蓝牙恢复后留给"先摸清谁在广播"的窗口：醒着的传感器 1s 内必出一帧广播，2s 足够 */
    private static final long BT_RECOVER_SCAN_MS = 2_000L;
    /** 扫描列表容量上限 */
    private static final int MAX_SCAN_ITEMS = 80;
    /** 同时保有的连接上限：多数栈实测 7 路左右，超发只会让所有路一起失败 */
    private static final int MAX_GATT_LINKS = 7;
    /** 关闭记录保留时长：超过即认为栈已回收 */
    private static final long CLOSING_KEEP_MS = 20_000L;

    private static SensorBleManager instance;

    private final Context appContext;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService ioWorker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "sensor-ble-io");
        t.setDaemon(true);
        return t;
    });

    private final BluetoothAdapter adapter;
    private BluetoothLeScanner scanner;
    private final SensorStore store;

    /**
     * 回调表：多个页面可同时监听（列表页、扫描页、资料页各挂各的，互不覆盖）。
     *
     * <p>用 CopyOnWriteArrayList 是因为页面会在自己的回调里注销自己（比如列表页收到
     * {@code onSavedChanged} 后重新绑定），遍历中改表必须不抛并发修改异常；
     * 回调全部在主线程派发，写表也只发生在主线程，遍历开销可忽略。</p>
     */
    private final List<Listener> listeners = new CopyOnWriteArrayList<>();

    /** 扫描表：LinkedHashMap 保插入序，新设备追加、老设备就地更新 */
    private final LinkedHashMap<String, SensorScanItem> scanItems = new LinkedHashMap<>();
    private boolean scanning = false;
    private boolean scanDirty = false;
    /** 关蓝牙前是否正在扫描：重开蓝牙后据此自动续扫（扫描页此时若已销毁会被 stopScan 清掉） */
    private boolean scanWanted = false;
    /** 补连窗口扫描是否在跑（与用户扫描互斥，复用同一个 scanCallback） */
    private boolean burstScanning = false;
    private long lastBurstAtMs = 0L;

    /** 每路设备一个 Link，key 为大写 MAC */
    private final Map<String, Link> links = new HashMap<>();
    /** 业务希望保持连接的集合：意外断线据此决定是否重连 */
    private final Map<String, Boolean> wantConnected = new HashMap<>();
    private final LinkedList<String> connectQueue = new LinkedList<>();
    /** 当前正在握手的那一路：非空表示串行泵被占用 */
    private String connectingMac;

    /**
     * 各 MAC 最近一次出现在扫描结果里的时刻（elapsedRealtime 毫秒）。
     *
     * <p>与 {@link #scanItems} 分开存：扫描表会随每次 startScan 清空、还会被 80 条上限挤掉，
     * 而这里只回答一个问题——"这台设备现在醒着吗"，供串行泵排序和超时选型用。
     * 没有它就无法区分"没电的心率带"和"刚掉线的速度传感器"，只能一律盲等 12s。</p>
     */
    private final Map<String, Long> advSeenMs = new HashMap<>();

    /** 保存列表的内存镜像：行渲染每帧都要查是否已保存，不能每次都去 Gson 解析 SP */
    private List<SavedSensor> savedCache;

    /** 最近一帧测量缓存：页面进入时直接续显，不用等下一帧 */
    private final Map<String, SensorReading> latest = new HashMap<>();

    /** 正在关闭的 GATT 登记：close 后迟到的回调按对象身份过滤，防误伤同 MAC 新链路 */
    private final Map<BluetoothGatt, Long> closing = new IdentityHashMap<>();

    private boolean autoReconnect = true;
    private int wheelCircumMm;
    /** 蓝牙状态广播是否已注册：destroy 时按此反注册，防重复注销抛异常 */
    private boolean btReceiverRegistered = false;

    /** 单路链路的全部会话状态 */
    private static class Link {
        final String mac;
        String name;
        BluetoothGatt gatt;
        int state = STATE_DISCONNECTED;
        SensorType type;
        BluetoothGattCharacteristic measChar;
        /** CSC 差值基线：断链必须清空，HR 不用 */
        SensorReading prevReading;
        double distanceM;
        long backoffMs = RECONNECT_BASE_MS;
        Runnable retryTask;
        Runnable timeoutTask;
        /** 当前看门狗在守哪个阶段，只影响超时日志的措辞 */
        String timeoutPhase;
        int discRetry;
        /** 上次因"扫到广播"提前重连的时刻：广播每秒来好几帧，不去重会把日志和队列刷爆 */
        long lastAdvKickMs;

        Link(String mac) {
            this.mac = mac;
        }
    }

    /**
     * 页面回调：可多个页面同时注册（{@link #setListener(Listener)}），互相不顶替。
     *
     * <p>六个方法都在主线程被调用，界面可直接 setText；每个监听者各自只摘自己
     * （{@link #removeListener(Listener)}），所以进页面注册、退页面注销要配成对。</p>
     */
    public interface Listener {
        void onScanStateChanged(boolean scanning);

        void onScanListChanged(List<SensorScanItem> items);

        /** 链路状态迁移，desc 为中文说明 */
        void onLinkStateChanged(String mac, int state, String desc);

        /** 收到并解析成功的测量帧（已切主线程） */
        void onReading(String mac, SensorReading reading);

        /** 保存列表变化（新增/删除），列表页据此刷新 */
        void onSavedChanged();

        void onLog(String text);
    }

    private SensorBleManager(Context context) {
        // 只持有 applicationContext：单例长期持有 Activity/Fragment 必然泄漏
        appContext = context.getApplicationContext();
        BluetoothManager bm = (BluetoothManager) appContext.getSystemService(Context.BLUETOOTH_SERVICE);
        adapter = bm != null ? bm.getAdapter() : null;
        store = new SensorStore(appContext);
        wheelCircumMm = store.wheelCircumMm();
        // 蓝牙开关的自愈能力与页面无关，放在单例构造里常驻注册
        registerBtStateReceiver();
    }

    public static synchronized SensorBleManager getInstance(Context context) {
        if (instance == null) {
            instance = new SensorBleManager(context);
        }
        return instance;
    }

    /**
     * 注册回调（多播）：同一实例重复注册只生效一次，不会收到双份数据。
     *
     * <p>传 null 表示清空整张表，保留老写法 {@code setListener(null)} 的"注销"直觉；
     * 但页面退场一律优先用 {@link #removeListener(Listener)} 只摘自己，
     * 否则会把同时在场的其它页面一起摘掉。</p>
     */
    public void setListener(Listener l) {
        if (l == null) {
            listeners.clear();
            return;
        }
        if (!listeners.contains(l)) {
            listeners.add(l);
        }
    }

    /**
     * 注销指定回调：只摘掉 l，不影响其它页面。
     *
     * <p>改多播后不再有"后注册顶掉前一个"，代价是必须自己摘干净——单例长期持有
     * 已销毁页面既泄漏，又会把数据投递给已经不存在的界面。所以每个页面都要在
     * {@code onDestroyView}（或本框架的 {@code onHiddenChanged(true)}）里调用本方法，
     * 重新显示时再 {@link #setListener(Listener)} 注册回来。</p>
     */
    public void removeListener(Listener l) {
        listeners.remove(l);
    }

    // ==================== 环境就绪 ====================

    public boolean isBluetoothOn() {
        return adapter != null && adapter.isEnabled();
    }

    public boolean hasPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return granted(android.Manifest.permission.BLUETOOTH_SCAN)
                    && granted(android.Manifest.permission.BLUETOOTH_CONNECT);
        }
        return granted(android.Manifest.permission.ACCESS_FINE_LOCATION);
    }

    private boolean granted(String permission) {
        return ContextCompat.checkSelfPermission(appContext, permission) == PackageManager.PERMISSION_GRANTED;
    }

    // ==================== 蓝牙开关自愈 ====================

    /**
     * 蓝牙开关状态广播。
     *
     * <p>为什么必须监听它：关蓝牙时底层不一定回 {@code onConnectionStateChange}，
     * 链路会僵在非断开状态， {@link #autoConnectSaved()} 便再也拉不起来；
     * 同时退避重连在蓝牙未开时发出去只会 12s 超时，反复翻倍到 32s 封顶，
     * 重开蓝牙后没有事件去打断这段退避——这正是"关蓝牙再开就不上数、
     * 必须扫一次才复活"的完整成因。收在这里处理，页面无需知道蓝牙发生过什么。</p>
     */
    private final BroadcastReceiver btStateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || !BluetoothAdapter.ACTION_STATE_CHANGED.equals(intent.getAction())) {
                return;
            }
            int state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_OFF);
            // 广播在 binder 线程投递，链路状态机只认主线程，一律切过去再动
            mainHandler.post(() -> {
                if (state == BluetoothAdapter.STATE_TURNING_OFF || state == BluetoothAdapter.STATE_OFF) {
                    onBluetoothOff();
                } else if (state == BluetoothAdapter.STATE_ON) {
                    onBluetoothOn();
                }
            });
        }
    };

    private void registerBtStateReceiver() {
        if (adapter == null || btReceiverRegistered) {
            return;
        }
        try {
            // 系统受保护广播：用 NOT_EXPORTED 既满足 Android 14+ 的注册要求，又挡掉外部伪造投递
            ContextCompat.registerReceiver(appContext, btStateReceiver,
                    new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
                    ContextCompat.RECEIVER_NOT_EXPORTED);
            btReceiverRegistered = true;
        } catch (Exception e) {
            XLog.e(TAG + " 蓝牙状态广播注册失败: " + e);
        }
    }

    /** 蓝牙关闭：链路一律复位拆干净，扫描侧就地清零，不留骗过后续判活的残留状态 */
    private void onBluetoothOff() {
        log("蓝牙已关闭，复位 " + links.size() + " 路链路");
        mainHandler.removeCallbacks(autoStopScan);
        mainHandler.removeCallbacks(flushScanTask);
        // 蓝牙都关了，补连扫描的注册早已随栈失效，只清状态（不能调 stopBurstScan，scanner 已死）
        mainHandler.removeCallbacks(burstStopTask);
        mainHandler.removeCallbacks(btRecoverTask);
        mainHandler.removeCallbacks(autoConnectScanTask);
        mainHandler.removeCallbacks(autoConnectSavedTask);
        burstScanning = false;
        // 间隔基准一并归零：重开蓝牙后那次"先摸清谁在广播"必须真扫得起来，
        // 否则会被关蓝牙前的时间戳按 20s 间隔挡掉，退化成盲连
        lastBurstAtMs = 0L;
        // 注意不能调 stopScan()：它会清掉续扫意图
        scanWanted = scanning;
        scanning = false;
        scanDirty = false;
        // 旧 scanner 的注册关系随栈一起被回收，必须丢弃重取，否则再开蓝牙后 startScan 静默失效
        scanner = null;
        connectQueue.clear();
        connectingMac = null;
        // advSeenMs 故意不清空：关蓝牙前正在广播的设备，重开之后大概率还在广播。
        // 清掉会让重开后的第一路一律走"快速失败"，反而把补连拖慢一轮。
        for (Link link : new ArrayList<>(links.values())) {
            resetLink(link);
            notifyLinkState(link.mac, STATE_DISCONNECTED, "蓝牙已关闭");
        }
        notifyScanState();
    }

    /**
     * 蓝牙重新打开：先扫一轮摸清哪些设备醒着，再按广播新鲜度排定连接顺序。
     *
     * <p>为什么不直接开连：串行泵只有一路名额，没醒的设备每次握手都要占满超时才失败，
     * 保存了 3 台而其中 1 台没电时，活着的设备会被顶到十几秒之后。先扫 2s，
     * 醒着的设备就都进了 {@link #advSeenMs}，泵会把它们排在队首并给足建链时间。</p>
     */
    private void onBluetoothOn() {
        scanner = null;
        if (scanWanted) {
            // 扫描页还开着就被蓝牙关闭打断过：重开后自动续扫，页面不用手动点刷新
            scanWanted = false;
            startScan();
        }
        if (wantConnected.isEmpty()) {
            log("蓝牙已开启，无待连设备");
            return;
        }
        log("蓝牙已开启，先扫一轮再补连 " + wantConnected.size() + " 路待连设备");
        // 这条扫描不看有没有页面在场：用户刚把蓝牙打开，无论页面在不在前台都该把设备拉回来
        startBurstScan("蓝牙恢复，先摸清谁在广播");
        mainHandler.removeCallbacks(btRecoverTask);
        mainHandler.postDelayed(btRecoverTask, BT_RECOVER_SCAN_MS);
    }

    /** 蓝牙恢复后的补连批处理：等一轮扫描把醒着的设备记进 advSeenMs 再发起 */
    private final Runnable btRecoverTask = () -> {
        for (String mac : new ArrayList<>(wantConnected.keySet())) {
            Link link = links.get(mac);
            if (link != null) {
                cancelRetry(link);
                link.backoffMs = RECONNECT_BASE_MS;
            }
            connect(mac);
        }
        autoConnectSaved();
    };

    // ==================== 保存列表 ====================

    /**
     * 读取保存列表（内存镜像，写盘时同步刷新）。
     *
     * <p>列表页每秒 ticker + 每次状态/读数回调都要重绑行，每行又要查一次"是否已保存"，
     * 直接走 SP 的话每秒要做十几次 Gson 解析；多设备并发时这部分白耗的 CPU 会挤占渲染。</p>
     */
    public List<SavedSensor> savedSensors() {
        if (savedCache == null) {
            savedCache = store.load();
        }
        return savedCache;
    }

    /** 搜索页点行：落 SP + 发起连接，一步完成"连接保存" */
    public void saveSensor(String mac, String name, SensorType type) {
        String key = normalize(mac);
        if (key == null || type == null) {
            log("保存失败：MAC 或类型非法 " + mac);
            return;
        }
        savedCache = store.upsert(new SavedSensor(key, name, type));
        log("已保存 " + key + "（" + type.label + "）");
        notifySavedChanged();
        connect(key);
    }

    /** 列表页删除：断开 + 摘除保存，不再自动重连 */
    public void removeSensor(String mac) {
        String key = normalize(mac);
        if (key == null) {
            return;
        }
        disconnect(key);
        savedCache = store.remove(key);
        latest.remove(key);
        log("已删除 " + key);
        notifySavedChanged();
    }

    /**
     * 列表页进入时调用：把保存过且当前没连上的设备全部拉起（幂等）。
     *
     * <p><b>一无所知时先扫一轮</b>：串行泵一次只放一路，而冷启动那一刻
     * {@link #advSeenMs} 是空的，泵无从判断谁醒着，只能按保存顺序开连。排在前面
     * 的若是那只没电的心率带，活着的速度传感器就得等它把 12s 全程超时占满才轮得到
     * ——这正是"一只没电拖死另一只"。先花 2s 扫一轮，醒着的设备全进 advSeenMs，
     * 泵自然把它们排到前面（实测迈金传感器 1s 内必出一帧广播）。
     * 已经有广播记录时（骑行途中返回本页）一秒都不等，立即开连。</p>
     */
    public void autoConnectSaved() {
        List<SavedSensor> saved = savedSensors();
        if (saved.isEmpty()) {
            return;
        }
        if (!isBluetoothOn() || !hasPermissions()) {
            log("蓝牙未开启或缺权限，" + saved.size() + " 台已保存设备待恢复后自动重连");
            return;
        }
        int n = 0;
        boolean anyAdvKnown = false;
        for (SavedSensor s : saved) {
            String key = normalize(s.mac);
            if (key == null) {
                continue;
            }
            Link link = links.get(key);
            // connect() 自带状态闸与僵死链路复位，这里只用来判断"要不要算作待连"
            if (link == null || isStale(link) || link.state == STATE_DISCONNECTED) {
                n++;
            }
            if (advSeenMs.containsKey(key)) {
                anyAdvKnown = true;
            }
        }
        if (n == 0) {
            return;
        }
        mainHandler.removeCallbacks(autoConnectScanTask);
        mainHandler.removeCallbacks(autoConnectSavedTask);
        if (anyAdvKnown) {
            log("自动连接已保存设备 " + n + " 台（串行错峰）");
            runAutoConnectSaved();
        } else {
            log("自动连接已保存设备 " + n + " 台（先等 " + (BT_RECOVER_SCAN_MS / 1000)
                    + "s 摸清谁在广播，避免没电的那一路顶在前面）");
            // 扫描和开连都推到下一个主循环：从扫描页返回时本页 onViewCreated 先跑，
            // 扫描页的 onDestroyView→stopScan 紧跟其后，会把刚挂上的补连扫描直接掐掉
            mainHandler.postDelayed(autoConnectScanTask, 300L);
        }
    }

    /** 补连第二段：把保存列表里的设备全部排进串行泵（声明必须在前，字段初始化器里不能前向引用） */
    private final Runnable autoConnectSavedTask = this::runAutoConnectSaved;

    /** 补连第一段：起一轮短扫摸清谁在广播，窗口到点再排连接 */
    private final Runnable autoConnectScanTask = () -> {
        startBurstScanIfNeeded("进入列表页，先摸清谁在广播");
        mainHandler.removeCallbacks(autoConnectSavedTask);
        mainHandler.postDelayed(autoConnectSavedTask, BT_RECOVER_SCAN_MS);
    };

    /** 真正把保存列表里的设备全部排进串行泵 */
    private void runAutoConnectSaved() {
        for (SavedSensor s : savedSensors()) {
            String key = normalize(s.mac);
            if (key != null) {
                connect(key);
            }
        }
    }

    /**
     * 链路是否只是"状态残留"：状态不是已断开，但会话里的 GATT 对象已经没了
     * （或已被登记为正在关闭）。典型成因是蓝牙被关过、或 close 后回调丢失。
     */
    private boolean isStale(Link link) {
        return link != null && link.state != STATE_DISCONNECTED
                && (link.gatt == null || closing.containsKey(link.gatt));
    }

    /** 链路复位：撤销全部挂起任务 + 拆链 + 状态与退避归零，供蓝牙关闭与僵死链路复用 */
    private void resetLink(Link link) {
        cancelRetry(link);
        cancelTimeout(link);
        closeGattAsync(link);
        link.state = STATE_DISCONNECTED;
        link.prevReading = null;
        link.backoffMs = RECONNECT_BASE_MS;
    }

    public boolean isSaved(String mac) {
        return savedType(mac) != null;
    }

    /** 已保存设备的登记类型，未保存返回 null */
    public SensorType savedType(String mac) {
        String key = normalize(mac);
        if (key == null) {
            return null;
        }
        for (SavedSensor s : savedSensors()) {
            if (key.equals(s.mac)) {
                return s.type;
            }
        }
        return null;
    }

    public SensorReading latestReading(String mac) {
        return latest.get(normalize(mac));
    }

    public void setWheelCircumferenceMm(int mm) {
        if (mm < 100 || mm > 4000) {
            log("轮周长 " + mm + "mm 超出合理范围(100~4000)，未采纳");
            return;
        }
        wheelCircumMm = mm;
        store.setWheelCircumMm(mm);
        log("轮周长已设为 " + mm + "mm");
    }

    public int getWheelCircumferenceMm() {
        return wheelCircumMm;
    }

    // ==================== 扫描 ====================

    private final ScanCallback scanCallback = new ScanCallback() {
        @Override
        public void onScanResult(int callbackType, ScanResult result) {
            // 与 GATT 回调同一条规矩：状态机只在主线程跑，回调一律切过去再动集合
            mainHandler.post(() -> handleScanResult(result));
        }

        @Override
        public void onBatchScanResults(List<ScanResult> results) {
            if (results == null) {
                return;
            }
            mainHandler.post(() -> {
                for (ScanResult r : results) {
                    handleScanResult(r);
                }
            });
        }

        @Override
        public void onScanFailed(int errorCode) {
            mainHandler.post(() -> {
                scanning = false;
                scanWanted = false;
                burstScanning = false;
                log("扫描失败 errorCode=" + errorCode + "（5=扫描次数超限，关蓝牙再开可恢复）");
                notifyScanState();
            });
        }
    };

    public void startScan() {
        if (scanning) {
            return;
        }
        // 用户扫描接管射频，补连扫描让位（同一 callback 不重复注册）
        stopBurstScan();
        if (!isBluetoothOn()) {
            log("蓝牙未开启，无法扫描");
            return;
        }
        if (!hasPermissions()) {
            log("缺少蓝牙/定位权限，无法扫描");
            return;
        }
        if (scanner == null) {
            scanner = adapter.getBluetoothLeScanner();
        }
        if (scanner == null) {
            log("设备不支持 BLE 扫描");
            return;
        }
        scanItems.clear();
        try {
            // 不加 ScanFilter：部分固件广播包不带服务 UUID，硬过滤会漏设备；
            // 全量收、按服务 UUID 软识别类型，搜索页只展示识别出的两类
            ScanSettings settings = new ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .setReportDelay(0)
                    .build();
            scanner.startScan(null, settings, scanCallback);
            scanning = true;
            scanWanted = true;
            log("开始扫描（" + (SCAN_AUTO_STOP_MS / 1000) + "s 后自动停止）");
            notifyScanState();
            flushScanLater();
            mainHandler.postDelayed(autoStopScan, SCAN_AUTO_STOP_MS);
        } catch (SecurityException e) {
            scanning = false;
            log("启动扫描被拒：" + e.getMessage());
            notifyScanState();
        }
    }

    private final Runnable autoStopScan = () -> {
        if (scanning) {
            stopScan();
            log("扫描已自动停止");
        }
    };

    public void stopScan() {
        mainHandler.removeCallbacks(autoStopScan);
        // 页面主动停扫就不该再被蓝牙恢复广播续扫，这行必须放在提前 return 之前
        scanWanted = false;
        // 页面离场一并收掉补连扫描，否则会在后台一直占着射频耗电
        stopBurstScan();
        if (!scanning || scanner == null) {
            return;
        }
        try {
            scanner.stopScan(scanCallback);
        } catch (SecurityException ignore) {
            // 权限中途被回收：状态照样要收敛
        }
        scanning = false;
        log("扫描停止，共发现 " + scanItems.size() + " 个设备");
        notifyScanState();
        notifyScanList();
    }

    public boolean isScanning() {
        return scanning;
    }

    // ==================== 补连窗口扫描 ====================

    /** 到点自停，避免补连扫描变成后台常驻耗电 */
    private final Runnable burstStopTask = () -> {
        if (!burstScanning) {
            return;
        }
        burstScanning = false;
        if (scanner != null) {
            try {
                scanner.stopScan(scanCallback);
            } catch (SecurityException ignore) {
                // 权限中途被回收：状态照样收敛
            }
        }
        log("补连扫描结束");
    };

    /**
     * 退避等待期发起一轮短扫：仅在有页面在场时才扫。
     *
     * <p>页面关掉就不占射频，避免骑行记录场景外持续耗电。频率由
     * {@link #BURST_SCAN_GAP_MS} 与 {@link #BURST_SCAN_MS} 兜着——每轮限时自停，
     * 两次之间至少隔 20s，不会变成常驻扫描。</p>
     */
    private void startBurstScanIfNeeded(String why) {
        if (listeners.isEmpty()) {
            return;
        }
        startBurstScan(why);
    }

    /**
     * 发起一轮限时短扫。
     *
     * <p>复用 {@link #scanCallback}，因此广播一到就命中 handleScanResult 里的
     * "撤销退避立即重连"分支，把最长 32s 的盲等压缩到秒级；同时把 MAC 记进
     * {@link #advSeenMs}，让串行泵知道该先连谁。</p>
     */
    private void startBurstScan(String why) {
        if (burstScanning || scanning) {
            return;
        }
        if (!isBluetoothOn() || !hasPermissions() || adapter == null) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (now - lastBurstAtMs < BURST_SCAN_GAP_MS) {
            return;
        }
        if (scanner == null) {
            scanner = adapter.getBluetoothLeScanner();
        }
        if (scanner == null) {
            return;
        }
        try {
            ScanSettings settings = new ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .setReportDelay(0)
                    .build();
            scanner.startScan(null, settings, scanCallback);
            burstScanning = true;
            lastBurstAtMs = now;
            log("补连扫描 " + (BURST_SCAN_MS / 1000) + "s（" + why + "）");
            mainHandler.postDelayed(burstStopTask, BURST_SCAN_MS);
        } catch (SecurityException e) {
            log("补连扫描被拒：" + e.getMessage());
        }
    }

    /** 停掉补连扫描：用户开扫、页面离场、蓝牙关闭都要调，防止残留注册 */
    private void stopBurstScan() {
        if (!burstScanning) {
            return;
        }
        mainHandler.removeCallbacks(burstStopTask);
        burstStopTask.run();
    }

    public List<SensorScanItem> snapshotScanItems() {
        return new ArrayList<>(scanItems.values());
    }

    /** 处理一帧广播：合并进扫描表，按服务 UUID 识别传感器类型 */
    @SuppressLint("MissingPermission")
    private void handleScanResult(ScanResult result) {
        if (result == null || result.getDevice() == null) {
            return;
        }
        String mac;
        try {
            mac = result.getDevice().getAddress();
        } catch (SecurityException e) {
            return;
        }
        if (TextUtils.isEmpty(mac)) {
            return;
        }
        mac = mac.toUpperCase(Locale.US);
        ScanRecord record = result.getScanRecord();

        SensorScanItem item = scanItems.get(mac);
        if (item == null) {
            if (scanItems.size() >= MAX_SCAN_ITEMS) {
                String oldest = null;
                for (String key : scanItems.keySet()) {
                    if (!links.containsKey(key)) {
                        oldest = key;
                        break;
                    }
                }
                if (oldest == null) {
                    return;
                }
                scanItems.remove(oldest);
            }
            item = new SensorScanItem();
            item.address = mac;
            scanItems.put(mac, item);
        }
        long now = SystemClock.elapsedRealtime();
        item.rssi = result.getRssi();
        item.connectable = result.isConnectable();
        item.lastSeenMs = now;
        item.seenCount++;
        // "对端醒着"的判据必须活过扫描表的清空与挤位，单独记一份（见 advSeenMs 注释）
        advSeenMs.put(mac, now);

        String name = record != null ? record.getDeviceName() : null;
        if (TextUtils.isEmpty(name)) {
            try {
                name = result.getDevice().getName();
            } catch (SecurityException ignore) {
                name = null;
            }
        }
        if (!TextUtils.isEmpty(name)) {
            item.name = name;
        }
        if (record != null && item.type == null) {
            item.type = detectType(record);
            if (item.type != null) {
                log("发现传感器：" + item.title() + "（" + item.type.label + "）" + mac + " " + item.rssiText());
            }
        }
        // 想连却断着的设备一旦见到广播＝对端已唤醒：撤销退避立即重连，不必等最长 32s 的
        // 退避到点（心率带佩戴唤醒后秒连、没电设备换上电池后自愈的关键）。
        // 条件不能只认 retryTask != null：链路刚被 resetLink 复位、或正排在队列里时，
        // retryTask 是空的，那一版写法会让"设备醒了却没人发起连接"，一直干等到下次进页面。
        // handleScanResult 已在主线程，connect() 自带状态闸与队列判重，可直接调。
        if (Boolean.TRUE.equals(wantConnected.get(mac))) {
            Link wanted = links.get(mac);
            long sinceKick = now - (wanted == null ? 0L : wanted.lastAdvKickMs);
            if (wanted != null && wanted.state == STATE_DISCONNECTED && sinceKick > 1_500L) {
                wanted.lastAdvKickMs = now;
                if (wanted.retryTask != null) {
                    cancelRetry(wanted);
                    wanted.backoffMs = RECONNECT_BASE_MS;
                    log(mac + " 扫描见到广播，撤销退避立即重连");
                } else {
                    log(mac + " 扫描见到广播，发起连接");
                }
                connect(mac);
            }
        }
        scanDirty = true;
        flushScanLater();
    }

    /**
     * 广播服务 UUID / 服务数据键里找已知传感器服务。
     *
     * <p>遍历 {@link SensorType} 而不是逐个 if：新增功率计等设备时这里不用改。
     * 一台设备同时广播多个服务时（迈金功率计常带 CSC），按枚举声明顺序取第一个命中的，
     * 连接后 {@link #handleServicesDiscovered} 还会用保存时登记的类型再校正一次。</p>
     */
    private SensorType detectType(ScanRecord record) {
        List<ParcelUuid> uuids = record.getServiceUuids();
        if (uuids != null) {
            for (ParcelUuid p : uuids) {
                SensorType t = matchServiceUuid(p == null ? null : p.getUuid());
                if (t != null) {
                    return t;
                }
            }
        }
        Map<ParcelUuid, byte[]> svcData = record.getServiceData();
        if (svcData != null) {
            for (ParcelUuid p : svcData.keySet()) {
                SensorType t = matchServiceUuid(p == null ? null : p.getUuid());
                if (t != null) {
                    return t;
                }
            }
        }
        return null;
    }

    /** UUID 是否等于某个已知服务的 128bit 形式（广播里的短 UUID 由协议栈展开后比对） */
    private static SensorType matchServiceUuid(UUID uuid) {
        if (uuid == null) {
            return null;
        }
        for (SensorType t : SensorType.values()) {
            if (t.serviceUuid.equals(uuid)) {
                return t;
            }
        }
        return null;
    }

    private final Runnable flushScanTask = new Runnable() {
        @Override
        public void run() {
            if (scanDirty) {
                scanDirty = false;
                notifyScanList();
            }
            if (scanning) {
                mainHandler.postDelayed(this, SCAN_FLUSH_MS);
            } else {
                notifyScanList();
            }
        }
    };

    private void flushScanLater() {
        if (!mainHandler.hasCallbacks(flushScanTask)) {
            mainHandler.postDelayed(flushScanTask, SCAN_FLUSH_MS);
        }
    }

    // ==================== 连接（串行泵） ====================

    /** 请求连接：入队后立即返回，实际握手由串行泵错峰执行 */
    public void connect(String mac) {
        String key = normalize(mac);
        if (key == null) {
            log("MAC 地址非法：" + mac);
            return;
        }
        // 先记下"业务想连"：此刻蓝牙没开也要留痕，等 ACTION_STATE_CHANGED 打开后自动补连。
        // 原实现在这里直接 return，导致 wantConnected 始终为空，重开蓝牙后无人拉起
        wantConnected.put(key, Boolean.TRUE);
        if (!isBluetoothOn() || !hasPermissions()) {
            log("蓝牙未开启或缺权限，" + key + " 已记为待连（蓝牙恢复后自动重连）");
            return;
        }
        // 槽位要按"真正占着 GATT 的链路"数，不能数 links.size()：连不上的设备条目会一直留在表里
        // （只有 disconnect 才摘），保存满 7 台后又恰好有几台没电时，新买的传感器会被误判
        // "槽位已满"而永远加不进来
        Link link = getOrCreateLink(key);
        if (isStale(link)) {
            // 状态挂着但 GATT 已被释放＝底层再也不会回回调：不复位就会永远显示"已连接"却无数据
            log(key + " 链路已僵（停在 " + stateName(link.state) + "），复位重连");
            resetLink(link);
        }
        if (usedSlots() >= MAX_GATT_LINKS) {
            // 不能一丢了事：wantConnected 已经记下它，可除了重新进页面就再没人发起连接。
            // 挂进退避队列自己重试，任意一路腾出槽位后自然补上
            log("已达连接槽上限 " + MAX_GATT_LINKS + " 路，" + key + " 延后重试");
            scheduleReconnect(key);
            return;
        }
        if (link.state != STATE_DISCONNECTED) {
            return;
        }
        if (!connectQueue.contains(key)) {
            connectQueue.add(key);
        }
        log("排队连接 " + key + "（队列 " + connectQueue.size() + " 路）");
        pumpConnectQueue();
    }

    /** 当前实际占用 GATT 槽的链路数（正在握手/已连/订阅中/就绪，或还攥着 gatt 对象） */
    private int usedSlots() {
        int n = 0;
        for (Link link : links.values()) {
            if (link.state != STATE_DISCONNECTED || link.gatt != null) {
                n++;
            }
        }
        return n;
    }

    /**
     * 发起队列里的下一路握手。
     *
     * <p>不按 FIFO 取：串行泵只有一路名额，队头若是一台没电/没醒的设备，
     * 后面的活设备就得等它超时（这正是"心率带没电会拖住速度传感器"）。
     * 改成取最近见过广播的那一路——只有正在广播的设备才连得上，没电的心率带
     * 永远进不了 {@link #advSeenMs}，自然被排到最后，活设备先连。</p>
     *
     * <p>超时选型只在"确实见过、但已经过期"时才用短超时。冷启动那会儿
     * {@link #advSeenMs} 整个是空的，一律按"睡着"快速失败会把正常的活设备也掐掉，
     * 白白多退避一轮——没证据说它睡着，就按全程超时等。</p>
     */
    private void pumpConnectQueue() {
        if (connectingMac != null || connectQueue.isEmpty()) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        String best = null;
        long bestSeen = 0L;
        // 顺手剔掉已经连上的条目：入队之后这一路可能被别的点位拉起（用户点行、扫描见到
        // 广播补连），留着它下次就会被再挑中并重复 connectGatt，白漏一个 GATT 槽
        Iterator<String> it = connectQueue.iterator();
        while (it.hasNext()) {
            String mac = it.next();
            Link link = links.get(mac);
            if (link == null || link.state != STATE_DISCONNECTED) {
                it.remove();
                continue;
            }
            Long seen = advSeenMs.get(mac);
            long ts = seen == null ? 0L : seen;
            if (best == null || ts > bestSeen) {
                best = mac;
                bestSeen = ts;
            }
        }
        if (best == null) {
            return;
        }
        boolean advFresh = bestSeen == 0L || now - bestSeen < ADV_FRESH_MS;
        connectingMac = best;
        connectQueue.remove(best);
        doConnect(best, advFresh);
    }

    /**
     * @param advFresh 对端近期是否广播过：醒着的设备按全程超时等，
     *                 没广播的用短超时快速失败，别把泵占死
     */
    @SuppressLint("MissingPermission")
    private void doConnect(String mac, boolean advFresh) {
        Link link = getOrCreateLink(mac);
        link.state = STATE_CONNECTING;
        link.discRetry = 0;
        link.timeoutPhase = advFresh ? "建链" : "建链（对端未广播，快速失败）";
        notifyLinkState(mac, STATE_CONNECTING, "握手中");
        BluetoothDevice device = getDevice(mac);
        if (device == null) {
            onConnectFailed(mac, "无法解析设备");
            return;
        }
        try {
            // autoConnect=false 直连更快；TRANSPORT_LE 明确走 BLE，避免部分栈先试经典蓝牙诱发 133
            link.gatt = device.connectGatt(appContext, false, gattCallback, BluetoothDevice.TRANSPORT_LE);
        } catch (SecurityException e) {
            onConnectFailed(mac, "无连接权限：" + e.getMessage());
            return;
        }
        if (link.gatt == null) {
            onConnectFailed(mac, "connectGatt 返回空");
            return;
        }
        // 看门狗守到 READY 为止（不是只守握手）：见 READY_TIMEOUT_MS 注释
        link.timeoutTask = () -> {
            if (link.state != STATE_DISCONNECTED && link.state != STATE_READY) {
                log(mac + " " + link.timeoutPhase + "超时（停在 " + stateName(link.state) + "）");
                closeGatt(link, null);
                onConnectFailed(mac, link.timeoutPhase + "超时");
            }
        };
        mainHandler.postDelayed(link.timeoutTask,
                advFresh ? CONNECT_TIMEOUT_MS : STALE_CONNECT_TIMEOUT_MS);
    }

    /** 释放串行泵占用并错峰发起下一路：成功与失败都必须走这里 */
    private void releasePump(String mac) {
        if (!TextUtils.equals(connectingMac, mac)) {
            return;
        }
        connectingMac = null;
        mainHandler.postDelayed(this::pumpConnectQueue, CONNECT_STAGGER_MS);
    }

    private void onConnectFailed(String mac, String why) {
        Link link = links.get(mac);
        if (link != null) {
            cancelTimeout(link);
            closeGattAsync(link);
            link.state = STATE_DISCONNECTED;
        }
        log(mac + " 连接失败：" + why);
        notifyLinkState(mac, STATE_DISCONNECTED, why);
        releasePump(mac);
        scheduleReconnect(mac);
    }

    /** 用户主动断开：摘除 wantConnected，不再自动重连 */
    public void disconnect(String mac) {
        String key = normalize(mac);
        if (key == null) {
            return;
        }
        wantConnected.remove(key);
        connectQueue.remove(key);
        Link link = links.get(key);
        if (link == null) {
            return;
        }
        cancelRetry(link);
        cancelTimeout(link);
        closeGattAsync(link);
        link.state = STATE_DISCONNECTED;
        link.prevReading = null;
        notifyLinkState(key, STATE_DISCONNECTED, "已手动断开");
        links.remove(key);
        releasePump(key);
    }

    /** 离开页面停扫描但保留链路 */
    public void stopScanKeepLinks() {
        stopScan();
    }

    /** 进程退出级销毁 */
    public synchronized void destroy() {
        if (btReceiverRegistered) {
            try {
                appContext.unregisterReceiver(btStateReceiver);
            } catch (IllegalArgumentException ignore) {
                // 未注册即注销：忽略
            }
            btReceiverRegistered = false;
        }
        stopScan();
        for (Link link : new ArrayList<>(links.values())) {
            disconnect(link.mac);
        }
        links.clear();
        wantConnected.clear();
        connectQueue.clear();
        connectingMac = null;
        advSeenMs.clear();
        latest.clear();
        savedCache = null;
        mainHandler.removeCallbacksAndMessages(null);
        ioWorker.shutdownNow();
        instance = null;
    }

    /** 断链收口：disconnect + close 成对，独立线程执行 */
    private void closeGattAsync(Link link) {
        closeGatt(link, null);
    }

    /**
     * 释放一路占用的 GATT 槽。
     *
     * @param callbackGatt GATT 回调带进来的会话对象，只在 {@code link.gatt} 尚未赋值时兜底。
     *                     connectGatt 的回调可能早于赋值完成，那时只读 link.gatt 拿到的是 null，
     *                     于是这个真实存在的会话既没被 close、之后也没人再引用它——槽位就此漏掉。
     *                     低端栈总共 7 个槽，漏几轮之后表现为所有设备一起再也连不上（status=133）。
     */
    private void closeGatt(Link link, BluetoothGatt callbackGatt) {
        final BluetoothGatt gatt = link.gatt != null ? link.gatt : callbackGatt;
        link.gatt = null;
        if (gatt == null) {
            return;
        }
        pruneClosing();
        closing.put(gatt, SystemClock.elapsedRealtime());
        ioWorker.execute(() -> {
            try {
                gatt.disconnect();
            } catch (Exception ignore) {
            }
            try {
                gatt.close();
            } catch (Exception ignore) {
            }
            XLog.d(TAG + " gatt closed on io thread: " + link.mac);
        });
    }

    private void pruneClosing() {
        long now = SystemClock.elapsedRealtime();
        Iterator<Map.Entry<BluetoothGatt, Long>> it = closing.entrySet().iterator();
        while (it.hasNext()) {
            if (now - it.next().getValue() > CLOSING_KEEP_MS) {
                it.remove();
            }
        }
    }

    /** 回调是否属于当前有效链路：已关闭的旧 gatt 迟到回调一律丢弃 */
    private Link liveLink(String mac, BluetoothGatt gatt) {
        if (mac == null || mac.isEmpty() || gatt == null || closing.containsKey(gatt)) {
            return null;
        }
        Link link = links.get(mac);
        if (link == null) {
            return null;
        }
        // gatt 字段尚未赋值时放行：connectGatt 的回调可能早于赋值完成
        if (link.gatt != null && link.gatt != gatt) {
            return null;
        }
        return link;
    }

    @SuppressLint("MissingPermission")
    private BluetoothDevice getDevice(String mac) {
        if (adapter == null) {
            return null;
        }
        try {
            return adapter.getRemoteDevice(mac);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String normalize(String mac) {
        if (TextUtils.isEmpty(mac)) {
            return null;
        }
        String key = mac.trim().toUpperCase(Locale.US);
        if (!key.matches("([0-9A-F]{2}:){5}[0-9A-F]{2}")) {
            return null;
        }
        return key;
    }

    private Link getOrCreateLink(String mac) {
        Link link = links.get(mac);
        if (link == null) {
            link = new Link(mac);
            links.put(mac, link);
        }
        return link;
    }

    // ==================== GATT 回调 ====================

    /**
     * 一份回调复用到所有连接，靠 gatt.getDevice() 区分是哪一路。
     *
     * <p><b>四个回调一律先切主线程再动状态机，这是多设备并发的底线。</b>
     * BluetoothGattCallback 由 binder 线程池投递：只连一只传感器时常常复用同一根线程，
     * 竞态被掩盖得看不出来；一旦两只以上同时握手，就有两条线程并发读写
     * {@link #links}、{@link #connectQueue}、{@link #closing} 这些普通集合
     * （HashMap 并发写会丢条目甚至死循环），表现为莫名掉线、重复连接、状态与数据错乱。
     * 全部收敛到主线程后整套状态机单线程串行，{@link #liveLink} 一类的判断才真正成立。</p>
     */
    private final BluetoothGattCallback gattCallback = new BluetoothGattCallback() {

        @Override
        public void onConnectionStateChange(BluetoothGatt gatt, int status, int newState) {
            final String mac = addrOf(gatt);
            final int st = status;
            final int ns = newState;
            mainHandler.post(() -> handleConnectionState(mac, gatt, st, ns));
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt gatt, int status) {
            final String mac = addrOf(gatt);
            final int st = status;
            mainHandler.post(() -> handleServicesDiscovered(mac, gatt, st));
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt gatt, BluetoothGattDescriptor descriptor, int status) {
            final String mac = addrOf(gatt);
            // 描述符对象由协议栈复用，跨线程只取不可变的 UUID
            final UUID uuid = descriptor == null ? null : descriptor.getUuid();
            final int st = status;
            mainHandler.post(() -> handleDescriptorWrite(mac, gatt, uuid, st));
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic c) {
            if (c == null || c.getValue() == null) {
                return;
            }
            final String mac = addrOf(gatt);
            final UUID cuuid = c.getUuid();
            // 必须就地拷贝：characteristic 是栈内复用对象，切到主线程时值可能已被下一帧覆盖，
            // 多设备高频推送（功率计可达每秒数十帧）下会读到串帧的脏数据
            final byte[] raw = c.getValue().clone();
            mainHandler.post(() -> handleCharacteristicChanged(mac, gatt, cuuid, raw));
        }
    };

    private void handleConnectionState(String mac, BluetoothGatt gatt, int status, int newState) {
        Link link = liveLink(mac, gatt);
        if (link == null) {
            return;
        }
        if (newState == BluetoothProfile.STATE_CONNECTED) {
            // 看门狗这里不能取消，改成守"到 READY"：连上之后还有发现服务、写 CCCD 两步，
            // 任一步不回调原实现就会让链路永久停在已连接且一帧数据都没有
            armReadyTimeout(link);
            link.state = STATE_CONNECTED;
            link.backoffMs = RECONNECT_BASE_MS;
            notifyLinkState(mac, STATE_CONNECTED, "已连接，发现服务");
            // CSC/HRS/CP 测量帧都 ≤ 20 字节，默认 MTU 23 够用，不必协商
            discover(mac, gatt);
            return;
        }
        boolean wanted = Boolean.TRUE.equals(wantConnected.get(mac));
        cancelTimeout(link);
        closeGatt(link, gatt);
        link.state = STATE_DISCONNECTED;
        link.prevReading = null;
        if (status != BluetoothGatt.GATT_SUCCESS) {
            log(mac + " 断开 status=" + describeStatus(status));
        }
        notifyLinkState(mac, STATE_DISCONNECTED, wanted ? "链路中断" : "已断开");
        releasePump(mac);
        if (wanted) {
            scheduleReconnect(mac);
        } else {
            links.remove(mac);
        }
    }

    /** 握手成功后把看门狗改挂到订阅完成，超时口径不变（超时即拆链重连） */
    private void armReadyTimeout(Link link) {
        link.timeoutPhase = "订阅";
        if (link.timeoutTask == null) {
            return;
        }
        mainHandler.removeCallbacks(link.timeoutTask);
        mainHandler.postDelayed(link.timeoutTask, READY_TIMEOUT_MS);
    }

    /** 一路走完全程：撤看门狗、置 READY、把串行泵让给下一路 */
    private void markReady(String mac, Link link) {
        cancelTimeout(link);
        link.state = STATE_READY;
        // 订阅成功＝对端确实活着，顺手刷新醒着记录（补连扫描此时多半已经停了）
        advSeenMs.put(mac, SystemClock.elapsedRealtime());
        notifyLinkState(mac, STATE_READY, "就绪（等待传感器数据）");
        // 泵要占到这路真正能出数据为止：连上就放行会让下一路的 connectGatt
        // 撞上本路的服务发现/写特征，两路 GATT 事务交叠正是 status=133 的典型成因
        releasePump(mac);
    }

    private void handleServicesDiscovered(String mac, BluetoothGatt gatt, int status) {
        Link link = liveLink(mac, gatt);
        if (link == null) {
            return;
        }
        if (status != BluetoothGatt.GATT_SUCCESS) {
            if (link.discRetry < 1) {
                link.discRetry++;
                log(mac + " 服务发现失败 status=" + describeStatus(status) + "，600ms 后重试一次");
                mainHandler.postDelayed(() -> {
                    if (liveLink(mac, gatt) != null) {
                        discover(mac, gatt);
                    }
                }, 600L);
                return;
            }
            onConnectFailed(mac, "服务发现失败 status=" + describeStatus(status));
            return;
        }
        // 类型按 SensorType 表匹配，新增传感器不用改这里。已保存过的设备优先用它保存时登记的
        // 类型：迈金功率计往往同时带 CP 与 CSC 两个服务，纯按表顺序会把它认成速度踏频，
        // 于是订阅到 0x2A5B 而不是 0x2A63，用户看到的就是一台"连上了但数值不对"的设备
        link.type = null;
        link.measChar = null;
        SensorType saved = savedType(mac);
        if (saved != null) {
            BluetoothGattService s = gatt.getService(saved.serviceUuid);
            if (s != null) {
                link.type = saved;
                link.measChar = s.getCharacteristic(saved.measUuid);
            }
        }
        for (SensorType t : SensorType.values()) {
            if (link.measChar != null) {
                break;
            }
            BluetoothGattService s = gatt.getService(t.serviceUuid);
            BluetoothGattCharacteristic c = s == null ? null : s.getCharacteristic(t.measUuid);
            if (c != null) {
                link.type = t;
                link.measChar = c;
            }
        }
        if (link.type == null || link.measChar == null) {
            onConnectFailed(mac, "没有已知传感器的测量特征，不是目标传感器");
            return;
        }
        link.state = STATE_SUBSCRIBING;
        notifyLinkState(mac, STATE_SUBSCRIBING, "订阅 " + link.type.label + " 通知");
        try {
            // 本地登记 + 写 CCCD 两步缺一不可
            gatt.setCharacteristicNotification(link.measChar, true);
            BluetoothGattDescriptor d = link.measChar.getDescriptor(UUID_CCCD);
            if (d == null) {
                log(mac + " 测量特征无 CCCD，仅本地登记订阅");
                markReady(mac, link);
                return;
            }
            d.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
            if (!gatt.writeDescriptor(d)) {
                log(mac + " writeDescriptor 被拒，200ms 后重试");
                mainHandler.postDelayed(() -> {
                    Link l = liveLink(mac, gatt);
                    if (l != null && l.state == STATE_SUBSCRIBING) {
                        retrySubscribe(gatt, l);
                    }
                }, 200L);
            }
        } catch (SecurityException e) {
            onConnectFailed(mac, "订阅无权限：" + e.getMessage());
        }
    }

    private void handleDescriptorWrite(String mac, BluetoothGatt gatt, UUID uuid, int status) {
        Link link = liveLink(mac, gatt);
        if (link == null || !UUID_CCCD.equals(uuid)) {
            return;
        }
        if (status != BluetoothGatt.GATT_SUCCESS) {
            log(mac + " 订阅失败 status=" + describeStatus(status));
            onConnectFailed(mac, "订阅测量通知失败");
            return;
        }
        log(mac + " 已订阅 " + link.type.label + " 测量通知");
        markReady(mac, link);
    }

    private void handleCharacteristicChanged(String mac, BluetoothGatt gatt, UUID cuuid, byte[] raw) {
        Link link = liveLink(mac, gatt);
        if (link == null) {
            return;
        }
        // 只认我们订阅过的那个测量特征：同一台设备往往还有别的通知特征（功率计的
        // CP Vector、被别的 App 订阅过的 CSC），混进来会按错的格式解析出假数据
        if (link.measChar == null || !cuuid.equals(link.measChar.getUuid())) {
            return;
        }
        // 能推数据＝这台肯定活着，刷新醒着记录，别让活设备掉线后被误判成睡着
        long now = SystemClock.elapsedRealtime();
        Long seen = advSeenMs.get(mac);
        if (seen == null || now - seen > ADV_ALIVE_REFRESH_MS) {
            advSeenMs.put(mac, now);
        }
        // 能收到推送说明链路活着，退避重置回起点
        link.backoffMs = RECONNECT_BASE_MS;
        handleMeasurement(link, raw);
    }

    private void retrySubscribe(BluetoothGatt gatt, Link link) {
        try {
            BluetoothGattDescriptor d = link.measChar.getDescriptor(UUID_CCCD);
            if (d != null) {
                d.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                gatt.writeDescriptor(d);
            }
        } catch (SecurityException e) {
            onConnectFailed(link.mac, "订阅无权限");
        }
    }

    private void discover(String mac, BluetoothGatt gatt) {
        try {
            if (!gatt.discoverServices()) {
                onConnectFailed(mac, "discoverServices 返回 false");
            }
        } catch (Exception e) {
            onConnectFailed(mac, "服务发现异常 " + e.getMessage());
        }
    }

    // ==================== 测量帧处理 ====================

    /** 解析并分发一帧测量数据（已在主线程） */
    private void handleMeasurement(Link link, byte[] raw) {
        SensorReading reading;
        if (link.type == null) {
            log(link.mac + " 类型未定，收到 " + SensorCodec.hex(raw));
            return;
        }
        // 按类型精确分发。这里绝不能写成"不是 HR 就当 CSC"：新增功率计后
        // CP 帧会掉进 CSC 解析，算出一个看起来很像样的错误速度而且不报错
        switch (link.type) {
            case HR:
                reading = SensorCodec.parseHr(raw);
                break;
            case POWER:
                reading = SensorCodec.parsePower(raw);
                if (reading != null) {
                    SensorCodec.derivePower(link.prevReading, reading);
                }
                break;
            case CSC:
                reading = SensorCodec.parseCsc(raw);
                if (reading != null) {
                    link.distanceM += SensorCodec.deriveCsc(link.prevReading, reading, wheelCircumMm);
                    reading.distanceM = link.distanceM;
                }
                break;
            default:
                log(link.mac + " 未支持 " + link.type.name() + " 的帧格式，HEX " + SensorCodec.hex(raw));
                return;
        }
        if (reading == null) {
            log(link.mac + " 测量帧格式异常 HEX " + SensorCodec.hex(raw));
            return;
        }
        // 累计量基线只在解析成功时前移，残帧不污染下一帧差值
        link.prevReading = reading;
        reading.timestampMs = SystemClock.elapsedRealtime();
        latest.put(link.mac, reading);
        // 测量帧留痕：多路并发时靠 MAC 区分各路数据流，排查断流/解析问题用
        XLog.d(TAG + " " + link.mac + " " + reading.summary() + "  HEX " + reading.rawHex);
        // reading 在 switch 各分支里赋值，不是 effectively final，lambda 要用得另起常量
        final String from = link.mac;
        final SensorReading frame = reading;
        emit(l -> l.onReading(from, frame));
    }

    // ==================== 重连 / 状态查询 ====================

    /** 指数退避重连：与 HjService、SppNotifyManager 同一套策略 */
    private void scheduleReconnect(String mac) {
        if (!autoReconnect || !Boolean.TRUE.equals(wantConnected.get(mac))) {
            return;
        }
        Link link = links.get(mac);
        if (link == null || link.retryTask != null) {
            return;
        }
        final long delay = link.backoffMs;
        link.backoffMs = Math.min(link.backoffMs * 2, RECONNECT_MAX_MS);
        link.retryTask = () -> {
            link.retryTask = null;
            if (!Boolean.TRUE.equals(wantConnected.get(mac))) {
                return;
            }
            // 状态闸：手动连接/扫描触发重连可能已把链路拉起，重复 connectGatt 会泄漏旧 GATT 槽
            if (link.state != STATE_DISCONNECTED) {
                return;
            }
            log(mac + " 退避 " + delay + "ms 到点，重发连接");
            if (!isBluetoothOn() || !hasPermissions()) {
                // 原实现在这里直接入队，绕过了 connect() 的就绪闸：蓝牙没开/权限被回收时
                // 发出去的握手必然占满一路超时，多设备时还会把泵从活设备手里抢走
                log(mac + " 蓝牙未开启或缺权限，暂停重连（恢复后自动续连）");
                return;
            }
            // 统一走 connect()：槽位上限、僵死链路复位、队列判重、泵调度都只有一处口径
            connect(mac);
        };
        log(mac + " 将退避 " + delay + "ms 后重连");
        mainHandler.postDelayed(link.retryTask, delay);
        // 退避期间短扫一次：设备醒来广播出现的瞬间就被抓住，不必干等这段盲退避
        startBurstScanIfNeeded("等 " + mac + " 退避 " + delay + "ms");
    }

    private void cancelRetry(Link link) {
        if (link.retryTask != null) {
            mainHandler.removeCallbacks(link.retryTask);
            link.retryTask = null;
        }
    }

    private void cancelTimeout(Link link) {
        if (link.timeoutTask != null) {
            mainHandler.removeCallbacks(link.timeoutTask);
            link.timeoutTask = null;
        }
    }

    public void setAutoReconnect(boolean enable) {
        autoReconnect = enable;
        log("断线自动重连：" + (enable ? "开" : "关"));
    }

    public boolean isAutoReconnect() {
        return autoReconnect;
    }

    public int linkState(String mac) {
        String key = normalize(mac);
        Link link = key == null ? null : links.get(key);
        return link == null ? STATE_DISCONNECTED : link.state;
    }

    public static String stateName(int state) {
        switch (state) {
            case STATE_CONNECTING:
                return "握手中";
            case STATE_CONNECTED:
                return "已连接";
            case STATE_SUBSCRIBING:
                return "订阅中";
            case STATE_READY:
                return "已连接";
            default:
                return "未连接";
        }
    }

    /** 把 GATT status 翻译成排查方向：133 是最常见的"万能错误码" */
    public static String describeStatus(int status) {
        switch (status) {
            case BluetoothGatt.GATT_SUCCESS:
                return "0 成功";
            case 8:
                return "8 LINK_LOSS（连接超时/对端掉线/干扰）";
            case 19:
                return "19 REMOTE_TERMINATED（对端主动断开）";
            case 22:
                return "22 COMMAND_FAILED（第一响应超时）";
            case 133:
                return "133 UNKNOWN（栈资源不足/并发连接/参数越界）";
            default:
                return String.valueOf(status);
        }
    }

    @SuppressLint("MissingPermission")
    private String addrOf(BluetoothGatt gatt) {
        try {
            String mac = gatt.getDevice().getAddress();
            return mac == null ? "" : mac.toUpperCase(Locale.US);
        } catch (Exception e) {
            return "";
        }
    }

    // ==================== 回调分发 ====================

    /** 一次派发要做的事：对表里每个在场监听者各执行一遍 */
    private interface Emit {
        void to(Listener l);
    }

    /**
     * 逐个派发。只允许在主线程调用（各 {@code notify*} 都已先 post 过来）。
     *
     * <p>单个监听者抛异常时只记一条日志就继续下一个：某个页面自己踩了空指针，
     * 不该连累其它页面的数据断流。遍历用的是 CopyOnWriteArrayList 的快照，
     * 页面在回调里注销自己也安全。</p>
     */
    private void emit(Emit action) {
        for (Listener l : listeners) {
            try {
                action.to(l);
            } catch (Exception e) {
                // 带上异常对象：页面回调里最常见的就是 view 已销毁，只有栈才能定位到行
                XLog.e(TAG + " 回调异常 " + l.getClass().getSimpleName() + "：" + e, e);
            }
        }
    }

    private void notifyLinkState(String mac, int state, String desc) {
        if (listeners.isEmpty()) {
            return;
        }
        mainHandler.post(() -> emit(l -> l.onLinkStateChanged(mac, state, desc)));
    }

    private void notifyScanState() {
        if (listeners.isEmpty()) {
            return;
        }
        final boolean s = scanning;
        mainHandler.post(() -> emit(l -> l.onScanStateChanged(s)));
    }

    private void notifyScanList() {
        if (listeners.isEmpty()) {
            return;
        }
        final List<SensorScanItem> snap = snapshotScanItems();
        mainHandler.post(() -> emit(l -> l.onScanListChanged(snap)));
    }

    private void notifySavedChanged() {
        if (listeners.isEmpty()) {
            return;
        }
        mainHandler.post(() -> emit(Listener::onSavedChanged));
    }

    private void log(String text) {
        XLog.d(TAG + " " + text);
        if (listeners.isEmpty()) {
            return;
        }
        mainHandler.post(() -> emit(l -> l.onLog(text)));
    }
}