package com.hjst.gather.fragments;

import android.Manifest;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.method.HideReturnsTransformationMethod;
import android.text.method.PasswordTransformationMethod;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.Fragment;
import androidx.recyclerview.widget.LinearLayoutManager;

import com.elvishew.xlog.XLog;
import com.hjst.gather.R;
import com.hjst.gather.databinding.DialogWifiConnectBinding;
import com.hjst.gather.databinding.DialogWifiInfoBinding;
import com.hjst.gather.databinding.FragmentWifiBinding;
import com.hjst.gather.ui.WifiNetworkAdapter;
import com.hjst.gather.widget.WifiSignalBars;
import com.hjst.gather.wifi.SecurityType;
import com.hjst.gather.wifi.WifiConnectWatcher;
import com.hjst.gather.wifi.WifiConnector;
import com.hjst.gather.wifi.WifiNetworkItem;
import com.hjst.gather.wifi.WifiScanner;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * WiFi 连接页（按截图 iOS 设置风格）。
 * <p>
 * 状态机：关闭态(中央引导) ↔ 开启态(我的网络卡片 + 其他网络列表)；
 * 开启态扫描中头部显示「读取中...」+ 紫色转圈。
 * <p>
 * 连接闭环：点列表项 → 密码弹窗 → 后台提交 →
 * 校验失败弹窗保留就地红字；提交成功立即关弹窗，列表项转「连接中」徽标+转圈 →
 * Watcher 判定成功(置顶卡片+Toast)/密码错(Toast)/超时(Toast+去系统设置引导)。
 * <p>
 * 版本差异：API ≤ 28 开关真开关 WiFi；API ≥ 29 系统禁止普通应用开关，
 * 开关与「开启 WiFi」按钮只做视觉回弹 + 拉起系统 WiFi 面板。
 * 返回主界面走 MainActivity.onBackPressed()，页内不做返回/底部按钮。
 */
public class WifiFragment extends Fragment {

    private static final String TAG = "WifiFragment";

    /** 扫描动画 grace 窗口：WiFi 刚开启时系统扫描约 2s 才出结果，
     *  而 startScan 被节流/空结果会提前复位 scanning，用该窗口覆盖空窗保证动画可见 */
    private static final long SCAN_ANIM_GRACE_MS = 5000L;

    private FragmentWifiBinding binding;
    private DialogWifiConnectBinding dialogBinding;
    private WifiNetworkAdapter adapter;
    private WifiScanner scanner;
    private WifiConnectWatcher watcher;
    private WifiManager wifiManager;
    private Context appContext;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService submitExecutor = Executors.newSingleThreadExecutor();

    private boolean scanning;
    private boolean suppressSwitchCallback;
    private long scanAnimDeadline;

    /** grace 窗口到点：重绘空态，把转圈收掉换成可点击重扫文案 */
    private final Runnable emptyAnimEnd = () -> {
        if (binding != null) {
            updateEmptyText();
        }
    };
    private AlertDialog connectDialog;
    private AlertDialog timeoutDialog;
    private AlertDialog infoDialog;
    private String dialogSsid;
    private SecurityType dialogSecurity;
    private ActivityResultLauncher<String[]> permissionLauncher;
    private BroadcastReceiver wifiStateReceiver;

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        binding = FragmentWifiBinding.inflate(inflater, container, false);
        return binding.getRoot();
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        appContext = requireContext().getApplicationContext();
        wifiManager = (WifiManager) appContext.getSystemService(Context.WIFI_SERVICE);
        scanner = new WifiScanner(requireContext());
        watcher = new WifiConnectWatcher(requireContext(), scanner);

        adapter = new WifiNetworkAdapter();
        adapter.setOnItemClickListener(this::onNetworkClick);
        binding.rvNetworks.setLayoutManager(new LinearLayoutManager(requireContext()));
        binding.rvNetworks.setAdapter(adapter);

        binding.swWifi.setOnCheckedChangeListener((v, isChecked) -> {
            if (suppressSwitchCallback) {
                return;
            }
            if (isChecked) {
                requestEnableWifi();
            } else {
                requestDisableWifi();
            }
        });
        binding.btnEnable.setOnClickListener(v -> requestEnableWifi());
        binding.btnDisconnect.setOnClickListener(v -> onDisconnectClick());
        // 整卡可点看详情；「断开」为可点子 View，其点击被子 View 消费不会冒泡到整卡
        binding.cardConnected.setOnClickListener(v -> showInfoDialog());
        // 底部刷新条不做：空态文案承担手动重扫/补授权入口
        binding.tvEmpty.setOnClickListener(v -> {
            if (hasScanPermission()) {
                rescan();
            } else {
                requestScanPermission();
            }
        });

        registerPermissionLauncher();
        registerWifiStateReceiver();
        renderWifiState();
        if (hasScanPermission()) {
            rescan();
        } else {
            requestScanPermission();
        }
    }

    @Override
    public void onResume() {
        super.onResume();
        if (binding == null) {
            return;
        }
        // 从系统面板返回时广播可能已错过，这里补一次状态与缓存刷新
        renderWifiState();
        if (scanner.isWifiEnabled() && hasScanPermission()) {
            scanner.snapshot((items, finished) -> applyItems(items));
        }
    }

    @Override
    public void onDestroyView() {
        watcher.cancel();
        scanner.release();
        if (wifiStateReceiver != null) {
            try {
                appContext.unregisterReceiver(wifiStateReceiver);
            } catch (IllegalArgumentException e) {
                // 未注册即注销：忽略
            }
            wifiStateReceiver = null;
        }
        dismissConnectDialog();
        if (timeoutDialog != null) {
            timeoutDialog.dismiss();
            timeoutDialog = null;
        }
        if (infoDialog != null) {
            infoDialog.dismiss();
            infoDialog = null;
        }
        submitExecutor.shutdownNow();
        mainHandler.removeCallbacksAndMessages(null);
        dialogBinding = null;
        binding = null;
        super.onDestroyView();
    }

    // ==================== 权限 ====================

    private void registerPermissionLauncher() {
        permissionLauncher = registerForActivityResult(
                new ActivityResultContracts.RequestMultiplePermissions(), result -> {
                    if (binding == null) {
                        return;
                    }
                    if (hasScanPermission()) {
                        rescan();
                    } else {
                        XLog.w(TAG + "   扫描权限被拒绝，列表置为授权引导态");
                        renderWifiState();
                    }
                });
    }

    /** Android 13+ 用 NEARBY_WIFI_DEVICES(neverForLocation)，低版本用精确定位 */
    private boolean hasScanPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return ContextCompat.checkSelfPermission(appContext, Manifest.permission.NEARBY_WIFI_DEVICES)
                    == PackageManager.PERMISSION_GRANTED;
        }
        return ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void requestScanPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissionLauncher.launch(new String[]{Manifest.permission.NEARBY_WIFI_DEVICES});
        } else {
            permissionLauncher.launch(new String[]{Manifest.permission.ACCESS_FINE_LOCATION});
        }
    }

    // ==================== 广播 ====================

    private void registerWifiStateReceiver() {
        wifiStateReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (binding == null) {
                    return;
                }
                String action = intent.getAction();
                if (WifiManager.WIFI_STATE_CHANGED_ACTION.equals(action)) {
                    renderWifiState();
                    if (scanner.isWifiEnabled() && hasScanPermission()) {
                        rescan();
                    }
                } else if (WifiManager.SCAN_RESULTS_AVAILABLE_ACTION.equals(action)) {
                    // 系统侧扫描完成：被动刷新缓存，不重复 startScan（避免节流）
                    if (!scanning && scanner.isWifiEnabled() && hasScanPermission()) {
                        scanner.snapshot((items, finished) -> applyItems(items));
                    }
                }
            }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction(WifiManager.WIFI_STATE_CHANGED_ACTION);
        filter.addAction(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION);
        ContextCompat.registerReceiver(appContext, wifiStateReceiver, filter,
                ContextCompat.RECEIVER_NOT_EXPORTED);
    }

    // ==================== 渲染 ====================

    /** 头部开关/状态字/图标 + 关闭态与开启态互斥切换 */
    private void renderWifiState() {
        if (binding == null) {
            return;
        }
        boolean enabled = scanner.isWifiEnabled();
        suppressSwitchCallback = true;
        binding.swWifi.setChecked(enabled, false);
        binding.swWifi.setColorResource(
                ContextCompat.getColor(appContext, R.color.wifi_switch_on_track),
                ContextCompat.getColor(appContext, R.color.wifi_switch_off_track),
                ContextCompat.getColor(appContext,
                        enabled ? R.color.wifi_switch_on_thumb : R.color.wifi_switch_off_thumb));
        suppressSwitchCallback = false;

        binding.ivHeaderIcon.setImageResource(enabled ? R.drawable.ic_wifi : R.drawable.ic_wifi_off);
        binding.ivHeaderIcon.setImageTintList(ColorStateList.valueOf(ContextCompat.getColor(appContext,
                enabled ? R.color.wifi_accent : R.color.wifi_icon_muted)));
        binding.groupOff.setVisibility(enabled ? View.GONE : View.VISIBLE);
        binding.groupOn.setVisibility(enabled ? View.VISIBLE : View.GONE);
        binding.pbHeader.setVisibility(enabled && scanning ? View.VISIBLE : View.GONE);

        if (!enabled) {
            scanning = false;
            scanAnimDeadline = 0;
            mainHandler.removeCallbacks(emptyAnimEnd);
            binding.tvState.setText("已关闭");
            binding.tvState.setTextColor(ContextCompat.getColor(appContext, R.color.wifi_text_gray));
            return;
        }
        binding.tvState.setText(scanning ? "读取中..." : "已开启");
        binding.tvState.setTextColor(ContextCompat.getColor(appContext, R.color.wifi_state_on));
        refreshConnectedCard();
        updateEmptyText();
    }

    /** 我的网络置顶卡片：无连接时整块隐藏 */
    private void refreshConnectedCard() {
        String ssid = scanner.getCurrentSsid();
        boolean has = ssid != null;
        binding.tvMyLabel.setVisibility(has ? View.VISIBLE : View.GONE);
        binding.cardConnected.setVisibility(has ? View.VISIBLE : View.GONE);
        if (has) {
            binding.tvConnectedSsid.setText(ssid);
        }
    }

    private void updateEmptyText() {
        if (adapter.getItemCount() > 0) {
            binding.groupEmpty.setVisibility(View.GONE);
            return;
        }
        binding.groupEmpty.setVisibility(View.VISIBLE);
        boolean anim = scanning || System.currentTimeMillis() < scanAnimDeadline;
        if (!hasScanPermission()) {
            binding.pbEmpty.setVisibility(View.GONE);
            binding.tvEmpty.setText("缺少扫描权限，点击此处授权");
        } else if (anim) {
            binding.pbEmpty.setVisibility(View.VISIBLE);
            binding.tvEmpty.setText("正在扫描周边网络…");
        } else {
            binding.pbEmpty.setVisibility(View.GONE);
            binding.tvEmpty.setText("未发现网络，点击此处重新扫描");
        }
    }

    // ==================== 扫描 ====================

    private void rescan() {
        if (!scanner.isWifiEnabled() || !hasScanPermission()) {
            renderWifiState();
            return;
        }
        scanning = true;
        scanAnimDeadline = System.currentTimeMillis() + SCAN_ANIM_GRACE_MS;
        mainHandler.removeCallbacks(emptyAnimEnd);
        mainHandler.postDelayed(emptyAnimEnd, SCAN_ANIM_GRACE_MS);
        renderWifiState();
        scanner.scan((items, scanFinished) -> {
            if (binding == null) {
                return;
            }
            applyItems(items);
            if (scanFinished) {
                scanning = false;
                renderWifiState();
            }
        });
    }

    /** 扫描快照 → 列表：已连接项剔除（由置顶卡片展示），其余进其他网络 */
    private void applyItems(List<WifiNetworkItem> items) {
        if (binding == null) {
            return;
        }
        String connected = scanner.getCurrentSsid();
        List<WifiNetworkItem> others = new ArrayList<>();
        for (WifiNetworkItem item : items) {
            if (!item.ssid.equals(connected)) {
                others.add(item);
            }
        }
        adapter.submit(others);
        refreshConnectedCard();
        updateEmptyText();
    }

    // ==================== 开关 ====================

    private void requestEnableWifi() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // 系统禁止普通应用开 WiFi：拉面板 + 开关视觉回弹到真实状态
            WifiConnector.openSystemWifiSettings(requireContext());
            revertSwitchSoon();
        } else {
            if (!WifiConnector.toggleWifi(wifiManager, true)) {
                toast("开启 WiFi 失败");
            }
            renderWifiState();
        }
    }

    private void requestDisableWifi() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiConnector.openSystemWifiSettings(requireContext());
            revertSwitchSoon();
        } else {
            if (!WifiConnector.toggleWifi(wifiManager, false)) {
                toast("关闭 WiFi 失败");
            }
            renderWifiState();
        }
    }

    /** 高版本开关只是视觉意图，稍后按真实状态回弹，避免开关与事实不符 */
    private void revertSwitchSoon() {
        mainHandler.postDelayed(() -> {
            if (binding != null) {
                renderWifiState();
            }
        }, 600);
    }

    // ==================== 连接 ====================

    private void onNetworkClick(WifiNetworkItem item) {
        if (item.ssid.equals(adapter.getConnectingSsid())) {
            return; // 等待中不重复提交
        }
        if (!item.security.supported()) {
            toast("企业网(802.1X)请到系统设置连接");
            WifiConnector.openSystemWifiSettings(requireContext());
            return;
        }
        showConnectDialog(item);
    }

    private void showConnectDialog(WifiNetworkItem item) {
        dialogBinding = DialogWifiConnectBinding.inflate(getLayoutInflater());
        dialogSsid = item.ssid;
        dialogSecurity = item.security;

        dialogBinding.tvDialogSsid.setText(item.ssid);
        dialogBinding.sigDialog.setLevel(item.bars);
        bindQuality(item.bars);

        boolean needPwd = item.security.needPassword();
        dialogBinding.tvPwdLabel.setVisibility(needPwd ? View.VISIBLE : View.GONE);
        dialogBinding.groupPassword.setVisibility(needPwd ? View.VISIBLE : View.GONE);
        dialogBinding.groupPwdHint.setVisibility(needPwd ? View.VISIBLE : View.GONE);
        dialogBinding.etPassword.setText("");
        dialogBinding.tvDialogError.setVisibility(View.GONE);
        dialogBinding.btnEye.setImageResource(R.drawable.ic_eye_off);
        dialogBinding.etPassword.setTransformationMethod(PasswordTransformationMethod.getInstance());

        dialogBinding.btnEye.setOnClickListener(v -> togglePasswordVisible());
        dialogBinding.btnConnect.setOnClickListener(v -> onSubmitClick());
        dialogBinding.btnCancel.setOnClickListener(v -> dismissConnectDialog());

        connectDialog = new AlertDialog.Builder(requireContext())
                .setView(dialogBinding.getRoot())
                .create();
        if (connectDialog.getWindow() != null) {
            connectDialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        }
        connectDialog.show();
    }

    /** 信号质量文案：4 优秀 / 3 良好 / 2 一般 / ≤1 较差 */
    private void bindQuality(int bars) {
        applyQuality(dialogBinding.sigDialog, dialogBinding.tvDialogQuality, bars);
    }

    /** 信号格 + 质量字统一绑定（连接弹窗/详情弹窗共用） */
    private void applyQuality(WifiSignalBars barsView, TextView qualityView, int bars) {
        barsView.setLevel(bars);
        String text;
        int color;
        if (bars >= 4) {
            text = "优秀";
            color = R.color.wifi_signal_on;
        } else if (bars == 3) {
            text = "良好";
            color = R.color.wifi_signal_on;
        } else if (bars == 2) {
            text = "一般";
            color = R.color.wifi_badge_enc_text;
        } else {
            text = "较差";
            color = R.color.wifi_error;
        }
        qualityView.setText(text);
        qualityView.setTextColor(ContextCompat.getColor(appContext, color));
    }

    private void togglePasswordVisible() {
        boolean visible = dialogBinding.etPassword.getTransformationMethod()
                instanceof HideReturnsTransformationMethod;
        if (visible) {
            dialogBinding.etPassword.setTransformationMethod(PasswordTransformationMethod.getInstance());
            dialogBinding.btnEye.setImageResource(R.drawable.ic_eye_off);
        } else {
            dialogBinding.etPassword.setTransformationMethod(HideReturnsTransformationMethod.getInstance());
            dialogBinding.btnEye.setImageResource(R.drawable.ic_eye);
        }
        dialogBinding.etPassword.setSelection(dialogBinding.etPassword.getText().length());
    }

    private void onSubmitClick() {
        String password = dialogBinding.etPassword.getText().toString();
        if (dialogSecurity.needPassword()) {
            if (password.isEmpty()) {
                showDialogError("请输入密码");
                return;
            }
            if (dialogSecurity == SecurityType.WEP
                    && password.length() != 5 && password.length() != 13
                    && password.length() != 16 && password.length() != 29) {
                showDialogError("WEP 密钥长度须为 5/13/16/29 位");
                return;
            }
            if ((dialogSecurity == SecurityType.WPA2_PSK || dialogSecurity == SecurityType.WPA3_SAE)
                    && (password.length() < 8 || password.length() > 63)) {
                showDialogError("密码长度须为 8~63 位");
                return;
            }
        }
        dialogBinding.btnConnect.setEnabled(false);
        dialogBinding.btnConnect.setAlpha(0.6f);
        final String ssid = dialogSsid;
        final SecurityType security = dialogSecurity;
        final Context ctx = appContext;
        // submit 内含 binder 调用，放后台线程避免主线程 ANR
        submitExecutor.execute(() -> {
            WifiConnector.Result result = WifiConnector.submit(ctx, ssid, password, security);
            mainHandler.post(() -> onSubmitResult(ssid, result));
        });
    }

    private void onSubmitResult(String ssid, WifiConnector.Result result) {
        if (binding == null) {
            return;
        }
        if (dialogBinding != null) {
            dialogBinding.btnConnect.setEnabled(true);
            dialogBinding.btnConnect.setAlpha(1f);
        }
        if (!result.submitted) {
            // 校验/系统拒绝：弹窗保留，就地红字说明原因，用户可直接改密码重试
            showDialogError(result.needSystemPanel
                    ? result.message + "，可去系统设置连接" : result.message);
            return;
        }
        dismissConnectDialog();
        beginConnecting(ssid);
    }

    private void showDialogError(String message) {
        if (dialogBinding == null) {
            return;
        }
        dialogBinding.tvDialogError.setVisibility(View.VISIBLE);
        dialogBinding.tvDialogError.setText(message);
    }

    private void dismissConnectDialog() {
        if (connectDialog != null) {
            connectDialog.dismiss();
            connectDialog = null;
        }
        dialogBinding = null;
    }

    /** 提交成功：等待态上列表项，终态交给 Watcher */
    private void beginConnecting(String ssid) {
        adapter.setConnecting(ssid);
        toast("正在连接 " + ssid);
        watcher.watch(ssid, connectListener);
    }

    private final WifiConnectWatcher.Listener connectListener = new WifiConnectWatcher.Listener() {
        @Override
        public void onConnected(String ssid) {
            if (binding == null) {
                return;
            }
            adapter.setConnecting(null);
            toast("已连接 " + ssid);
            rescan();
        }

        @Override
        public void onAuthFailed(String ssid) {
            if (binding == null) {
                return;
            }
            adapter.setConnecting(null);
            toast("密码错误，无法连接 " + ssid);
            rescan();
        }

        @Override
        public void onTimeout(String ssid) {
            if (binding == null) {
                return;
            }
            adapter.setConnecting(null);
            toast("连接 " + ssid + " 超时");
            showTimeoutGuide(ssid);
        }
    };

    private void showTimeoutGuide(String ssid) {
        timeoutDialog = new AlertDialog.Builder(requireContext())
                .setTitle("连接超时")
                .setMessage("系统未能在限定时间内完成连接，可前往系统设置手动连接「" + ssid + "」。")
                .setPositiveButton("去系统设置", (d, w) ->
                        WifiConnector.openSystemWifiSettings(requireContext()))
                .setNegativeButton("取消", null)
                .show();
    }

    // ==================== 已连接详情 ====================

    /** 整卡点击：只读详情弹窗；扫描快照查不到时用 WifiInfo 兜底 */
    private void showInfoDialog() {
        String ssid = scanner.getCurrentSsid();
        if (ssid == null) {
            return;
        }
        WifiNetworkItem item = scanner.findItem(ssid);
        WifiInfo info = wifiManager.getConnectionInfo();
        DialogWifiInfoBinding b = DialogWifiInfoBinding.inflate(getLayoutInflater());
        b.tvInfoSsid.setText(ssid);
        int bars = item != null ? item.bars : wifiManager.calculateSignalLevel(info.getRssi(), 5);
        applyQuality(b.sigInfo, b.tvInfoQuality, bars);
        b.tvInfoRssi.setText((item != null ? item.rssi : info.getRssi()) + " dBm");
        b.tvInfoSecurity.setText(item != null ? item.security.label() : "未知");
        b.tvInfoBand.setText(info.getFrequency() >= 4900 ? "5 GHz" : "2.4 GHz");
        b.tvInfoSpeed.setText(info.getLinkSpeed() + " Mbps");
        b.tvInfoIp.setText(formatIp(info.getIpAddress()));
        b.tvInfoBssid.setText(item != null ? item.bssid : info.getBSSID());
        b.btnClose.setOnClickListener(v -> {
            if (infoDialog != null) {
                infoDialog.dismiss();
                infoDialog = null;
            }
        });
        infoDialog = new AlertDialog.Builder(requireContext())
                .setView(b.getRoot())
                .create();
        if (infoDialog.getWindow() != null) {
            infoDialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        }
        infoDialog.show();
    }

    /** WifiInfo.ipAddress 为小端 int，按字节还原点分十进制 */
    private static String formatIp(int addr) {
        return (addr & 0xff) + "." + ((addr >> 8) & 0xff) + "."
                + ((addr >> 16) & 0xff) + "." + ((addr >> 24) & 0xff);
    }

    // ==================== 断开 ====================

    private void onDisconnectClick() {
        String ssid = scanner.getCurrentSsid();
        if (ssid == null) {
            return;
        }
        final Context ctx = appContext;
        submitExecutor.execute(() -> {
            WifiConnector.disconnect(ctx, ssid);
            mainHandler.post(() -> {
                if (binding == null) {
                    return;
                }
                toast("已断开 " + ssid);
                rescan();
            });
        });
    }

    private void toast(String message) {
        Toast.makeText(appContext, message, Toast.LENGTH_SHORT).show();
    }
}