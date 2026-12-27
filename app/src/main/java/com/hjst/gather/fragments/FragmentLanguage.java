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
import com.hjst.gather.databinding.FragmentLanguageBinding;

/**
 * 选择语言页（系统设置 → 系统 → 语言）：12 种语言单选。
 *
 * <p>只管界面：进页面回填选中档位、点整行切选中、选中项标题变紫加粗、圆点走 radio_sleep 两态。
 * 档位比其它页多，互斥与着色统一按数组下标遍历，点击用行数组查下标，避免 12 段 if-else。
 * 语言落库、界面文案刷新与 locale 切换属业务。
 */
public class FragmentLanguage extends Fragment implements View.OnClickListener,
        CompoundButton.OnCheckedChangeListener {

    private static final String TAG = "FragmentLanguage";

    /** 选项下标，与布局里从上到下的顺序一致（0=English … 10=简体中文、11=繁體中文） */
    private static final int OPT_ZH_CN = 10;
    /** 截图中进页面时选中的是简体中文，后续改为从持久化读取 */
    private static final int OPT_DEFAULT = OPT_ZH_CN;

    private FragmentLanguageBinding binding;
    /** 十二个选项按显示顺序存放，互斥和加粗都靠它遍历 */
    private RadioButton[] options;
    /** 与 options 同序的标题列，选中项靠它改变色与加粗 */
    private TextView[] optionTexts;
    /** 与 options 同序的整行容器，点击时按下标定位 */
    private View[] rows;
    /**
     * 代码回填选中态时置为 true：RadioButton.setChecked 会同步回调
     * {@link CompoundButton.OnCheckedChangeListener}，不加这道闸门会在初始化时误触发一次「用户选择」。
     */
    private boolean suppressCheckCallback;

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        binding = DataBindingUtil.inflate(inflater, R.layout.fragment_language, container, false);
        return binding.getRoot();
    }

    @Override
    public void onHiddenChanged(boolean hidden) {
        super.onHiddenChanged(hidden);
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
                binding.rbEn, binding.rbDe, binding.rbEs, binding.rbFr, binding.rbIt, binding.rbJa,
                binding.rbKo, binding.rbNl, binding.rbPl, binding.rbPt, binding.rbZhCn, binding.rbZhTw
        };
        optionTexts = new TextView[]{
                binding.tvEnTitle, binding.tvDeTitle, binding.tvEsTitle, binding.tvFrTitle, binding.tvItTitle, binding.tvJaTitle,
                binding.tvKoTitle, binding.tvNlTitle, binding.tvPlTitle, binding.tvPtTitle, binding.tvZhCnTitle, binding.tvZhTwTitle
        };
        rows = new View[]{
                binding.optEn, binding.optDe, binding.optEs, binding.optFr, binding.optIt, binding.optJa,
                binding.optKo, binding.optNl, binding.optPl, binding.optPt, binding.optZhCn, binding.optZhTw
        };

        //圆点本身不可点，点整行才切选中
        for (int i = 0; i < rows.length; i++) {
            rows[i].setOnClickListener(this);
            options[i].setOnCheckedChangeListener(this);
        }

        //回填当前档位
        applyCheck(OPT_DEFAULT);

        //...
    }

    @Override
    public void onClick(View v) {
        for (int i = 0; i < rows.length; i++) {
            if (v == rows[i]){
                applyCheck(i);
                return;
            }
        }
    }

    /** 单选互斥已由 applyCheck 统一处理，这里只留语言落库的分支 */
    @Override
    public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
        if (suppressCheckCallback || !isChecked) return;

        //语言切换：业务待接（buttonView 即被选中的档位）
    }

    /**
     * 切到第 index 个选项：圆点两态由 radio_sleep 跟随 checked 自动切，
     * 这里补上互斥（没走 RadioGroup，需手动清掉其它项）与选中项标题变紫加粗。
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
        rows = null;
        super.onDestroyView();
    }

}
