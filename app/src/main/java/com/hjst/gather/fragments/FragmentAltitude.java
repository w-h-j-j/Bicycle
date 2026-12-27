package com.hjst.gather.fragments;

import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CompoundButton;
import android.widget.RadioButton;
import android.widget.SeekBar;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.databinding.DataBindingUtil;
import androidx.fragment.app.Fragment;

import com.hjst.gather.R;
import com.hjst.gather.databinding.DialogAltitudeInputBinding;
import com.hjst.gather.databinding.FragmentAltitudeBinding;

import java.util.Locale;

/**
 * 海拔校准页（系统设置 → 传感器 → 海拔校准）：自动 / 手动 二选一，每项带一个动作按钮。
 *
 * <p>只管界面：进页面回填选中档位、点整行切选中、按钮可用性跟着选中走
 * （选自动 → 「立即校准」亮、「输入海拔」灰；选手动 → 反过来）。
 * 圆环单选不像其它页那样把标题改紫加粗，选中只靠圆环表达，所以这里没有文字着色代码。
 * 「输入海拔」已接上弹窗（拖滑条实时改数值、确定回填到「当前海拔」行、取消丢弃）；
 * 真实的海拔读数与执行校准属业务。
 */
public class FragmentAltitude extends Fragment implements View.OnClickListener,
        CompoundButton.OnCheckedChangeListener {

    private static final String TAG = "FragmentAltitude";

    /** 选项下标，与布局里从上到下的顺序一致 */
    private static final int OPT_AUTO = 0;
    private static final int OPT_MANUAL = 1;
    /** 截图中进页面时选中的是自动，后续改为从持久化读取 */
    private static final int OPT_DEFAULT = OPT_AUTO;

    /**
     * 弹窗滑条的量程：海拔真实可负（死海一带约 -430 米），所以不从 0 起。
     * SeekBar 只吃整数，用「一格 0.1 米」换算：progress = (value - MIN) * 10。
     */
    private static final float ALTITUDE_MIN = -500f;
    private static final float ALTITUDE_MAX = 2500f;
    private static final int ALTITUDE_PER_METER = 10;
    /** 设计稿弹窗里显示的初值，也是本会话内记住的手动海拔 */
    private static final float ALTITUDE_DEFAULT = 53.0f;

    private FragmentAltitudeBinding binding;
    /** 海拔输入弹窗：页面退场时要主动释放，否则窗口泄漏 */
    private AlertDialog altitudeDialog;
    /** 已确认的手动海拔（确定按钮提交） */
    private float manualAltitude = ALTITUDE_DEFAULT;
    /** 弹窗内正在拖的临时值：没点确定就丢弃，不能污染 manualAltitude */
    private float dialogAltitude = ALTITUDE_DEFAULT;
    /** 两个选项按显示顺序存放，互斥靠它遍历 */
    private RadioButton[] options;
    /**
     * 代码回填选中态时置为 true：RadioButton.setChecked 会同步回调
     * {@link CompoundButton.OnCheckedChangeListener}，不加这道闸门会在初始化时误触发一次「用户选择」。
     */
    private boolean suppressCheckCallback;

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        binding = DataBindingUtil.inflate(inflater, R.layout.fragment_altitude, container, false);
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
                binding.rbAuto, binding.rbManual
        };

        //自动     圆点本身不可点，点整行才切选中
        binding.optAuto.setOnClickListener(this);
        binding.rbAuto.setOnCheckedChangeListener(this);

        //手动
        binding.optManual.setOnClickListener(this);
        binding.rbManual.setOnCheckedChangeListener(this);

        //按钮：注册监听后自身可点，事件不会冒泡到整行，所以点按钮不会误切选中项
        binding.btnCalibrate.setOnClickListener(this);
        binding.btnInputAltitude.setOnClickListener(this);

        //回填当前档位
        applyCheck(OPT_DEFAULT);

        //...
    }

    @Override
    public void onClick(View v) {
        if (v == binding.optAuto){
            applyCheck(OPT_AUTO);
        } else if (v == binding.optManual){
            applyCheck(OPT_MANUAL);
        } else if (v == binding.btnCalibrate){
            //立即校准：业务待接
        } else if (v == binding.btnInputAltitude){
            //输入海拔：弹滑条输入框
            showAltitudeDialog();
        }
    }

    /** 单选互斥已由 applyCheck 统一处理，这里只留校准方式落库的分支 */
    @Override
    public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
        if (suppressCheckCallback) return;

        if (buttonView == binding.rbAuto){
            //自动校准：业务待接
        } else if (buttonView == binding.rbManual){
            //手动校准：业务待接
        }
    }

    /**
     * 切到第 index 个选项：圆环两态由 radio_ring 跟随 checked 自动切，
     * 这里补上互斥（没走 RadioGroup，需手动清掉另一项），并让两个按钮的可用性跟随选中项 ——
     * 底色与文字色由 bg_settings_button / settings_button_text 的 state_enabled 自己切，无需改外观代码。
     */
    private void applyCheck(int index) {
        suppressCheckCallback = true;
        for (int i = 0; i < options.length; i++) {
            options[i].setChecked(i == index);
        }
        binding.btnCalibrate.setEnabled(index == OPT_AUTO);
        binding.btnInputAltitude.setEnabled(index == OPT_MANUAL);
        suppressCheckCallback = false;
    }

    @Override
    public void onDestroyView() {
        dismissAltitudeDialog();
        binding = null;
        options = null;
        super.onDestroyView();
    }

    /**
     * 海拔输入弹窗：布局自带标题与单位，这里只把当前值装进滑条并处理两个按钮。
     *
     * <p>滑条区间是 0 ~ (量程*10) 的整数，换算成米后实时刷到上方文本，所以文本与滑条不会走偏。
     */
    private void showAltitudeDialog() {

        DialogAltitudeInputBinding d =
                DialogAltitudeInputBinding.inflate(LayoutInflater.from(requireContext()));

        dialogAltitude = manualAltitude;
        d.sbAltitude.setMax((int) ((ALTITUDE_MAX - ALTITUDE_MIN) * ALTITUDE_PER_METER));
        d.sbAltitude.setProgress(altitudeToProgress(manualAltitude));
        d.tvAltitudeValue.setText(formatAltitude(manualAltitude));

        d.sbAltitude.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                dialogAltitude = ALTITUDE_MIN + progress / (float) ALTITUDE_PER_METER;
                d.tvAltitudeValue.setText(formatAltitude(dialogAltitude));
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
            }
        });

        d.btnAltitudeCancel.setOnClickListener(view -> dismissAltitudeDialog());
        d.btnAltitudeConfirm.setOnClickListener(view -> {
            dismissAltitudeDialog();
            //确定：界面先把读数行改成刚选的值，下发气压计基准属业务待接
            manualAltitude = dialogAltitude;
            binding.tvAltitudeNow.setText(formatAltitude(manualAltitude) + " m");
        });

        altitudeDialog = new AlertDialog.Builder(requireContext())
                .setView(d.getRoot())
                .create();
        if (altitudeDialog.getWindow() != null) {
            //窗口背景设透明，圆角才由 bg_settings_dialog 承担，否则会被系统白底方框包住
            altitudeDialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        }
        altitudeDialog.show();
    }

    private void dismissAltitudeDialog() {
        if (altitudeDialog != null) {
            altitudeDialog.dismiss();
            altitudeDialog = null;
        }
    }

    /** 米 → 滑条整数刻度（四舍五入后夹到量程内，避免浮点误差越界） */
    private int altitudeToProgress(float meter) {
        int progress = Math.round((meter - ALTITUDE_MIN) * ALTITUDE_PER_METER);
        return Math.max(0, Math.min(progress, (int) ((ALTITUDE_MAX - ALTITUDE_MIN) * ALTITUDE_PER_METER)));
    }

    /** 统一一位小数，Locale.US 防止某些 ROM 上出现小数逗号 */
    private String formatAltitude(float meter) {
        return String.format(Locale.US, "%.1f", meter);
    }

}
