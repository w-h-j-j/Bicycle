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
import com.hjst.gather.databinding.FragmentThemeBinding;

/**
 * 颜色模式页（系统设置 → 颜色模式）：自动 / 白天 / 晚上 三档单选 + 时间切换说明。
 *
 * <p>本类只管界面：进页面回填选中档位、点整行切选中、选中项圆点与标题样式联动。
 * 单选圆点与说明卡片复用休眠页那套资源（radio_sleep 状态图 + Sleep* 系列 style），两页外观保持一致。
 * 日出日落时间、当前模式、下次切换时间以及真正切换应用主题都属业务，界面上先按截图摆静态占位。
 */
public class FragmentTheme extends Fragment implements View.OnClickListener,
        CompoundButton.OnCheckedChangeListener {

    private static final String TAG = "FragmentTheme";

    /** 选项下标，与布局里从上到下的顺序一致 */
    private static final int OPT_AUTO = 0;
    private static final int OPT_DAY = 1;
    private static final int OPT_NIGHT = 2;
    /** 截图中进页面时选中的是「自动」，后续改为从 prefs 读取 */
    private static final int OPT_DEFAULT = OPT_AUTO;

    /** 「自动」档副文案两态：选中时给出当前模式与下次切换，未选中时只留说明与日出日落占位 */
    private static final String SUB_AUTO_ON = "☀️ 当前白天模式 | 下次切换：今天 18:00 日落后切换夜间";
    private static final String SUB_AUTO_OFF = "根据日出日落自动切换 ☀️ --:-- 🌙 --:--";

    private FragmentThemeBinding binding;
    /** 三个选项按显示顺序存放，互斥与选中态样式都靠它遍历 */
    private RadioButton[] options;
    /** 与 options 同序的标题文字，选中项靠它改变色与加粗 */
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
        binding = DataBindingUtil.inflate(inflater, R.layout.fragment_theme, container, false);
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
                binding.rbAuto, binding.rbDay, binding.rbNight
        };
        optionTexts = new TextView[]{
                binding.tvAutoTitle, binding.tvDayTitle, binding.tvNightTitle
        };

        //自动 (日出日落)     圆点本身不可点，点整行才切选中
        binding.optAuto.setOnClickListener(this);
        binding.rbAuto.setOnCheckedChangeListener(this);

        //白天 (日间模式)
        binding.optDay.setOnClickListener(this);
        binding.rbDay.setOnCheckedChangeListener(this);

        //晚上 (夜间模式)
        binding.optNight.setOnClickListener(this);
        binding.rbNight.setOnCheckedChangeListener(this);

        //回填当前档位
        applyCheck(OPT_DEFAULT);

        //...
    }

    @Override
    public void onClick(View v) {
        if (v == binding.optAuto){
            applyCheck(OPT_AUTO);
        } else if (v == binding.optDay){
            applyCheck(OPT_DAY);
        } else if (v == binding.optNight){
            applyCheck(OPT_NIGHT);
        }
    }

    /** 单选互斥已由 applyCheck 统一处理，这里只留「真正切换主题」的落库分支 */
    @Override
    public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
        if (suppressCheckCallback) return;

        if (buttonView == binding.rbAuto){
            //自动：按日出日落切换主题，业务待接
        } else if (buttonView == binding.rbDay){
            //白天：固定亮色，业务待接
        } else if (buttonView == binding.rbNight){
            //晚上：固定深色，业务待接
        }
    }

    /**
     * 切到第 index 个选项：圆点两态由 radio_sleep 跟随 checked 自动切，
     * 这里补上互斥（没走 RadioGroup，需手动清掉其它项）、选中项标题变紫加粗，
     * 以及「自动」档副文案的两态改写。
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
        binding.tvAutoSub.setText(index == OPT_AUTO ? SUB_AUTO_ON : SUB_AUTO_OFF);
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
