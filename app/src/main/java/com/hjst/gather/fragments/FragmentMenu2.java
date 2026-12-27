package com.hjst.gather.fragments;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.databinding.DataBindingUtil;
import androidx.fragment.app.Fragment;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.ItemTouchHelper;
import androidx.recyclerview.widget.RecyclerView;

import com.elvishew.xlog.XLog;
import com.hjst.gather.R;
import com.hjst.gather.databinding.FragmentMenu2Binding;
import com.hjst.gather.model.Menu2ItemInfo;
import com.hjst.gather.ui.Menu2Adapter;

import java.util.ArrayList;
import java.util.List;

/**
 * 菜单2（两列功能菜单页）：RecyclerView + 底部半透明状态栏。
 *
 * <p>交互链路：
 * <ol>
 *   <li>长按任一 Item → {@link #enterEditMode()}：底部栏右侧浮出对勾、所有卡片开始轻微抖动；</li>
 *   <li>长按手势同时把这一项交给 ItemTouchHelper 抓住，之后可任意拖到别的格子，其余项自动让位；</li>
 *   <li>点对勾 → 保存当前 id 顺序到 SharedPreferences 并退出编辑态；</li>
 *   <li>点返回箭头 → 编辑态下等于「放弃本次改动」（按存档重排回原位），非编辑态才真正退到上一页。</li>
 * </ol>
 *
 * <p>记忆只存顺序（id 序列），不存别的东西：下次进来 {@link #applySavedOrder()} 按存档重排，
 * 存档里没有的新菜单项按默认顺序接到末尾，因此加项不会打乱用户已经排好的相对位置。
 *
 * <p>界面阶段只做点击初始化：Item 点击只打日志分发，真正的页面跳转由业务在
 * {@link Menu2ItemInfo#getFragmentClassName()} 上接。
 */
public class FragmentMenu2 extends Fragment implements View.OnClickListener {

    private static final String TAG = "FragmentMenu2";

    /** 顺序存档：单独一个 prefs 文件，只放一项，避免和别的页面混在一起 */
    private static final String PREFS_NAME = "menu2";
    private static final String KEY_ORDER = "item_order";

    /** 被抓起来的卡片放大比例：1.06 既能看出「拿在手上了」，又不至于把相邻格子挤变形 */
    private static final float DRAG_SCALE = 1.06f;
    /** 被抓起时的抬起高度（px），配合缩放做出浮起效果 */
    private static final float DRAG_ELEVATION = 10f;

    private FragmentMenu2Binding binding;
    private final List<Menu2ItemInfo> items = new ArrayList<>();
    private Menu2Adapter adapter;
    private ItemTouchHelper itemTouchHelper;
    /** 是否处于长按进入的拖动模式 */
    private boolean editing;

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        binding = DataBindingUtil.inflate(inflater, R.layout.fragment_menu2, container, false);
        return binding.getRoot();
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);

        initView();
    }

    private void initView() {

        // 数据：默认顺序 = 设计稿顺序，再按存档重排
        items.addAll(defaultItems());
        applySavedOrder();

        binding.rvMenu2.setLayoutManager(new GridLayoutManager(requireContext(), 2));
        adapter = new Menu2Adapter(items);
        // 点击：界面阶段只分发，业务在此接 item.getFragmentClassName() 的跳转
        adapter.setOnItemClickListener(new Menu2Adapter.OnItemClickListener() {
            @Override
            public void onItemClick(Menu2ItemInfo item, int position) {
                XLog.d(TAG + "   点击 Item：" + item.getTitle() + " pos=" + position);
            }
        });
        // 长按：先进编辑态（抖动 + 出对勾），再把这一项抓起来
        adapter.setOnItemLongClickListener(new Menu2Adapter.OnItemLongClickListener() {
            @Override
            public void onItemLongClick(Menu2Adapter.Holder holder, int position) {
                enterEditMode();
                if (itemTouchHelper != null) {
                    itemTouchHelper.startDrag(holder);
                }
            }
        });
        binding.rvMenu2.setAdapter(adapter);
        attachDragHelper();

        // 底部状态栏：左返回、右对勾（对勾只在编辑态可见）
        binding.ivMenu2Back.setOnClickListener(this);
        binding.ivMenu2Check.setOnClickListener(this);
        binding.ivMenu2Check.setVisibility(View.GONE);
    }

    /** 设计稿默认顺序：路线 / 训练 / 指南针 / 活动模式 / 我的资料 / 历史记录 / 传感器 / 系统设置 / APP / WiFi / Store / 扩展 */
    private List<Menu2ItemInfo> defaultItems() {
        List<Menu2ItemInfo> list = new ArrayList<>();
        list.add(new Menu2ItemInfo("route", R.drawable.ic_menu2_route, "路线"));
        list.add(new Menu2ItemInfo("train", R.drawable.ic_menu2_train, "训练"));
        list.add(new Menu2ItemInfo("compass", R.drawable.ic_menu2_compass, "指南针"));
        list.add(new Menu2ItemInfo("activity", R.drawable.ic_menu2_activity, "活动模式"));
        list.add(new Menu2ItemInfo("profile", R.drawable.ic_menu2_person, "我的资料"));
        list.add(new Menu2ItemInfo("history", R.drawable.ic_menu2_history, "历史记录"));
        list.add(new Menu2ItemInfo("sensor", R.drawable.ic_sensor, "传感器"));
        // 系统设置带红点：设计稿里唯一一项有待处理事项。齿轮用描边版，
        // 工程原有的 ic_settings 是实心齿轮，放在这排线稿图标里会明显偏重
        list.add(new Menu2ItemInfo("settings", R.drawable.ic_menu2_settings, "系统设置", true, null));
        list.add(new Menu2ItemInfo("app", R.drawable.ic_apps, "APP"));
        list.add(new Menu2ItemInfo("wifi", R.drawable.ic_wifi, "WiFi"));
        list.add(new Menu2ItemInfo("store", R.drawable.ic_menu2_store, "Store"));
        list.add(new Menu2ItemInfo("extend", R.drawable.ic_menu2_extend, "扩展"));
        return list;
    }

    /**
     * 挂拖拽助手。四向都能拖（两列网格只能上下拖的话，跨列就换不了位）。
     *
     * <p>{@code isLongPressDragEnabled()} 关掉是必须的：默认实现会在长按时直接开始拖动，
     * 我们的「进入编辑态」这一步就丢了；改成手动 startDrag，顺序由长按回调里那两行保证。
     */
    private void attachDragHelper() {
        ItemTouchHelper.Callback callback = new ItemTouchHelper.Callback() {

            @Override
            public int getMovementFlags(@NonNull RecyclerView recyclerView,
                                        @NonNull RecyclerView.ViewHolder viewHolder) {
                // 非编辑态返回 0 标志：ItemTouchHelper 不接管任何手势，列表照常滚动
                int dragDirs = editing
                        ? (ItemTouchHelper.UP | ItemTouchHelper.DOWN
                                | ItemTouchHelper.LEFT | ItemTouchHelper.RIGHT)
                        : 0;
                return makeMovementFlags(dragDirs, 0);
            }

            @Override
            public boolean onMove(@NonNull RecyclerView recyclerView,
                                  @NonNull RecyclerView.ViewHolder from,
                                  @NonNull RecyclerView.ViewHolder target) {
                adapter.onItemMove(from.getBindingAdapterPosition(), target.getBindingAdapterPosition());
                return true;
            }

            @Override
            public void onSwiped(@NonNull RecyclerView.ViewHolder viewHolder, int direction) {
                // 不支持侧滑删除
            }

            @Override
            public boolean isLongPressDragEnabled() {
                return false;
            }

            @Override
            public void onSelectedChanged(@Nullable RecyclerView.ViewHolder viewHolder, int actionState) {
                super.onSelectedChanged(viewHolder, actionState);
                if (actionState == ItemTouchHelper.ACTION_STATE_DRAG && viewHolder != null) {
                    // 只有手上这一项停抖并浮起，其余项继续抖，才能看出「拿起来 / 还在那儿」
                    if (viewHolder instanceof Menu2Adapter.Holder) {
                        ((Menu2Adapter.Holder) viewHolder).stopJiggle();
                    }
                    viewHolder.itemView.setScaleX(DRAG_SCALE);
                    viewHolder.itemView.setScaleY(DRAG_SCALE);
                    viewHolder.itemView.setElevation(DRAG_ELEVATION);
                }
            }

            @Override
            public void clearView(@NonNull RecyclerView recyclerView,
                                  @NonNull RecyclerView.ViewHolder viewHolder) {
                super.clearView(recyclerView, viewHolder);
                viewHolder.itemView.setScaleX(1f);
                viewHolder.itemView.setScaleY(1f);
                viewHolder.itemView.setElevation(0f);
                if (viewHolder instanceof Menu2Adapter.Holder) {
                    ((Menu2Adapter.Holder) viewHolder).setJiggle(editing);
                }
            }
        };
        itemTouchHelper = new ItemTouchHelper(callback);
        itemTouchHelper.attachToRecyclerView(binding.rvMenu2);
    }

    /** 进入拖动模式：抖动 + 显示对勾。重复调用无副作用（拖动中每项都会长按一次以上） */
    private void enterEditMode() {
        if (editing) return;

        editing = true;
        adapter.setEditing(true);
        adapter.refreshJiggle(binding.rvMenu2);
        binding.ivMenu2Check.setVisibility(View.VISIBLE);
        XLog.d(TAG + "   进入拖动模式");
    }

    /**
     * 退出拖动模式。
     *
     * @param save true = 对勾（落盘当前顺序）；false = 返回箭头（丢弃本次改动，回到存档顺序）
     */
    private void exitEditMode(boolean save) {
        if (!editing) return;

        editing = false;
        adapter.setEditing(false);
        if (save) {
            saveOrder();
        } else {
            // 放弃改动：数据源整个换成「默认顺序 + 存档」，比逐项还原简单且不会漏
            items.clear();
            items.addAll(defaultItems());
            applySavedOrder();
            adapter.notifyDataSetChanged();
        }
        // notifyDataSetChanged 之后 child 会被重新绑定，这里再刷一次覆盖当前屏上未重建的项
        adapter.refreshJiggle(binding.rvMenu2);
        binding.ivMenu2Check.setVisibility(View.GONE);
        XLog.d(TAG + "   退出拖动模式，save=" + save);
    }

    /** 落盘当前顺序（只存 id，逗号分隔） */
    private void saveOrder() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(items.get(i).getId());
        }
        prefs().edit().putString(KEY_ORDER, sb.toString()).apply();
    }

    /**
     * 按存档重排。
     *
     * <p>做法是「从当前列表里按存档顺序逐个摘出来」而不是按下标取值：存档里的 id 若已被删除
     * 就自然跳过，没出现在存档里的新项最后整体接到尾部，两种情况都不用额外判空。
     */
    private void applySavedOrder() {
        String saved = prefs().getString(KEY_ORDER, null);
        if (saved == null || saved.isEmpty()) return;

        List<Menu2ItemInfo> rest = new ArrayList<>(items);
        List<Menu2ItemInfo> sorted = new ArrayList<>(rest.size());
        for (String id : saved.split(",")) {
            for (int i = 0; i < rest.size(); i++) {
                if (rest.get(i).getId().equals(id)) {
                    sorted.add(rest.remove(i));
                    break;
                }
            }
        }
        sorted.addAll(rest);
        items.clear();
        items.addAll(sorted);
    }

    private SharedPreferences prefs() {
        return requireContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    @Override
    public void onClick(View v) {
        if (v == binding.ivMenu2Back) {
            if (editing) {
                // 编辑态下箭头 = 取消本次拖动，不保存
                exitEditMode(false);
            } else {
                // 交给 Activity 统一处理：有回退栈先弹栈，没有就回主网格菜单
                requireActivity().onBackPressed();
            }
        } else if (v == binding.ivMenu2Check) {
            // 对勾 = 保存并退出
            exitEditMode(true);
        }
    }

    @Override
    public void onDestroyView() {
        // 先停动画再置空 binding：ObjectAnimator 持有 itemView，视图销毁后还在跑就是泄漏
        if (adapter != null && binding != null) {
            adapter.setEditing(false);
            adapter.refreshJiggle(binding.rvMenu2);
        }
        binding = null;
        adapter = null;
        itemTouchHelper = null;
        super.onDestroyView();
    }
}
