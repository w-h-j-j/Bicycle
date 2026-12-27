package com.hjst.gather.fragments;

import android.content.res.ColorStateList;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CompoundButton;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.databinding.DataBindingUtil;
import androidx.fragment.app.Fragment;

import com.hjst.gather.R;
import com.hjst.gather.databinding.FragmentDiagLogBinding;

/**
 * 故障诊断日志页（系统设置 → 系统 → 故障诊断日志）：采集开关卡 + 采集状态卡。
 *
 * <p>只管界面：开关整行可点（胶囊本身不可点，与设置页同一套做法），状态卡的图标与标题跟着开关走。
 * 设计稿只画了关闭态「已关闭采集」，开启态文案按语义补为「正在采集」（图标换成对勾圆环、着色用主紫），
 * 业务接上后若文案不同，改 {@link #applyCollected(boolean)} 里的两行即可。
 * 文件数、占用容量、日志目录三行是业务回填点，当前放的是设计稿里的占位数值。
 * 开关落库、写日志、导出到电脑、清空目录都属业务，按钮点击只留分支。
 */
public class FragmentDiagLog extends Fragment implements View.OnClickListener,
        CompoundButton.OnCheckedChangeListener {

    private static final String TAG = "FragmentDiagLog";

    private FragmentDiagLogBinding binding;
    /**
     * 代码回填开关态时置为 true：setChecked 会同步回调 OnCheckedChangeListener，
     * 不加这道闸门会在初始化时误报一次「用户改开关」。
     */
    private boolean suppressCheckCallback;

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        binding = DataBindingUtil.inflate(inflater, R.layout.fragment_diag_log, container, false);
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

        //采集开关：点整行切换，胶囊自身不响应点击
        binding.rowDiagSwitch.setOnClickListener(this);
        binding.swDiag.setOnCheckedChangeListener(this);

        //导出日志 / 清空日志
        binding.btnExportLog.setOnClickListener(this);
        binding.btnClearLog.setOnClickListener(this);

        //按当前开关态刷一次状态卡（默认关闭，与设计稿一致）
        applyCollected(binding.swDiag.isChecked());
    }

    @Override
    public void onClick(View v) {
        if (v == binding.rowDiagSwitch){
            //只切换开关状态，采集策略由 onCheckedChanged 里联动
            binding.swDiag.toggle();
        } else if (v == binding.btnExportLog){
            //把 /sdcard/logs 导出到可被电脑读取的位置：业务待接
        } else if (v == binding.btnClearLog){
            //清空日志目录（需二次确认）：业务待接
        }
    }

    @Override
    public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
        if (suppressCheckCallback) return;

        if (buttonView == binding.swDiag){
            applyCollected(isChecked);
            //开关状态落库、启停日志线程：业务待接
        }
    }

    /**
     * 状态卡标题与图标跟随开关：关闭 = ⓘ 灰「已关闭采集」，开启 = 对勾圆环 紫「正在采集」。
     * 也是业务回填入口：读库拿到上次的开关值后调它，页面就按该值刷胶囊与状态卡（不会回调监听）。
     */
    public void applyCollected(boolean collected) {
        if (binding == null) return;

        suppressCheckCallback = true;
        binding.swDiag.setChecked(collected);
        suppressCheckCallback = false;

        //不用 ic_check_circle：它把蓝底白勾写死在 fillColor 里，tint 会把整张刷成实心圆
        binding.ivDiagStateIcon.setImageResource(collected
                ? R.drawable.ic_collecting : R.drawable.ic_info_outline);
        binding.ivDiagStateIcon.setImageTintList(ColorStateList.valueOf(ContextCompat.getColor(
                requireContext(),
                collected ? R.color.set_switch_on_track : R.color.set_text_title)));
        binding.tvDiagState.setText(collected ? "正在采集" : "已关闭采集");
    }

    @Override
    public void onDestroyView() {
        binding = null;
        super.onDestroyView();
    }

}
