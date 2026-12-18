package com.hjst.gather.fit;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;

import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;

import com.elvishew.xlog.XLog;
import com.garmin.fit.Activity;
import com.garmin.fit.ActivityMesg;
import com.garmin.fit.ActivityMesgListener;
import com.garmin.fit.BikeProfileMesg;
import com.garmin.fit.DateTime;
import com.garmin.fit.Decode;
import com.garmin.fit.DeviceInfoMesg;
import com.garmin.fit.DeviceInfoMesgListener;
import com.garmin.fit.Event;
import com.garmin.fit.EventMesg;
import com.garmin.fit.EventType;
import com.garmin.fit.FileCreatorMesg;
import com.garmin.fit.FileEncoder;
import com.garmin.fit.FileIdMesg;
import com.garmin.fit.Fit;
import com.garmin.fit.GpsMetadataMesg;
import com.garmin.fit.LapMesg;
import com.garmin.fit.LapMesgListener;
import com.garmin.fit.LapTrigger;
import com.garmin.fit.Manufacturer;
import com.garmin.fit.MesgBroadcaster;
import com.garmin.fit.RecordMesg;
import com.garmin.fit.RecordMesgListener;
import com.garmin.fit.SessionMesg;
import com.garmin.fit.SessionMesgListener;
import com.garmin.fit.SessionTrigger;
import com.garmin.fit.SourceType;
import com.garmin.fit.Sport;
import com.garmin.fit.SportMesg;
import com.garmin.fit.SubSport;
import com.garmin.fit.TimestampCorrelationMesg;
import com.garmin.fit.UserProfileMesg;
import com.garmin.fit.ZonesTargetMesg;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/**
 * FIT 骑行记录工具类（单例）。
 *
 * <p>基于官方 Garmin FIT SDK（{@code com.garmin:fit}）封装，对外只提供「开始 / 追加 / 分圈 / 结束 /
 * 列表 / 读取 / 删除」七类操作。文件头、定义消息、字段换算、CRC 全部由 SDK 处理，本类只补三件 SDK 不管的事：
 *
 * <ul>
 *   <li><b>存储</b>：SDK 的 {@link FileEncoder} 只接受 {@link File}，无法直接写分区存储下的公共目录，
 *       因此录制期先写应用私有目录（免权限），结束时再复制到系统 {@code Download/fit}；</li>
 *   <li><b>统计</b>：SDK 只按字段原样写入，不计算汇总。lap / session 的均值、极值、累计爬升、
 *       NP 与 TSS 由本类累加后回填，否则平台读到的汇总全为空；</li>
 *   <li><b>线程</b>：所有文件 IO 串行在单线程执行，保证 record 时序与收尾顺序，回调统一切回主线程。</li>
 * </ul>
 *
 * <p>典型用法：
 * <pre>{@code
 * FitFileManager fit = FitFileManager.getInstance(context);
 * fit.setListener(listener);
 * fit.startRecording(null);                      // null = 自动命名
 * RecordMesg r = fit.newRecord(System.currentTimeMillis());
 * r.setSpeed(8.3f);                              // m/s，物理单位，SDK 自行换算 scale
 * r.setHeartRate((short) 142);
 * fit.appendRecord(r);
 * fit.stopRecording();
 * }</pre>
 *
 * <p>页面销毁时务必 {@code setListener(null)}，否则单例会持有已销毁的页面。
 */
public class FitFileManager {

    private static final String TAG = "FitFileManager";
    /** 公共目录名：系统 Download 下的子目录 */
    private static final String DIR_NAME = "fit";
    private static final String EXT = ".fit";
    private static final String MIME_TYPE = "application/octet-stream";
    /** NP 的滚动平均窗口：30 秒（按每秒一条 record 计） */
    private static final int NP_WINDOW = 30;
    /** 人体做功效率，用于由机械功估算卡路里 */
    private static final double HUMAN_EFFICIENCY = 0.24;
    private static final double JOULES_PER_KCAL = 4184.0;

    @SuppressWarnings("StaticFieldLeak")
    private static volatile FitFileManager instance;

    private final Context appContext;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    /** 单线程串行：record 落盘顺序必须与到达顺序一致，且 stop 要等全部 append 写完才能收尾 */
    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "fit-io");
        t.setPriority(Thread.NORM_PRIORITY);
        return t;
    });

    private volatile FitListener listener;

    // ==================== 录制状态（仅 io 线程读写，recording 除外） ====================
    private volatile boolean recording;
    private FileEncoder encoder;
    private File workFile;
    private String currentName;
    private long startMillis;
    private int lapIntervalSeconds = 300;
    private Integer ftp;
    private int lapIndex;
    private long lastFitSeconds;
    private int recordCount;
    private final List<DeviceInfoMesg> pendingDevices = new ArrayList<>();

    // ==================== 可选头部配置（增强消息，null = 不写入） ====================

    /** 用户档案：体重/年龄/最大心率，导入平台后由平台自算卡路里 */
    private volatile UserProfileMesg userProfile;
    /** 心率/功率区间阈值，平台据此显示训练区间分布图 */
    private volatile ZonesTargetMesg zonesTarget;
    /** sport 独立消息（session 已含 sport/sub_sport，此处附名称等补充信息） */
    private volatile SportMesg sport;
    /** 自车档案：轮径/车重/ANT+ 传感器配对 */
    private volatile BikeProfileMesg bikeProfile;
    /** GPS 状态快照：精度/位置/航向 */
    private volatile GpsMetadataMesg gpsMetadata;
    /** 设备时钟与系统时钟对齐记录 */
    private volatile TimestampCorrelationMesg timestampCorrelation;
    private Stats lapStats = new Stats();
    private Stats sessionStats = new Stats();

    private FitFileManager(Context context) {
        // 只留 applicationContext，避免单例拖住 Activity
        this.appContext = context.getApplicationContext();
    }

    public static synchronized FitFileManager getInstance(Context context) {
        if (instance == null) {
            instance = new FitFileManager(context);
        }
        return instance;
    }

    // ==================== 回调接口 ====================

    /** 全部回调在主线程执行，可直接刷新 UI。 */
    public interface FitListener {
        /** 文件已创建、头部已写入 */
        void onRecordingStarted(String fileName, String location);

        /** 每条 record 落盘后触发 */
        void onRecordAppended(int recordCount, RecordMesg record);

        /** 收尾完成且已复制到公共目录；{@code file} 为回读解析的结果 */
        void onRecordingStopped(String fileName, FitFile file);

        void onFilesListed(List<FitFileInfo> files);

        void onFileRead(FitFile file);

        void onFileDeleted(String fileName);

        /** @param operation start / append / lap / stop / list / read / delete */
        void onError(String operation, String message);
    }

    // ==================== 结果容器 ====================

    /** 一个 .fit 文件的解析结果，字段直接是 SDK 的强类型消息。 */
    public static class FitFile {
        private final String fileName;
        private final String location;
        private final List<RecordMesg> records = new ArrayList<>();
        private final List<LapMesg> laps = new ArrayList<>();
        private final List<DeviceInfoMesg> devices = new ArrayList<>();
        private SessionMesg session;
        private boolean crcValid;
        private long fileSize;

        FitFile(String fileName, String location) {
            this.fileName = fileName;
            this.location = location;
        }

        public String getFileName() {
            return fileName;
        }

        /** Android 10+ 为 content:// Uri，9- 为绝对路径 */
        public String getLocation() {
            return location;
        }

        public List<RecordMesg> getRecords() {
            return records;
        }

        public List<LapMesg> getLaps() {
            return laps;
        }

        public List<DeviceInfoMesg> getDevices() {
            return devices;
        }

        /** 半成品文件（未正常 stop）没有 session，可能为 null */
        @Nullable
        public SessionMesg getSession() {
            return session;
        }

        /** false 表示文件未正常结束（断电 / 进程被杀），records 仍可用但缺汇总 */
        public boolean isCrcValid() {
            return crcValid;
        }

        public long getFileSize() {
            return fileSize;
        }

        /** 总里程（米）。session 缺失时回退到最后一条 record 的累计里程。 */
        public double getTotalDistance() {
            if (session != null && session.getTotalDistance() != null) {
                return session.getTotalDistance();
            }
            for (int i = records.size() - 1; i >= 0; i--) {
                Float d = records.get(i).getDistance();
                if (d != null) {
                    return d;
                }
            }
            return 0;
        }

        /** 时长（秒）。session 缺失时用首尾 record 时间差。 */
        public double getDurationSeconds() {
            if (session != null && session.getTotalElapsedTime() != null) {
                return session.getTotalElapsedTime();
            }
            if (records.size() < 2) {
                return 0;
            }
            DateTime first = records.get(0).getTimestamp();
            DateTime last = records.get(records.size() - 1).getTimestamp();
            if (first == null || last == null) {
                return 0;
            }
            return last.getTimestamp() - first.getTimestamp();
        }
    }

    /** 目录列表项。 */
    public static class FitFileInfo {
        private final String name;
        private final long size;
        private final long lastModified;
        private final String location;

        FitFileInfo(String name, long size, long lastModified, String location) {
            this.name = name;
            this.size = size;
            this.lastModified = lastModified;
            this.location = location;
        }

        public String getName() {
            return name;
        }

        public long getSize() {
            return size;
        }

        /** Unix 毫秒 */
        public long getLastModified() {
            return lastModified;
        }

        public String getLocation() {
            return location;
        }
    }

    // ==================== 配置 ====================

    public void setListener(@Nullable FitListener listener) {
        this.listener = listener;
    }

    public boolean isRecording() {
        return recording;
    }

    @Nullable
    public String getCurrentFileName() {
        return currentName;
    }

    /** 自动分圈间隔（秒），默认 300；传 0 表示只手动分圈。须在 startRecording 前设置。 */
    public void setLapInterval(int seconds) {
        this.lapIntervalSeconds = Math.max(0, seconds);
    }

    /** 阈值功率（瓦）。不设则 session 不含 TSS，其余统计不受影响。 */
    public void setFtp(@Nullable Integer ftp) {
        this.ftp = ftp;
    }

    /**
     * 预登记 ANT+ 传感器，startRecording 时写入文件。不登记也能正常记录，
     * 登记后平台能显示数据来源设备。
     */
    public void addDeviceInfo(DeviceInfoMesg device) {
        if (device == null) {
            return;
        }
        submit("device", () -> pendingDevices.add(device));
    }

    // ==================== 增强消息配置（start 前设置，录制头部写入） ====================

    /**
     * 用户档案：体重/年龄/最大心率等，导入平台后由平台自算卡路里。
     * 传 null 清除；设置后调用方可继续修改原对象（内部存快照）。
     */
    public void setUserProfile(@Nullable UserProfileMesg profile) {
        userProfile = profile == null ? null : new UserProfileMesg(profile);
    }

    /** 心率/功率区间阈值（Z1-Z5），平台据此显示训练区间分布。 */
    public void setZonesTarget(@Nullable ZonesTargetMesg zones) {
        zonesTarget = zones == null ? null : new ZonesTargetMesg(zones);
    }

    /** sport 独立消息（session 已含 sport/sub_sport，此处可附名称）。 */
    public void setSport(@Nullable SportMesg sport) {
        this.sport = sport == null ? null : new SportMesg(sport);
    }

    /** 自车档案：轮径、车重、ANT+ 传感器配对编号。 */
    public void setBikeProfile(@Nullable BikeProfileMesg profile) {
        bikeProfile = profile == null ? null : new BikeProfileMesg(profile);
    }

    /** GPS 状态快照。timestamp 未填时写入处自动补当前时间。 */
    public void setGpsMetadata(@Nullable GpsMetadataMesg metadata) {
        gpsMetadata = metadata == null ? null : new GpsMetadataMesg(metadata);
    }

    /** 设备时钟与系统时钟对齐记录。timestamp/system_timestamp 未填时自动补。 */
    public void setTimestampCorrelation(@Nullable TimestampCorrelationMesg correlation) {
        timestampCorrelation = correlation == null ? null : new TimestampCorrelationMesg(correlation);
    }

    /**
     * 创建一条已填好时间戳的 record。
     *
     * <p>业务层不要自己 {@code new RecordMesg()} 再 setTimestamp：SDK 的
     * {@code DateTime(long)} 参数是 FIT 秒（自 1989-12-31 起），传系统毫秒会溢出 uint32，
     * 字段会被静默丢弃且不报错。统一走本方法由 SDK 换算。
     *
     * @param timeMillis Unix 毫秒
     */
    public RecordMesg newRecord(long timeMillis) {
        RecordMesg record = new RecordMesg();
        record.setTimestamp(toDateTime(timeMillis));
        return record;
    }

    /** 目录的人读描述，供 UI 展示。 */
    public String getDirectoryDescription() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return Environment.DIRECTORY_DOWNLOADS + "/" + DIR_NAME + "/";
        }
        return new File(Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS), DIR_NAME).getAbsolutePath();
    }

    // ==================== 录制流程 ====================

    /**
     * 开始记录。
     *
     * @param fileName 传 null 或空则自动命名 {@code Gather_Ride_yyyyMMdd_HHmmss.fit}；
     *                 同名已存在时自动追加 {@code _1}、{@code _2}，不覆盖旧记录
     */
    public void startRecording(@Nullable String fileName) {
        submit("start", () -> {
            if (recording) {
                postError("start", "已在记录中");
                return;
            }
            try {
                String name = resolveUniqueName(fileName);
                workFile = new File(workDir(), name);
                encoder = new FileEncoder(workFile, Fit.ProtocolVersion.V2_0);

                startMillis = System.currentTimeMillis();
                lapIndex = 0;
                recordCount = 0;
                lastFitSeconds = 0;
                lapStats = new Stats();
                sessionStats = new Stats();
                lapStats.reset(startMillis);
                sessionStats.reset(startMillis);

                writeHeader(startMillis);
                recording = true;

                String location = workFile.getAbsolutePath();
                XLog.tag(TAG).i("start recording: " + name + ", work file=" + location);
                post(() -> {
                    FitListener l = listener;
                    if (l != null) {
                        l.onRecordingStarted(name, location);
                    }
                });
            } catch (Exception e) {
                XLog.tag(TAG).e("start failed: " + e);
                closeQuietly();
                recording = false;
                postError("start", describe(e));
            }
        });
    }

    /**
     * 追加一条骑行数据。可在任意线程调用，内部串行排队。
     * 未开始记录时静默丢弃（传感器可能先于用户点击就在发数据）。
     *
     * <p>传入的 record 会被立即快照，调用方可以复用同一个对象填下一秒数据。
     */
    public void appendRecord(@Nullable RecordMesg record) {
        if (record == null) {
            return;
        }
        // 本方法异步执行，而 RecordMesg 是可变对象：调用方若复用同一对象填下一秒数据，
        // 不快照会让 IO 线程读到被改后的值，故在调用线程立即拷贝
        final RecordMesg snapshot = new RecordMesg(record);
        submit("append", () -> {
            if (!recording || encoder == null) {
                return;
            }
            try {
                clampTimestamp(snapshot);
                encoder.write(snapshot);
                recordCount++;

                long millis = toMillis(snapshot.getTimestamp());
                lapStats.accept(snapshot, millis);
                sessionStats.accept(snapshot, millis);

                int count = recordCount;
                post(() -> {
                    FitListener l = listener;
                    if (l != null) {
                        l.onRecordAppended(count, snapshot);
                    } else {
                        XLog.tag(TAG).w("listener 未注册，丢弃 onRecordAppended 回调");
                    }
                });

                // 自动分圈：距本圈开始已满间隔就切圈
                if (lapIntervalSeconds > 0
                        && millis - lapStats.startMillis >= lapIntervalSeconds * 1000L) {
                    writeLap(LapTrigger.TIME);
                }
            } catch (Exception e) {
                XLog.tag(TAG).e("append failed: " + e);
                postError("append", describe(e));
            }
        });
    }

    /** 手动分圈。 */
    public void markLap() {
        submit("lap", () -> {
            if (!recording || encoder == null) {
                return;
            }
            try {
                writeLap(LapTrigger.MANUAL);
            } catch (Exception e) {
                XLog.tag(TAG).e("markLap failed: " + e);
                postError("lap", describe(e));
            }
        });
    }

    /** 结束记录：写末圈 / session / activity，关闭编码器，复制到公共目录并回读。 */
    public void stopRecording() {
        submit("stop", () -> {
            if (!recording) {
                postError("stop", "当前没有在记录");
                return;
            }
            recording = false;
            String name = currentName;
            try {
                long endMillis = System.currentTimeMillis();
                writeEvent(EventType.STOP_ALL, endMillis);
                writeLap(LapTrigger.SESSION_END);
                writeSession(endMillis);
                writeActivity(endMillis);
                encoder.close();
                encoder = null;

                String location = publish(workFile, name);
                long size = workFile.length();
                // 临时文件已复制到公共目录，删除避免堆积
                if (!workFile.delete()) {
                    XLog.tag(TAG).w("临时文件删除失败: " + workFile);
                }

                FitFile file = readAndParse(name, location);
                file.fileSize = size;
                XLog.tag(TAG).i("stop recording: " + name + " -> " + location
                        + ", records=" + recordCount + ", bytes=" + size);
                post(() -> {
                    FitListener l = listener;
                    if (l != null) {
                        l.onRecordingStopped(name, file);
                    }
                });
            } catch (Exception e) {
                XLog.tag(TAG).e("stop failed: " + e);
                closeQuietly();
                postError("stop", describe(e));
            } finally {
                currentName = null;
                workFile = null;
                pendingDevices.clear();
            }
        });
    }

    // ==================== 文件管理 ====================

    /** 列出 Download/fit 下的所有记录，按修改时间倒序。 */
    public void listFiles() {
        submit("list", () -> {
            try {
                List<FitFileInfo> files = queryFiles();
                post(() -> {
                    FitListener l = listener;
                    if (l != null) {
                        l.onFilesListed(files);
                    }
                });
            } catch (Exception e) {
                XLog.tag(TAG).e("list failed: " + e);
                postError("list", describe(e));
            }
        });
    }

    /** 读取并解析指定文件。 */
    public void readFile(String fileName) {
        submit("read", () -> {
            try {
                FitFile file = readAndParse(fileName, resolveLocation(fileName));
                post(() -> {
                    FitListener l = listener;
                    if (l != null) {
                        l.onFileRead(file);
                    }
                });
            } catch (Exception e) {
                XLog.tag(TAG).e("read failed: " + e);
                postError("read", describe(e));
            }
        });
    }

    /** 删除指定文件。 */
    public void deleteFile(String fileName) {
        submit("delete", () -> {
            try {
                boolean deleted;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    Uri uri = findUri(fileName);
                    deleted = uri != null && appContext.getContentResolver().delete(uri, null, null) > 0;
                } else {
                    deleted = new File(publicDir(), fileName).delete();
                }
                if (!deleted) {
                    postError("delete", "文件不存在或无删除权限: " + fileName);
                    return;
                }
                post(() -> {
                    FitListener l = listener;
                    if (l != null) {
                        l.onFileDeleted(fileName);
                    }
                });
            } catch (Exception e) {
                XLog.tag(TAG).e("delete failed: " + e);
                postError("delete", describe(e));
            }
        });
    }

    /** 释放 IO 线程。进程级单例通常不需要调用。 */
    public void shutdown() {
        ioExecutor.shutdown();
    }

    // ==================== 写入细节 ====================

    private void writeHeader(long millis) throws IOException {
        FileIdMesg fileId = new FileIdMesg();
        // com.garmin.fit.File 与 java.io.File 同名，此处必须全限定
        fileId.setType(com.garmin.fit.File.ACTIVITY);
        fileId.setManufacturer(Manufacturer.DEVELOPMENT);
        fileId.setProduct(1);
        fileId.setSerialNumber(1L);
        fileId.setProductName("Gather Bike Computer");
        fileId.setTimeCreated(toDateTime(millis));
        encoder.write(fileId);

        FileCreatorMesg creator = new FileCreatorMesg();
        creator.setSoftwareVersion(100);
        creator.setHardwareVersion((short) 1);
        encoder.write(creator);

        // 可选增强消息，按惯例顺序 user_profile → zones_target → sport → bike_profile
        // → gps_metadata → timestamp_correlation，未设置的整条跳过
        writeOptionalConfigs(millis);

        // device_index 0 约定为码表本体，外接传感器从 1 起由 addDeviceInfo 登记
        DeviceInfoMesg self = new DeviceInfoMesg();
        self.setTimestamp(toDateTime(millis));
        self.setDeviceIndex((short) 0);
        self.setManufacturer(Manufacturer.DEVELOPMENT);
        self.setProduct(1);
        self.setSerialNumber(1L);
        self.setProductName("Gather Bike Computer");
        self.setSourceType(SourceType.LOCAL);
        encoder.write(self);

        for (DeviceInfoMesg device : pendingDevices) {
            if (device.getTimestamp() == null) {
                device.setTimestamp(toDateTime(millis));
            }
            encoder.write(device);
        }

        writeEvent(EventType.START, millis);
    }

    /**
     * 头部可选增强消息。字段在 setter 时已存快照，此处补 timestamp 兜底
     * 改的是快照副本，不与调用方竞态。
     */
    private void writeOptionalConfigs(long millis) throws IOException {
        if (userProfile != null) {
            encoder.write(userProfile);
        }
        if (zonesTarget != null) {
            encoder.write(zonesTarget);
        }
        if (sport != null) {
            encoder.write(sport);
        }
        if (bikeProfile != null) {
            encoder.write(bikeProfile);
        }
        if (gpsMetadata != null) {
            if (gpsMetadata.getTimestamp() == null) {
                gpsMetadata.setTimestamp(toDateTime(millis));
            }
            encoder.write(gpsMetadata);
        }
        if (timestampCorrelation != null) {
            if (timestampCorrelation.getTimestamp() == null) {
                timestampCorrelation.setTimestamp(toDateTime(millis));
            }
            if (timestampCorrelation.getSystemTimestamp() == null) {
                timestampCorrelation.setSystemTimestamp(toDateTime(millis));
            }
            encoder.write(timestampCorrelation);
        }
    }

    private void writeEvent(EventType type, long millis) throws IOException {
        EventMesg event = new EventMesg();
        event.setTimestamp(toDateTime(millis));
        event.setEvent(Event.TIMER);
        event.setEventType(type);
        encoder.write(event);
    }

    /** 切圈：写出本圈汇总，并把下一圈的基线推到当前累计值。 */
    private void writeLap(LapTrigger trigger) throws IOException {
        long endMillis = lapStats.endMillis > 0 ? lapStats.endMillis : System.currentTimeMillis();
        LapMesg lap = new LapMesg();
        lap.setMessageIndex(lapIndex);
        lap.setTimestamp(toDateTime(endMillis));
        lap.setStartTime(toDateTime(lapStats.startMillis));
        lap.setTotalElapsedTime(elapsed(lapStats));
        lap.setTotalTimerTime(elapsed(lapStats));
        lap.setTotalDistance(lapStats.distance());
        lap.setTotalCycles(lapStats.cycles());
        lap.setTotalWork(lapStats.work());
        lap.setTotalCalories(lapStats.calories());
        lap.setAvgSpeed(lapStats.avgSpeed());
        lap.setMaxSpeed(lapStats.maxSpeed());
        lap.setAvgHeartRate(lapStats.avgHeartRate());
        lap.setMaxHeartRate(lapStats.maxHeartRate());
        lap.setAvgCadence(lapStats.avgCadence());
        lap.setMaxCadence(lapStats.maxCadence());
        lap.setAvgPower(lapStats.avgPower());
        lap.setMaxPower(lapStats.maxPower());
        lap.setTotalAscent(lapStats.ascent());
        lap.setTotalDescent(lapStats.descent());
        lap.setNormalizedPower(lapStats.normalizedPower());
        lap.setStartPositionLat(lapStats.startLat);
        lap.setStartPositionLong(lapStats.startLon);
        lap.setEndPositionLat(lapStats.endLat);
        lap.setEndPositionLong(lapStats.endLon);
        lap.setLapTrigger(trigger);
        lap.setSport(Sport.CYCLING);
        lap.setSubSport(SubSport.ROAD);
        lap.setEventGroup((short) 0);
        encoder.write(lap);

        lapIndex++;
        // record 里的 distance / total_cycles / accumulated_power 都是全程累计值，
        // 而 lap 要的是本圈增量，故把下一圈的基线推到当前累计值
        double nextDistance = lapStats.lastDistance;
        long nextCycles = lapStats.lastCycles;
        long nextWork = lapStats.lastWork;
        long nextStart = endMillis;
        lapStats.reset(nextStart);
        lapStats.baselineDistance = nextDistance;
        lapStats.baselineCycles = nextCycles;
        lapStats.baselineWork = nextWork;
    }

    private void writeSession(long endMillis) throws IOException {
        SessionMesg session = new SessionMesg();
        session.setMessageIndex(0);
        session.setTimestamp(toDateTime(endMillis));
        session.setStartTime(toDateTime(sessionStats.startMillis));
        session.setTotalElapsedTime(elapsed(sessionStats));
        session.setTotalTimerTime(elapsed(sessionStats));
        session.setTotalDistance(sessionStats.distance());
        session.setTotalCycles(sessionStats.cycles());
        session.setTotalWork(sessionStats.work());
        session.setTotalCalories(sessionStats.calories());
        session.setAvgSpeed(sessionStats.avgSpeed());
        session.setMaxSpeed(sessionStats.maxSpeed());
        session.setAvgHeartRate(sessionStats.avgHeartRate());
        session.setMaxHeartRate(sessionStats.maxHeartRate());
        session.setAvgCadence(sessionStats.avgCadence());
        session.setMaxCadence(sessionStats.maxCadence());
        session.setAvgPower(sessionStats.avgPower());
        session.setMaxPower(sessionStats.maxPower());
        session.setTotalAscent(sessionStats.ascent());
        session.setTotalDescent(sessionStats.descent());
        session.setNormalizedPower(sessionStats.normalizedPower());
        session.setTrainingStressScore(trainingStressScore(sessionStats));
        session.setStartPositionLat(sessionStats.startLat);
        session.setStartPositionLong(sessionStats.startLon);
        session.setEndPositionLat(sessionStats.endLat);
        session.setEndPositionLong(sessionStats.endLon);
        session.setSport(Sport.CYCLING);
        session.setSubSport(SubSport.ROAD);
        session.setTrigger(SessionTrigger.ACTIVITY_END);
        session.setFirstLapIndex(0);
        session.setNumLaps(lapIndex);
        session.setEventGroup((short) 0);
        encoder.write(session);
    }

    private void writeActivity(long endMillis) throws IOException {
        ActivityMesg activity = new ActivityMesg();
        activity.setTimestamp(toDateTime(endMillis));
        activity.setTotalTimerTime(elapsed(sessionStats));
        activity.setNumSessions(1);
        activity.setType(Activity.MANUAL);
        activity.setEvent(Event.ACTIVITY);
        activity.setEventType(EventType.STOP_ALL);
        activity.setLocalTimestamp((endMillis - DateTime.OFFSET) / 1000);
        activity.setEventGroup((short) 0);
        encoder.write(activity);
    }

    /**
     * 时间戳倒退做钳制而非抛异常：传感器时钟抖动不该中断整场记录，
     * 但乱序会被平台判为损坏数据，故钳到上一条时刻并告警。
     */
    private void clampTimestamp(RecordMesg record) {
        DateTime ts = record.getTimestamp();
        if (ts == null) {
            record.setTimestamp(new DateTime(Math.max(1, lastFitSeconds)));
            return;
        }
        long seconds = ts.getTimestamp();
        if (seconds < lastFitSeconds) {
            XLog.tag(TAG).w("时间戳倒退 " + seconds + " < " + lastFitSeconds + "，已钳制");
            record.setTimestamp(new DateTime(lastFitSeconds));
        } else {
            lastFitSeconds = seconds;
        }
    }

    // ==================== 统计 ====================

    private static Float elapsed(Stats s) {
        return (float) Math.max(0, (s.endMillis - s.startMillis) / 1000.0);
    }

    private Float trainingStressScore(Stats s) {
        if (ftp == null || ftp <= 0) {
            return null;
        }
        Integer np = s.normalizedPower();
        if (np == null || np <= 0) {
            return null;
        }
        double hours = Math.max(0, (s.endMillis - s.startMillis) / 3600000.0);
        double intensity = np / (double) ftp;
        return (float) (hours * intensity * intensity * 100);
    }

    /**
     * 汇总累加器。lap 与 session 各持一份，区别只在基线：
     * session 的基线恒为 0，lap 的基线是上一圈结束时的累计值。
     */
    private static final class Stats {
        long startMillis;
        long endMillis;
        int count;
        double sumSpeed;
        double maxSpeed;
        int nSpeed;
        long sumHr;
        int maxHr;
        int nHr;
        long sumCadence;
        int maxCadence;
        int nCadence;
        long sumPower;
        int maxPower;
        int nPower;
        double ascent;
        double descent;
        Double prevAltitude;
        Integer startLat;
        Integer startLon;
        Integer endLat;
        Integer endLon;
        // 累计量：record 里是全程累计值，输出时要减基线
        double lastDistance;
        long lastCycles;
        long lastWork;
        double baselineDistance;
        long baselineCycles;
        long baselineWork;
        final ArrayDeque<Integer> powerWindow = new ArrayDeque<>();
        double npFourthPowerSum;
        int npSampleCount;

        void reset(long startMillis) {
            this.startMillis = startMillis;
            this.endMillis = startMillis;
            count = 0;
            sumSpeed = 0;
            maxSpeed = 0;
            nSpeed = 0;
            sumHr = 0;
            maxHr = 0;
            nHr = 0;
            sumCadence = 0;
            maxCadence = 0;
            nCadence = 0;
            sumPower = 0;
            maxPower = 0;
            nPower = 0;
            ascent = 0;
            descent = 0;
            prevAltitude = null;
            startLat = null;
            startLon = null;
            endLat = null;
            endLon = null;
            lastDistance = 0;
            lastCycles = 0;
            lastWork = 0;
            powerWindow.clear();
            npFourthPowerSum = 0;
            npSampleCount = 0;
        }

        void accept(RecordMesg r, long millis) {
            count++;
            endMillis = Math.max(endMillis, millis);

            Float speed = r.getSpeed();
            if (speed != null) {
                sumSpeed += speed;
                nSpeed++;
                maxSpeed = Math.max(maxSpeed, speed);
            }
            Short hr = r.getHeartRate();
            if (hr != null) {
                sumHr += hr;
                nHr++;
                maxHr = Math.max(maxHr, hr);
            }
            Short cadence = r.getCadence();
            if (cadence != null) {
                sumCadence += cadence;
                nCadence++;
                maxCadence = Math.max(maxCadence, cadence);
            }
            Integer power = r.getPower();
            if (power != null) {
                sumPower += power;
                nPower++;
                maxPower = Math.max(maxPower, power);
                acceptPowerForNp(power);
            }
            Float altitude = r.getAltitude();
            if (altitude != null) {
                if (prevAltitude != null) {
                    double delta = altitude - prevAltitude;
                    if (delta > 0) {
                        ascent += delta;
                    } else {
                        descent -= delta;
                    }
                }
                prevAltitude = (double) altitude;
            }
            Integer lat = r.getPositionLat();
            Integer lon = r.getPositionLong();
            if (lat != null && lon != null) {
                if (startLat == null) {
                    startLat = lat;
                    startLon = lon;
                }
                endLat = lat;
                endLon = lon;
            }
            Float distance = r.getDistance();
            if (distance != null) {
                lastDistance = Math.max(lastDistance, distance);
            }
            Long cycles = r.getTotalCycles();
            if (cycles != null) {
                lastCycles = Math.max(lastCycles, cycles);
            }
            Long work = r.getAccumulatedPower();
            if (work != null) {
                lastWork = Math.max(lastWork, work);
            }
        }

        /** NP = 30 秒滚动平均功率的四次方均值再开四次方。 */
        private void acceptPowerForNp(int power) {
            powerWindow.addLast(power);
            if (powerWindow.size() > NP_WINDOW) {
                powerWindow.removeFirst();
            }
            if (powerWindow.size() < NP_WINDOW) {
                return;
            }
            double avg = 0;
            for (int p : powerWindow) {
                avg += p;
            }
            avg /= NP_WINDOW;
            npFourthPowerSum += Math.pow(avg, 4);
            npSampleCount++;
        }

        Float distance() {
            double v = lastDistance - baselineDistance;
            return v > 0 ? (float) v : 0f;
        }

        Long cycles() {
            long v = lastCycles - baselineCycles;
            return v > 0 ? v : 0L;
        }

        Long work() {
            long v = lastWork - baselineWork;
            return v > 0 ? v : 0L;
        }

        Integer calories() {
            long work = lastWork - baselineWork;
            if (work <= 0) {
                return 0;
            }
            return (int) (work / JOULES_PER_KCAL / HUMAN_EFFICIENCY);
        }

        Float avgSpeed() {
            return nSpeed == 0 ? null : (float) (sumSpeed / nSpeed);
        }

        Float maxSpeed() {
            return nSpeed == 0 ? null : (float) maxSpeed;
        }

        Short avgHeartRate() {
            return nHr == 0 ? null : (short) (sumHr / nHr);
        }

        Short maxHeartRate() {
            return nHr == 0 ? null : (short) maxHr;
        }

        Short avgCadence() {
            return nCadence == 0 ? null : (short) (sumCadence / nCadence);
        }

        Short maxCadence() {
            return nCadence == 0 ? null : (short) maxCadence;
        }

        Integer avgPower() {
            return nPower == 0 ? null : (int) (sumPower / nPower);
        }

        Integer maxPower() {
            return nPower == 0 ? null : maxPower;
        }

        Integer ascent() {
            return (int) Math.round(ascent);
        }

        Integer descent() {
            return (int) Math.round(descent);
        }

        Integer normalizedPower() {
            if (npSampleCount == 0) {
                return null;
            }
            return (int) Math.round(Math.pow(npFourthPowerSum / npSampleCount, 0.25));
        }
    }

    // ==================== 存储 ====================

    /** 录制期临时目录：应用私有外部目录，免权限且不受分区存储限制。 */
    private File workDir() {
        File dir = appContext.getExternalFilesDir(DIR_NAME);
        if (dir == null) {
            dir = new File(appContext.getFilesDir(), DIR_NAME);
        }
        if (!dir.exists() && !dir.mkdirs()) {
            XLog.tag(TAG).w("创建临时目录失败: " + dir);
        }
        return dir;
    }

    private File publicDir() {
        return new File(Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS), DIR_NAME);
    }

    /** 把录制好的临时文件复制到系统 Download/fit，返回 Uri 字符串或绝对路径。 */
    private String publish(File src, String name) throws IOException {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return publishViaMediaStore(src, name);
        }
        return publishViaFile(src, name);
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private String publishViaMediaStore(File src, String name) throws IOException {
        ContentResolver resolver = appContext.getContentResolver();
        ContentValues values = new ContentValues();
        values.put(MediaStore.Downloads.DISPLAY_NAME, name);
        values.put(MediaStore.Downloads.MIME_TYPE, MIME_TYPE);
        values.put(MediaStore.Downloads.RELATIVE_PATH,
                Environment.DIRECTORY_DOWNLOADS + "/" + DIR_NAME + "/");
        // IS_PENDING 占位：写入期间对其他应用不可见，避免半成品被文件管理器扫到
        values.put(MediaStore.Downloads.IS_PENDING, 1);

        Uri uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        if (uri == null) {
            throw new IOException("MediaStore 插入失败");
        }
        try (InputStream in = new FileInputStream(src);
             OutputStream out = resolver.openOutputStream(uri)) {
            if (out == null) {
                throw new IOException("openOutputStream 返回 null");
            }
            copy(in, out);
        } catch (IOException e) {
            // 失败必须清掉 IS_PENDING=1 的僵尸条目，否则该条目永远无法被外部访问也无法被清理
            resolver.delete(uri, null, null);
            throw e;
        }

        ContentValues done = new ContentValues();
        done.put(MediaStore.Downloads.IS_PENDING, 0);
        resolver.update(uri, done, null, null);
        return uri.toString();
    }

    private String publishViaFile(File src, String name) throws IOException {
        File dir = publicDir();
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IOException("无法创建目录（缺少存储权限？）: " + dir);
        }
        File dst = new File(dir, name);
        try (InputStream in = new FileInputStream(src); OutputStream out = new FileOutputStream(dst)) {
            copy(in, out);
        }
        return dst.getAbsolutePath();
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[8192];
        int len;
        while ((len = in.read(buffer)) > 0) {
            out.write(buffer, 0, len);
        }
        out.flush();
    }

    @Nullable
    @RequiresApi(Build.VERSION_CODES.Q)
    private Uri findUri(String name) {
        String selection = MediaStore.Downloads.DISPLAY_NAME + " = ? AND "
                + MediaStore.Downloads.RELATIVE_PATH + " LIKE ?";
        String[] args = {name, Environment.DIRECTORY_DOWNLOADS + "/" + DIR_NAME + "/%"};
        try (Cursor cursor = appContext.getContentResolver().query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                new String[]{MediaStore.Downloads._ID},
                selection, args, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                long id = cursor.getLong(0);
                return Uri.withAppendedPath(MediaStore.Downloads.EXTERNAL_CONTENT_URI, String.valueOf(id));
            }
        }
        return null;
    }

    private List<FitFileInfo> queryFiles() {
        List<FitFileInfo> files = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            queryViaMediaStore(files);
        } else {
            File dir = publicDir();
            File[] children = dir.listFiles();
            if (children != null) {
                for (File f : children) {
                    if (f.isFile() && f.getName().endsWith(EXT)) {
                        files.add(new FitFileInfo(f.getName(), f.length(),
                                f.lastModified(), f.getAbsolutePath()));
                    }
                }
            }
        }
        // 用 Collections.sort 而非 List.sort：后者是 API 24+ 方法，minSdk 23 会 NoSuchMethodError
        Collections.sort(files, (a, b) -> Long.compare(b.getLastModified(), a.getLastModified()));
        return files;
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private void queryViaMediaStore(List<FitFileInfo> out) {
        String selection = MediaStore.Downloads.RELATIVE_PATH + " LIKE ?";
        String[] args = {Environment.DIRECTORY_DOWNLOADS + "/" + DIR_NAME + "/%"};
        String[] columns = {MediaStore.Downloads.DISPLAY_NAME, MediaStore.Downloads.SIZE,
                MediaStore.Downloads.DATE_MODIFIED, MediaStore.Downloads._ID};
        try (Cursor cursor = appContext.getContentResolver().query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI, columns, selection, args, null)) {
            if (cursor == null) {
                return;
            }
            while (cursor.moveToNext()) {
                String name = cursor.getString(0);
                if (name == null || !name.endsWith(EXT)) {
                    continue;
                }
                long id = cursor.getLong(3);
                Uri uri = Uri.withAppendedPath(MediaStore.Downloads.EXTERNAL_CONTENT_URI, String.valueOf(id));
                // MediaStore 的 DATE_MODIFIED 单位是秒
                out.add(new FitFileInfo(name, cursor.getLong(1), cursor.getLong(2) * 1000L, uri.toString()));
            }
        }
    }

    private String resolveLocation(String name) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Uri uri = findUri(name);
            return uri == null ? null : uri.toString();
        }
        return new File(publicDir(), name).getAbsolutePath();
    }

    private InputStream openInput(String name) throws IOException {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Uri uri = findUri(name);
            if (uri == null) {
                throw new FileNotFoundException("文件不存在: " + name);
            }
            InputStream in = appContext.getContentResolver().openInputStream(uri);
            if (in == null) {
                throw new IOException("openInputStream 返回 null: " + name);
            }
            return in;
        }
        return new FileInputStream(new File(publicDir(), name));
    }

    // ==================== 解析 ====================

    private FitFile readAndParse(String name, @Nullable String location) throws IOException {
        FitFile file = new FitFile(name, location);
        Decode decode = new Decode();
        MesgBroadcaster broadcaster = new MesgBroadcaster(decode);

        broadcaster.addListener((RecordMesgListener) file.records::add);
        broadcaster.addListener((LapMesgListener) file.laps::add);
        broadcaster.addListener((DeviceInfoMesgListener) file.devices::add);
        broadcaster.addListener((SessionMesgListener) mesg -> file.session = mesg);
        broadcaster.addListener((ActivityMesgListener) mesg -> { /* activity 消息本类不额外保留 */ });

        // 必须用双参数 read(in, broadcaster)：单参数 read(in) 不会触发任何监听器
        try (InputStream in = openInput(name)) {
            boolean ok = decode.read(in, broadcaster);
            XLog.tag(TAG).d("decode " + name + " ok=" + ok + ", records=" + file.records.size()
                    + ", laps=" + file.laps.size());
        }

        // CRC 校验要重新打开流：checkFileIntegrity 会把流读到末尾
        try (InputStream in = openInput(name)) {
            file.crcValid = decode.checkFileIntegrity(in);
        }
        return file;
    }

    // ==================== 工具 ====================

    private String resolveUniqueName(@Nullable String requested) {
        String base = requested;
        if (base == null || base.trim().isEmpty()) {
            base = "Gather_Ride_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
                    .format(new Date()) + EXT;
        } else if (!base.endsWith(EXT)) {
            base = base + EXT;
        }
        String name = base;
        int suffix = 1;
        while (nameExists(name)) {
            String stem = base.substring(0, base.length() - EXT.length());
            name = stem + "_" + suffix + EXT;
            suffix++;
        }
        currentName = name;
        return name;
    }

    private boolean nameExists(String name) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return findUri(name) != null;
        }
        return new File(publicDir(), name).exists();
    }

    /**
     * 系统毫秒 → SDK 时间。
     *
     * <p>{@code DateTime(long)} 的参数是 FIT 秒（自 1989-12-31 起），直接传系统毫秒会溢出 uint32，
     * 字段被静默丢弃且不报错，故统一走 {@link Date} 构造器让 SDK 换算。
     */
    private static DateTime toDateTime(long millis) {
        return new DateTime(new Date(millis));
    }

    private static long toMillis(@Nullable DateTime time) {
        return time == null ? System.currentTimeMillis() : time.getTimestamp() * 1000L + DateTime.OFFSET;
    }

    private void closeQuietly() {
        if (encoder != null) {
            try {
                encoder.close();
            } catch (Exception e) {
                XLog.tag(TAG).w("关闭编码器失败: " + e);
            }
            encoder = null;
        }
        if (workFile != null && workFile.exists() && !workFile.delete()) {
            XLog.tag(TAG).w("临时文件删除失败: " + workFile);
        }
    }

    private static String describe(Throwable e) {
        String message = e.getMessage();
        return message == null ? e.getClass().getSimpleName() : message;
    }

    private void post(Runnable action) {
        mainHandler.post(action);
    }

    /**
     * 提交 IO 任务。
     *
     * <p>注意：这里只是把任务放进队列，不会创建线程——单线程池全程复用同一个 "fit-io" 线程，
     * ThreadFactory 里的 new Thread 只在该线程首次创建（或意外死亡后重建）时执行一次。
     *
     * <p>shutdown 之后 Executor 会抛 RejectedExecutionException，若不捕获会直接崩在调用方线程
     * （可能是主线程），故统一在此降级为错误回调。
     */
    private void submit(String operation, Runnable task) {
        try {
            ioExecutor.execute(task);
        } catch (RejectedExecutionException e) {
            XLog.tag(TAG).w("IO 线程已关闭，丢弃任务: " + operation);
            postError(operation, "记录器已关闭");
        }
    }

    private void postError(String operation, String message) {
        post(() -> {
            FitListener l = listener;
            if (l != null) {
                l.onError(operation, message);
            } else {
                XLog.tag(TAG).w("listener 未注册，丢弃错误回调: " + operation + " / " + message);
            }
        });
    }
}
