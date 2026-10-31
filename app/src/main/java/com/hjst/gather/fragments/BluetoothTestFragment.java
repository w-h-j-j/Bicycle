package com.hjst.gather.fragments;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.Fragment;

import com.elvishew.xlog.XLog;
import com.hjst.gather.R;
import com.hjst.gather.databinding.FragmentBluetoothTestBinding;
import com.hjst.gather.spp.SppNotifyManager;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 蓝牙转发测试页 —— SPP 通知转发功能（来电/短信 → 码表）的控制与观察面板。
 *
 * <p>页面四块职能：</p>
 * <ol>
 *     <li><b>总开关</b>：驱动 {@link SppNotifyManager#setEnabled(boolean)}，状态持久化，
 *     再次进入页面时按上次开关自动恢复链路（{@link #onResume} 补拉起）；</li>
 *     <li><b>设备绑定</b>：从系统已配对设备列表单选码表，MAC 交 Manager 持久记忆后自动重连；</li>
 *     <li><b>链路状态</b>：实时显示 连接/重连退避/缺权限 等状态（Manager 主线程回调直刷）；</li>
 *     <li><b>转发记录</b>：业务报文事件流（心跳 PING/PONG 按工程过滤规则不上屏），
 *     追加后自动滚底保证最新可见。</li>
 * </ol>
 *
 * <p>权限与蓝牙就绪全部在本页闭环（未来此页可能是客户端唯一界面）：
 * 打开开关前运行时申请 READ_PHONE_STATE 与 BLUETOOTH_CONNECT/SCAN（Android 12+
 * 新模型，低版本安装期已授予）；授权被拒开关自动回弹——普通拒绝下次拨开关仍会弹
 * 系统窗，永久拒绝（系统不再弹窗）则弹说明框引导跳本应用设置页手动授权，
 * 返回本页由 {@link #onResume} 检测授权上升沿自动补重连；蓝牙未开时弹系统
 * 一键开启确认框（不可用则降级跳设置页），开启返回后自动补重连/续接选设备。</p>
 *
 * <p>与其它子页一致，返回上一页交由系统返回键触发 MainActivity.navigateBack()。</p>
 */
public class BluetoothTestFragment extends Fragment implements SppNotifyManager.SppClientListener {

    /** 日志标签：页面侧引导/降级动作独立可检索 */
    private static final String TAG = "SPP_TEST_PAGE";

    /** 记录行时间戳格式：时分秒足够定位一次转发行为 */
    private static final SimpleDateFormat TIME_FMT = new SimpleDateFormat("HH:mm:ss", Locale.getDefault());

    private FragmentBluetoothTestBinding binding;
    private SppNotifyManager manager;

    /** 代码回弹开关时置 true：屏蔽 setChecked 触发的 OnCheckedChangeListener，防递归 */
    private boolean suppressSwitchCallback = false;

    /** 蓝牙开启确认框是否展示中：Manager 状态回调可能连续触发，防叠弹多个对话框 */
    private boolean btPromptShowing = false;

    /** 本次开启框是否点了"开启蓝牙"：选"稍后/取消" dismiss 时撤销"开后自动续接选设备"的预约 */
    private boolean btEnableConfirmed = false;

    /** 用户点"选择设备"时蓝牙未开：先弹开启框，开启成功后自动续接设备列表，操作流不断 */
    private boolean pendingOpenPickerAfterEnable = false;

    /** 上次 onResume 时的蓝牙状态快照：检测"去设置里手动打开后返回"的上升沿，页面外路径也能续接 */
    private boolean lastResumeBluetoothOn = false;

    /** 上次 onResume 时的权限缺失快照：检测"去系统设置手动授权后返回"的上升沿，补重连+提示 */
    private boolean lastResumePermissionsMissing = true;

    /** 最近一次弹"蓝牙未开"引导框的时刻：重连退避命中蓝牙仍未开时会反复回调，防连环骚扰 */
    private long lastBtPromptMs = 0L;

    /** 自动引导弹框的最小间隔：30 秒内不重复弹（用户主动点"选择设备"不受限） */
    private static final long BT_PROMPT_SUPPRESS_MS = 30000L;

    /** 蓝牙开启请求器：ACTION_REQUEST_ENABLE 系统确认框的结果，同意后补重连并刷新页面 */
    private final ActivityResultLauncher<Intent> enableBtLauncher =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
                if (result.getResultCode() == Activity.RESULT_OK) {
                    appendRecord("蓝牙已开启");
                    // 开关已开、此前因蓝牙没连通：就绪后立即补一次连接（connecting 防抖兼得）
                    if (manager != null && manager.isEnabled()) {
                        manager.reconnectNow();
                    }
                    if (pendingOpenPickerAfterEnable) {
                        pendingOpenPickerAfterEnable = false;
                        showDevicePicker();
                    }
                } else {
                    appendRecord("已取消开启蓝牙，转发暂不可用");
                }
                refreshUi();
            });

    /** 多权限一次性请求器：全部授予才真正打开转发开关 */
    private final ActivityResultLauncher<String[]> permissionLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestMultiplePermissions(), grantedMap -> {
                List<String> denied = new ArrayList<>();
                for (String permission : grantedMap.keySet()) {
                    if (!Boolean.TRUE.equals(grantedMap.get(permission))) {
                        denied.add(permission);
                    }
                }
                if (denied.isEmpty()) {
                    appendRecord("权限授予完成，启动转发");
                    manager.setEnabled(true);
                    return;
                }
                // 开关先回弹：无论走哪条恢复路径，都不保留"看似已开"的假状态
                setSwitchCheckedQuietly(false);
                // 二次区分：仍可向系统申请（ rationale=true，下次还会弹窗）vs 永久拒绝
                // （"不允许/禁止"后系统不再弹窗，只能引导去设置页手动授权）
                List<String> permanently = new ArrayList<>();
                for (String permission : denied) {
                    if (!ActivityCompat.shouldShowRequestPermissionRationale(requireActivity(), permission)) {
                        permanently.add(permission);
                    }
                }
                if (permanently.isEmpty()) {
                    appendRecord("权限被拒绝，无法转发来电/短信；再打开开关可重新授权");
                } else {
                    appendRecord("权限已被永久拒绝，系统不再弹窗：" + permissionSummary(permanently));
                    showPermissionSettingsDialog(permanently);
                }
            });

    /** inflate DataBinding 布局并返回根视图；binding 在此创建、onDestroyView 置空 */
    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        binding = FragmentBluetoothTestBinding.inflate(inflater, container, false);
        return binding.getRoot();
    }

    /** 装配交互：注册监听、还原持久化状态、绑定开关/按钮事件 */
    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        manager = SppNotifyManager.getInstance(requireContext());
        manager.setListener(this);

        // 还原上次开关与绑定设备（Manager 内存态未启动时也能正确显示）
        refreshUi();

        binding.swEnable.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (suppressSwitchCallback) {
                return;     // 代码回弹触发，非用户操作
            }
            if (isChecked) {
                requestPermissionsThenEnable();
            } else {
                manager.setEnabled(false);
                appendRecord("转发已停用");
            }
        });

        binding.btnPickDevice.setOnClickListener(v -> showDevicePicker());
        binding.btnReconnect.setOnClickListener(v -> {
            if (!manager.isEnabled()) {
                appendRecord("请先打开转发总开关");
                return;
            }
            appendRecord("手动触发重连");
            manager.reconnectNow();
        });
    }

    /**
     * 页面可见时恢复运转：上次退出前开关为开、但内存态未启动（进程冷启动首次进入），
     * 则补一次 setEnabled(true)，实现"重启自动恢复转发"而无需常驻后台组件。
     */
    @Override
    public void onResume() {
        super.onResume();
        if (manager != null) {
            // 权限缺失→已授予上升沿（含去系统设置页手动授权后返回）：
            // Manager 缺权限时会退避重试，这里立即补一次重连提速，并提示恢复
            boolean nowMissing = missingRuntimePermissions();
            if (lastResumePermissionsMissing && !nowMissing) {
                appendRecord("检测到权限已授予");
                if (manager.isEnabled() && !manager.isConnected()) {
                    manager.reconnectNow();
                }
            }
            lastResumePermissionsMissing = nowMissing;

            if (!manager.isEnabled() && manager.isPersistedEnabled()) {
                if (nowMissing) {
                    // 上次为开启但权限被永久拒绝：自动恢复无意义且刷不出系统弹窗，
                    // 保持回弹状态，由 refreshUi 的缺权限提示引导用户去设置授权
                    appendRecord("缺少权限无法恢复转发，请在设置中授权后重新打开开关");
                } else {
                    appendRecord("检测到上次为开启状态，自动恢复转发");
                    manager.setEnabled(true);
                }
            }
            // 蓝牙关→开上升沿（含用户绕开确认框、去系统设置手动打开后返回）：
            // 补一次连接，并续接之前预约的"开后选设备"，页面外路径也不丢流程
            boolean btOn = bluetoothReady();
            if (btOn && !lastResumeBluetoothOn) {
                if (manager.isEnabled() && !manager.isConnected()) {
                    appendRecord("检测到蓝牙已开启，立即重试连接");
                    manager.reconnectNow();
                }
                if (pendingOpenPickerAfterEnable) {
                    pendingOpenPickerAfterEnable = false;
                    showDevicePicker();
                }
            }
            lastResumeBluetoothOn = btOn;
            // 从系统设置/蓝牙开启确认框返回：全量同步页面与内存态
            refreshUi();
        }
    }

    /** 离开视图：注销回调（泄漏纪律：单例绝不可继续持有已销毁页面）并释放 binding */
    @Override
    public void onDestroyView() {
        if (manager != null) {
            manager.setListener(null);
        }
        binding = null;
        super.onDestroyView();
    }

    // ==================== 权限 ====================

    /**
     * 汇总运行时权限清单并按需申请：全部就绪则直接开启，否则弹窗等结果。
     *
     * <p>清单口径：READ_PHONE_STATE 取主叫号码（各版本）；BLUETOOTH_CONNECT 连接已配对设备、
     * BLUETOOTH_SCAN 枚举设备列表 —— 两者仅 Android 12+ 为运行时权限，低版本安装期已生效。</p>
     */
    private void requestPermissionsThenEnable() {
        List<String> needed = new ArrayList<>();
        if (!granted(Manifest.permission.READ_PHONE_STATE)) {
            needed.add(Manifest.permission.READ_PHONE_STATE);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (!granted(Manifest.permission.BLUETOOTH_CONNECT)) {
                needed.add(Manifest.permission.BLUETOOTH_CONNECT);
            }
            if (!granted(Manifest.permission.BLUETOOTH_SCAN)) {
                needed.add(Manifest.permission.BLUETOOTH_SCAN);
            }
        }
        if (needed.isEmpty()) {
            manager.setEnabled(true);
            appendRecord("转发已启用");
        } else {
            // 开关视觉先保持用户拨开的状态，授权结果回来后统一收口（授予→开启；拒绝→回弹）
            permissionLauncher.launch(needed.toArray(new String[0]));
        }
    }

    /** 权限是否已授予（ContextCompat 封装统一判空口径） */
    private boolean granted(String permission) {
        return ContextCompat.checkSelfPermission(requireContext(), permission)
                == PackageManager.PERMISSION_GRANTED;
    }

    /** 转发所需运行时权限是否仍缺失（与 requestPermissionsThenEnable 的清单口径一致） */
    private boolean missingRuntimePermissions() {
        if (!granted(Manifest.permission.READ_PHONE_STATE)) {
            return true;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return !granted(Manifest.permission.BLUETOOTH_CONNECT)
                    || !granted(Manifest.permission.BLUETOOTH_SCAN);
        }
        return false;
    }

    /** 权限名 → 用户可读说明：弹窗/提示语里说清"缺哪一个、影响什么" */
    private String permissionSummary(List<String> permissions) {
        StringBuilder sb = new StringBuilder();
        for (String permission : permissions) {
            if (sb.length() > 0) {
                sb.append("、");
            }
            if (Manifest.permission.READ_PHONE_STATE.equals(permission)) {
                sb.append("通话（获取来电号码）");
            } else if (Manifest.permission.BLUETOOTH_CONNECT.equals(permission)) {
                sb.append("蓝牙连接");
            } else if (Manifest.permission.BLUETOOTH_SCAN.equals(permission)) {
                sb.append("蓝牙扫描（选择设备）");
            } else {
                sb.append(permission);
            }
        }
        return sb.toString();
    }

    /**
     * 永久拒绝后的唯一恢复通道：弹说明框引导跳本 App 的系统权限设置页手动授权。
     *
     * <p>系统弹窗已不再出现（"禁止"后权限进入永久拒绝态），此处用应用内对话框讲清
     * 缺哪个权限、影响什么功能，跳设置返回后由 {@link #onResume} 检测授权完成自动续接。</p>
     */
    private void showPermissionSettingsDialog(List<String> denied) {
        if (binding == null) {
            return;     // 授权结果可能晚于页面退场
        }
        new AlertDialog.Builder(requireContext())
                .setTitle("需要手动授权")
                .setMessage("「" + permissionSummary(denied) + "」权限已被禁止，系统不会再弹出授权窗口。\n"
                        + "请在设置中手动开启后返回本页，转发将自动恢复。")
                .setPositiveButton("去设置", (dialog, which) -> openAppPermissionSettings())
                .setNegativeButton("稍后", null)
                .show();
    }

    /** 跳本 App 的系统应用详情页（各 ROM 均从此进入权限管理）；失败兜底为文字提示 */
    private void openAppPermissionSettings() {
        try {
            Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            // package: URI 各版本通用（Uri.fromPackageName 需 API29+，minSdk23 不可用）
            intent.setData(Uri.parse("package:" + requireContext().getPackageName()));
            startActivity(intent);
        } catch (ActivityNotFoundException e) {
            binding.tvHint.setText("无法打开应用设置页，请到系统设置中找到本应用手动授权");
        }
    }

    /** 手机蓝牙是否就绪（未开启时 Manager 内部已兜底提示，此处仅设备列表用得到） */
    private boolean bluetoothReady() {
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        return adapter != null && adapter.isEnabled();
    }

    // ==================== 设备选择 ====================

    /**
     * 弹出已配对设备单选列表：绑定动作 = 存 MAC + Manager 内部链路重建。
     *
     * <p>只列 bond 过的设备（getBondedDevices），不做主动扫描：码表是固定外设，
     * 配对应由用户在系统设置完成，页面职责收窄、也规避 SCAN 权限的长时间弹窗。</p>
     */
    private void showDevicePicker() {
        if (!bluetoothReady()) {
            // 不再只留一行提示文字：预约"开启成功后继续选设备"，本页内闭环完成整个操作流
            pendingOpenPickerAfterEnable = true;
            showBluetoothEnableDialog(true);   // 用户主动触发：不受防骚扰间隔限制
            return;
        }
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        Set<BluetoothDevice> bonded;
        try {
            bonded = adapter.getBondedDevices();
        } catch (SecurityException e) {
            binding.tvHint.setText("缺少蓝牙权限，请重新授权后再选择设备");
            return;
        }
        if (bonded == null || bonded.isEmpty()) {
            binding.tvHint.setText("系统内无已配对设备：请先在蓝牙设置中与码表配对");
            return;
        }
        // 稳定排序展示：名称(空则退回MAC) + MAC 后缀，避免每次打开顺序跳变
        List<BluetoothDevice> devices = new ArrayList<>(bonded);
        devices.sort((a, b) -> safeName(a).compareToIgnoreCase(safeName(b)));
        String[] labels = new String[devices.size()];
        for (int i = 0; i < devices.size(); i++) {
            BluetoothDevice d = devices.get(i);
            labels[i] = safeName(d) + "（" + d.getAddress() + "）";
        }
        int checkedIndex = indexOfBound(devices);
        new AlertDialog.Builder(requireContext())
                .setTitle("选择码表设备（已配对）")
                .setSingleChoiceItems(labels, checkedIndex, (dialog, which) -> {
                    BluetoothDevice picked = devices.get(which);
                    manager.bindDevice(picked.getAddress(), safeName(picked));
                    refreshDeviceLabel();
                    appendRecord("已绑定码表：" + safeName(picked));
                    dialog.dismiss();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 设备显示名兜底：部分码表无名称，getName() 返回 null，退回 MAC 保证列表可辨识 */
    private String safeName(BluetoothDevice device) {
        try {
            String name = device.getName();
            return TextUtils.isEmpty(name) ? device.getAddress() : name;
        } catch (SecurityException e) {
            return device.getAddress();   // 12+ 缺 BLUETOOTH_CONNECT：降级 MAC 展示，不崩
        }
    }

    /** 当前绑定 MAC 在候选列表中的下标（未绑定/不在列表返回 -1，对话框不预选） */
    private int indexOfBound(List<BluetoothDevice> devices) {
        String mac = manager.getDeviceMac();
        if (TextUtils.isEmpty(mac)) {
            return -1;
        }
        for (int i = 0; i < devices.size(); i++) {
            if (mac.equals(devices.get(i).getAddress())) {
                return i;
            }
        }
        return -1;
    }

    // ==================== UI 刷新 ====================

    /** 设备标签：未选择灰色提示，已绑定显示"名称（MAC）"深色 */
    private void refreshDeviceLabel() {
        if (binding == null) {
            return;
        }
        String name = manager.getDeviceName();
        String mac = manager.getDeviceMac();
        if (TextUtils.isEmpty(mac)) {
            binding.tvDevice.setText("未选择");
            binding.tvDevice.setTextColor(color(R.color.compass_text_gray));
        } else {
            binding.tvDevice.setText((TextUtils.isEmpty(name) ? "设备" : name) + "（" + mac + "）");
            binding.tvDevice.setTextColor(color(R.color.compass_text_dark));
        }
    }

    /** 组装当前状态描述文案（首进页面时 Manager 还没回调，据内存态推断） */
    private String currentStateDesc() {
        if (!manager.isEnabled()) {
            return "转发未启用";
        }
        if (TextUtils.isEmpty(manager.getDeviceMac())) {
            return "未选择码表设备";
        }
        return manager.isConnected() ? "已连接：" + manager.getDeviceName() : "连接中…";
    }

    /** 状态灯文案 + 颜色：已连接绿、其余灰（与指南针质量条同色系，页面观感一致） */
    private void renderState(boolean connected, String desc) {
        if (binding == null) {
            return;
        }
        binding.tvState.setText(desc);
        binding.tvState.setTextColor(color(connected ? R.color.compass_quality_ok : R.color.compass_text_gray));
    }

    /** 以编程方式设置开关且屏蔽回调（用户操作不走此方法，避免事件回环）；视图已销毁则忽略 */
    private void setSwitchCheckedQuietly(boolean checked) {
        if (binding == null) {
            return;     // 授权结果可能晚于页面退场，兜底防 NPE
        }
        suppressSwitchCallback = true;
        binding.swEnable.setChecked(checked);
        suppressSwitchCallback = false;
    }

    /** 全量同步页面与 Manager 内存态（进页/从系统页面或确认框返回时调用） */
    private void refreshUi() {
        if (binding == null || manager == null) {
            return;
        }
        setSwitchCheckedQuietly(manager.isEnabled());
        refreshDeviceLabel();
        renderState(manager.isConnected(), currentStateDesc());
        // 开关开着但运行时权限缺失（多为设置页撤回后返回）：显式提示，别让用户对着灰状态猜
        binding.tvHint.setText(manager.isEnabled() && missingRuntimePermissions()
                ? "缺少通话/蓝牙权限，来电短信无法转发，请在系统设置中授权" : "");
    }

    // ==================== 蓝牙开启引导（本页闭环，不要求用户自己跑去设置） ====================

    /** Manager 专用信号回调：连接时发现蓝牙没开，弹引导框（已主线程，受防骚扰间隔约束） */
    @Override
    public void onNeedEnableBluetooth() {
        showBluetoothEnableDialog(false);
    }

    /**
     * 弹"蓝牙未开启"引导框：主推系统一键开启（ACTION_REQUEST_ENABLE 确认框），
     * 备选跳系统蓝牙设置；"稍后"则仅留状态提示，不阻断其它操作。
     *
     * <p>防叠弹：btPromptShowing 标记 + dismiss 统一复位；选"稍后/取消"时撤销
     * "开后自动选设备"预约，避免用户换个入口后被莫名弹列表。</p>
     *
     * @param forced true=用户主动触发（点选设备），忽略间隔抑制；
     *               false=回调驱动（退避重试命中蓝牙未开），30s 内不重复弹防骚扰
     */
    private void showBluetoothEnableDialog(boolean forced) {
        long now = System.currentTimeMillis();
        if (btPromptShowing || binding == null
                || (!forced && now - lastBtPromptMs < BT_PROMPT_SUPPRESS_MS)) {
            return;
        }
        lastBtPromptMs = now;
        btPromptShowing = true;
        btEnableConfirmed = false;
        new AlertDialog.Builder(requireContext())
                .setTitle("蓝牙未开启")
                .setMessage("转发需要通过蓝牙连接码表，是否立即开启？")
                .setPositiveButton("开启蓝牙", (dialog, which) -> {
                    btEnableConfirmed = true;
                    requestEnableBluetooth();
                })
                .setNeutralButton("去系统设置", (dialog, which) -> {
                    btEnableConfirmed = true;   // 去设置也算正向前进，回来后继续预约流程
                    openBluetoothSettings();
                })
                .setNegativeButton("稍后", null)
                .setOnDismissListener(d -> {
                    btPromptShowing = false;
                    if (!btEnableConfirmed) {
                        pendingOpenPickerAfterEnable = false;
                    }
                    btEnableConfirmed = false;
                })
                .show();
    }

    /**
     * 拉起系统蓝牙开启确认框。部分新系统/ROM 限制普通 App 直接开启（抛异常），
     * 此时降级为跳系统蓝牙设置页，体验略重但路径不断。
     *
     * <p>注：Android 12+ 发起此 Intent 需 BLUETOOTH_CONNECT/SCAN 已授予，
     * 本项在开关打开前已由 permissionLauncher 兜住。</p>
     */
    private void requestEnableBluetooth() {
        try {
            enableBtLauncher.launch(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE));
        } catch (SecurityException | IllegalStateException | ActivityNotFoundException e) {
            XLog.w(TAG, "系统一键开启不可用，降级跳蓝牙设置：" + e.getMessage());
            openBluetoothSettings();
        }
    }

    /** 跳系统蓝牙设置页（兼作"去设置"按钮与一键开启失败的降级路径） */
    private void openBluetoothSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS));
        } catch (ActivityNotFoundException e) {
            binding.tvHint.setText("本机无蓝牙设置入口，请在系统设置中手动开启蓝牙");
        }
    }

    private int color(int colorRes) {
        return ContextCompat.getColor(requireContext(), colorRes);
    }

    // ==================== Manager 回调（均已保证主线程） ====================

    /** 链路状态变化：直刷状态行（Manager 已切主线程，无需再 post） */
    @Override
    public void onStateChange(boolean connected, String desc) {
        renderState(connected, desc);
    }

    /**
     * 新增转发记录：追加"时间 内容"一行并自动滚底。
     *
     * <p>心跳 PING/PONG 已由 Manager 按工程过滤规则拦截，此处收到的全是业务事件。</p>
     */
    @Override
    public void onRecord(String text) {
        appendRecord(text);
    }

    /** 记录落屏：binding 判空兜底视图已销毁；post 后 fullScroll 保证追加行可见 */
    private void appendRecord(String text) {
        if (binding == null) {
            return;
        }
        binding.tvRecords.append(TIME_FMT.format(new Date()) + "  " + text + "\n");
        binding.scrollRecords.post(() -> {
            if (binding != null) {
                binding.scrollRecords.fullScroll(View.FOCUS_DOWN);
            }
        });
    }
}
