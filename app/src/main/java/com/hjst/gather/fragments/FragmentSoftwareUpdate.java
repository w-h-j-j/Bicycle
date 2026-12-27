package com.hjst.gather.fragments;

import android.content.res.ColorStateList;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.databinding.DataBindingUtil;
import androidx.fragment.app.Fragment;

import com.hjst.gather.R;
import com.hjst.gather.databinding.FragmentSoftwareUpdateBinding;

/**
 * 软件更新页（系统设置 → 系统 → 软件更新）：当前版本卡 + 检查状态卡。
 *
 * <p>只管界面：状态卡的图标、标题、说明是一组，必须一起换（见 {@link #showState(int)}），
 * 否则会出现「图标是失败、文字还在提示点按钮」这种半截状态。
 * 设计稿给了「未检查」和「检查失败」两态，检查中 / 已是最新 / 发现新版本 这三态
 * 等业务拿到服务器返回后，按同一入口加常量与分支即可，布局不用改。
 * 连服务器、比对版本、下载刷写固件都属业务，按钮点击只留分支。
 */
public class FragmentSoftwareUpdate extends Fragment implements View.OnClickListener {

    private static final String TAG = "FragmentSoftwareUpdate";

    /** 状态区档位，与 showState() 入参一致 */
    public static final int STATE_IDLE = 0;
    public static final int STATE_FAILED = 1;

    private FragmentSoftwareUpdateBinding binding;
    /** 当前档位，仅用于业务重复调用 showState 时跳过一次无谓刷新 */
    private int state = STATE_IDLE;

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        binding = DataBindingUtil.inflate(inflater, R.layout.fragment_software_update, container, false);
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

        //检查更新：按钮自身可点，事件不冒泡到卡片
        binding.btnCheckUpdate.setOnClickListener(this);

        showState(STATE_IDLE);
    }

    /**
     * 切换状态区。图标本身是 24dp 矢量，颜色靠 tint：
     * 未检查用图标块同款深色，失败用暗橙（比红色轻，表示「可以再试」而非「出事了」）。
     */
    public void showState(int newState) {
        if (binding == null) return;
        if (state == newState && binding.tvStateTitle.length() > 0) return;
        state = newState;

        if (newState == STATE_FAILED) {
            binding.ivStateIcon.setImageResource(R.drawable.ic_cloud_off);
            binding.ivStateIcon.setImageTintList(ColorStateList.valueOf(
                    ContextCompat.getColor(requireContext(), R.color.set_state_warn)));
            binding.tvStateTitle.setText("检查失败");
            binding.tvStateDesc.setText("无法连接服务器，请检查网络");
        } else {
            binding.ivStateIcon.setImageResource(R.drawable.ic_download_box);
            binding.ivStateIcon.setImageTintList(ColorStateList.valueOf(
                    ContextCompat.getColor(requireContext(), R.color.set_icon_tint)));
            binding.tvStateTitle.setText("点击下方按钮检查更新");
            binding.tvStateDesc.setText("将连接服务器检查是否有新版本固件。");
        }
    }

    @Override
    public void onClick(View v) {
        if (v == binding.btnCheckUpdate){
            //连接服务器检查新版本固件：业务待接（拿到结果后调 showState 换状态区）
        }
    }

    @Override
    public void onDestroyView() {
        binding = null;
        super.onDestroyView();
    }

}
