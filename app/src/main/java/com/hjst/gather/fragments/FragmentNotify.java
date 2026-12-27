package com.hjst.gather.fragments;

import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.databinding.DataBindingUtil;
import androidx.fragment.app.Fragment;
import androidx.viewpager2.widget.ViewPager2;

import com.hjst.gather.R;
import com.hjst.gather.databinding.FragmentNotifyBinding;
import com.hjst.gather.ui.NotifyPageAdapter;

/**
 * 通知面板：三页内容（设置 / 设备连接 / 消息）左右滑动，头部页名与底部页码跟随当前页。
 *
 * <p>只管界面：滑动换页由 ViewPager2 自带手势完成，这里只做三件事 ——
 * 给头部换标题与图标、给页码换形状（当前页是短横、其余是圆点）、把页内卡片的点击分发成空分支。
 * 页里的 WiFi 状态、连接提示、消息条数都是设计稿初值，真实数据与跳转目标属业务。
 * 亮度、音量两根竖条是可拖动的 SeekBar，但拖动结果只留在控件自身，不落盘也不下发系统。
 */
public class FragmentNotify extends Fragment implements NotifyPageAdapter.OnPageItemClickListener {

    private static final String TAG = "FragmentNotify";

    /** 页序固定，头部标题与图标按下标取，避免再建一个数据类 */
    private static final String[] PAGE_TITLES = {"设置", "设备连接", "消息"};
    private static final int[] PAGE_ICONS = {
            R.drawable.ic_settings, R.drawable.ic_devices, R.drawable.ic_notifications
    };
    /** 页码尺寸（px）：未选中是小圆点，选中是短横，与截图一致 */
    private static final int DOT_WIDTH = 9;
    private static final int DOT_ACTIVE_WIDTH = 14;

    private FragmentNotifyBinding binding;
    private View[] dots;
    /** 注册与释放必须成对，否则 Fragment 视图销毁后回调仍持有旧 binding */
    private ViewPager2.OnPageChangeCallback pageChangeCallback;

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        binding = DataBindingUtil.inflate(inflater, R.layout.fragment_notify, container, false);
        return binding.getRoot();
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);

        initView();
    }

    private void initView() {

        //底部按钮栏：返回键（与物理返回同路，交回 Activity 弹出回退栈）
        binding.btnBack.setOnClickListener(v -> requireActivity().onBackPressed());

        dots = new View[]{binding.dotNotify0, binding.dotNotify1, binding.dotNotify2};

        binding.vpNotify.setAdapter(new NotifyPageAdapter(this));
        //三页全部驻留：默认会回收离屏页，滑一圈回来亮度条位置就丢了（2 = 左右两侧各预加载两页）
        binding.vpNotify.setOffscreenPageLimit(2);

        pageChangeCallback = new ViewPager2.OnPageChangeCallback() {
            @Override
            public void onPageSelected(int position) {
                applyPage(position);
            }
        };
        binding.vpNotify.registerOnPageChangeCallback(pageChangeCallback);

        //首屏：setData 之后不会立刻回调 onPageSelected，这里手动应用一次
        applyPage(binding.vpNotify.getCurrentItem());

        //...
    }

    /** 切页只动头部与页码，页内容各自是独立布局 */
    private void applyPage(int position) {
        if (position < 0 || position >= PAGE_TITLES.length) {
            return;
        }
        binding.tvNotifyTitle.setText(PAGE_TITLES[position]);
        binding.ivNotifyIcon.setImageResource(PAGE_ICONS[position]);

        for (int i = 0; i < dots.length; i++) {
            boolean active = i == position;
            ViewGroup.LayoutParams lp = dots[i].getLayoutParams();
            lp.width = active ? DOT_ACTIVE_WIDTH : DOT_WIDTH;
            dots[i].setBackgroundResource(active
                    ? R.drawable.bg_notify_dot_active : R.drawable.bg_notify_dot);
        }
    }

    /**
     * 页内卡片点击：page 是页序，viewId 是卡片 id。
     * 分支都留空 —— 跳转目标（WiFi 开关页、显示设置、活动模式、传感器、设备连接、音乐、
     * 固件升级、训练详情）由业务决定接哪个页面。
     */
    @Override
    public void onNotifyItemClick(int page, int viewId) {
        if (viewId == R.id.card_wifi) {
            //WiFi 卡：业务待接
        } else if (viewId == R.id.tile_display) {
            //显示设置：业务待接
        } else if (viewId == R.id.tile_compass) {
            //指南针：业务待接
        } else if (viewId == R.id.card_activity) {
            //活动模式：业务待接
        } else if (viewId == R.id.card_route) {
            //路线：业务待接
        } else if (viewId == R.id.card_sensor) {
            //传感器：业务待接
        } else if (viewId == R.id.tile_bluetooth) {
            //蓝牙块：业务待接
        } else if (viewId == R.id.card_device) {
            //设备连接：业务待接
        } else if (viewId == R.id.card_music) {
            //音乐：业务待接
        } else if (viewId == R.id.card_firmware) {
            //固件升级：业务待接
        } else if (viewId == R.id.card_training) {
            //训练详情：业务待接
        }
    }

    @Override
    public void onDestroyView() {
        if (pageChangeCallback != null && binding != null) {
            binding.vpNotify.unregisterOnPageChangeCallback(pageChangeCallback);
            pageChangeCallback = null;
        }
        binding = null;
        dots = null;
        super.onDestroyView();
    }

}
