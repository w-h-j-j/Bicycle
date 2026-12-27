package com.hjst.gather.ui;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import com.hjst.gather.R;

/**
 * 通知面板（FragmentNotify）的 ViewPager2 适配器：三页各是一个写死的布局，没有数据可绑。
 *
 * <p>页内卡片的点击不写在 Fragment 里去找 findViewById —— ViewPager2 的页面挂在内部
 * RecyclerView 上，页面视图会随滑动回收，从外部按 id 取既不可靠也没必要。这里在
 * {@link #onBindViewHolder} 里按页把可点控件的 id 表遍历一遍，统一回调到
 * {@link OnPageItemClickListener}，Fragment 只需按 id 分支。
 */
public class NotifyPageAdapter extends RecyclerView.Adapter<NotifyPageAdapter.PageHolder> {

    /** 页序即数组下标：0 设置、1 设备连接、2 消息 */
    private static final int[] PAGE_LAYOUTS = {
            R.layout.notify_page_settings,
            R.layout.notify_page_device,
            R.layout.notify_page_message
    };

    /** 每页里需要注册监听的卡片 id，与 PAGE_LAYOUTS 一一对应 */
    private static final int[][] PAGE_CLICK_IDS = {
            {R.id.card_wifi, R.id.tile_display, R.id.tile_compass,
                    R.id.card_activity, R.id.card_route, R.id.card_sensor},
            {R.id.tile_bluetooth, R.id.card_device, R.id.card_music},
            {R.id.card_firmware, R.id.card_training}
    };

    private final OnPageItemClickListener itemClickListener;

    public NotifyPageAdapter(OnPageItemClickListener itemClickListener) {
        this.itemClickListener = itemClickListener;
    }

    @NonNull
    @Override
    public PageHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        //attachToRoot 必须为 false，ViewPager2 会自己给页面套 MATCH_PARENT 的 LayoutParams
        View page = LayoutInflater.from(parent.getContext())
                .inflate(PAGE_LAYOUTS[viewType], parent, false);
        return new PageHolder(page);
    }

    @Override
    public void onBindViewHolder(@NonNull PageHolder holder, int position) {
        for (final int id : PAGE_CLICK_IDS[position]) {
            View card = holder.itemView.findViewById(id);
            if (card == null) {
                continue;
            }
            card.setOnClickListener(v -> {
                if (itemClickListener != null) {
                    itemClickListener.onNotifyItemClick(position, id);
                }
            });
        }
    }

    /** 三页布局不同，viewType 直接用作页序，RecyclerView 才会按页分别复用 */
    @Override
    public int getItemViewType(int position) {
        return position;
    }

    @Override
    public int getItemCount() {
        return PAGE_LAYOUTS.length;
    }

    static class PageHolder extends RecyclerView.ViewHolder {

        PageHolder(@NonNull View itemView) {
            super(itemView);
        }
    }

    /**
     * 页内卡片点击回调。
     *
     * @param page  页序，见 {@link #PAGE_LAYOUTS}
     * @param viewId 被点的卡片 id
     */
    public interface OnPageItemClickListener {
        void onNotifyItemClick(int page, int viewId);
    }
}
