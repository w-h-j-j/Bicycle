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
import com.hjst.gather.databinding.FragmentUnitTempBinding;

/**
 * 温度页（系统设置 → 单位 → 温度）：摄氏度 / 华氏度 二选一 + 单位说明。
 *
 * <p>只管界面：进页面回填选中档位、点整行切选中、选中项变紫加粗、说明卡片「当前设置」跟随刷新。
 * 单位落库与全局温度换算属业务，onCheckedChanged 的分支留空。
 */
public class FragmentUnitTemp extends Fragment implements View.OnClickListener,
        CompoundButton.OnCheckedChangeListener {

    private static final String TAG = "FragmentUnitTemp";

    /** 选项下标，与布局里从上到下的顺序一致 */
    private static final int OPT_CELSIUS = 0;
    private static final int OPT_FAHRENHEIT = 1;
    /** 截图中进页面时选中的是摄氏度，后续改为从持久化读取 */
    private static final int OPT_DEFAULT = OPT_CELSIUS;

    /** 说明卡片末行随选中项改写 */
    private static final String VALUE_CELSIUS = "· 当前设置：摄氏度 (°C)";
    private static final String VALUE_FAHRENHEIT = "· 当前设置：华氏度 (°F)";

    private FragmentUnitTempBinding binding;
    /** 两个选项按显示顺序存放，互斥和加粗都靠它遍历 */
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
        binding = DataBindingUtil.inflate(inflater, R.layout.fragment_unit_temp, container, false);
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
                binding.rbCelsius, binding.rbFahrenheit
        };
        optionTexts = new TextView[]{
                binding.tvCelsiusTitle, binding.tvFahrenheitTitle
        };

        //摄氏度     圆点本身不可点，点整行才切选中
        binding.optCelsius.setOnClickListener(this);
        binding.rbCelsius.setOnCheckedChangeListener(this);

        //华氏度
        binding.optFahrenheit.setOnClickListener(this);
        binding.rbFahrenheit.setOnCheckedChangeListener(this);

        //回填当前档位
        applyCheck(OPT_DEFAULT);

        //...
    }

    @Override
    public void onClick(View v) {
        if (v == binding.optCelsius){
            applyCheck(OPT_CELSIUS);
        } else if (v == binding.optFahrenheit){
            applyCheck(OPT_FAHRENHEIT);
        }
    }

    /** 单选互斥已由 applyCheck 统一处理，这里只留单位落库的分支 */
    @Override
    public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
        if (suppressCheckCallback) return;

        if (buttonView == binding.rbCelsius){
            //摄氏度：业务待接
        } else if (buttonView == binding.rbFahrenheit){
            //华氏度：业务待接
        }
    }

    /**
     * 切到第 index 个选项：圆点两态由 radio_sleep 跟随 checked 自动切，
     * 这里补上互斥（没走 RadioGroup，需手动清掉另一项）、选中项标题变紫加粗与「当前设置」行刷新。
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
        binding.tvUnitValue.setText(index == OPT_CELSIUS ? VALUE_CELSIUS : VALUE_FAHRENHEIT);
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
