package com.hjst.gather.fragments;

import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.RadioButton;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.databinding.DataBindingUtil;
import androidx.fragment.app.Fragment;

import com.hjst.gather.R;
import com.hjst.gather.databinding.DialogPickListBinding;
import com.hjst.gather.databinding.FragmentBikeAddBinding;

import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;

/**
 * 添加 / 编辑自行车页（我的自行车 → ＋，或 ⋮ → 编辑）：
 * 名称输入 + 轮径选择 + 曲柄长度选择 + 底部「← 返回 / ✓ 保存」。
 *
 * <p>只管界面：轮径、曲柄行点开弹出可滚动的单选列表弹窗（同一份 dialog_pick_list 复用），
 * 确定后回填到对应行文案；名称是普通输入框。轮径/曲柄的候选表按设计稿内置，
 * 真实保存、按选中轮径换算周长写死到车辆记录属业务。尺寸一律 px 写死。
 */
public class FragmentBikeAdd extends Fragment implements View.OnClickListener {

    private static final String TAG = "FragmentBikeAdd";

    /** 轮径候选：{规格名, 轮胎周长}，与设计稿列表顺序一致；默认选中 700c × 25 */
    private static final String[][] WHEELS = {
            {"26\" × 1.0", "1913 mm"},
            {"26\" × 1.25", "1953 mm"},
            {"26\" × 1.5", "1981 mm"},
            {"26\" × 1.75", "2026 mm"},
            {"26\" × 1.95", "2050 mm"},
            {"26\" × 2.1", "2068 mm"},
            {"26\" × 2.125", "2070 mm"},
            {"26\" × 2.35", "2083 mm"},
            {"650b / 27.5\"", "2200 mm"},
            {"27.5\" × 2.1", "2215 mm"},
            {"27.5\" × 2.25", "2225 mm"},
            {"700c × 18", "2070 mm"},
            {"700c × 19", "2080 mm"},
            {"700c × 20", "2086 mm"},
            {"700c × 21", "2089 mm"},
            {"700c × 22", "2093 mm"},
            {"700c × 23", "2096 mm"},
            {"700c × 24", "2101 mm"},
            {"700c × 25", "2105 mm"},
            {"700c × 26", "2115 mm"},
            {"700c × 27", "2126 mm"},
            {"700c × 28", "2136 mm"},
            {"700c × 30", "2146 mm"},
            {"700c × 31", "2151 mm"},
            {"700c × 32", "2155 mm"},
            {"700c × 33", "2159 mm"},
            {"700c × 34", "2164 mm"},
            {"700c × 35", "2168 mm"},
            {"700c × 36", "2172 mm"},
            {"700c × 38", "2180 mm"},
            {"700c × 40", "2200 mm"},
            {"700c × 42", "2224 mm"},
            {"700c × 45", "2242 mm"},
            {"700c × 50", "2293 mm"},
            {"29\" × 1.9", "2288 mm"},
            {"29\" × 2.1", "2326 mm"},
            {"29\" × 2.25", "2345 mm"},
            {"29\" × 2.3", "2355 mm"},
    };
    /** 轮径默认选中项下标（700c × 25） */
    private static final int WHEEL_DEFAULT = 18;

    /** 曲柄长度候选：只有主文案、无周长副文案 */
    private static final String[][] CRANKS = {
            {"160.0 mm", ""},
            {"162.5 mm", ""},
            {"165.0 mm", ""},
            {"167.5 mm", ""},
            {"170.0 mm", ""},
            {"172.5 mm", ""},
            {"175.0 mm", ""},
            {"177.5 mm", ""},
            {"180.0 mm", ""},
    };
    /** 曲柄默认选中项下标（170.0 mm） */
    private static final int CRANK_DEFAULT = 4;

    private FragmentBikeAddBinding binding;
    private AlertDialog shownDialog;
    private int wheelIndex = WHEEL_DEFAULT;
    private int crankIndex = CRANK_DEFAULT;

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        binding = DataBindingUtil.inflate(inflater, R.layout.fragment_bike_add, container, false);
        return binding.getRoot();
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        initView();
    }

    private void initView() {
        // 用默认下标回填两行初值
        binding.tvBikeWheel.setText(WHEELS[wheelIndex][0] + " (" + WHEELS[wheelIndex][1] + ")");
        binding.tvBikeCrank.setText(CRANKS[crankIndex][0]);

        binding.rowWheel.setOnClickListener(this);
        binding.rowCrank.setOnClickListener(this);
        binding.btnAddBack.setOnClickListener(this);
        binding.btnAddSave.setOnClickListener(this);
    }

    @Override
    public void onClick(View v) {
        if (v == binding.rowWheel) {
            showPickDialog(true);
        } else if (v == binding.rowCrank) {
            showPickDialog(false);
        } else if (v == binding.btnAddBack) {
            getParentFragmentManager().popBackStack();
        } else if (v == binding.btnAddSave) {
            // 保存车辆：名称/轮径/曲柄下发属业务，这里仅返回上级
            getParentFragmentManager().popBackStack();
        }
    }

    /** 轮径 / 曲柄共用的单选列表弹窗：整行点选，选中项标题加粗，确定回填、取消丢弃 */
    private void showPickDialog(final boolean isWheel) {
        DialogPickListBinding d =
                DialogPickListBinding.inflate(LayoutInflater.from(requireContext()));

        String[][] data = isWheel ? WHEELS : CRANKS;
        d.tvPickTitle.setText(isWheel ? "选择轮径" : "选择曲柄长度");
        // 右上「轮胎周长」只轮径有；曲柄无副文案，隐藏表头
        d.tvPickHeader.setVisibility(isWheel ? View.VISIBLE : View.GONE);

        final int[] temp = {isWheel ? wheelIndex : crankIndex};
        // 打开时先记住当前选中项，稍后把列表滚到它、让用户一眼看到已选值（否则默认停在列表顶部）
        final int initial = temp[0];
        final TextView[] titles = new TextView[data.length];
        final RadioButton[] radios = new RadioButton[data.length];
        LayoutInflater inflater = LayoutInflater.from(requireContext());

        for (int i = 0; i < data.length; i++) {
            final int index = i;
            View row = inflater.inflate(R.layout.item_pick_row, d.llPickList, false);
            TextView title = row.findViewById(R.id.tv_pick_title);
            TextView value = row.findViewById(R.id.tv_pick_value);
            RadioButton radio = row.findViewById(R.id.rb_pick);
            title.setText(data[i][0]);
            if (data[i][1].isEmpty()) {
                value.setVisibility(View.GONE);
            } else {
                value.setText(data[i][1]);
            }
            row.setOnClickListener(view -> applyPick(titles, radios, temp, index));
            d.llPickList.addView(row);
            titles[i] = title;
            radios[i] = radio;
        }
        applyPick(titles, radios, temp, temp[0]);
        // 布局完成后把选中行滚到可视区顶部（getChildAt 下标即数据下标，行按序 inflate）。
        // ScrollView 会自动夹到最大滚动量：曲柄这类短列表因此贴到底，选中项上方露出上一行一角，与设计稿一致。
        d.svPickList.post(() -> {
            View sel = d.llPickList.getChildAt(initial);
            if (sel != null) {
                d.svPickList.scrollTo(0, sel.getTop());
            }
        });

        d.btnPickCancel.setOnClickListener(view -> dismissDialog());
        d.btnPickConfirm.setOnClickListener(view -> {
            if (isWheel) {
                wheelIndex = temp[0];
                binding.tvBikeWheel.setText(WHEELS[wheelIndex][0] + " (" + WHEELS[wheelIndex][1] + ")");
            } else {
                crankIndex = temp[0];
                binding.tvBikeCrank.setText(CRANKS[crankIndex][0]);
            }
            dismissDialog();
        });

        shownDialog = new AlertDialog.Builder(requireContext())
                .setView(d.getRoot())
                .create();
        if (shownDialog.getWindow() != null) {
            shownDialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        }
        shownDialog.show();
    }

    /** 清掉其它项、点亮目标项：圆环随 checked 自动切，选中项标题加粗（TextView 无 state_checked，代码切） */
    private void applyPick(TextView[] titles, RadioButton[] radios, int[] temp, int index) {
        temp[0] = index;
        for (int i = 0; i < radios.length; i++) {
            boolean checked = i == index;
            radios[i].setChecked(checked);
            titles[i].getPaint().setFakeBoldText(checked);
            titles[i].invalidate();
        }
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
