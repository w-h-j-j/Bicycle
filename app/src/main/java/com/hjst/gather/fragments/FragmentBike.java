package com.hjst.gather.fragments;

import android.app.Dialog;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.RadioButton;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.databinding.DataBindingUtil;
import androidx.fragment.app.Fragment;

import com.hjst.gather.R;
import com.hjst.gather.databinding.FragmentBikeBinding;
import com.hjst.gather.databinding.SheetBikeActionBinding;

import java.util.ArrayList;
import java.util.List;

/**
 * 我的自行车页（我的资料 → 自行车参数）：车辆卡片列表 + 底部「← 返回 / ＋ 添加」。
 *
 * <p>只管界面：进页面按数据把 item_bike 逐张 inflate 进 ll_bike_list，点整卡选中
 * （选中卡换青绿描边底 + 实心环，其余复位），点卡片右上 ⋮ 弹编辑 / 删除底部面板。
 * 这里用两份设计稿示例车辆占位；真实车辆增删改查、当前车持久化属业务。尺寸一律 px 写死。
 */
public class FragmentBike extends Fragment implements View.OnClickListener {

    private static final String TAG = "FragmentBike";

    private FragmentBikeBinding binding;
    /** 底部动作面板：页面退场释放，避免窗口泄漏 */
    private Dialog actionSheet;
    /** 示例车辆数据（真实来源为业务），下标即选中态 */
    private final List<BikeInfo> bikes = new ArrayList<>();
    private int selectedIndex = 0;
    /** 与 bikes 同步的卡片视图，切选中时遍历刷背景与圆环 */
    private final List<View> cards = new ArrayList<>();

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        binding = DataBindingUtil.inflate(inflater, R.layout.fragment_bike, container, false);
        return binding.getRoot();
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        initView();
    }

    private void initView() {
        // 设计稿示例：gg 选中、gf 未选
        bikes.add(new BikeInfo("gg", "700c × 25", "170.0 mm"));
        bikes.add(new BikeInfo("gf", "700c × 25", "170.0 mm"));
        selectedIndex = 0;

        binding.btnBikeBack.setOnClickListener(this);
        binding.btnBikeAdd.setOnClickListener(this);

        rebuildList();
    }

    /** 按 bikes 重建卡片列表：inflate item_bike、绑点击、填文案，再统一刷一次选中态 */
    private void rebuildList() {
        binding.llBikeList.removeAllViews();
        cards.clear();
        LayoutInflater inflater = LayoutInflater.from(requireContext());
        for (int i = 0; i < bikes.size(); i++) {
            final int index = i;
            BikeInfo info = bikes.get(i);
            View card = inflater.inflate(R.layout.item_bike, binding.llBikeList, false);

            TextView name = card.findViewById(R.id.tv_bike_name);
            TextView wheel = card.findViewById(R.id.tv_bike_wheel);
            TextView crank = card.findViewById(R.id.tv_bike_crank);
            name.setText(info.name);
            wheel.setText("轮径：" + info.wheel);
            crank.setText("曲柄长度：" + info.crank);

            // 整卡点击=选中；⋮ 自身可点=弹面板，事件不冒泡到整卡
            card.setOnClickListener(v -> selectBike(index));
            card.findViewById(R.id.btn_bike_more).setOnClickListener(v -> showActionSheet(index));

            binding.llBikeList.addView(card);
            cards.add(card);
        }
        applySelection();
    }

    private void selectBike(int index) {
        selectedIndex = index;
        applySelection();
        // 选中车辆下发给运动记录：业务待接
    }

    /** 选中卡换青绿描边底 + 点亮圆环，其余用默认卡底 + 空环 */
    private void applySelection() {
        for (int i = 0; i < cards.size(); i++) {
            View card = cards.get(i);
            boolean selected = i == selectedIndex;
            card.setBackgroundResource(selected
                    ? R.drawable.bg_bike_card_selected : R.drawable.bg_settings_card);
            ((RadioButton) card.findViewById(R.id.rb_bike)).setChecked(selected);
        }
    }

    /** 底部动作面板：编辑跳到添加页（带 index 复用同页），删除从列表移除后重建 */
    private void showActionSheet(final int index) {
        SheetBikeActionBinding sheet =
                SheetBikeActionBinding.inflate(LayoutInflater.from(requireContext()));

        actionSheet = new Dialog(requireContext(), R.style.SettingsSheetDialog);
        actionSheet.setContentView(sheet.getRoot());

        sheet.sheetMask.setOnClickListener(v -> dismissSheet());
        sheet.actEdit.setOnClickListener(v -> {
            dismissSheet();
            // 编辑：复用添加页，业务真正回填待接（这里仅示意跳转）
            openAddPage();
        });
        sheet.actDelete.setOnClickListener(v -> {
            dismissSheet();
            // 删除：从示例列表移除并重建；真实删除属业务
            if (index >= 0 && index < bikes.size()) {
                bikes.remove(index);
                selectedIndex = Math.min(selectedIndex, Math.max(0, bikes.size() - 1));
                rebuildList();
            }
        });

        actionSheet.show();
    }

    private void dismissSheet() {
        if (actionSheet != null) {
            actionSheet.dismiss();
            actionSheet = null;
        }
    }

    private void openAddPage() {
        requireActivity().getSupportFragmentManager().beginTransaction()
                .replace(R.id.fragment_container, new FragmentBikeAdd(), "FragmentBikeAdd")
                .addToBackStack(null)
                .commit();
    }

    @Override
    public void onClick(View v) {
        if (v == binding.btnBikeBack) {
            // 返回上一级（我的资料）：本页是入栈打开的，弹回退栈即可
            getParentFragmentManager().popBackStack();
        } else if (v == binding.btnBikeAdd) {
            openAddPage();
        }
    }

    @Override
    public void onDestroyView() {
        dismissSheet();
        binding = null;
        cards.clear();
        bikes.clear();
        super.onDestroyView();
    }

    /** 车辆条目：名称 / 轮径 / 曲柄长度（真实字段与单位换算属业务） */
    private static class BikeInfo {
        final String name;
        final String wheel;
        final String crank;

        BikeInfo(String name, String wheel, String crank) {
            this.name = name;
            this.wheel = wheel;
            this.crank = crank;
        }
    }
}
