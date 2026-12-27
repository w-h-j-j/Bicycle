package com.hjst.gather.fragments;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.elvishew.xlog.XLog;
import com.hjst.gather.R;
import com.hjst.gather.sensor.SensorBleManager;
import com.hjst.gather.sensor.SensorReading;
import com.hjst.gather.sensor.SensorScanAdapter;
import com.hjst.gather.sensor.SensorScanItem;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 传感器搜索页：进入自动扫描速度踏频(CSC 0x1816)/心率(HRS 0x180D)两类传感器。
 *
 * <p>职能：</p>
 * <ol>
 *     <li>进入即自动开扫（权限/蓝牙未就绪先弹系统框，就绪后自动续扫），15s 自动停，
 *     右上刷新键可重新扫描；</li>
 *     <li>结果列表只展示广播里识别出服务 UUID 的设备（其余 BLE 设备不上屏）；</li>
 *     <li>点行=保存并连接一步完成（{@link SensorBleManager#saveSensor} 落 SP + 发起连接），
 *     已保存设备挂绿标、点击等价重连；连接进度与原始 HEX 进日志卡便于核对协议；</li>
 *     <li>返回键弹回退栈回列表页；离开页面停扫描但保留已建立的链路。</li>
 * </ol>
 */
public class SensorScanFragment extends Fragment
        implements SensorBleManager.Listener, SensorScanAdapter.Callback {

    private static final String TAG = "SENSOR_SCAN_PAGE";
    private static final SimpleDateFormat TIME_FMT = new SimpleDateFormat("HH:mm:ss", Locale.getDefault());
    /** 日志环形容量：够看一轮连接全过程，又不至于撑爆 TextView */
    private static final int MAX_LOG_LINES = 200;

    private SensorBleManager manager;
    private SensorScanAdapter adapter;
    private TextView tvScanState;
    private TextView tvEmpty;
    private TextView tvLog;
    private ScrollView scrollLog;

    private final List<String> logLines = new ArrayList<>();

    /** 权限/蓝牙未就绪时挂起的动作（进入自动扫描/手动重扫）：就绪后自动续接 */
    private Runnable pendingAction;

    private final ActivityResultLauncher<String[]> permissionLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestMultiplePermissions(), grantedMap -> {
                boolean allGranted = true;
                for (Boolean granted : grantedMap.values()) {
                    allGranted &= Boolean.TRUE.equals(granted);
                }
                if (allGranted) {
                    continueReadyFlow();
                } else {
                    pendingAction = null;
                    appendLog("蓝牙权限被拒绝，无法扫描");
                }
            });

    private final ActivityResultLauncher<Intent> enableBtLauncher =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
                if (result.getResultCode() == Activity.RESULT_OK) {
                    runPendingAction();
                } else {
                    pendingAction = null;
                    appendLog("已取消开启蓝牙");
                }
            });

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        return inflater.inflate(R.layout.fragment_sensor_scan, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        manager = SensorBleManager.getInstance(requireContext());
        manager.setListener(this);

        tvScanState = view.findViewById(R.id.tv_scan_state);
        tvEmpty = view.findViewById(R.id.tv_empty);
        tvLog = view.findViewById(R.id.tv_log);
        scrollLog = view.findViewById(R.id.scroll_log);

        RecyclerView rvScan = view.findViewById(R.id.rv_scan);
        rvScan.setLayoutManager(new LinearLayoutManager(requireContext()));
        adapter = new SensorScanAdapter(manager, this);
        rvScan.setAdapter(adapter);

        view.findViewById(R.id.btn_back).setOnClickListener(v -> requireActivity().onBackPressed());
        view.findViewById(R.id.btn_rescan).setOnClickListener(v -> ensureReadyThen(manager::startScan));

        // 进入页面自动搜索：就绪保障后开扫
        ensureReadyThen(manager::startScan);
        refreshScanState();
    }

    @Override
    public void onDestroyView() {
        if (manager != null) {
            // 停扫描省电、把射频让给连接；链路保留，列表页继续收数据
            manager.stopScanKeepLinks();
            // 只摘自己这一份，列表页等同时在场的页面照常收数据
            manager.removeListener(this);
        }
        adapter = null;
        super.onDestroyView();
    }

    // ==================== 行交互 ====================

    @Override
    public void onPick(SensorScanItem item) {
        if (item.type == null) {
            return;
        }
        // 保存 + 连接一步完成；已保存设备重复点击等价重连（upsert 幂等）
        manager.saveSensor(item.address, item.name, item.type);
        Toast.makeText(requireContext(),
                "已保存并连接：" + item.title() + "（" + item.type.label + "）", Toast.LENGTH_SHORT).show();
        if (adapter != null) {
            adapter.notifyDataSetChanged();
        }
    }

    // ==================== 权限 / 蓝牙就绪 ====================

    private void ensureReadyThen(Runnable action) {
        pendingAction = action;
        continueReadyFlow();
    }

    private void continueReadyFlow() {
        if (pendingAction == null) {
            return;
        }
        if (!manager.hasPermissions()) {
            permissionLauncher.launch(neededPermissions());
            return;
        }
        if (!manager.isBluetoothOn()) {
            enableBtLauncher.launch(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE));
            return;
        }
        runPendingAction();
    }

    private void runPendingAction() {
        Runnable action = pendingAction;
        pendingAction = null;
        if (action != null) {
            action.run();
        }
    }

    private String[] neededPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return new String[]{Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT};
        }
        return new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
    }

    // ==================== Manager 回调（已主线程） ====================

    @Override
    public void onScanStateChanged(boolean scanning) {
        refreshScanState();
    }

    @Override
    public void onScanListChanged(List<SensorScanItem> items) {
        // 只展示识别出 CSC/HRS 服务 UUID 的设备
        List<SensorScanItem> targets = new ArrayList<>();
        for (SensorScanItem item : items) {
            if (item.type != null) {
                targets.add(item);
            }
        }
        if (adapter != null) {
            adapter.submit(targets);
        }
        if (tvEmpty != null) {
            tvEmpty.setVisibility(targets.isEmpty() ? View.VISIBLE : View.GONE);
        }
        refreshScanState();
    }

    private void refreshScanState() {
        if (tvScanState == null || manager == null) {
            return;
        }
        int n = adapter == null ? 0 : adapter.getItemCount();
        tvScanState.setText(manager.isScanning()
                ? "扫描中… 已发现 " + n + " 台传感器"
                : "扫描已停止 · 共 " + n + " 台（点刷新重扫）");
    }

    @Override
    public void onLinkStateChanged(String mac, int state, String desc) {
        appendLog(mac + " " + SensorBleManager.stateName(state) + "：" + desc);
    }

    @Override
    public void onReading(String mac, SensorReading reading) {
        appendLog(mac + " " + reading.summary() + "  HEX " + reading.rawHex);
    }

    @Override
    public void onSavedChanged() {
        if (adapter != null) {
            adapter.notifyDataSetChanged();
        }
    }

    @Override
    public void onLog(String text) {
        appendLog(text);
    }

    /** 追加一行日志（环形 200 行）并滚底，保证最新可见 */
    private void appendLog(String text) {
        XLog.d(TAG + " " + text);
        if (tvLog == null) {
            return;
        }
        logLines.add(TIME_FMT.format(new Date()) + " " + text);
        while (logLines.size() > MAX_LOG_LINES) {
            logLines.remove(0);
        }
        StringBuilder sb = new StringBuilder();
        for (String line : logLines) {
            sb.append(line).append('\n');
        }
        tvLog.setText(sb.toString());
        scrollLog.post(() -> scrollLog.fullScroll(View.FOCUS_DOWN));
    }
}