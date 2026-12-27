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
import com.hjst.gather.databinding.FragmentUnitDistanceBinding;

/**
 * 距离和速度页（系统设置 → 单位 → 距离和速度）：公制 / 英制 二选一 + 单位说明。
 *
 * <p>只管界面：进页面回填选中档位、点整行切选中、选中项变紫加粗、说明卡片「当前设置」跟随刷新。
 * 单位落库与全局显示换算属业务，onCheckedChanged 的分支留空。
 */
public class FragmentUnitDistance extends Fragment implements View.OnClickListener,
        CompoundButton.OnCheckedChangeListener {

    private static final String TAG = "FragmentUnitDistance";

    /** 选项下标，与布局里从上到下的顺序一致 */
    private static final int OPT_METRIC = 0;
    private static final int OPT_IMPERIAL = 1;
    /** 截图中进页面时选中的是公制，后续改为从持久化读取 */
    private static final int OPT_DEFAULT = OPT_METRIC;

    /** 说明卡片末行随选中项改写 */
    private static final String VALUE_METRIC = "· 当前设置：公制 (km / km/h)";
    private static final String VALUE_IMPERIAL = "· 当前设置：英制 (mi / mph)";

    private FragmentUnitDistanceBinding binding;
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
        binding = DataBindingUtil.inflate(inflater, R.layout.fragment_unit_distance, container, false);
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
                binding.rbMetric, binding.rbImperial
        };
        optionTexts = new TextView[]{
                binding.tvMetricTitle, binding.tvImperialTitle
        };

        //公制     圆点本身不可点，点整行才切选中
        binding.optMetric.setOnClickListener(this);
        binding.rbMetric.setOnCheckedChangeListener(this);

        //英制
        binding.optImperial.setOnClickListener(this);
        binding.rbImperial.setOnCheckedChangeListener(this);

        //回填当前档位
        applyCheck(OPT_DEFAULT);

        //...
    }

    @Override
    public void onClick(View v) {
        if (v == binding.optMetric){
            applyCheck(OPT_METRIC);
        } else if (v == binding.optImperial){
            applyCheck(OPT_IMPERIAL);
        }
    }

    /** 单选互斥已由 applyCheck 统一处理，这里只留单位落库的分支 */
    @Override
    public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
        if (suppressCheckCallback) return;

        if (buttonView == binding.rbMetric){
            //公制：业务待接
        } else if (buttonView == binding.rbImperial){
            //英制：业务待接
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
        binding.tvUnitValue.setText(index == OPT_METRIC ? VALUE_METRIC : VALUE_IMPERIAL);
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
