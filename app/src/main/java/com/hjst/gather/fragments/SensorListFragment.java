package com.hjst.gather.fragments;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.fragment.app.Fragment;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.elvishew.xlog.XLog;
import com.hjst.gather.R;
import com.hjst.gather.sensor.SavedSensor;
import com.hjst.gather.sensor.SavedSensorAdapter;
import com.hjst.gather.sensor.SensorBleManager;
import com.hjst.gather.sensor.SensorReading;
import com.hjst.gather.sensor.SensorScanItem;

import java.util.ArrayList;
import java.util.List;

/**
 * 传感器列表页（模块入口，仿码表厂商"已保存传感器"页）。
 *
 * <p>职能：</p>
 * <ol>
 *     <li>展示 SP 持久化的已保存传感器（{@link SensorBleManager#savedSensors()}）；</li>
 *     <li>进入页面自动把保存过的设备全部连上（{@link SensorBleManager#autoConnectSaved()}，
 *     串行错峰防 status=133），行内实时显示连接状态与最新测量值（1s ticker 刷新，
 *     停发 4s 归占位）；</li>
 *     <li>整行点击=连接/断开切换；删除键=确认后摘除（断开 + 删 SP，不再自动重连）；</li>
 *     <li>右下角搜索键入栈打开 {@link SensorScanFragment}，返回本页自动续连。</li>
 * </ol>
 *
 * <p>权限/蓝牙就绪在本页闭环：缺权限弹系统授权、蓝牙未开弹一键开启确认框，
 * 就绪后自动续接此前挂起的动作。离开页面只注销回调，链路保留（单例持有）。</p>
 *
 * <p><b>转场兼容</b>：宿主可能是 replace+回弹栈（本页 view 销毁重建，回调 onViewCreated/onResume），
 * 也可能是 hide/show + remove 的自维护栈（本页 view 常驻，只回调 onHiddenChanged(false)）。
 * 两类点位统一收敛到 {@code resumePage()}，保证从搜索页保存返回后列表必然重取、
 * 监听必然在本页的回调表里（回调是多播的，扫描页在场也不会把本页顶掉）。</p>
 */
public class SensorListFragment extends Fragment
        implements SensorBleManager.Listener, SavedSensorAdapter.Callback {

    private static final String TAG = "SENSOR_LIST_PAGE";

    /**
     * 实时值/状态刷新的合并窗口。
     *
     * <p>多路并发时每路的测量通知是各自独立投递的：CSC 每秒 2~4 帧、HR 每秒 1 帧，
     * 再加上功率计，逐帧 {@code notifyDataSetChanged()} 会变成每秒十几次全量重绑。
     * 列表里的人眼根本看不出 250ms 的差别（数值本来就是滚动量），但 MTK 低端机上
     * 全量重绑是要重排重绘的，省下来就是不掉帧。</p>
     */
    private static final long UI_MERGE_MS = 250L;

    private SensorBleManager manager;
    private SavedSensorAdapter adapter;
    private RecyclerView rvSaved;
    private TextView tvEmpty;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    /** ticker 是否在跑：三处点位都可能启动，用标志位防重复挂循环（重复会翻倍刷频） */
    private boolean ticking = false;
    /** 当前屏上行的 MAC 快照：ticker 据此判断保存列表有没有变化，变了才重取 */
    private final List<String> shownMacs = new ArrayList<>();
    /** 有通知帧/状态变化待上屏 */
    private boolean uiDirty = false;
    /** 合并刷新任务是否已排队：只在 1s ticker 之外额外挂一个延迟任务，不常驻 */
    private boolean uiRefreshScheduled = false;

    /**
     * 每秒重绑列表：刷新实时值新鲜度与链路状态（列表只有几台，全量重绑开销可忽略）。
     *
     * <p>另外每秒比对一次保存列表的 MAC 集合：宿主用 hide/show + remove 的转场风格时，
     * 从扫描页返回只会回调 onHiddenChanged，onViewCreated/onResume 都不会执行，
     * 单靠生命周期刷新会漏掉新增/删除的行，这里做一道与转场方式无关的兜底。</p>
     */
    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            if (!ticking) {
                return;
            }
            if (savedDiffers()) {
                refreshSaved();
            } else {
                flushUi();
            }
            mainHandler.postDelayed(this, 1000L);
        }
    };

    /** 合并窗口到点：把攒下的通知帧一次性重绑上屏 */
    private final Runnable uiRefreshTask = new Runnable() {
        @Override
        public void run() {
            uiRefreshScheduled = false;
            if (uiDirty) {
                flushUi();
            }
        }
    };

    /** 权限/蓝牙未就绪时挂起的动作：就绪后自动续接，操作流不断 */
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
                    XLog.w(TAG + " 蓝牙权限被拒绝，传感器功能不可用");
                }
            });

    private final ActivityResultLauncher<Intent> enableBtLauncher =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
                if (result.getResultCode() == Activity.RESULT_OK) {
                    runPendingAction();
                } else {
                    pendingAction = null;
                    XLog.w(TAG + " 已取消开启蓝牙");
                }
            });

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        return inflater.inflate(R.layout.fragment_sensor_list, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        manager = SensorBleManager.getInstance(requireContext());

        rvSaved = view.findViewById(R.id.rv_saved);
        tvEmpty = view.findViewById(R.id.tv_empty);
        rvSaved.setLayoutManager(new LinearLayoutManager(requireContext()));
        adapter = new SavedSensorAdapter(manager, this);
        rvSaved.setAdapter(adapter);

        view.findViewById(R.id.btn_back).setOnClickListener(v -> requireActivity().onBackPressed());
        view.findViewById(R.id.btn_search).setOnClickListener(v ->
                getParentFragmentManager().beginTransaction()
                        .replace(R.id.fragment_container, new SensorScanFragment(), "SensorScanFragment")
                        .addToBackStack(null)
                        .commit());

        resumePage();
    }

    /**
     * 页面重新可见的统一入口，三个点位都要调：
     * <ol>
     *     <li>{@code onViewCreated}——冷建（含 replace+回弹栈恢复视图）；</li>
     *     <li>{@code onResume}——Activity 级恢复；</li>
     *     <li>{@code onHiddenChanged(false)}——宿主用 hide/show + remove 转场时，
     *     本页 view 全程没销毁，只有这一个回调会响。</li>
     * </ol>
     * 每处都做同一套动作：确认在监听表里 → 重取列表 → 起 ticker → 补连已保存设备。
     */
    private void resumePage() {
        if (manager == null) {
            return;
        }
        // 回调表是多播的，本页从没摘过自己，这句通常只是幂等确认（重复注册不生效）；
        // 留着是因为别处可能 setListener(null) 清过表，一进来就把监听重新挂稳
        manager.setListener(this);
        refreshSaved();
        startTicker();
        if (manager.hasPermissions() && manager.isBluetoothOn()) {
            manager.autoConnectSaved();
        }
    }

    /** 回到本页（含从搜索页返回）：刷新列表并把保存过的设备补连上 */
    @Override
    public void onResume() {
        super.onResume();
        // hide/show 风格宿主下，被扫描页遮住的本页照样会随 Activity 恢复收到 onResume。
        // 回调是多播的，收数据不影响别人；但看不见时不该起 ticker 白耗 CPU，也不该补连
        if (isHidden()) {
            stopTicker();
            return;
        }
        resumePage();
    }

    /**
     * hide/show 转场的唯一感知点。
     *
     * <p>注意入参语义是「是否被隐藏」：从扫描页返回本页时是 false，
     * 跳去扫描页时是 true（此时 view 未销毁、ticker 还在跑，顺手停掉省电）。</p>
     */
    @Override
    public void onHiddenChanged(boolean hidden) {
        super.onHiddenChanged(hidden);
        if (hidden) {
            stopTicker();
        } else {
            resumePage();
        }
    }

    private void startTicker() {
        if (ticking) {
            return;
        }
        ticking = true;
        mainHandler.post(ticker);
    }

    private void stopTicker() {
        ticking = false;
        mainHandler.removeCallbacks(ticker);
        mainHandler.removeCallbacks(uiRefreshTask);
        uiRefreshScheduled = false;
    }

    /** 请求一次合并刷新：窗口内来多少帧都只重绑一次 */
    private void requestUiRefresh() {
        if (isHidden()) {
            // hide/show 宿主下本页 view 常驻、监听也没摘，被遮住时照样收帧；
            // 看不见就别重绑，回到本页时 resumePage 会整体刷新
            return;
        }
        uiDirty = true;
        if (uiRefreshScheduled) {
            return;
        }
        uiRefreshScheduled = true;
        mainHandler.postDelayed(uiRefreshTask, UI_MERGE_MS);
    }

    /** 真正上屏：全量重绑（行数为个位数，不必逐项 notifyItemChanged） */
    private void flushUi() {
        uiDirty = false;
        if (adapter != null) {
            adapter.notifyDataSetChanged();
        }
    }

    @Override
    public void onDestroyView() {
        stopTicker();
        if (manager != null) {
            // 只摘自己这一份，不影响同时在场的其它页面；链路保留，回本页继续收数
            manager.removeListener(this);
        }
        adapter = null;
        super.onDestroyView();
    }

    private void refreshSaved() {
        if (adapter == null || manager == null) {
            return;
        }
        List<SavedSensor> saved = manager.savedSensors();
        adapter.submit(saved);
        shownMacs.clear();
        for (SavedSensor s : saved) {
            shownMacs.add(s.mac);
        }
        tvEmpty.setVisibility(saved.isEmpty() ? View.VISIBLE : View.GONE);
        rvSaved.setVisibility(saved.isEmpty() ? View.GONE : View.VISIBLE);
    }

    /** 保存列表与屏上快照是否已不一致（新增/删除/顺序变化） */
    private boolean savedDiffers() {
        if (manager == null) {
            return false;
        }
        List<SavedSensor> saved = manager.savedSensors();
        if (saved.size() != shownMacs.size()) {
            return true;
        }
        for (int i = 0; i < saved.size(); i++) {
            if (!shownMacs.get(i).equals(saved.get(i).mac)) {
                return true;
            }
        }
        return false;
    }

    // ==================== 行交互 ====================

    @Override
    public void onToggle(SavedSensor sensor) {
        if (manager.linkState(sensor.mac) == SensorBleManager.STATE_DISCONNECTED) {
            ensureReadyThen(() -> manager.connect(sensor.mac));
        } else {
            manager.disconnect(sensor.mac);
        }
    }

    @Override
    public void onDelete(SavedSensor sensor) {
        String name = sensor.name == null || sensor.name.isEmpty() ? sensor.mac : sensor.name;
        new AlertDialog.Builder(requireContext())
                .setTitle("删除传感器")
                .setMessage("删除「" + name + "」？\n将断开连接并移除保存记录。")
                .setPositiveButton("删除", (d, w) -> manager.removeSensor(sensor.mac))
                .setNegativeButton("取消", null)
                .show();
    }

    // ==================== 权限 / 蓝牙就绪 ====================

    /** 就绪则立即执行；缺权限先弹授权、蓝牙未开再弹开启框，全部就绪后自动续接 */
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

    /** 与 Manager.hasPermissions 同口径：Android 12+ 扫描/连接，低版本定位 */
    private String[] neededPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return new String[]{Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT};
        }
        return new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
    }

    // ==================== Manager 回调（已主线程） ====================

    @Override
    public void onScanStateChanged(boolean scanning) {
        // 列表页不扫描，忽略
    }

    @Override
    public void onScanListChanged(List<SensorScanItem> items) {
        // 列表页不扫描，忽略
    }

    @Override
    public void onLinkStateChanged(String mac, int state, String desc) {
        // 状态变化也要走合并窗口：连着几路补连时会连着回调
        requestUiRefresh();
    }

    @Override
    public void onReading(String mac, SensorReading reading) {
        // 多路通知帧各自独立投递，逐帧重绑在低端机上白吃 CPU，见 UI_MERGE_MS
        requestUiRefresh();
    }

    @Override
    public void onSavedChanged() {
        refreshSaved();
    }

    @Override
    public void onLog(String text) {
        XLog.d(TAG + " " + text);
    }
}