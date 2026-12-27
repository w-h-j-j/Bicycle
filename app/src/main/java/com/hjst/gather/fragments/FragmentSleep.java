package com.hjst.gather.fragments;

import android.graphics.Typeface;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CompoundButton;
import android.widget.RadioButton;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.databinding.DataBindingUtil;
import androidx.fragment.app.Fragment;

import com.hjst.gather.R;
import com.hjst.gather.databinding.FragmentSleepBinding;

/**
 * 休眠设置页（系统设置 → 休眠）：五个关机时间档位单选 + 一段规则说明。
 *
 * <p>圆点两态由 radio_sleep 状态图跟随 checked，选中项文字的变紫与加粗在代码里切
 * （TextView 不带 state_checked，ColorStateList 用不上）；档位落库与真正下发到休眠策略尚未接入。
 */
public class FragmentSleep extends Fragment implements View.OnClickListener,
        CompoundButton.OnCheckedChangeListener {

    private static final String TAG = "FragmentSleep";

    /** 选项下标，与布局里从上到下的顺序一致 */
    private static final int OPT_1_MIN = 0;
    private static final int OPT_5_MIN = 1;
    private static final int OPT_10_MIN = 2;
    private static final int OPT_15_MIN = 3;
    private static final int OPT_MANUAL = 4;
    /** 截图中进页面时选中的是 15 分钟，后续改为从 prefs 读取 */
    private static final int OPT_DEFAULT = OPT_15_MIN;

    private FragmentSleepBinding binding;
    /** 五个选项按显示顺序存放，互斥和加粗都靠它遍历，免得每处写五遍 */
    private RadioButton[] options;
    /** 与 options 同序的文字列，选中项靠它改变色与加粗 */
    private TextView[] optionTexts;
    /**
     * 代码回填选中态时置为 true：RadioButton.setChecked 会同步回调
     * {@link CompoundButton.OnCheckedChangeListener}，不加这道闸门会在初始化时误触发一次「用户选择」。
     */
    private boolean suppressCheckCallback;

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        binding = DataBindingUtil.inflate(inflater, R.layout.fragment_sleep, container, false);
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
                binding.rb1min, binding.rb5min, binding.rb10min, binding.rb15min, binding.rbManual
        };
        optionTexts = new TextView[]{
                binding.tv1min, binding.tv5min, binding.tv10min, binding.tv15min, binding.tvManual
        };

        //1 分钟     圆点本身不可点，点整行才切选中
        binding.opt1min.setOnClickListener(this);
        binding.rb1min.setOnCheckedChangeListener(this);

        //5 分钟
        binding.opt5min.setOnClickListener(this);
        binding.rb5min.setOnCheckedChangeListener(this);

        //10 分钟
        binding.opt10min.setOnClickListener(this);
        binding.rb10min.setOnCheckedChangeListener(this);

        //15 分钟
        binding.opt15min.setOnClickListener(this);
        binding.rb15min.setOnCheckedChangeListener(this);

        //手动     唯一带副文案的选项，选中即不自动关机
        binding.optManual.setOnClickListener(this);
        binding.rbManual.setOnCheckedChangeListener(this);

        //回填当前档位
        applyCheck(OPT_DEFAULT);

        //...
    }

    @Override
    public void onClick(View v) {
        if (v == binding.opt1min){
            applyCheck(OPT_1_MIN);
        } else if (v == binding.opt5min){
            applyCheck(OPT_5_MIN);
        } else if (v == binding.opt10min){
            applyCheck(OPT_10_MIN);
        } else if (v == binding.opt15min){
            applyCheck(OPT_15_MIN);
        } else if (v == binding.optManual){
            applyCheck(OPT_MANUAL);
        }
    }

    /** 单选互斥已由 applyCheck 统一处理，这里只留落库与下发分支 */
    @Override
    public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
        if (suppressCheckCallback) return;

        if (buttonView == binding.rbManual){
            //手动：关闭闲置自动关机
        } else {
            //其余四档：按分钟数设置闲置自动关机
        }
    }

    /**
     * 切到第 index 个选项：圆点两态由 radio_sleep 跟随 checked 自动切，
     * 这里补上互斥（没走 RadioGroup，需手动清掉其它项）与选中项文字的变紫加粗。
     */
    private void applyCheck(int index) {
        suppressCheckCallback = true;
        int colorOn = ContextCompat.getColor(requireContext(), R.color.set_switch_on_track);
        int colorOff = ContextCompat.getColor(requireContext(), R.color.set_text_title);
        for (int i = 0; i < options.length; i++) {
            options[i].setChecked(i == index);
            optionTexts[i].setTextColor(i == index ? colorOn : colorOff);
            optionTexts[i].setTypeface(null, i == index ? Typeface.BOLD : Typeface.NORMAL);
        }
        suppressCheckCallback = false;
    }

    @Override
    public void onDestroyView() {
        binding = null;
        options = null;
        optionTexts = null;
        super.onDestroyView();
    }

}
