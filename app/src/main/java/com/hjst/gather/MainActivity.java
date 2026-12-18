package com.hjst.gather;

import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.Toast;

import com.elvishew.xlog.XLog;
import com.garmin.fit.BikeProfileMesg;
import com.garmin.fit.DeviceInfoMesg;
import com.garmin.fit.Gender;
import com.garmin.fit.GpsMetadataMesg;
import com.garmin.fit.LapMesg;
import com.garmin.fit.RecordMesg;
import com.garmin.fit.SessionMesg;
import com.garmin.fit.SourceType;
import com.garmin.fit.Sport;
import com.garmin.fit.SportMesg;
import com.garmin.fit.SubSport;
import com.garmin.fit.TimestampCorrelationMesg;
import com.garmin.fit.UserProfileMesg;
import com.garmin.fit.ZonesTargetMesg;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.databinding.DataBindingUtil;
import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentTransaction;
import androidx.recyclerview.widget.GridLayoutManager;

import com.hjst.gather.databinding.ActivityMainBinding;
import com.hjst.gather.fragments.SerialPortFragment;
import com.hjst.gather.model.GridItemInfo;
import com.hjst.gather.ui.GridMenuAdapter;
import com.hjst.gather.fragments.CompassFragment;
import com.hjst.gather.fragments.BluetoothTestFragment;
import com.hjst.gather.fragments.DashboardFragment;
import com.hjst.gather.fragments.OkHttpTestFragment;
import com.hjst.gather.fragments.LedControlFragment;
import com.hjst.gather.fragments.TTSFragment;
import com.hjst.gather.fit.FitFileManager;
import com.hjst.gather.fragments.WifiFragment;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

public class MainActivity extends AppCompatActivity {

    private static final String TAG = "MainActivity";

    /** FIT 模拟示例：总帧数，每帧代表 1 秒，即模拟一段 5 分钟的骑行 */
    private static final int FIT_SIM_TOTAL = 300;

    /** 历史列表页的文件时间显示格式 */
    private static final SimpleDateFormat FIT_FILE_DATE =
            new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US);

    private ActivityMainBinding binding;
    private final List<GridItemInfo> menuItems = new ArrayList<>();

    /** 通知权限请求器（Android 13+） */
    private ActivityResultLauncher<String> notificationPermissionLauncher;

    // ==================== FIT 记录模拟示例 ====================

    /** 模拟传感器的节拍器（真实接入时由 ANT+ 回调驱动，不需要它） */
    private final Handler fitSimHandler = new Handler(Looper.getMainLooper());
    /** 已发送的模拟帧序号 */
    private int fitSimTick;
    /** 模拟起点对应的真实墙钟，record 时间轴按每帧 +1 秒推进 */
    private long fitSimStart;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        binding = DataBindingUtil.setContentView(this, R.layout.activity_main);

        // 注册权限回调
        registerPermissionLaunchers();

        // 申请通知权限并启动设备信息自动上报前台服务
        requestNotificationPermission();
        startAutoService();

        // 长连接兜底预热：正常冷启动已在闪屏页连上；此处只覆盖"进程被回收后直接恢复 MainActivity"
        // 这条不走闪屏的路径。isRunning 判空保证幂等，不会打断闪屏期已建立的握手。
        if (!HjService.isRunning()) {
            HjService.start(this);
        }

        // 初始化菜单数据
        initMenuData();

        // 初始化 RecyclerView（3列网格）
        binding.rvMenu.setLayoutManager(new GridLayoutManager(this, 3));
        GridMenuAdapter adapter = new GridMenuAdapter(menuItems);
        adapter.setOnItemClickListener(new GridMenuAdapter.OnItemClickListener() {
            @Override
            public void onItemClick(GridItemInfo item, int position) {
                navigateToFragment(item);
            }
        });
        binding.rvMenu.setAdapter(adapter);

        // FIT 工具类演示：自动模拟一段 5 分钟骑行并落盘到 Download/fit（验证完可整段删除）
        startFitSimulationIfNeeded();
    }

    /**
     * 构建菜单数据源 —— 后续新增功能模块在此追加即可
     */
    private void initMenuData() {
        menuItems.add(new GridItemInfo(
                R.drawable.ic_dashboard,
                "仪表盘",
                R.drawable.bg_icon_circle_blue,
                DashboardFragment.class.getName()
        ));
        menuItems.add(new GridItemInfo(
                R.drawable.ic_map_marker,
                "串口调试",
                R.drawable.bg_icon_circle_green,
                SerialPortFragment.class.getName()
        ));
        menuItems.add(new GridItemInfo(
                R.drawable.ic_tts,
                "语音播报",
                R.drawable.bg_icon_circle_orange,
                TTSFragment.class.getName()
        ));
        menuItems.add(new GridItemInfo(
                R.drawable.ic_network,
                "长连接",
                R.drawable.bg_icon_circle_purple,
                OkHttpTestFragment.class.getName()
        ));
        menuItems.add(new GridItemInfo(
                R.drawable.ic_led,
                "小灯控制",
                R.drawable.bg_icon_circle_green,
                LedControlFragment.class.getName()
        ));
        menuItems.add(new GridItemInfo(
                R.drawable.ic_compass,
                "指南针",
                R.drawable.bg_icon_circle_cyan,
                CompassFragment.class.getName()
        ));
        menuItems.add(new GridItemInfo(
                R.drawable.ic_bluetooth,
                "我的蓝牙",
                R.drawable.bg_icon_circle_blue,
                BluetoothTestFragment.class.getName()
        ));
        menuItems.add(new GridItemInfo(
                R.drawable.ic_wifi,
                "WiFi连接",
                R.drawable.bg_icon_circle_cyan,
                WifiFragment.class.getName()
        ));
    }

    /**
     * 点击 Item → 通过反射创建 Fragment 并覆盖显示
     * 后续新增 Fragment 只需在 initMenuData() 加一条数据即可，无需改此处
     */
    private void navigateToFragment(GridItemInfo item) {
        Fragment targetFragment;
        try {
            Class<?> clazz = Class.forName(item.getFragmentClassName());
            targetFragment = (Fragment) clazz.newInstance();
        } catch (ClassNotFoundException e) {
            XLog.e(TAG + "   Fragment 类未找到：" + item.getFragmentClassName() + " - " + e.getMessage());
            return;
        } catch (Exception e) {
            XLog.e(TAG + "   Fragment 实例化失败：" + item.getFragmentClassName() + " - " + e.getMessage());
            return;
        }

        // 隐藏网格菜单，显示 Fragment 容器
        binding.layoutGrid.setVisibility(View.GONE);
        binding.fragmentContainer.setVisibility(View.VISIBLE);

        // 加载 Fragment
        getSupportFragmentManager().beginTransaction()
                .setTransition(FragmentTransaction.TRANSIT_FRAGMENT_FADE)
                .replace(R.id.fragment_container, targetFragment, item.getFragmentClassName())
                .commit();
    }

    /**
     * Fragment 返回主界面
     */
    public void navigateBack() {
        // 移除 Fragment
        Fragment fragment = getSupportFragmentManager().findFragmentById(R.id.fragment_container);
        if (fragment != null) {
            getSupportFragmentManager().beginTransaction()
                    .remove(fragment)
                    .commit();
        }
        // 隐藏 Fragment 容器，恢复网格菜单
        binding.fragmentContainer.setVisibility(View.GONE);
        binding.layoutGrid.setVisibility(View.VISIBLE);
    }

    // ==================== FIT 记录模拟示例 ====================

    /**
     * 模拟一段 5 分钟骑行，演示 {@link FitFileManager} 的完整用法。
     *
     * <p>真实接入时只需把 {@link #dispatchSimulatedSensor()} 换成 ANT+ 回调：
     * 收到哪帧就 newRecord 后填哪几个字段，再 appendRecord。模拟按真实节奏每秒一帧，
     * 300 帧即 5 分钟；文件落在系统 Download/fit/Demo_Ride.fit，可导入 Garmin Connect
     * 等平台验证。
     */
    private void startFitSimulationIfNeeded() {
        FitFileManager fit = FitFileManager.getInstance(this);
        // 旋转重建或重复进入时避免叠跑：已在记录就不再起新模拟
        if (fit.isRecording()) {
            return;
        }
        fit.setFtp(200);            // 设了 TSS 才会计算
        fit.setLapInterval(60);     // 60 秒自动分圈，5 分钟共 5 圈

        fit.setListener(new FitSimListener());

        // 预登记一个模拟功率计（不登记也能正常记录，登记后平台能看到数据来源设备）
        DeviceInfoMesg sensor = new DeviceInfoMesg();
        sensor.setDeviceIndex((short) 1);
        sensor.setProductName("Sim ANT+ Bike Power");
        sensor.setAntDeviceNumber(20022);
        sensor.setSourceType(SourceType.ANTPLUS);
        fit.addDeviceInfo(sensor);

        // 增强消息演示（6 类）：均为可选，不设置就整条不写入
        // 1. 用户档案：平台据此自算卡路里
        UserProfileMesg user = new UserProfileMesg();
        user.setWeight(70f);                       // kg
        user.setAge((short) 35);
        user.setGender(Gender.MALE);
        user.setDefaultMaxBikingHeartRate((short) 190);
        fit.setUserProfile(user);

        // 2. 心率/功率区间：平台显示训练区间分布图（FTP 与 setFtp 保持一致）
        ZonesTargetMesg zones = new ZonesTargetMesg();
        zones.setMaxHeartRate((short) 190);
        zones.setThresholdHeartRate((short) 165); // 心率阈值（LT）
        zones.setFunctionalThresholdPower(200);   // 功率 FTP
        fit.setZonesTarget(zones);

        // 3. sport 独立消息：可附名称，session 里的 sport 依然会写
        SportMesg sportMsg = new SportMesg();
        sportMsg.setSport(Sport.CYCLING);
        sportMsg.setSubSport(SubSport.ROAD);
        sportMsg.setName("Road Biking");
        fit.setSport(sportMsg);

        // 4. 自车档案：车重与 ANT+ 配对编号
        BikeProfileMesg bike = new BikeProfileMesg();
        bike.setMessageIndex(0);
        bike.setName("Gather Road Bike");
        bike.setSport(Sport.CYCLING);
        bike.setSubSport(SubSport.ROAD);
        bike.setBikeWeight(9.5f);
        bike.setBikePowerAntId(20022);
        fit.setBikeProfile(bike);

        // 5. GPS 状态快照：起点坐标（timestamp 会由工具类自动补当前时间）
        GpsMetadataMesg gps = new GpsMetadataMesg();
        gps.setPositionLat(semicircles(39.9042));
        gps.setPositionLong(semicircles(116.4074));
        fit.setGpsMetadata(gps);

        // 6. 时钟对齐记录：两个时间戳均由工具类自动补当前时间
        fit.setTimestampCorrelation(new TimestampCorrelationMesg());

        // 演示：历史记录列表页数据源（异步，结果走 onFilesListed 回调）
        fit.listFiles();

        fitSimTick = 0;
        fit.startRecording("Demo_Ride.fit");
    }

    /** 模拟 ANT+ 传感器每秒一帧：0~120s 平路 → 120~240s 爬坡 6% → 240~300s 下坡滑行。 */
    private void dispatchSimulatedSensor() {
        FitFileManager fit = FitFileManager.getInstance(this);
        if (fitSimTick >= FIT_SIM_TOTAL) {
            fit.stopRecording();
            return;
        }
        int t = fitSimTick++;
        RecordMesg r = fit.newRecord(fitSimStart + t * 1000L);
        if (t < 120) {                 // 平路
            r.setSpeed(8.0f);          // m/s
            r.setPower(185);
            r.setHeartRate((short) 135);
            r.setCadence((short) 85);
            r.setAltitude(50f + t * 0.02f);
            r.setGrade(0.2f);
            r.setDistance(8f * t);
            r.setAccumulatedPower(185L * t);
        } else if (t < 240) {          // 爬坡 6%
            r.setSpeed(4.5f);
            r.setPower(265);
            r.setHeartRate((short) 162);
            r.setCadence((short) 72);
            r.setAltitude(52.4f + (t - 120) * 0.35f);
            r.setGrade(6f);
            r.setDistance(960f + 4.5f * (t - 120));
            r.setAccumulatedPower(22200L + 265L * (t - 120));
        } else {                       // 下坡滑行
            r.setSpeed(12.5f);
            r.setPower(85);
            r.setHeartRate((short) 125);
            r.setCadence((short) 95);
            r.setAltitude(94.4f - (t - 240) * 0.2f);
            r.setGrade(-2.8f);
            r.setDistance(1500f + 12.5f * (t - 240));
            r.setAccumulatedPower(54000L + 85L * (t - 240));
        }
        // 轨迹：向东北方向直线推进
        r.setPositionLat(semicircles(39.9042 + t * 0.00003));
        r.setPositionLong(semicircles(116.4074 + t * 0.00003));
        // temperature 故意不设，演示"未采集 = null = 字段不写入"
        fit.appendRecord(r);

        fitSimHandler.postDelayed(this::dispatchSimulatedSensor, 1000);
    }

    /** 度 → semicircles，FIT 经纬度的存储单位。 */
    private static int semicircles(double degrees) {
        return (int) Math.round(degrees * (1L << 31) / 180.0);
    }

    /** semicircles → 度（semicircles 的逆运算，读轨迹时用）。 */
    private static double degrees(int semicircles) {
        return semicircles * 180.0 / (1L << 31);
    }

    private static float orZero(Float value) {
        return value == null ? 0f : value;
    }

    /** 秒 → "mm:ss"（超 1 小时为 "hh:mm:ss"），对应截图 00:18 样式。 */
    private static String formatClock(long seconds) {
        long h = seconds / 3600;
        long m = (seconds % 3600) / 60;
        long sec = seconds % 60;
        return h > 0
                ? String.format(Locale.US, "%02d:%02d:%02d", h, m, sec)
                : String.format(Locale.US, "%02d:%02d", m, sec);
    }

    /**
     * 演示：把 FitFile 映射到「历史记录」页三个 Tab 的显示项（对照设计截图）。
     *
     * <p>概览 Tab 的 7 项全部来自 session 这一条汇总消息，不需要遍历 records；
     * 分析 Tab（心率/功率/踏频曲线、圈速表）和轨迹 Tab（地图折线）才需要遍历列表消息。
     * 所有数值字段都是包装类型——没采到的帧为 null，界面按"无数据"处理而不是当 0。
     */
    private void mapFitFileToHistoryUi(FitFileManager.FitFile file) {
        SessionMesg s = file.getSession();
        if (s == null) {
            XLog.e(TAG + ", FIT 无 session（文件损坏或 CRC 未通过），无法展示");
            return;
        }

        // ==================== Tab1 概览（截图左） ====================
        // 「距离」大数字：session.total_distance 单位米，界面按 km 显示
        double distanceKm = orZero(s.getTotalDistance()) / 1000.0;
        // 「运动时间」：total_timer_time 秒，暂停期间不累计 → 截图 00:18
        long moveSec = (long) orZero(s.getTotalTimerTime());
        // 「总时间」：total_elapsed_time 秒，start 到 stop 的墙钟差（含暂停）→ 截图 00:20
        long elapsedSec = (long) orZero(s.getTotalElapsedTime());
        // 「均速 / 最高速」：m/s，界面 km/h 要 ×3.6
        double avgKmh = orZero(s.getAvgSpeed()) * 3.6;
        double maxKmh = orZero(s.getMaxSpeed()) * 3.6;
        // 「累计上升 / 累计下降」：米
        int ascent = s.getTotalAscent() == null ? 0 : s.getTotalAscent();
        int descent = s.getTotalDescent() == null ? 0 : s.getTotalDescent();

        XLog.i(TAG + ", [概览] 距离=" + String.format(Locale.US, "%.2f km", distanceKm)
                + "  运动时间=" + formatClock(moveSec)
                + "  总时间=" + formatClock(elapsedSec)
                + "  均速=" + String.format(Locale.US, "%.1f km/h", avgKmh)
                + "  最高速=" + String.format(Locale.US, "%.1f km/h", maxKmh)
                + "  上升=" + ascent + "m  下降=" + descent + "m");

        // ==================== Tab2 分析（截图右） ====================
        // 曲线数据源：遍历 records，x=相对起点的秒数，y=指标值。
        // 没采到的帧该字段为 null —— 跳过即可（画成断点），不要补 0
        List<RecordMesg> records = file.getRecords();
        List<int[]> hrCurve = new ArrayList<>();      // {相对秒, 心率 bpm}
        List<int[]> powerCurve = new ArrayList<>();   // {相对秒, 功率 W}
        List<int[]> cadenceCurve = new ArrayList<>(); // {相对秒, 踏频 rpm}
        long baseSec = records.isEmpty() || records.get(0).getTimestamp() == null
                ? 0L : records.get(0).getTimestamp().getTimestamp();
        for (RecordMesg r : records) {
            if (r.getTimestamp() == null) {
                continue;
            }
            int sec = (int) (r.getTimestamp().getTimestamp() - baseSec);
            if (r.getHeartRate() != null) {
                hrCurve.add(new int[]{sec, r.getHeartRate()});
            }
            if (r.getPower() != null) {
                powerCurve.add(new int[]{sec, r.getPower()});
            }
            if (r.getCadence() != null) {
                cadenceCurve.add(new int[]{sec, r.getCadence()});
            }
        }
        // 圈速表数据源：laps 列表，每圈 total_distance / total_timer_time / avg_speed / avg_power
        List<LapMesg> laps = file.getLaps();
        XLog.i(TAG + ", [分析] 心率点=" + hrCurve.size() + "  功率点=" + powerCurve.size()
                + "  踏频点=" + cadenceCurve.size() + "  圈数=" + laps.size());

        // ==================== Tab3 轨迹 ====================
        // 地图折线：records 的 position_lat/long 是 semicircles 编码，要转回度数
        List<double[]> track = new ArrayList<>();
        for (RecordMesg r : records) {
            Integer lat = r.getPositionLat();
            Integer lon = r.getPositionLong();
            if (lat != null && lon != null) {
                track.add(new double[]{degrees(lat), degrees(lon)});
            }
        }
        XLog.i(TAG + ", [轨迹] 点数=" + track.size()
                + (track.isEmpty() ? ""
                        : "  起点=" + track.get(0)[0] + "," + track.get(0)[1]
                                + "  终点=" + track.get(track.size() - 1)[0] + ","
                                + track.get(track.size() - 1)[1]));
    }

    /** 模拟示例的回调：结果走日志与 Toast，真实接入时这里刷界面。 */
    private class FitSimListener implements FitFileManager.FitListener {

        @Override
        public void onRecordingStarted(String fileName, String location) {
            XLog.i(TAG + ", FIT 模拟开始: " + fileName + " -> " + location);
            Toast.makeText(MainActivity.this, "FIT 模拟开始: " + fileName, Toast.LENGTH_SHORT).show();
            fitSimStart = System.currentTimeMillis();
            fitSimHandler.post(MainActivity.this::dispatchSimulatedSensor);
        }

        @Override
        public void onRecordAppended(int count, RecordMesg record) {
            XLog.i(TAG + ", FIT 内容：" + ", speed=" + record.getSpeed() + " m/s");
            // 真实场景：刷新实时仪表（速度/心率/功率）。演示里每 60 条打一条进度
            if (count % 60 == 0) {
                XLog.d(TAG + ", FIT 进度: " + count + "/" + FIT_SIM_TOTAL
                        + ", speed=" + record.getSpeed() + " m/s");
            }
        }

        @Override
        public void onRecordingStopped(String fileName, FitFileManager.FitFile file) {
            SessionMesg session = file.getSession();
            String summary = session == null ? "无汇总(CRC 未通过)"
                    : String.format(Locale.US,
                            "里程 %.0f m / 均速 %.1f km/h / 均功率 %d W / 爬升 %d m / %d 圈",
                            session.getTotalDistance(), session.getAvgSpeed() * 3.6,
                            session.getAvgPower(), session.getTotalAscent(), session.getNumLaps());
            XLog.i(TAG + ", FIT 模拟完成: " + fileName + ", CRC=" + file.isCrcValid() + ", " + summary);
            Toast.makeText(MainActivity.this, "FIT 模拟完成\n" + summary, Toast.LENGTH_LONG).show();
            // 演示一：直接用 stop 回读的对象映射界面
            mapFitFileToHistoryUi(file);
            // 演示二：历史列表点击某一项时，readFile 异步解析后走同一套取数代码
            FitFileManager.getInstance(MainActivity.this).readFile(fileName);
        }

        @Override
        public void onFilesListed(List<FitFileManager.FitFileInfo> files) {
            // 历史记录列表页数据源：文件名 / 大小 / 修改时间（已按时间倒序）
            StringBuilder sb = new StringBuilder();
            for (FitFileManager.FitFileInfo info : files) {
                sb.append("\n  ").append(info.getName())
                        .append("  ").append(info.getSize() / 1024).append(" KB")
                        .append("  ").append(FIT_FILE_DATE.format(new Date(info.getLastModified())));
            }
            XLog.i(TAG + ", FIT 文件列表(" + files.size() + "):" + sb);
        }

        @Override
        public void onFileRead(FitFileManager.FitFile file) {
            XLog.i(TAG + ", FIT 读盘回验: " + file.getFileName());
            mapFitFileToHistoryUi(file);
        }

        @Override
        public void onFileDeleted(String fileName) {
        }

        @Override
        public void onError(String operation, String message) {
            XLog.e(TAG + ", FIT " + operation + " 失败: " + message);
            Toast.makeText(MainActivity.this, "FIT " + operation + " 失败: " + message,
                    Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onDestroy() {
        // 模拟示例清理：停节拍、注销监听防泄漏；模拟未跑完 Activity 就销毁时
        // 主动收尾，否则单例会停在 recording 状态，文件也永远是半成品
        fitSimHandler.removeCallbacksAndMessages(null);
        FitFileManager fit = FitFileManager.getInstance(this);
        fit.setListener(null);
        if (fit.isRecording()) {
            fit.stopRecording();
        }
        super.onDestroy();
    }

    // ==================== 权限与服务 ====================

    private void registerPermissionLaunchers() {
        // Android 13+：申请通知权限（拒绝不影响服务运行，仅不显示通知）
        notificationPermissionLauncher = registerForActivityResult(
                new ActivityResultContracts.RequestPermission(),
                granted -> {
                    if (granted) {
                        XLog.d(TAG + "   通知权限已授予");
                    } else {
                        XLog.w(TAG + "   通知权限被拒绝，前台服务通知将不显示");
                    }
                });
    }

    // ==================== 自动上报服务 ====================

    /**
     * 启动设备信息定时上报前台服务（重复启动幂等）
     */
    private void startAutoService() {
        ContextCompat.startForegroundService(this, new Intent(this, AutoService.class));
        XLog.d(TAG + "   AutoService 已启动");

        ContextCompat.startForegroundService(this, new Intent(this, HjService.class));
        XLog.d(TAG + "   HjService 已启动");
    }

    /**
     * Android 13+ 通知为运行时权限，需动态申请；低版本无需处理
     */
    private void requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            notificationPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS);
        }
    }

    @Override
    public void onBackPressed() {
        if (binding.fragmentContainer.getVisibility() == View.VISIBLE) {
            navigateBack();
        } else {
            super.onBackPressed();
        }
    }
}
