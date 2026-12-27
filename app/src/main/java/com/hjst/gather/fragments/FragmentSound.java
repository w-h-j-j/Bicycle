package com.hjst.gather.fragments;

import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CompoundButton;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.databinding.DataBindingUtil;
import androidx.fragment.app.Fragment;

import com.hjst.gather.R;
import com.hjst.gather.databinding.FragmentSoundBinding;

/**
 * 声音页（系统设置 → 系统 → 声音）：总开关 + 13 个场景的提示音选择行。
 *
 * <p>只管界面：进页面回填开关初值、点声音行切开关、每行点击弹出贴底的提示音选择弹窗
 * （{@link SoundPickSheet}，标题=场景名、默认档副文案=该场景默认音频）。
 * 每行小字「默认 · xxx.wav」按截图写死在布局里，接上音频选择后由业务回填。
 * 开关落库、音频扫描、试听与下发到固件都属业务，分支留空。
 */
public class FragmentSound extends Fragment implements View.OnClickListener,
        CompoundButton.OnCheckedChangeListener {

    private static final String TAG = "FragmentSound";

    /** 截图中进页面时声音是开启的，后续改为从持久化读取 */
    private static final boolean SOUND_DEFAULT = true;

    private FragmentSoundBinding binding;
    /**
     * 代码回填开关状态时置为 true：CheckBox.setChecked 会同步回调
     * {@link CompoundButton.OnCheckedChangeListener}，不加这道闸门会在初始化时误触发一次「用户切换」。
     */
    private boolean suppressSwitchCallback;
    /** 当前显示的提示音选择弹窗：同一时刻只允许一个，退出页面时要跟着收掉免得漏窗 */
    private SoundPickSheet pickSheet;

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        binding = DataBindingUtil.inflate(inflater, R.layout.fragment_sound, container, false);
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

        //声音     开关本身不可点，点整行切换
        binding.rowSoundSwitch.setOnClickListener(this);
        binding.swSound.setOnCheckedChangeListener(this);
        suppressSwitchCallback = true;
        binding.swSound.setChecked(SOUND_DEFAULT);
        suppressSwitchCallback = false;

        //以下每行进入各自的提示音选择页
        binding.rowKey.setOnClickListener(this);
        binding.rowBack.setOnClickListener(this);
        binding.rowStartRide.setOnClickListener(this);
        binding.rowContinueRide.setOnClickListener(this);
        binding.rowSaveRecord.setOnClickListener(this);
        binding.rowSpeedAlert.setOnClickListener(this);
        binding.rowCadenceAlert.setOnClickListener(this);
        binding.rowHrAlert.setOnClickListener(this);
        binding.rowPowerAlert.setOnClickListener(this);
        binding.rowFuelAlert.setOnClickListener(this);
        binding.rowTurnAlert.setOnClickListener(this);
        binding.rowRearAlert.setOnClickListener(this);
        binding.rowDangerCleared.setOnClickListener(this);

        //...
    }

    @Override
    public void onClick(View v) {
        if (v == binding.rowSoundSwitch){
            //只切换开关状态，静音策略待补
            binding.swSound.toggle();
        } else if (v == binding.rowKey){
            //按键
            showPickSheet("按键", "2A_Key_Confirm.wav");
        } else if (v == binding.rowBack){
            //返回
            showPickSheet("返回", "2B_Key_Back.wav");
        } else if (v == binding.rowStartRide){
            //开始骑行
            showPickSheet("开始骑行", "4_Start_Riding.wav");
        } else if (v == binding.rowContinueRide){
            //继续骑行（与开始骑行共用同一个默认音频，照截图）
            showPickSheet("继续骑行", "4_Start_Riding.wav");
        } else if (v == binding.rowSaveRecord){
            //保存记录
            showPickSheet("保存记录", "5_Save_Riding.wav");
        } else if (v == binding.rowSpeedAlert){
            //速度提醒
            showPickSheet("速度提醒", "3_Notification.wav");
        } else if (v == binding.rowCadenceAlert){
            //踏频提醒
            showPickSheet("踏频提醒", "3_Notification.wav");
        } else if (v == binding.rowHrAlert){
            //心率提醒
            showPickSheet("心率提醒", "3_Notification.wav");
        } else if (v == binding.rowPowerAlert){
            //功率提醒
            showPickSheet("功率提醒", "3_Notification.wav");
        } else if (v == binding.rowFuelAlert){
            //补给提醒
            showPickSheet("补给提醒", "3_Notification.wav");
        } else if (v == binding.rowTurnAlert){
            //转弯提醒
            showPickSheet("转弯提醒", "3_Notification.wav");
        } else if (v == binding.rowRearAlert){
            //后后来车（标题照截图）
            showPickSheet("后后来车", "1_Danger_Warning.wav");
        } else if (v == binding.rowDangerCleared){
            //危险解除
            showPickSheet("危险解除", "6_Danger_Cleared.wav");
        }
    }

    /** 提示音选择弹窗：贴底通栏、从下沿滑入，只画界面，选中结果仅靠回调报出去 */
    private void showPickSheet(String title, String defaultFile) {
        //先收掉上一个，避免连点两行叠出两层弹窗
        dismissPickSheet();

        pickSheet = new SoundPickSheet(requireContext(), title, defaultFile);
        pickSheet.setOnPickListener(option -> {
            //选中档落库 + 回填行内小字：业务待接
        });
        pickSheet.show();
    }

    private void dismissPickSheet() {
        if (pickSheet != null) {
            //不等滑出动画，直接关：这里可能是连点两行换弹窗，也可能是退出页面，
            //留个动画尾巴反而会造成两层弹窗叠在一起闪一下
            pickSheet.dismissImmediate();
            pickSheet = null;
        }
    }

    /** 开关状态由整行点击驱动，这里只留落库分支 */
    @Override
    public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
        if (suppressSwitchCallback) return;

        //声音总开关：业务待接
    }

    @Override
    public void onDestroyView() {
        dismissPickSheet();
        binding = null;
        super.onDestroyView();
    }

}
