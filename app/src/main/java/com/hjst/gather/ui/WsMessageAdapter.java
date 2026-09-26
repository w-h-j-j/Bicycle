package com.hjst.gather.ui;

import android.view.LayoutInflater;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.RecyclerView;

import com.hjst.gather.R;
import com.hjst.gather.databinding.ItemWsMessageBinding;
import com.hjst.gather.model.WsMessage;

import java.util.ArrayList;
import java.util.List;

/**
 * 长连接测试页的消息流适配器。
 *
 * <p>特点：<b>追加式</b>刷新（新消息插入到列表末尾），按消息方向着色区分——
 * 上行(蓝)、下行(绿)、系统事件(橙)。数据量小且只在尾部增长，因此用轻量的
 * {@code notifyItem*} 局部刷新，未引入 DiffUtil。</p>
 */
public class WsMessageAdapter extends RecyclerView.Adapter<WsMessageAdapter.ViewHolder> {

    /** 各类型对应的展示前缀，下标与 {@link WsMessage} 的 TYPE_* 常量严格对齐 */
    private static final String[] PREFIX = {"发送", "接收", "系统"};

    /** 数据源：按时间顺序累积的消息记录 */
    private final List<WsMessage> items = new ArrayList<>();

    /**
     * 尾部追加一条消息，只重绘新增项。滚动到底部由调用方（页面）负责。
     */
    public void append(WsMessage message) {
        items.add(message);
        notifyItemInserted(items.size() - 1);
    }

    /**
     * 移除指定位置条目（用于超出上限时裁剪最旧记录）。
     * 删除后其后的条目下标整体前移，需再刷新剩余区间，避免复用错位的旧数据。
     */
    public void removeItemAt(int position) {
        if (position < 0 || position >= items.size()) return;
        items.remove(position);
        notifyItemRemoved(position);
        // 位置整体前移，刷新剩余区间避免错位
        notifyItemRangeChanged(position, items.size() - position);
    }

    /**
     * 清空全部消息，批量通知移除区间。
     */
    public void clear() {
        int size = items.size();
        items.clear();
        notifyItemRangeRemoved(0, size);
    }

    @NonNull
    @Override
    public ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        ItemWsMessageBinding binding = ItemWsMessageBinding.inflate(
                LayoutInflater.from(parent.getContext()), parent, false);
        return new ViewHolder(binding);
    }

    /**
     * 绑定单条消息：设置"前缀+时间"元信息、正文，并按方向给正文着色。
     */
    @Override
    public void onBindViewHolder(@NonNull ViewHolder holder, int position) {
        WsMessage msg = items.get(position);
        holder.binding.tvMeta.setText(PREFIX[msg.getType()] + " " + msg.getTime());
        holder.binding.tvContent.setText(msg.getContent());

        // 方向 → 颜色：上行蓝、下行绿、系统橙
        int colorRes;
        if (msg.getType() == WsMessage.TYPE_SEND) {
            colorRes = R.color.ws_send;
        } else if (msg.getType() == WsMessage.TYPE_RECEIVE) {
            colorRes = R.color.ws_receive;
        } else {
            colorRes = R.color.ws_system;
        }
        holder.binding.tvContent.setTextColor(
                ContextCompat.getColor(holder.itemView.getContext(), colorRes));
    }

    @Override
    public int getItemCount() {
        return items.size();
    }

    /** 用 ViewBinding 缓存条目内控件引用，免去 findViewById */
    static class ViewHolder extends RecyclerView.ViewHolder {

        final ItemWsMessageBinding binding;

        ViewHolder(ItemWsMessageBinding binding) {
            super(binding.getRoot());
            this.binding = binding;
        }
    }
}
