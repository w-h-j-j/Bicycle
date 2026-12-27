package com.hjst.gather.fragments;

import android.content.SharedPreferences;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CompoundButton;
import android.widget.SeekBar;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.databinding.DataBindingUtil;
import androidx.fragment.app.Fragment;

import com.hjst.gather.BuildConfig;
import com.hjst.gather.R;
import com.hjst.gather.databinding.FragmentSettingsBinding;

public class SettingsFragment extends Fragment implements View.OnClickListener,
        CompoundButton.OnCheckedChangeListener {

    private static final String TAG = "SettingsFragment";


    /** 亮度限幅：0% 会让屏幕黑到看不见，按 1% 兜底 */
    private static final int BRIGHTNESS_MIN = 1;
    private static final int BRIGHTNESS_MAX = 100;
    /** 截图中默认亮度百分比 */
    private static final int BRIGHTNESS_DEFAULT = 8;

    private FragmentSettingsBinding binding;
    private SharedPreferences prefs;
    /**
     * 代码回填开关状态时置为 true：CheckBox.setChecked 会同步回调
     * {@link CompoundButton.OnCheckedChangeListener}，不加这道闸门会在初始化时误触发一次「用户切换」。
     */
    private boolean suppressSwitchCallback;

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        binding = DataBindingUtil.inflate(inflater, R.layout.fragment_settings, container, false);
        return binding.getRoot();
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);

        initView();
    }

    private void initView() {

        //底部按钮栏：返回键
        binding.btnBack.setOnClickListener(this);

        //开关初始态：回填期间压住监听，避免被当成一次用户切换
        suppressSwitchCallback = true;
        binding.swAutoBacklight.setChecked(true);
        binding.swTimeFormat.setChecked(true);
        suppressSwitchCallback = false;

        //自动背光调整     不允许点击开关，点击开关无作用，之点击binding.rowAutoBacklight有效
        binding.rowAutoBacklight.setOnClickListener(this);
        binding.swAutoBacklight.setOnCheckedChangeListener(this);

        //亮度条：拖动过程中刷新右侧百分比
        binding.sbBrightness.setMax(BRIGHTNESS_MAX);
        binding.sbBrightness.setProgress(BRIGHTNESS_DEFAULT);
        binding.sbBrightness.setOnSeekBarChangeListener(seekBarChangeListener);

        //休眠
        binding.rowSleep.setOnClickListener(this);
        binding.tvSleepValue.setText("5分钟");

        //壁纸
        binding.rowWallpaper.setOnClickListener(this);
        binding.tvWallpaperValue.setText("默认壁纸");

        //颜色模式
        binding.rowColorMode.setOnClickListener(this);
        binding.tvColorModeValue.setText("白天");

        //距离和速度
        binding.rowUnitDistance.setOnClickListener(this);
        binding.tvUnitDistanceValue.setText("公制 (km / km/h)");

        //温度
        binding.rowUnitTemp.setOnClickListener(this);
        binding.tvUnitTempValue.setText("摄氏度 (°C)");

        //体重
        binding.rowUnitWeight.setOnClickListener(this);
        binding.tvUnitWeightValue.setText("千克 (kg)");

        //时间格式     开关本身不可点，点整行切换（开启=24小时制，关闭=12小时制）
        binding.rowTimeFormat.setOnClickListener(this);
        binding.swTimeFormat.setOnCheckedChangeListener(this);
        binding.tvTimeFormatValue.setText("24 小时制");

        //海拔校准     未校准过给占位，校准后回填海拔值
        binding.rowAltitude.setOnClickListener(this);
        binding.tvAltitudeValue.setText("--");

        //指南针安装方向
        binding.rowCompassMount.setOnClickListener(this);
        binding.tvCompassMountValue.setText("竖屏正装（默认）");

        //设备连接
        binding.rowDeviceConnect.setOnClickListener(this);
        binding.tvDeviceConnectValue.setText("开启");

        //声音
        binding.rowSound.setOnClickListener(this);
        binding.tvSoundValue.setText("开启");

        //语言
        binding.rowLanguage.setOnClickListener(this);
        binding.tvLanguageValue.setText("简体中文");

        //自动时区
        binding.rowTimeZone.setOnClickListener(this);
        binding.tvTimeZoneValue.setText("上海 +08:00");

        //软件更新     小字是固定说明文字，不随状态变，无需回填
        binding.rowSoftwareUpdate.setOnClickListener(this);

        //设备固件升级     小字同上，固定说明
        binding.rowFirmwareUpdate.setOnClickListener(this);

        //故障诊断日志
        binding.rowDiagLog.setOnClickListener(this);
        binding.tvDiagLogValue.setText("关闭");

        //关于     版本号取安装包，避免与截图写死脱节
        binding.rowAbout.setOnClickListener(this);
        binding.tvAboutValue.setText("v" + BuildConfig.VERSION_NAME);

        //恢复出厂设置     小字同上，固定说明
        binding.rowFactoryReset.setOnClickListener(this);

        //...
    }

    @Override
    public void onClick(View v) {
        if (v == binding.btnBack){
            //底部返回键：与物理返回同路，交回 Activity 处理（弹出回退栈/退出设置页）
            requireActivity().onBackPressed();
        } else if (v == binding.rowAutoBacklight){
            //只切换开关状态，背光策略逻辑待补
            binding.swAutoBacklight.toggle();
        } else if (v == binding.rowSleep){
            //休眠页
            requireActivity().getSupportFragmentManager().beginTransaction()
                    .replace(R.id.fragment_container, new FragmentSleep(), "FragmentSleep")
                    .addToBackStack(null)
                    .commit();
        } else if (v == binding.rowWallpaper){

        } else if (v == binding.rowColorMode){
            //颜色模式页：入回退栈，返回时先弹回设置页
            requireActivity().getSupportFragmentManager().beginTransaction()
                    .replace(R.id.fragment_container, new FragmentTheme(), "FragmentTheme")
                    .addToBackStack(null)
                    .commit();
        } else if (v == binding.rowUnitDistance){
            //距离和速度页：入回退栈，返回时先弹回设置页
            requireActivity().getSupportFragmentManager().beginTransaction()
                    .replace(R.id.fragment_container, new FragmentUnitDistance(), "FragmentUnitDistance")
                    .addToBackStack(null)
                    .commit();
        } else if (v == binding.rowUnitTemp){
            //温度页
            requireActivity().getSupportFragmentManager().beginTransaction()
                    .replace(R.id.fragment_container, new FragmentUnitTemp(), "FragmentUnitTemp")
                    .addToBackStack(null)
                    .commit();
        } else if (v == binding.rowUnitWeight){
            //体重页
            requireActivity().getSupportFragmentManager().beginTransaction()
                    .replace(R.id.fragment_container, new FragmentUnitWeight(), "FragmentUnitWeight")
                    .addToBackStack(null)
                    .commit();
        } else if (v == binding.rowTimeFormat){
            //只切换开关状态，时间格式与「24 小时制」文案联动待补
            binding.swTimeFormat.toggle();
        } else if (v == binding.rowAltitude){
            //海拔校准页
            requireActivity().getSupportFragmentManager().beginTransaction()
                    .replace(R.id.fragment_container, new FragmentAltitude(), "FragmentAltitude")
                    .addToBackStack(null)
                    .commit();
        } else if (v == binding.rowCompassMount){
            //指南针安装方向页
            requireActivity().getSupportFragmentManager().beginTransaction()
                    .replace(R.id.fragment_container, new FragmentCompassMount(), "FragmentCompassMount")
                    .addToBackStack(null)
                    .commit();
        } else if (v == binding.rowDeviceConnect){
            //设备连接页
            requireActivity().getSupportFragmentManager().beginTransaction()
                    .replace(R.id.fragment_container, new FragmentDeviceConnect(), "FragmentDeviceConnect")
                    .addToBackStack(null)
                    .commit();
        } else if (v == binding.rowSound){
            //声音页
            requireActivity().getSupportFragmentManager().beginTransaction()
                    .replace(R.id.fragment_container, new FragmentSound(), "FragmentSound")
                    .addToBackStack(null)
                    .commit();
        } else if (v == binding.rowLanguage){
            //选择语言页
            requireActivity().getSupportFragmentManager().beginTransaction()
                    .replace(R.id.fragment_container, new FragmentLanguage(), "FragmentLanguage")
                    .addToBackStack(null)
                    .commit();
        } else if (v == binding.rowTimeZone){

        } else if (v == binding.rowSoftwareUpdate){
            //软件更新页
            requireActivity().getSupportFragmentManager().beginTransaction()
                    .replace(R.id.fragment_container, new FragmentSoftwareUpdate(), "FragmentSoftwareUpdate")
                    .addToBackStack(null)
                    .commit();
        } else if (v == binding.rowFirmwareUpdate){
            //设备固件升级页暂无设计稿
        } else if (v == binding.rowDiagLog){
            //故障诊断日志页
            requireActivity().getSupportFragmentManager().beginTransaction()
                    .replace(R.id.fragment_container, new FragmentDiagLog(), "FragmentDiagLog")
                    .addToBackStack(null)
                    .commit();
        } else if (v == binding.rowAbout){
            //关于页
            requireActivity().getSupportFragmentManager().beginTransaction()
                    .replace(R.id.fragment_container, new FragmentAbout(), "FragmentAbout")
                    .addToBackStack(null)
                    .commit();
        } else if (v == binding.rowFactoryReset){
            //恢复出厂设置页
            requireActivity().getSupportFragmentManager().beginTransaction()
                    .replace(R.id.fragment_container, new FragmentFactoryReset(), "FragmentFactoryReset")
                    .addToBackStack(null)
                    .commit();
        }
    }

    /** 行尾开关状态回调：后续在此落库与下发，当前只留分支 */
    @Override
    public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
        if (suppressSwitchCallback) return;

        if (buttonView == binding.swAutoBacklight){
            //自动背光调整 开/关
        } else if (buttonView == binding.swTimeFormat){
            //时间格式 24/12 小时制
        }
    }

    private final SeekBar.OnSeekBarChangeListener seekBarChangeListener = new SeekBar.OnSeekBarChangeListener() {
        @Override
        public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
            if (seekBar == binding.sbBrightness){
                int brightness = Math.max(BRIGHTNESS_MIN, Math.min(BRIGHTNESS_MAX, progress));
                binding.tvBrightness.setText(brightness + "%");
            }
        }

        @Override
        public void onStartTrackingTouch(SeekBar seekBar) {

        }

        @Override
        public void onStopTrackingTouch(SeekBar seekBar) {

        }
    };

    @Override
    public void onDestroyView() {
        binding = null;
        super.onDestroyView();
    }

}
