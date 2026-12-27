package com.hjst.gather;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.SystemClock;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

import com.elvishew.xlog.XLog;
import com.hjst.gather.sensor.SavedSensor;
import com.hjst.gather.sensor.SensorBleManager;
import com.hjst.gather.sensor.SensorReading;
import com.hjst.gather.sensor.SensorScanItem;
import com.hjst.gather.sensor.SensorType;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 开机就立即启动的服务
 *
 * <p>前台服务（connectedDevice 类型）：注册在 {@link SensorBleManager} 的多播回调表上，
 * 把链路状态与数据帧落到日志。做成前台是为了让监听在 App 退到桌面后不被系统回收——
 * 传感器链路本身由单例维持，但进程一旦被杀，回调和重连都会一起停。</p>
 * */
public class BleServer extends Service {

    private static final String TAG = "BLE_SERVER";

    /** 1001/1002 已被 AutoService / HjService 占用，通知 id 不能撞 */
    private static final int NOTIFICATION_ID = 1003;
    private static final String CHANNEL_ID = "ble_server_sensor";

    /** 数据帧 3 帧/秒·每台，全打会刷爆日志：每路最多这么久出一条 */
    private static final long READ_LOG_INTERVAL_MS = 1000L;

    private SensorBleManager manager;

    /** 各路上一次打数据日志的时刻（elapsedRealtime），用于节流 */
    private final Map<String, Long> lastReadLogAt = new HashMap<>();

    /** 上一轮扫描表条数，只在数目变化时打，避免每帧广播都出一条 */
    private int lastScanCount = -1;

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        // 必须抢在先：startForegroundService 拉起后限时 5s 内要 startForeground，
        // 否则系统判定 ANR / RemoteServiceException，注册回调和连接都得往后排
        startAsForegroundService();
        manager = SensorBleManager.getInstance(this);
        // 多播：本页注册只追加自己，不会把界面页的监听顶掉
        manager.setListener(listener);
        XLog.i(TAG + " 服务创建：已保存 " + manager.savedSensors().size() + " 台"
                + "，蓝牙" + (manager.isBluetoothOn() ? "已开" : "未开")
                + "，权限" + (manager.hasPermissions() ? "齐" : "缺失"));
        manager.autoConnectSaved();
    }

    @Override
    public void onDestroy() {
        // 必须摘干净：单例跨服务存活，不摘就会把数据投给已销毁的服务
        if (manager != null) {
            manager.removeListener(listener);
        }
        XLog.i(TAG + " 服务销毁");
        super.onDestroy();
    }

    @Override
    public int onStartCommand(@Nullable Intent intent, int flags, int startId) {
        // START_STICKY：进程被系统杀掉后会在资源允许时重建服务，重启后 onCreate 会自动重连传感器；
        // 对已在运行的服务重复 startService 只走这里一次，不会重复 onCreate、也不会重复挂监听
        return START_STICKY;
    }

    /**
     * 升级为前台服务：创建低优先级通知渠道并 startForeground。
     *
     * <p>Android 12(API 31) 起连外设类前台服务要显式带 {@code CONNECTED_DEVICE} 类型，
     * 低版本这个常量还不存在，走无类型的重载。点击通知回到 MainActivity。</p>
     */
    private void startAsForegroundService() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "传感器服务", NotificationManager.IMPORTANCE_LOW);
            channel.setShowBadge(false);
            getSystemService(NotificationManager.class).createNotificationChannel(channel);
        }

        Intent tapIntent = new Intent(this, MainActivity.class);
        PendingIntent contentIntent = PendingIntent.getActivity(
                this, 0, tapIntent, PendingIntent.FLAG_IMMUTABLE);

        Notification notification = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(getString(R.string.app_name))
                .setContentText("传感器链路监听中")
                .setContentIntent(contentIntent)
                .setOngoing(true)                              // 常驻不可滑动清除
                .setPriority(NotificationCompat.PRIORITY_LOW)  // 低打扰
                .build();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            startForeground(NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    /**
     * mac 换成人话：迈金·速度踏频 D5:0B:B3:88:72:82。
     *
     * <p>名字要从已保存列表里翻（单例没有按 mac 取 name 的接口），没保存过的设备
     * 只报类型和 mac，不至于打出"null·null"这种没法排查的日志。</p>
     */
    private String who(String mac) {
        return who(mac, null);
    }

    /**
     * 同上，但调用方已经知道类型（数据帧里带着、或链路判出来了）时传进来。
     *
     * <p>没落 SP 的设备（连接中途失败、或搜索页没点保存）按 mac 查是查不到类型的，
     * 全靠这个兜底参数才能打出"心率"而不是"未知类型"。</p>
     */
    private String who(String mac, SensorType knownType) {
        SensorType type = manager == null ? null : manager.savedType(mac);
        if (type == null) {
            type = knownType;
        }
        String name = null;
        if (manager != null) {
            for (SavedSensor s : manager.savedSensors()) {
                if (s.mac.equals(mac)) {
                    name = s.name;
                    break;
                }
            }
        }
        return (name == null ? "未命名" : name) + "·" + (type == null ? "未知类型" : type.label)
                + " " + mac;
    }

    /** Float 字段可能是 null（CSC 首帧无差值），统一打 --，别把 null 拼进数字格式里 */
    private static String num(Float value, String fmt) {
        return value == null ? "--" : String.format(Locale.US, fmt, value);
    }

    /**
     * 这路链路是哪种传感器。
     *
     * <p>先查已保存列表（搜索页保存时会落类型），查不到就退到最后一帧的类型——
     * 连接过程中断开时 SP 里可能压根没有这条记录。</p>
     */
    private SensorType typeOf(String mac) {
        if (manager == null) {
            return null;
        }
        SensorType type = manager.savedType(mac);
        if (type != null) {
            return type;
        }
        SensorReading last = manager.latestReading(mac);
        return last == null ? null : last.type;
    }

    private final SensorBleManager.Listener listener = new SensorBleManager.Listener() {
        @Override
        public void onScanStateChanged(boolean scanning) {
            XLog.d(TAG + " 扫描" + (scanning ? "进行中" : "已停止"));
        }

        @Override
        public void onScanListChanged(List<SensorScanItem> items) {
            // 广播每来一条都会回调，数目没变就不打，否则日志全被它占满
            if (items.size() == lastScanCount) {
                return;
            }
            lastScanCount = items.size();
            int known = 0;
            StringBuilder brief = new StringBuilder();
            for (SensorScanItem item : items) {
                if (item.type == null) {
                    continue;
                }
                known++;
                if (brief.length() > 0) {
                    brief.append("、");
                }
                brief.append(item.address).append('(').append(item.type.label).append(')');
            }
            XLog.d(TAG + " 扫描表 " + items.size() + " 条广播，识别出传感器 " + known
                    + " 台" + (known == 0 ? "" : "：" + brief));
        }

        @Override
        public void onLinkStateChanged(String mac, int state, String desc) {
            if (state != SensorBleManager.STATE_DISCONNECTED) {
                String name = SensorBleManager.stateName(state);
                // 单例有些状态的 desc 与状态名同字（如「握手中」），同字就不重复打；
                // 用「·」而不是括号衔接，避免「已连接（就绪（等待传感器数据））」这种套娃
                XLog.d(TAG + " 链路 " + who(mac) + " → " + name
                        + (name.equals(desc) ? "" : " · " + desc));
                return;
            }

            // 断开：先分清是哪一类传感器，再把这一路最后的读数一起打出来，
            // 事后能区分"链路真断了"和"设备醒着但没数据"
            logLinkOff(mac, typeOf(mac), manager == null ? null : manager.latestReading(mac), desc);
        }

        @Override
        public void onReading(String mac, SensorReading reading) {
            // 数据帧按路节流：只在跨类型核对协议时才临时调小 READ_LOG_INTERVAL_MS
            long now = SystemClock.elapsedRealtime();
            Long last = lastReadLogAt.get(mac);
            if (last != null && now - last < READ_LOG_INTERVAL_MS) {
                return;
            }
            lastReadLogAt.put(mac, now);
            logReading(mac, reading);
        }

        @Override
        public void onSavedChanged() {
            XLog.d(TAG + " 已保存列表变化，共 "
                    + (manager == null ? 0 : manager.savedSensors().size()) + " 台");
        }

        @Override
        public void onLog(String text) {
            // 不重复打：单例内部 log() 已经用 XLog.d 落过同一句（tag SENSOR_BLE），
            // 这里再打一遍只是把同样的话写两次。要统一出口时把那句改成只走回调即可。
        }
    };

    /** 按类型输出一帧数据。抽出来是为了能在没有实物的情况下喂假帧验证分支 */
    private void logReading(String mac, SensorReading reading) {
        SensorType type = reading.type;
        if (type == null) {
            XLog.w(TAG + " 数据 " + who(mac) + " 类型未定，HEX " + reading.rawHex);
            return;
        }
        // 三类传感器各自的可用字段不同，null 的含义也不同，逐类打自己的值
        switch (type) {
            case CSC:
                // 首帧只有累计数：速度与踏频要两帧做差，所以第一帧是 null
                XLog.d(TAG + " 数据[速度踏频] " + who(mac, type)
                        + "  速度 " + num(reading.speedKmh, "%.1f") + " km/h"
                        + "  踏频 " + num(reading.cadenceRpm, "%.0f") + " rpm"
                        + "  里程 " + String.format(Locale.US, "%.2f", reading.distanceM / 1000.0) + " km"
                        + "  轮圈累计 " + reading.wheelRevs + " 圈"
                        + "  曲柄累计 " + reading.crankRevs + " 圈");
                break;
            case HR:
                // hrBpm 为 null 不是断连：心率带离开手腕就上报 0，解析层判成未佩戴
                XLog.d(TAG + " 数据[心率] " + who(mac, type) + "  心率 "
                        + (reading.hrBpm == null ? "-- bpm（未佩戴）" : reading.hrBpm + " bpm"));
                break;
            case POWER:
                XLog.d(TAG + " 数据[功率] " + who(mac, type)
                        + "  功率 " + (reading.powerW == null ? "--" : reading.powerW) + " W"
                        + "  踏频 " + num(reading.cadenceRpm, "%.0f") + " rpm"
                        + (reading.hasCrank ? "" : "（本帧无曲柄字段）"));
                break;
            default:
                XLog.w(TAG + " 数据[" + type.name() + "] " + who(mac, type)
                        + " 未预置输出格式，HEX " + reading.rawHex);
                break;
        }
    }

    /** 断开日志：type 为 null 时只能报"类型未知"，因为 Java 的 switch(null) 会 NPE */
    private void logLinkOff(String mac, SensorType type, SensorReading last, String desc) {
        String lastText;
        if (type == null) {
            // 没保存过、也没收过帧的设备（如建链即失败）走这里
            lastText = "，类型未知，无历史读数";
        } else {
            switch (type) {
                case CSC:
                    lastText = last == null ? "，这一路还没收到过数据帧"
                            : "，最后读数 速度 " + num(last.speedKmh, "%.1f") + " km/h"
                            + "  踏频 " + num(last.cadenceRpm, "%.0f") + " rpm"
                            + "  里程 " + String.format(Locale.US, "%.2f", last.distanceM / 1000.0) + " km";
                    break;
                case HR:
                    // hrBpm 为 null 是"没佩戴"不是"没连上"：断开前一直 null 说明电极没贴合
                    lastText = last == null ? "，这一路还没收到过数据帧"
                            : "，最后心率 " + (last.hrBpm == null ? "--（未佩戴）" : last.hrBpm + " bpm");
                    break;
                case POWER:
                    lastText = last == null ? "，这一路还没收到过数据帧"
                            : "，最后功率 " + (last.powerW == null ? "--" : last.powerW + " W")
                            + "  踏频 " + num(last.cadenceRpm, "%.0f") + " rpm";
                    break;
                default:
                    lastText = "，" + type.label + " 未预置读数格式";
                    break;
            }
        }
        // desc 能分清断开性质：链路中断（会自动重连）/已手动断开/蓝牙已关闭/建链失败原因
        XLog.w(TAG + " 断开 " + who(mac, type) + "，原因：" + desc + lastText);
    }
}
