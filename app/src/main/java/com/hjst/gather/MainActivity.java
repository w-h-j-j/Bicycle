package com.hjst.gather;

import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.view.View;

import com.elvishew.xlog.XLog;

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
import com.hjst.gather.fragments.WifiFragment;

import java.util.ArrayList;
import java.util.List;

public class MainActivity extends AppCompatActivity {

    private static final String TAG = "MainActivity";

    private ActivityMainBinding binding;
    private final List<GridItemInfo> menuItems = new ArrayList<>();

    /** 通知权限请求器（Android 13+） */
    private ActivityResultLauncher<String> notificationPermissionLauncher;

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
