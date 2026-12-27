package com.hjst.gather.fragments;

import android.app.Dialog;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.text.InputType;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.databinding.DataBindingUtil;
import androidx.fragment.app.Fragment;

import com.elvishew.xlog.XLog;
import com.hjst.gather.R;
import com.hjst.gather.databinding.DialogBirthBinding;
import com.hjst.gather.databinding.DialogGenderBinding;
import com.hjst.gather.databinding.DialogNumberBinding;
import com.hjst.gather.databinding.FragmentProfileBinding;
import com.hjst.gather.sensor.SensorBleManager;
import com.hjst.gather.sensor.SensorReading;
import com.hjst.gather.sensor.SensorScanItem;
import com.hjst.gather.sensor.SensorType;
import com.hjst.gather.utils.HrZoneCalculator;

import java.util.Calendar;
import java.util.List;
import java.util.Locale;

/**
 * 我的资料页（系统设置入口之一）：用户信息（性别 / 出生年月 / 身高 / 重量）+ 自行车参数 + 训练区间。
 *
 * <p>只管界面与点击初始化：点用户信息四行分别弹出对应输入弹窗，确定后把值回填到行内文案；
 * 点「我的自行车」进车辆列表页，「心率区间 / 功率区间」留业务接线。
 * 真实资料的持久化、单位随系统设置切换（cm/inch、kg/lb）属业务，这里用设计稿默认值占位。
 */
public class FragmentProfile extends Fragment implements View.OnClickListener {

    private static final String TAG = "FragmentProfile";

    /** 数值弹窗的两种形态：身高（整数 cm）与体重（一位小数 kg） */
    private static final int NUM_HEIGHT = 0;
    private static final int NUM_WEIGHT = 1;

    /** 出生年份可选范围下限；上限取当前年，避免选到未来 */
    private static final int BIRTH_YEAR_MIN = 1900;

    private FragmentProfileBinding binding;
    /** 当前弹出的对话框：页面退场统一释放，避免窗口泄漏 */
    private AlertDialog shownDialog;

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        binding = DataBindingUtil.inflate(inflater, R.layout.fragment_profile, container, false);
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
        binding.rowGender.setOnClickListener(this);
        binding.rowBirth.setOnClickListener(this);
        binding.rowHeight.setOnClickListener(this);
        binding.rowWeight.setOnClickListener(this);
        binding.rowBike.setOnClickListener(this);
        binding.rowHrZone.setOnClickListener(this);
        binding.rowPowerZone.setOnClickListener(this);
        SensorBleManager.getInstance(getContext()).setListener(listener);
        SensorBleManager.getInstance(getContext()).autoConnectSaved();
    }

    @Override
    public void onHiddenChanged(boolean hidden) {
        super.onHiddenChanged(hidden);
        if (hidden){
            SensorBleManager.getInstance(getContext()).removeListener(listener);
        } else {
            // 隐藏时摘过自己，回到本页必须重新挂上，否则数据不会再送进来
            SensorBleManager m = SensorBleManager.getInstance(getContext());
            m.setListener(listener);
            m.autoConnectSaved();
        }
    }

    @Override
    public void onClick(View v) {
        if (v == binding.rowGender) {
            showGenderDialog();
        } else if (v == binding.rowBirth) {
            showBirthDialog();
        } else if (v == binding.rowHeight) {
            showNumberDialog(NUM_HEIGHT);
        } else if (v == binding.rowWeight) {
            showNumberDialog(NUM_WEIGHT);
        } else if (v == binding.rowBike) {
            // 进我的自行车列表页：入回退栈，返回时先弹回本页
            requireActivity().getSupportFragmentManager().beginTransaction()
                    .replace(R.id.fragment_container, new FragmentBike(), "FragmentBike")
                    .addToBackStack(null)
                    .commit();
        } else if (v == binding.rowHrZone) {
            // 进心率区间页：入回退栈，返回时先弹回本页
            requireActivity().getSupportFragmentManager().beginTransaction()
                    .replace(R.id.fragment_container, new FragmentHrZone(), "FragmentHrZone")
                    .addToBackStack(null)
                    .commit();
        } else if (v == binding.rowPowerZone) {
            // 进功率区间页：入回退栈，返回时先弹回本页
            requireActivity().getSupportFragmentManager().beginTransaction()
                    .replace(R.id.fragment_container, new FragmentPowerZone(), "FragmentPowerZone")
                    .addToBackStack(null)
                    .commit();
        }
    }

    /** 选择性别：三行圆环单选，整行点击切选中（圆环本身不可点），确定回填 */
    private void showGenderDialog() {
        DialogGenderBinding d = DialogGenderBinding.inflate(LayoutInflater.from(requireContext()));

        // 用当前行文案反查选中项，取消态初值与页面保持一致
        String current = binding.tvProfileGender.getText().toString();
        applyGenderCheck(d, "男".equals(current) ? 0 : "女".equals(current) ? 1 : 2);

        d.optMale.setOnClickListener(v -> applyGenderCheck(d, 0));
        d.optFemale.setOnClickListener(v -> applyGenderCheck(d, 1));
        d.optOther.setOnClickListener(v -> applyGenderCheck(d, 2));

        d.btnGenderCancel.setOnClickListener(v -> dismissDialog());
        d.btnGenderConfirm.setOnClickListener(v -> {
            binding.tvProfileGender.setText(checkedGenderText(d));
            dismissDialog();
        });

        showDialog(d.getRoot());
    }

    /** 清掉另两项、点亮目标项：radio_ring 两态随 checked 自动切，无需改外观 */
    private void applyGenderCheck(DialogGenderBinding d, int index) {
        d.rbMale.setChecked(index == 0);
        d.rbFemale.setChecked(index == 1);
        d.rbOther.setChecked(index == 2);
    }

    private String checkedGenderText(DialogGenderBinding d) {
        if (d.rbFemale.isChecked()) return "女";
        if (d.rbOther.isChecked()) return "其他";
        return "男";
    }

    /** 出生年月：年份 / 月份各一组 ⊖ 数值 ⊕，确定后拼成「1998 年 3 月」回填 */
    private void showBirthDialog() {
        DialogBirthBinding d = DialogBirthBinding.inflate(LayoutInflater.from(requireContext()));

        // 从当前行解析出年月作为初值（解析失败退回设计稿默认），存进 final 数组供监听器读写
        int[] ym = parseBirth(binding.tvProfileBirth.getText().toString());
        final int[] year = {ym[0]};
        final int[] month = {ym[1]};
        d.tvBirthYear.setText(String.valueOf(year[0]));
        d.tvBirthMonth.setText(String.valueOf(month[0]));

        int thisYear = Calendar.getInstance().get(Calendar.YEAR);
        d.btnYearMinus.setOnClickListener(v -> {
            if (year[0] > BIRTH_YEAR_MIN) d.tvBirthYear.setText(String.valueOf(--year[0]));
        });
        d.btnYearPlus.setOnClickListener(v -> {
            if (year[0] < thisYear) d.tvBirthYear.setText(String.valueOf(++year[0]));
        });
        d.btnMonthMinus.setOnClickListener(v -> {
            if (month[0] > 1) d.tvBirthMonth.setText(String.valueOf(--month[0]));
        });
        d.btnMonthPlus.setOnClickListener(v -> {
            if (month[0] < 12) d.tvBirthMonth.setText(String.valueOf(++month[0]));
        });

        d.btnBirthCancel.setOnClickListener(v -> dismissDialog());
        d.btnBirthConfirm.setOnClickListener(v -> {
            binding.tvProfileBirth.setText(year[0] + " 年 " + month[0] + " 月");
            dismissDialog();
        });

        showDialog(d.getRoot());
    }

    /** 从「1998 年 3 月」取回 [年, 月]，拿不到就用设计稿默认 1998 / 3 */
    private int[] parseBirth(String text) {
        try {
            String[] parts = text.replace("年", " ").replace("月", " ").trim().split("\\s+");
            return new int[]{Integer.parseInt(parts[0]), Integer.parseInt(parts[1])};
        } catch (Exception e) {
            return new int[]{1998, 3};
        }
    }

    /** 身高 / 体重输入：同一份布局，按 kind 换标题、单位、键盘与小数位 */
    private void showNumberDialog(int kind) {
        DialogNumberBinding d = DialogNumberBinding.inflate(LayoutInflater.from(requireContext()));

        boolean isHeight = kind == NUM_HEIGHT;
        d.tvNumberTitle.setText(isHeight ? "身高" : "体重");
        d.tvNumberUnit.setText(isHeight ? "cm" : "kg");
        // 身高整数、体重一位小数：键盘与初值分别给
        d.etNumber.setInputType(isHeight ? InputType.TYPE_CLASS_NUMBER
                : (InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL));
        d.etNumber.setText(isHeight
                ? binding.tvProfileHeight.getText().toString().replace(" cm", "")
                : binding.tvProfileWeight.getText().toString().replace(" kg", ""));

        d.btnNumberCancel.setOnClickListener(v -> dismissDialog());
        d.btnNumberConfirm.setOnClickListener(v -> {
            String raw = d.etNumber.getText().toString().trim();
            if (raw.isEmpty()) {
                dismissDialog();
                return;
            }
            if (isHeight) {
                binding.tvProfileHeight.setText(raw + " cm");
            } else {
                // 体重统一一位小数，与截图「70.0 kg」一致
                try {
                    binding.tvProfileWeight.setText(String.format(Locale.US, "%.1f", Float.parseFloat(raw)) + " kg");
                } catch (NumberFormatException e) {
                    binding.tvProfileWeight.setText(raw + " kg");
                }
            }
            dismissDialog();
        });

        showDialog(d.getRoot());
    }

    /** 统一入口：AlertDialog + 透明窗口底，圆角由 bg_settings_dialog 承担 */
    private void showDialog(View content) {
        dismissDialog();
        shownDialog = new AlertDialog.Builder(requireContext())
                .setView(content)
                .create();
        if (shownDialog.getWindow() != null) {
            shownDialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        }
        shownDialog.show();
    }

    private void dismissDialog() {
        if (shownDialog != null) {
            shownDialog.dismiss();
            shownDialog = null;
        }
    }

    @Override
    public void onResume() {
        super.onResume();
        // 心率区间页保存后回到本页，副标题回显当前所选区间类型（未保存过则维持默认）
        if (binding != null) {
            int type = requireContext()
                    .getSharedPreferences("hr_zone", android.content.Context.MODE_PRIVATE)
                    .getInt("type", HrZoneCalculator.TYPE_MAX);
            binding.tvProfileHrZone.setText(HrZoneCalculator.TYPE_NAMES[type]);
        }
    }

    @Override
    public void onDestroyView() {
        dismissDialog();
        binding = null;
        SensorBleManager.getInstance(getContext()).removeListener(listener);
        super.onDestroyView();
    }

    private SensorBleManager.Listener listener = new SensorBleManager.Listener() {
        @Override
        public void onScanStateChanged(boolean scanning) {

        }

        @Override
        public void onScanListChanged(List<SensorScanItem> items) {

        }

        @Override
        public void onLinkStateChanged(String mac, int state, String desc) {

        }

        @Override
        public void onReading(String mac, SensorReading reading) {
            if (reading.type == SensorType.CSC) {
                XLog.i("速度踏频 speed：" + String.format(Locale.US, "%.1f", reading.speedKmh == null ? 0f : reading.speedKmh));
                XLog.i("速度踏频 distance："+ String.format(Locale.US, "%.2f", reading.distanceM / 1000));
            }
        }

        @Override
        public void onSavedChanged() {

        }

        @Override
        public void onLog(String text) {

        }
    };

}
