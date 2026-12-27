package com.hjst.gather.fragments;

import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.databinding.DataBindingUtil;
import androidx.fragment.app.Fragment;

import com.hjst.gather.R;
import com.hjst.gather.databinding.FragmentFactoryResetBinding;

/**
 * 恢复出厂设置页（系统设置 → 系统 → 恢复出厂设置）：警示卡 + 九项清除清单 + 底部红色大按钮。
 *
 * <p>只管界面：清单每行都注册了点击（业务可单项清除），底部按钮才是整机恢复。
 * 九行只是「会清掉什么」的说明，行内不放开关，所以这里没有选中态。
 * 真正执行前必须二次确认（可复用设备连接页那套确认弹窗），确认后清数据、重启应用属业务，
 * 当前一律留空分支。
 */
public class FragmentFactoryReset extends Fragment implements View.OnClickListener {

    private static final String TAG = "FragmentFactoryReset";

    private FragmentFactoryResetBinding binding;

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        binding = DataBindingUtil.inflate(inflater, R.layout.fragment_factory_reset, container, false);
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

        //清单九行：逐行注册，业务可只接其中几项
        binding.rowResetRides.setOnClickListener(this);
        binding.rowResetMap.setOnClickListener(this);
        binding.rowResetWifi.setOnClickListener(this);
        binding.rowResetSensor.setOnClickListener(this);
        binding.rowResetActivity.setOnClickListener(this);
        binding.rowResetProfile.setOnClickListener(this);
        binding.rowResetRoutes.setOnClickListener(this);
        binding.rowResetApps.setOnClickListener(this);
        binding.rowResetSystem.setOnClickListener(this);

        //整机恢复
        binding.btnFactoryReset.setOnClickListener(this);
    }

    @Override
    public void onClick(View v) {
        if (v == binding.rowResetRides){
            //删除所有历史骑行记录：业务待接
        } else if (v == binding.rowResetMap){
            //删除已下载的离线地图：业务待接
        } else if (v == binding.rowResetWifi){
            //清除WiFi连接缓存：业务待接
        } else if (v == binding.rowResetSensor){
            //清除传感器配对缓存：业务待接
        } else if (v == binding.rowResetActivity){
            //删除自定义活动模式，预设模式恢复默认：业务待接
        } else if (v == binding.rowResetProfile){
            //「我的资料」恢复到默认值：业务待接
        } else if (v == binding.rowResetRoutes){
            //删除所有收藏路线：业务待接
        } else if (v == binding.rowResetApps){
            //删除所有用户安装的应用：业务待接
        } else if (v == binding.rowResetSystem){
            //系统设置恢复默认值（时区除外）：业务待接
        } else if (v == binding.btnFactoryReset){
            //整机恢复出厂：先弹二次确认，确认后清数据并重启应用，业务待接
        }
    }

    @Override
    public void onDestroyView() {
        binding = null;
        super.onDestroyView();
    }

}
