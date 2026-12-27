package com.hjst.gather.fragments;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.core.content.ContextCompat;
import androidx.databinding.DataBindingUtil;
import androidx.fragment.app.Fragment;

import com.hjst.gather.R;
import com.hjst.gather.databinding.DialogHrUpperBinding;
import com.hjst.gather.databinding.DialogNumberBinding;
import com.hjst.gather.databinding.FragmentPowerZoneBinding;
import com.hjst.gather.utils.PowerZoneCalculator;

/**
 * 功率区间页（我的资料 → 训练区间 → 功率区间）。与心率区间页同构，按「标准做法」实现完整业务逻辑：
 *
 * <p>① 基准 FTP（功能阈值功率）点开数字弹窗编辑；② 7 个功率区间按 {@link PowerZoneCalculator}
 * 以 %FTP 实时换算瓦特，点前 6 个区间弹「Zn 上限」弹窗、边输入边刷新预览；③「恢复默认数据」重置草稿；
 * ④ ✓ 保存写 SharedPreferences，← 返回丢弃未保存改动。
 *
 * <p>功率区间不像心率有三种口径，标准就是单一 %FTP，故无「区间类型」选择器。UI 复用「心率区间页」的
 * Hr* 样式、item_hr_zone 行布局与 dialog_hr_upper 上限弹窗（这些件与本功能同属训练区间族，共享不重复导出）。
 */
public class FragmentPowerZone extends Fragment implements View.OnClickListener {

    private static final String TAG = "FragmentPowerZone";

    /** 持久化：单独 prefs 文件 */
    private static final String PREFS = "power_zone";
    private static final String K_FTP = "ftp";
    private static final String K_UPPER = "upper";

    private FragmentPowerZoneBinding binding;
    private AlertDialog shownDialog;

    // ===== 内存草稿（进入时从 prefs 载入，保存时写回） =====
    private int ftp;
    private int[] upper;

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        binding = DataBindingUtil.inflate(inflater, R.layout.fragment_power_zone, container, false);
        return binding.getRoot();
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        loadPrefs();
        initView();
        refreshAll();
    }

    private void initView() {
        binding.rowFtp.setOnClickListener(this);
        binding.btnPwReset.setOnClickListener(this);
        binding.btnPwBack.setOnClickListener(this);
        binding.btnPwSave.setOnClickListener(this);
    }

    @Override
    public void onClick(View v) {
        if (v == binding.rowFtp) {
            showFtpDialog();
        } else if (v == binding.btnPwReset) {
            resetDefaults();
        } else if (v == binding.btnPwBack) {
            // 返回丢弃未保存草稿
            requireActivity().getSupportFragmentManager().popBackStack();
        } else if (v == binding.btnPwSave) {
            savePrefs();
            requireActivity().getSupportFragmentManager().popBackStack();
        }
    }

    // ==================== 刷新 ====================

    private void refreshAll() {
        binding.tvFtp.setText(ftp + " W");
        rebuildZones();
    }

    /** 重建 7 个区间行：色块按索引上色，名称/百分比/范围由计算器给出，前 6 行可点编辑上限 */
    private void rebuildZones() {
        LinearLayout ll = binding.llPwZones;
        ll.removeAllViews();
        LayoutInflater inflater = LayoutInflater.from(requireContext());
        int[] colors = {
                ContextCompat.getColor(requireContext(), R.color.pw_zone_1),
                ContextCompat.getColor(requireContext(), R.color.pw_zone_2),
                ContextCompat.getColor(requireContext(), R.color.pw_zone_3),
                ContextCompat.getColor(requireContext(), R.color.pw_zone_4),
                ContextCompat.getColor(requireContext(), R.color.pw_zone_5),
                ContextCompat.getColor(requireContext(), R.color.pw_zone_6),
                ContextCompat.getColor(requireContext(), R.color.pw_zone_7),
        };
        for (int i = 0; i < PowerZoneCalculator.ZONE_COUNT; i++) {
            if (i > 0) ll.addView(makeDivider());

            View row = inflater.inflate(R.layout.item_hr_zone, ll, false);
            row.findViewById(R.id.v_zone_square).setBackgroundTintList(ColorStateList.valueOf(colors[i]));
            ((TextView) row.findViewById(R.id.tv_zone_name)).setText(PowerZoneCalculator.ZONE_NAMES[i]);
            ((TextView) row.findViewById(R.id.tv_zone_pct)).setText(PowerZoneCalculator.pctLabel(upper, i));
            ((TextView) row.findViewById(R.id.tv_zone_range)).setText(PowerZoneCalculator.rangeLabel(ftp, upper, i));

            // 只有前 6 个区间有独立「上限」可编辑（区间 7 由 Z6 上限推导），末行不给点击
            if (i < upper.length) {
                final int zone = i;
                row.setOnClickListener(v -> showUpperDialog(zone));
            } else {
                row.setClickable(false);
            }
            ll.addView(row);
        }
    }

    /** 区间行之间的细分隔线：左右缩进与行内边距对齐 */
    private View makeDivider() {
        View div = new View(requireContext());
        int margin = dp2px(28);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp2px(1)));
        lp.leftMargin = margin;
        lp.rightMargin = margin;
        div.setLayoutParams(lp);
        div.setBackgroundColor(ContextCompat.getColor(requireContext(), R.color.set_divider));
        return div;
    }

    // ==================== 弹窗 ====================

    /** FTP 数字弹窗：复用 dialog_number，单位 W */
    private void showFtpDialog() {
        DialogNumberBinding d = DialogNumberBinding.inflate(LayoutInflater.from(requireContext()));
        d.tvNumberTitle.setText("FTP 功能阈值功率");
        d.tvNumberUnit.setText("W");
        d.etNumber.setInputType(InputType.TYPE_CLASS_NUMBER);
        d.etNumber.setText(String.valueOf(ftp));

        d.btnNumberCancel.setOnClickListener(v -> dismissDialog());
        d.btnNumberConfirm.setOnClickListener(v -> {
            int value = parseInt(d.etNumber.getText().toString(), -1);
            if (value > 0) {
                ftp = value;
                refreshAll();
            }
            dismissDialog();
        });
        showDialog(d.getRoot());
    }

    /** Zn 上限弹窗：复用 dialog_hr_upper，单位 %FTP，边输边刷新「= X W」+ 基准信息 */
    private void showUpperDialog(int zone) {
        DialogHrUpperBinding d = DialogHrUpperBinding.inflate(LayoutInflater.from(requireContext()));
        d.tvUpperTitle.setText("Z" + (zone + 1) + " 上限");
        d.tvUpperUnit.setText(PowerZoneCalculator.UNIT);
        d.etUpper.setText(String.valueOf(upper[zone]));
        updateUpperPreview(d, zone);

        d.etUpper.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { }
            @Override public void afterTextChanged(Editable s) {
                updateUpperPreview(d, zone);
            }
        });

        d.btnUpperCancel.setOnClickListener(v -> dismissDialog());
        d.btnUpperConfirm.setOnClickListener(v -> {
            int pct = parseInt(d.etUpper.getText().toString(), -1);
            if (pct > 0) {
                upper[zone] = pct;
                refreshAll();
            }
            dismissDialog();
        });
        showDialog(d.getRoot());
    }

    /** 依据当前输入刷新预览：空/非法回落到已存上限，保证「= X W」始终有值 */
    private void updateUpperPreview(DialogHrUpperBinding d, int zone) {
        int pct = parseInt(d.etUpper.getText().toString(), upper[zone]);
        d.tvUpperPreview.setText("= " + PowerZoneCalculator.watt(ftp, pct) + " W");
        d.tvUpperBase.setText(PowerZoneCalculator.baseInfo(ftp));
    }

    /** 恢复默认数据：FTP 与上限全部回到默认（仍是草稿，保存才落盘） */
    private void resetDefaults() {
        ftp = PowerZoneCalculator.DEF_FTP;
        upper = PowerZoneCalculator.defaultUpper();
        refreshAll();
    }

    // ==================== 持久化 ====================

    private void loadPrefs() {
        SharedPreferences p = requireContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        ftp = p.getInt(K_FTP, PowerZoneCalculator.DEF_FTP);
        upper = readUpper(p.getString(K_UPPER, null));
    }

    private void savePrefs() {
        requireContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putInt(K_FTP, ftp)
                .putString(K_UPPER, joinUpper(upper))
                .apply();
    }

    /** 读上限：缺省或长度不足回落到默认，多余值忽略 */
    private int[] readUpper(String csv) {
        int[] def = PowerZoneCalculator.defaultUpper();
        if (csv == null || csv.isEmpty()) return def;
        String[] parts = csv.split(",");
        int[] out = new int[def.length];
        for (int i = 0; i < def.length; i++) {
            out[i] = i < parts.length ? parseInt(parts[i], def[i]) : def[i];
        }
        return out;
    }

    private String joinUpper(int[] arr) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < arr.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(arr[i]);
        }
        return sb.toString();
    }

    // ==================== 工具 ====================

    private int parseInt(String s, int def) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return def;
        }
    }

    private int dp2px(int dp) {
        return Math.round(dp * getResources().getDisplayMetrics().density);
    }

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
    public void onDestroyView() {
        dismissDialog();
        binding = null;
        super.onDestroyView();
    }
}
