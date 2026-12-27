package com.hjst.gather.fragments;

import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CompoundButton;
import android.widget.ImageView;
import android.widget.RadioButton;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.core.widget.ImageViewCompat;
import androidx.databinding.DataBindingUtil;
import androidx.fragment.app.Fragment;

import com.hjst.gather.R;
import com.hjst.gather.databinding.FragmentCompassMountBinding;

/**
 * 指南针安装方向页（系统设置 → 传感器 → 指南针安装方向）：竖屏正装 / 横屏右侧朝上 / 倒置 / 横屏左侧朝上 四选一。
 *
 * <p>只管界面：进页面回填选中档位、点整行切选中、选中项标题变紫加粗、行尾姿态图标同步变紫（未选深灰）。
 * 姿态图标是 ImageView，跟标题一样不认 state_checked，所以颜色只能在代码里 tint。
 * 安装方向落库与指南针偏置补偿属业务，onCheckedChanged 的分支留空。
 */
public class FragmentCompassMount extends Fragment implements View.OnClickListener,
        CompoundButton.OnCheckedChangeListener {

    private static final String TAG = "FragmentCompassMount";

    /** 选项下标，与布局里从上到下的顺序一致 */
    private static final int OPT_PORTRAIT = 0;
    private static final int OPT_RIGHT_UP = 1;
    private static final int OPT_INVERTED = 2;
    private static final int OPT_LEFT_UP = 3;
    /** 截图中进页面时选中的是竖屏正装，后续改为从持久化读取 */
    private static final int OPT_DEFAULT = OPT_PORTRAIT;

    private FragmentCompassMountBinding binding;
    /** 四个选项按显示顺序存放，互斥、加粗、图标换色都靠它遍历 */
    private RadioButton[] options;
    /** 与 options 同序的标题列 */
    private TextView[] optionTexts;
    /** 与 options 同序的姿态图标列 */
    private ImageView[] optionIcons;
    /**
     * 代码回填选中态时置为 true：RadioButton.setChecked 会同步回调
     * {@link CompoundButton.OnCheckedChangeListener}，不加这道闸门会在初始化时误触发一次「用户选择」。
     */
    private boolean suppressCheckCallback;

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        binding = DataBindingUtil.inflate(inflater, R.layout.fragment_compass_mount, container, false);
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

        options = new RadioButton[]{
                binding.rbPortrait, binding.rbRightUp, binding.rbInverted, binding.rbLeftUp
        };
        optionTexts = new TextView[]{
                binding.tvPortraitTitle, binding.tvRightUpTitle, binding.tvInvertedTitle, binding.tvLeftUpTitle
        };
        optionIcons = new ImageView[]{
                binding.ivPortrait, binding.ivRightUp, binding.ivInverted, binding.ivLeftUp
        };

        //竖屏正装   圆点本身不可点，点整行才切选中
        binding.optPortrait.setOnClickListener(this);
        binding.rbPortrait.setOnCheckedChangeListener(this);

        //横屏 · 右侧朝上
        binding.optRightUp.setOnClickListener(this);
        binding.rbRightUp.setOnCheckedChangeListener(this);

        //倒置安装
        binding.optInverted.setOnClickListener(this);
        binding.rbInverted.setOnCheckedChangeListener(this);

        //横屏 · 左侧朝上
        binding.optLeftUp.setOnClickListener(this);
        binding.rbLeftUp.setOnCheckedChangeListener(this);

        //回填当前档位
        applyCheck(OPT_DEFAULT);

        //...
    }

    @Override
    public void onClick(View v) {
        if (v == binding.optPortrait){
            applyCheck(OPT_PORTRAIT);
        } else if (v == binding.optRightUp){
            applyCheck(OPT_RIGHT_UP);
        } else if (v == binding.optInverted){
            applyCheck(OPT_INVERTED);
        } else if (v == binding.optLeftUp){
            applyCheck(OPT_LEFT_UP);
        }
    }

    /** 单选互斥已由 applyCheck 统一处理，这里只留安装方向落库的分支 */
    @Override
    public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
        if (suppressCheckCallback) return;

        if (buttonView == binding.rbPortrait){
            //竖屏正装：业务待接
        } else if (buttonView == binding.rbRightUp){
            //横屏右侧朝上：业务待接
        } else if (buttonView == binding.rbInverted){
            //倒置安装：业务待接
        } else if (buttonView == binding.rbLeftUp){
            //横屏左侧朝上：业务待接
        }
    }

    /**
     * 切到第 index 个选项：圆点两态由 radio_sleep 跟随 checked 自动切，
     * 这里补上互斥（没走 RadioGroup，需手动清掉其它项）、选中项标题变紫加粗，
     * 并把选中档的姿态图标一起 tint 成紫色，其余还原成标题深灰。
     */
    private void applyCheck(int index) {
        suppressCheckCallback = true;
        int colorOn = ContextCompat.getColor(requireContext(), R.color.set_switch_on_track);
        int colorOff = ContextCompat.getColor(requireContext(), R.color.set_text_title);
        for (int i = 0; i < options.length; i++) {
            options[i].setChecked(i == index);
            optionTexts[i].setTextColor(i == index ? colorOn : colorOff);
            optionTexts[i].setTypeface(null, i == index ? Typeface.BOLD : Typeface.NORMAL);
            ImageViewCompat.setImageTintList(optionIcons[i],
                    ColorStateList.valueOf(i == index ? colorOn : colorOff));
        }
        suppressCheckCallback = false;
    }

    @Override
    public void onDestroyView() {
        binding = null;
        options = null;
        optionTexts = null;
        optionIcons = null;
        super.onDestroyView();
    }

}
