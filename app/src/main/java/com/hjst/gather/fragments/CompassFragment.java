package com.hjst.gather.fragments;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.Fragment;

import com.hjst.gather.MainActivity;
import com.hjst.gather.R;
import com.hjst.gather.databinding.FragmentCompassBinding;

import java.util.Locale;

/**
 * 指南针页 —— 姿态传感器 + 定位 双输入，驱动罗盘表盘、角度读数与经纬度展示（对照设计稿第一张图）。
 *
 * <p>页面职责与数据链路：</p>
 * <ol>
 *     <li><b>方位来源</b>：优先 ROTATION_VECTOR（系统内部融合加速度+陀螺+地磁，
 *     直接给出绝对姿态），取其方位角 azimuth 驱动表盘；设备无该融合传感器时（如只有加速+地磁），
 *     自动退化为 TYPE_ACCELEROMETER + TYPE_MAGNETIC_FIELD 双传感器手动解算：
 *     getRotationMatrix(重力, 磁场) → getOrientation 取 azimuth；静止时重力即理想输入，无需低通分离线性加速度。</li>
 *     <li><b>平滑</b>：原始值抖动明显，对"最短角差"做低通滤波（α=0.15），跨 0°/360° 走短弧不跳变。</li>
 *     <li><b>读数卡片</b>：把平滑后的方位角格式化为大角度数字 + 八方位中英文名（北/N、东/E…）。</li>
 *     <li><b>质量条</b>：被动显示地磁 accuracy（0~3）映射的校准质量百分比（10%~100%），不含交互式校准。</li>
 *     <li><b>经纬度</b>：经 LocationManager 取 GPS/网络定位，格式化后左右两列展示；无权限时运行时申请。</li>
 * </ol>
 *
 * <p>生命周期遵循工程惯例：onResume 注册传感器与定位、onPause 一并注销，页面离开不耗电；
 * onDestroyView 置空 binding 防止泄漏，所有回调都以 binding 判空兜底视图已销毁的情况。</p>
 */
public class CompassFragment extends Fragment {

    /** 低通滤波系数：越小越平滑、跟随越滞后 */
    private static final float SMOOTH_ALPHA = 0.15f;

    /** 定位回调最小间隔（毫秒）：够用于经纬度展示，避免过频刷新 */
    private static final long LOCATION_MIN_TIME_MS = 2000L;

    private FragmentCompassBinding binding;

    private SensorManager sensorManager;
    /** 融合姿态传感器：首选方位来源 */
    private Sensor rotationVectorSensor;
    /** 退化链路：无 ROTATION_VECTOR 时由加速度 + 地磁手动解算方位角 */
    private Sensor accelerometerSensor;
    private Sensor magneticFieldSensor;

    /** 退化链路缓存的两路原始读数，任一更新即尝试解算一次 */
    private final float[] accelValues = new float[3];
    private final float[] magValues = new float[3];
    /** 两路读数是否都已至少收到过一帧（缺一不可解算） */
    private boolean accelReady = false;
    private boolean magReady = false;
    /** 解算复用的工作数组，避免在传感器回调里频繁 new */
    private final float[] rotMatrix = new float[9];
    private final float[] orientation = new float[3];

    /** 定位管理器：为经纬度展示提供数据 */
    private LocationManager locationManager;

    /** 平滑后的方位角，volatile：传感器线程写、主线程读 */
    private volatile float smoothedAzimuth = 0f;

    /** 定位权限请求器：授予后立即开始更新经纬度 */
    private final ActivityResultLauncher<String> locationPermissionLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted -> {
                if (granted) startLocationUpdates();
            });

    /** 定位回调：主线程投递，刷新左右两侧经纬度 */
    private final LocationListener locationListener = new LocationListener() {
        @Override
        public void onLocationChanged(@NonNull Location location) {
            renderLocation(location);
        }

        @Override
        public void onProviderEnabled(@NonNull String provider) {
        }

        @Override
        public void onProviderDisabled(@NonNull String provider) {
        }
    };

    /** 加速度/地磁读数刷新后手动解算方位角：重力×磁场构建旋转矩阵，取 [0] 方位角 */
    private void computeAzimuthFromSensors() {
        // 手机平放时加速度≈重力（够用）；剧烈运动下线性加速度会污染解算，直接丢弃该帧
        float accelLenSq = accelValues[0] * accelValues[0]
                + accelValues[1] * accelValues[1] + accelValues[2] * accelValues[2];
        if (accelLenSq < 4.0f) return;                 // 接近自由落体/读数异常：不可信
        // 退化链路无系统姿态融合，倾角过大时水平投影失真，只取近似水平的姿态
        if (Math.abs(accelValues[2]) < 3.0f) return;   // 屏幕接近竖直：方位角不可靠
        // 官方双传感器接口：重力+磁场直接构建旋转矩阵（outGearMatrix 传 null，内部正交化）
        SensorManager.getRotationMatrix(rotMatrix, null, accelValues, magValues);
        // 输出顺序同 ROTATION_VECTOR 分支：[0]=方位角 [1]=俯仰 [2]=横滚
        SensorManager.getOrientation(rotMatrix, orientation);
        handleAzimuth((float) Math.toDegrees(orientation[0]));
    }

    /**
     * 传感器回调：ROTATION_VECTOR 模式直接取姿态；退化模式缓存两路读数并尝试手动解算。
     * 主线程（registerListener 未指定 handler，随注册线程）
     */
    private final SensorEventListener sensorListener = new SensorEventListener() {
        @Override
        public void onSensorChanged(SensorEvent event) {
            switch (event.sensor.getType()) {
                case Sensor.TYPE_ROTATION_VECTOR:
                    // ROTATION_VECTOR 的 event.values 是旋转矢量（长度≥4），
                    // 不能直接喂 getOrientation（它要 9 元素旋转矩阵），必须先转矩阵
                    // 复用字段数组：本分支与退化分支互斥，不会并发使用 rotMatrix/orientation
                    SensorManager.getRotationMatrixFromVector(rotMatrix, event.values);
                    // getOrientation 输出顺序：[0]=方位角azimuth(绕Z,指南针所需)、[1]=俯仰pitch、[2]=横滚roll
                    SensorManager.getOrientation(rotMatrix, orientation);
                    handleAzimuth((float) Math.toDegrees(orientation[0]));
                    break;
                case Sensor.TYPE_ACCELEROMETER:
                    System.arraycopy(event.values, 0, accelValues, 0, 3);
                    accelReady = true;
                    if (magReady) computeAzimuthFromSensors();
                    break;
                case Sensor.TYPE_MAGNETIC_FIELD:
                    System.arraycopy(event.values, 0, magValues, 0, 3);
                    if (!magReady) {
                        magReady = true;
                        // 首帧主动刷质量条：accuracy 回调只在等级变化时才到达，不能干等
                        if (binding != null) renderQuality(event.accuracy);
                    }
                    if (accelReady) computeAzimuthFromSensors();
                    break;
                default:
                    break;
            }
        }

        @Override
        public void onAccuracyChanged(Sensor sensor, int accuracy) {
            // 被动刷新质量条（无交互式校准）：融合模式取姿态传感器，退化模式取地磁
            if (binding == null) return;
            if (rotationVectorSensor != null && sensor.getType() == Sensor.TYPE_ROTATION_VECTOR) {
                renderQuality(accuracy);
            } else if (sensor.getType() == Sensor.TYPE_MAGNETIC_FIELD) {
                renderQuality(accuracy);
            }
        }
    };

    /** inflate DataBinding 布局并返回根视图；binding 在此创建、onDestroyView 置空 */
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        binding = FragmentCompassBinding.inflate(inflater, container, false);
        return binding.getRoot();
    }

    /**
     * 视图就绪：获取系统服务、绑定返回按钮、必要时拉起定位权限申请。
     * 定位/传感器真正开始工作放在 onResume，保证"注册—注销"对称。
     */
    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        // 系统服务：姿态传感器驱动表盘，定位管理器驱动经纬度
        sensorManager = (SensorManager) requireContext().getSystemService(Context.SENSOR_SERVICE);
        locationManager = (LocationManager) requireContext().getSystemService(Context.LOCATION_SERVICE);

        // 页内返回：交回 MainActivity 的网格主页
        binding.btnBack.setOnClickListener(v -> {
            if (getActivity() instanceof MainActivity) {
                ((MainActivity) getActivity()).navigateBack();
            }
        });

        // 无定位权限则运行时申请（清单已声明 FINE/COARSE）；已授予时 onResume 里统一开始
        if (!hasLocationPermission()) {
            locationPermissionLauncher.launch(Manifest.permission.ACCESS_FINE_LOCATION);
        }
    }

    /** 前台时开始采样：注册姿态传感器，并在已有定位权限时启动经纬度更新 */
    @Override
    public void onResume() {
        super.onResume();
        registerSensors();
        if (hasLocationPermission()) startLocationUpdates();
    }

    /** 离开前台即全部注销：传感器 + 定位，避免后台耗电（与 onResume 注册对称） */
    @Override
    public void onPause() {
        if (sensorManager != null) sensorManager.unregisterListener(sensorListener);
        stopLocationUpdates();
        super.onPause();
    }

    /** 视图销毁时置空 binding，防止传感器/定位回调持有已销毁视图造成泄漏 */
    @Override
    public void onDestroyView() {
        super.onDestroyView();
        binding = null;
    }

    // ==================== 传感器 ====================

    /**
     * 注册传感器：有 ROTATION_VECTOR 就用融合模式；没有则注册加速度 + 地磁走手动解算退化模式，
     * 两者都缺才停留在静态展示。onPause 的 unregisterListener(listener) 会注销该 listener
     * 名下的全部传感器，与这里的多路注册天然对称。
     */
    private void registerSensors() {
        if (sensorManager == null) return;
        // 每次注册重新探测模式，两路读数缓存复位（残留旧值会参与新一次解算）
        accelReady = false;
        magReady = false;
        rotationVectorSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
        if (rotationVectorSensor != null) {
            sensorManager.registerListener(sensorListener, rotationVectorSensor,
                    SensorManager.SENSOR_DELAY_UI);
            return;
        }
        accelerometerSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        magneticFieldSensor = sensorManager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD);
        if (accelerometerSensor != null && magneticFieldSensor != null) {
            // 部分设备虽无 ROTATION_VECTOR 但有 GAME_ROTATION_VECTOR，为保持退化链路单一，
            // 统一用标准加速/地磁两传感器手动解算
            sensorManager.registerListener(sensorListener, accelerometerSensor,
                    SensorManager.SENSOR_DELAY_GAME);
            sensorManager.registerListener(sensorListener, magneticFieldSensor,
                    SensorManager.SENSOR_DELAY_GAME);
        }
    }

    /**
     * 处理一帧原始方位角：先做低通平滑，再把结果同时喂给表盘控件与顶部读数。
     *
     * @param rawAzimuth 传感器解算出的原始方位角（度，可能为负）
     * <p>平滑按"最短角差"推进：把 target 与当前值的差折叠到 ±180 内，使跨 0°/360°
     * （如 359°→1°）走短弧而非倒退一整圈；再乘以 SMOOTH_ALPHA 只逼近一小步，达到抑制抖动、
     * 跟随顺滑的效果。CompassView 内部还有一层缓动，此处先平滑避免双重滞后叠加过多。</p>
     */
    private void handleAzimuth(float rawAzimuth) {
        if (binding == null) return;                    // 视图已销毁：丢弃回调
        float target = (rawAzimuth + 360f) % 360f;      // 归一化到 [0,360)
        float delta = target - smoothedAzimuth;
        if (delta > 180f) delta -= 360f;                // 折叠到 ±180：走最短弧
        if (delta < -180f) delta += 360f;
        // 仅向目标逼近 SMOOTH_ALPHA 比例（低通滤波），得到平滑不抖的跟随
        smoothedAzimuth = (smoothedAzimuth + delta * SMOOTH_ALPHA + 360f) % 360f;

        binding.compassView.setAzimuth(smoothedAzimuth);        // 驱动表盘+指针旋转
        binding.tvAzimuth.setText(String.format(Locale.getDefault(), "%.1f", smoothedAzimuth));
        String[] cnEn = directionOf(smoothedAzimuth);           // 八方位中英文名
        binding.tvDirectionCn.setText(cnEn[0]);
        binding.tvDirectionEn.setText(cnEn[1]);
    }

    // ==================== 定位（经纬度） ====================

    /** FINE 或 COARSE 任一已授予即视为有定位权限 */
    private boolean hasLocationPermission() {
        return ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED
                || ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.ACCESS_COARSE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    /**
     * 开始定位：先用 last known 立即回填一次（避免等首次 GPS），再注册 GPS/网络更新。
     * 权限已在外层校验，SecurityException 兜底吞掉。
     */
    private void startLocationUpdates() {
        if (locationManager == null || binding == null) return;
        Location last = null;
        try {
            last = locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER);
            if (last == null) {
                last = locationManager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER);
            }
        } catch (SecurityException ignored) {
        }
        if (last != null) renderLocation(last);

        try {
            locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER,
                    LOCATION_MIN_TIME_MS, 0f, locationListener);
            if (locationManager.getProvider(LocationManager.NETWORK_PROVIDER) != null) {
                locationManager.requestLocationUpdates(LocationManager.NETWORK_PROVIDER,
                        LOCATION_MIN_TIME_MS, 0f, locationListener);
            }
        } catch (SecurityException ignored) {
        }
    }

    /** 注销定位回调（onPause 调用，离开页面不耗电） */
    private void stopLocationUpdates() {
        if (locationManager != null) {
            locationManager.removeUpdates(locationListener);
        }
    }

    /** 经纬度格式化：绝对值 + 半球标识（N/S、E/W） */
    private void renderLocation(Location location) {
        if (binding == null) return;
        binding.tvLatitude.setText(formatCoord(location.getLatitude(),
                location.getLatitude() >= 0 ? "N" : "S"));
        binding.tvLongitude.setText(formatCoord(location.getLongitude(),
                location.getLongitude() >= 0 ? "E" : "W"));
    }

    /**
     * 坐标格式化为"绝对值（保留 4 位小数）°+ 半球标识"，如 31.2304°N。
     *
     * @param value      原始经纬度（带符号：纬 N/S、经 E/W）
     * @param hemisphere 调用方根据符号选好的半球字母
     */
    private static String formatCoord(double value, String hemisphere) {
        return String.format(Locale.getDefault(), "%.4f°%s", Math.abs(value), hemisphere);
    }

    // ==================== UI 渲染 ====================

    /** 校准质量条：accuracy 0~3 映射 10%/30%/60%/100%，高=绿色、其余橙色 */
    private void renderQuality(int accuracy) {
        int progress;
        int color;
        switch (accuracy) {
            case SensorManager.SENSOR_STATUS_ACCURACY_HIGH:
                progress = 100;
                color = getContext().getColor(R.color.compass_quality_ok);
                break;
            case SensorManager.SENSOR_STATUS_ACCURACY_MEDIUM:
                progress = 60;
                color = getContext().getColor(R.color.ws_system);
                break;
            case SensorManager.SENSOR_STATUS_ACCURACY_LOW:
                progress = 30;
                color = getContext().getColor(R.color.ws_system);
                break;
            default:   // UNRELIABLE / 未收到首帧
                progress = 10;
                color = getContext().getColor(R.color.ws_system);
                break;
        }
        binding.pbQuality.setProgress(progress);
        binding.pbQuality.setProgressTintList(ColorStateList.valueOf(color));
        binding.tvQualityPercent.setText(progress + "%");
        binding.tvQualityPercent.setTextColor(color);
    }

    /** 方位角 → {中文, 英文} 八方位名（每格 45°，边界取 ±22.5°） */
    private static String[] directionOf(float azimuth) {
        int index = (int) ((azimuth + 22.5f) / 45f) % 8;
        switch (index) {
            case 0: return new String[]{"北", "N"};
            case 1: return new String[]{"东北", "NE"};
            case 2: return new String[]{"东", "E"};
            case 3: return new String[]{"东南", "SE"};
            case 4: return new String[]{"南", "S"};
            case 5: return new String[]{"西南", "SW"};
            case 6: return new String[]{"西", "W"};
            default: return new String[]{"西北", "NW"};
        }
    }
}
