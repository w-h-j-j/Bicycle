package com.hjst.gather.fragments;

import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CompoundButton;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.databinding.DataBindingUtil;
import androidx.fragment.app.Fragment;

import com.hjst.gather.R;
import com.hjst.gather.databinding.DialogSettingsConfirmBinding;
import com.hjst.gather.databinding.FragmentDeviceConnectBinding;

/**
 * 设备连接页（系统设置 → 系统 → 设备连接）：蓝牙开关 + 手机配对 + 蓝牙耳机。
 *
 * <p>只管界面：进页面回填开关初值、点蓝牙行弹「切换连接？」确认、确认后才切开关状态、点另外两行进入下一级。
 * 关闭方向才弹确认（开启没有破坏性），与截图行为一致。
 * 真正的蓝牙开关、配对码、耳机连接与耳机列表都属业务，分支留空。
 */
public class FragmentDeviceConnect extends Fragment implements View.OnClickListener,
        CompoundButton.OnCheckedChangeListener {

    private static final String TAG = "FragmentDeviceConnect";

    /** 截图中进页面时蓝牙是开启的，后续改为从持久化或系统状态读取 */
    private static final boolean BT_DEFAULT = true;

    private FragmentDeviceConnectBinding binding;
    /** 确认弹窗：页面退场时要主动释放，否则窗口泄漏 */
    private AlertDialog switchDialog;
    /**
     * 代码回填开关状态时置为 true：CheckBox.setChecked 会同步回调
     * {@link CompoundButton.OnCheckedChangeListener}，不加这道闸门会在初始化时误触发一次「用户切换」。
     */
    private boolean suppressSwitchCallback;

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        binding = DataBindingUtil.inflate(inflater, R.layout.fragment_device_connect, container, false);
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

        //蓝牙     开关本身不可点，点整行先弹确认再切
        binding.rowBluetooth.setOnClickListener(this);
        binding.swBluetooth.setOnCheckedChangeListener(this);
        setSwitchChecked(BT_DEFAULT);

        //手机配对
        binding.rowPairPhone.setOnClickListener(this);

        //蓝牙耳机
        binding.rowBtEarphone.setOnClickListener(this);

        //...
    }

    @Override
    public void onClick(View v) {
        if (v == binding.rowBluetooth){
            if (binding.swBluetooth.isChecked()){
                //开启 → 关闭：先确认
                showSwitchDialog();
            } else {
                //关闭 → 开启：直接切
                setSwitchChecked(true);
            }
        } else if (v == binding.rowPairPhone){
            //手机配对：业务待接（生成配对码）
        } else if (v == binding.rowBtEarphone){
            //蓝牙耳机：业务待接（进入耳机列表页）
        }
    }

    /** 开关状态由整行点击驱动，这里只留落库分支 */
    @Override
    public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
        if (suppressSwitchCallback) return;

        //蓝牙开关：业务待接
    }

    /** 切换连接确认弹窗：布局自带文案，这里只管装进透明背景的 AlertDialog */
    private void showSwitchDialog() {

        DialogSettingsConfirmBinding d = DialogSettingsConfirmBinding.inflate(LayoutInflater.from(requireContext()));

        d.btnCancel.setOnClickListener(view -> dismissSwitchDialog());
        d.btnConfirm.setOnClickListener(view -> {
            dismissSwitchDialog();
            //确认切换：界面先切到关闭，真正的关蓝牙属业务待接
            setSwitchChecked(false);
        });

        switchDialog = new AlertDialog.Builder(requireContext())
                .setView(d.getRoot())
                .create();
        if (switchDialog.getWindow() != null) {
            switchDialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        }
        switchDialog.show();
    }

    private void dismissSwitchDialog() {
        if (switchDialog != null) {
            switchDialog.dismiss();
            switchDialog = null;
        }
    }

    /** 代码切开关：setChecked 会同步回调监听，用闸门挡掉这次「伪用户操作」 */
    private void setSwitchChecked(boolean checked) {
        suppressSwitchCallback = true;
        binding.swBluetooth.setChecked(checked);
        suppressSwitchCallback = false;
    }

    @Override
    public void onDestroyView() {
        dismissSwitchDialog();
        binding = null;
        super.onDestroyView();
    }

}
