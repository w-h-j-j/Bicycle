package com.hjst.gather.fragments;

import android.content.SharedPreferences;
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
import com.hjst.gather.databinding.DialogHrInfoBinding;
import com.hjst.gather.databinding.DialogHrUpperBinding;
import com.hjst.gather.databinding.DialogNumberBinding;
import com.hjst.gather.databinding.FragmentHrZoneBinding;
import com.hjst.gather.utils.HrZoneCalculator;

/**
 * 心率区间页（我的资料 → 训练区间 → 心率区间）。按「标准做法」实现完整业务逻辑：
 *
 * <p>① 区间类型三选一（最大心率 %HRmax / 储备心率 Karvonen / 乳酸阈 %LTHR），切换即换基准输入、
 * 区间名称、默认上限与单位；② 基准心率（最大/静息/乳酸阈）点开数字弹窗编辑；③ 6 个区间实时按
 * {@link HrZoneCalculator} 换算 bpm，点前 5 个区间弹「Zn 上限」弹窗、边输入边刷新预览；
 * ④「恢复默认数据」把当前草稿重置为默认；⑤ ✓ 保存写入 SharedPreferences，← 返回丢弃未保存改动。
 *
 * <p>编辑期改动只存内存草稿（draft），点保存才落盘，符合「编辑—提交」设置页惯例；下次进入读回。
 */
public class FragmentHrZone extends Fragment implements View.OnClickListener {

    private static final String TAG = "FragmentHrZone";

    /** 持久化：单独一个 prefs 文件，键与页面字段一一对应 */
    private static final String PREFS = "hr_zone";
    private static final String K_TYPE = "type";
    private static final String K_MAX_HR = "max_hr";
    private static final String K_REST_HR = "rest_hr";
    private static final String K_LTHR = "lthr";
    private static final String K_UPPER_MAX = "upper_max";
    private static final String K_UPPER_HRR = "upper_hrr";
    private static final String K_UPPER_LTHR = "upper_lthr";

    /** 基准心率数字弹窗的三种字段 */
    private static final int FIELD_MAX_HR = 0;
    private static final int FIELD_REST_HR = 1;
    private static final int FIELD_LTHR = 2;

    private FragmentHrZoneBinding binding;
    private AlertDialog shownDialog;

    // ===== 内存草稿（进入时从 prefs 载入，保存时写回） =====
    private int zoneType;
    private int maxHr;
    private int restHr;
    private int lthr;
    /** 每种类型各一份 5 个上限百分比，切换类型互不覆盖 */
    private final int[][] upper = new int[3][];

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        binding = DataBindingUtil.inflate(inflater, R.layout.fragment_hr_zone, container, false);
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
        binding.ivHrInfo.setOnClickListener(this);
        binding.rowTypeMax.setOnClickListener(this);
        binding.rowTypeHrr.setOnClickListener(this);
        binding.rowTypeLthr.setOnClickListener(this);
        binding.rowMaxHr.setOnClickListener(this);
        binding.rowRestHr.setOnClickListener(this);
        binding.rowLthr.setOnClickListener(this);
        binding.btnHrReset.setOnClickListener(this);
        binding.btnHrBack.setOnClickListener(this);
        binding.btnHrSave.setOnClickListener(this);
    }

    @Override
    public void onClick(View v) {
        if (v == binding.ivHrInfo) {
            showInfoDialog();
        } else if (v == binding.rowTypeMax) {
            zoneType = HrZoneCalculator.TYPE_MAX;
            refreshAll();
        } else if (v == binding.rowTypeHrr) {
            zoneType = HrZoneCalculator.TYPE_HRR;
            refreshAll();
        } else if (v == binding.rowTypeLthr) {
            zoneType = HrZoneCalculator.TYPE_LTHR;
            refreshAll();
        } else if (v == binding.rowMaxHr) {
            showBpmDialog(FIELD_MAX_HR);
        } else if (v == binding.rowRestHr) {
            showBpmDialog(FIELD_REST_HR);
        } else if (v == binding.rowLthr) {
            showBpmDialog(FIELD_LTHR);
        } else if (v == binding.btnHrReset) {
            resetDefaults();
        } else if (v == binding.btnHrBack) {
            // 返回丢弃未保存草稿：直接出栈，不写 prefs
            popBack();
        } else if (v == binding.btnHrSave) {
            savePrefs();
            popBack();
        }
    }

    // ==================== 刷新 ====================

    /** 一次性刷新：类型选中态 + 基准卡显隐/文案 + 区间列表 */
    private void refreshAll() {
        refreshTypeRows();
        refreshBaseCard();
        rebuildZones();
    }

    /** 三行类型：选中行标题变紫加粗并显示✓，其余恢复默认 */
    private void refreshTypeRows() {
        applyTypeState(binding.tvTypeMax, binding.ivCheckMax, zoneType == HrZoneCalculator.TYPE_MAX);
        applyTypeState(binding.tvTypeHrr, binding.ivCheckHrr, zoneType == HrZoneCalculator.TYPE_HRR);
        applyTypeState(binding.tvTypeLthr, binding.ivCheckLthr, zoneType == HrZoneCalculator.TYPE_LTHR);
    }

    private void applyTypeState(TextView text, View check, boolean selected) {
        text.setTextColor(ContextCompat.getColor(requireContext(),
                selected ? R.color.hr_accent : R.color.set_text_title));
        text.getPaint().setFakeBoldText(selected);
        text.invalidate();
        check.setVisibility(selected ? View.VISIBLE : View.GONE);
    }

    /** 基准卡按模式显隐并回填数值：最大心率(单/顶) + 静息心率(底) + 乳酸阈(单) */
    private void refreshBaseCard() {
        binding.tvMaxHr.setText(maxHr + " bpm");
        binding.tvRestHr.setText(restHr + " bpm");
        binding.tvLthr.setText(lthr + " bpm");

        boolean showMax = zoneType == HrZoneCalculator.TYPE_MAX || zoneType == HrZoneCalculator.TYPE_HRR;
        boolean showRest = zoneType == HrZoneCalculator.TYPE_HRR;
        boolean showLthr = zoneType == HrZoneCalculator.TYPE_LTHR;

        binding.rowMaxHr.setVisibility(showMax ? View.VISIBLE : View.GONE);
        binding.vDivRest.setVisibility(showRest ? View.VISIBLE : View.GONE);
        binding.rowRestHr.setVisibility(showRest ? View.VISIBLE : View.GONE);
        binding.vDivLthr.setVisibility(View.GONE); // 乳酸阈恒为唯一行，不需要分隔线
        binding.rowLthr.setVisibility(showLthr ? View.VISIBLE : View.GONE);

        // 圆角背景：单行用 single，多行时首/尾用 top/bottom
        if (zoneType == HrZoneCalculator.TYPE_MAX) {
            binding.rowMaxHr.setBackgroundResource(R.drawable.bg_settings_row_single);
        } else if (zoneType == HrZoneCalculator.TYPE_HRR) {
            binding.rowMaxHr.setBackgroundResource(R.drawable.bg_settings_row_top);
            binding.rowRestHr.setBackgroundResource(R.drawable.bg_settings_row_bottom);
        } else {
            binding.rowLthr.setBackgroundResource(R.drawable.bg_settings_row_single);
        }
    }

    /** 重建 6 个区间行：色块按索引上色，名称/百分比/范围由计算器给出，前 5 行可点编辑上限 */
    private void rebuildZones() {
        LinearLayout ll = binding.llHrZones;
        ll.removeAllViews();
        LayoutInflater inflater = LayoutInflater.from(requireContext());
        int[] colors = {
                ContextCompat.getColor(requireContext(), R.color.hr_zone_1),
                ContextCompat.getColor(requireContext(), R.color.hr_zone_2),
                ContextCompat.getColor(requireContext(), R.color.hr_zone_3),
                ContextCompat.getColor(requireContext(), R.color.hr_zone_4),
                ContextCompat.getColor(requireContext(), R.color.hr_zone_5),
                ContextCompat.getColor(requireContext(), R.color.hr_zone_6),
        };
        int[] curUpper = upper[zoneType];
        for (int i = 0; i < HrZoneCalculator.ZONE_COUNT; i++) {
            if (i > 0) ll.addView(makeDivider());

            View row = inflater.inflate(R.layout.item_hr_zone, ll, false);
            row.findViewById(R.id.v_zone_square)
                    .setBackgroundTintList(android.content.res.ColorStateList.valueOf(colors[i]));
            ((TextView) row.findViewById(R.id.tv_zone_name))
                    .setText(HrZoneCalculator.ZONE_NAMES[zoneType][i]);
            ((TextView) row.findViewById(R.id.tv_zone_pct))
                    .setText(HrZoneCalculator.pctLabel(curUpper, i));
            ((TextView) row.findViewById(R.id.tv_zone_range))
                    .setText(HrZoneCalculator.rangeLabel(zoneType, maxHr, restHr, lthr, curUpper, i));

            // 只有前 5 个区间有独立「上限」可编辑（区间 6 由 Z5 上限推导），末行不给点击
            if (i < curUpper.length) {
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

    /** 区间类型说明：固定科普文案，一次性写入正文 */
    private void showInfoDialog() {
        DialogHrInfoBinding d = DialogHrInfoBinding.inflate(LayoutInflater.from(requireContext()));
        d.tvHrInfoBody.setText(
                "最大心率区间\n"
                        + "以最大心率（HRmax）为基准，划分 6 个训练区间，是码表最常见的默认方式，适合大多数骑手。\n\n"
                        + "储备心率区间\n"
                        + "采用 Karvonen 公式，基于心率储备（HRmax − 静息心率）计算，对体能较好的骑手更精准。\n\n"
                        + "乳酸阈心率区间\n"
                        + "以乳酸阈心率（LTHR）为基准，划分训练区间，适合做过乳酸阈测试、追求精准强度的进阶骑手。");
        d.btnHrInfoOk.setOnClickListener(v -> dismissDialog());
        showDialog(d.getRoot());
    }

    /** 基准心率数字弹窗（最大/静息/乳酸阈共用一份布局，按 field 换标题与初值） */
    private void showBpmDialog(int field) {
        DialogNumberBinding d = DialogNumberBinding.inflate(LayoutInflater.from(requireContext()));
        d.tvNumberTitle.setText(field == FIELD_MAX_HR ? "最大心率"
                : field == FIELD_REST_HR ? "静息心率" : "乳酸阈心率");
        d.tvNumberUnit.setText("bpm");
        d.etNumber.setInputType(InputType.TYPE_CLASS_NUMBER);
        int current = field == FIELD_MAX_HR ? maxHr : field == FIELD_REST_HR ? restHr : lthr;
        d.etNumber.setText(String.valueOf(current));

        d.btnNumberCancel.setOnClickListener(v -> dismissDialog());
        d.btnNumberConfirm.setOnClickListener(v -> {
            int value = parseInt(d.etNumber.getText().toString(), -1);
            if (value > 0) {
                if (field == FIELD_MAX_HR) maxHr = value;
                else if (field == FIELD_REST_HR) restHr = value;
                else lthr = value;
                refreshAll();
            }
            dismissDialog();
        });
        showDialog(d.getRoot());
    }

    /** Zn 上限弹窗：标题/单位随类型，输入即时刷新「= X bpm」与基准信息，确定写回该上限 */
    private void showUpperDialog(int zone) {
        DialogHrUpperBinding d = DialogHrUpperBinding.inflate(LayoutInflater.from(requireContext()));
        d.tvUpperTitle.setText("Z" + (zone + 1) + " 上限");
        d.tvUpperUnit.setText(HrZoneCalculator.UNIT[zoneType]);
        d.etUpper.setText(String.valueOf(upper[zoneType][zone]));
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
                upper[zoneType][zone] = pct;
                refreshAll();
            }
            dismissDialog();
        });
        showDialog(d.getRoot());
    }

    /** 依据当前输入刷新预览：空/非法回落到已存上限，保证「= X bpm」始终有值 */
    private void updateUpperPreview(DialogHrUpperBinding d, int zone) {
        int pct = parseInt(d.etUpper.getText().toString(), upper[zoneType][zone]);
        d.tvUpperPreview.setText("= " + HrZoneCalculator.bpm(zoneType, maxHr, restHr, lthr, pct) + " bpm");
        d.tvUpperBase.setText(HrZoneCalculator.baseInfo(zoneType, maxHr, restHr, lthr));
    }

    /** 恢复默认数据：基准心率与三种类型的上限全部回到默认（仍是草稿，保存才落盘） */
    private void resetDefaults() {
        maxHr = HrZoneCalculator.DEF_MAX_HR;
        restHr = HrZoneCalculator.DEF_REST_HR;
        lthr = HrZoneCalculator.DEF_LTHR;
        upper[0] = HrZoneCalculator.defaultUpper(HrZoneCalculator.TYPE_MAX);
        upper[1] = HrZoneCalculator.defaultUpper(HrZoneCalculator.TYPE_HRR);
        upper[2] = HrZoneCalculator.defaultUpper(HrZoneCalculator.TYPE_LTHR);
        refreshAll();
    }

    // ==================== 持久化 ====================

    private void loadPrefs() {
        SharedPreferences p = requireContext().getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE);
        zoneType = clampType(p.getInt(K_TYPE, HrZoneCalculator.TYPE_MAX));
        maxHr = p.getInt(K_MAX_HR, HrZoneCalculator.DEF_MAX_HR);
        restHr = p.getInt(K_REST_HR, HrZoneCalculator.DEF_REST_HR);
        lthr = p.getInt(K_LTHR, HrZoneCalculator.DEF_LTHR);
        upper[0] = readUpper(p, K_UPPER_MAX, HrZoneCalculator.TYPE_MAX);
        upper[1] = readUpper(p, K_UPPER_HRR, HrZoneCalculator.TYPE_HRR);
        upper[2] = readUpper(p, K_UPPER_LTHR, HrZoneCalculator.TYPE_LTHR);
    }

    private void savePrefs() {
        requireContext().getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE).edit()
                .putInt(K_TYPE, zoneType)
                .putInt(K_MAX_HR, maxHr)
                .putInt(K_REST_HR, restHr)
                .putInt(K_LTHR, lthr)
                .putString(K_UPPER_MAX, joinUpper(upper[0]))
                .putString(K_UPPER_HRR, joinUpper(upper[1]))
                .putString(K_UPPER_LTHR, joinUpper(upper[2]))
                .apply();
    }

    /** 读上限：缺省或长度不足回落到默认，多余值忽略 */
    private int[] readUpper(SharedPreferences p, String key, int type) {
        String csv = p.getString(key, null);
        if (csv == null || csv.isEmpty()) return HrZoneCalculator.defaultUpper(type);
        String[] parts = csv.split(",");
        int[] def = HrZoneCalculator.defaultUpper(type);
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

    private int clampType(int t) {
        return (t >= HrZoneCalculator.TYPE_MAX && t <= HrZoneCalculator.TYPE_LTHR)
                ? t : HrZoneCalculator.TYPE_MAX;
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

    private void popBack() {
        requireActivity().getSupportFragmentManager().popBackStack();
    }

    private void showDialog(View content) {
        dismissDialog();
        shownDialog = new AlertDialog.Builder(requireContext())
                .setView(content)
                .create();
        if (shownDialog.getWindow() != null) {
            shownDialog.getWindow().setBackgroundDrawable(new ColorDrawable(android.graphics.Color.TRANSPARENT));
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
