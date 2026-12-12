package com.hjst.gather.ui;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.RecyclerView;

import com.hjst.gather.R;
import com.hjst.gather.databinding.ItemWifiNetworkBinding;
import com.hjst.gather.wifi.SecurityType;
import com.hjst.gather.wifi.WifiNetworkItem;

import java.util.ArrayList;
import java.util.List;

/**
 * 周边网络列表适配器（只承载「其他网络」，已连接项由页面顶部卡片展示）。
 * <p>
 * 「连接中」是瞬态 UI 状态，存在本 Adapter 的 connectingSsid 字段而非数据模型：
 * 扫描刷新会重建模型列表，若把等待态放模型里会被刷新抹掉（上一版的坑）。
 */
public class WifiNetworkAdapter extends RecyclerView.Adapter<WifiNetworkAdapter.ViewHolder> {

    public interface OnItemClickListener {
        void onItemClick(WifiNetworkItem item);
    }

    private final List<WifiNetworkItem> items = new ArrayList<>();
    private String connectingSsid;
    private OnItemClickListener clickListener;

    public void setOnItemClickListener(OnItemClickListener listener) {
        this.clickListener = listener;
    }

    /** 提交新扫描快照（整体刷新，列表量级小无需 DiffUtil） */
    public void submit(List<WifiNetworkItem> newItems) {
        items.clear();
        if (newItems != null) {
            items.addAll(newItems);
        }
        notifyDataSetChanged();
    }

    /** 设置/清除连接中目标；传 null 清态 */
    public void setConnecting(String ssid) {
        this.connectingSsid = ssid;
        notifyDataSetChanged();
    }

    public String getConnectingSsid() {
        return connectingSsid;
    }

    public boolean isConnecting() {
        return connectingSsid != null;
    }

    @NonNull
    @Override
    public ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        ItemWifiNetworkBinding binding = ItemWifiNetworkBinding.inflate(
                LayoutInflater.from(parent.getContext()), parent, false);
        return new ViewHolder(binding);
    }

    @Override
    public void onBindViewHolder(@NonNull ViewHolder holder, int position) {
        WifiNetworkItem item = items.get(position);
        ItemWifiNetworkBinding b = holder.binding;

        b.sigBars.setLevel(item.bars);
        b.tvSsid.setText(item.ssid);
        b.tvRssi.setText(item.rssi + " dBm");

        boolean connecting = item.ssid.equals(connectingSsid);
        if (connecting) {
            // 等待态：淡蓝「连接中」徽标 + 转圈，用户不必盯着弹窗
            b.tvBadge.setVisibility(View.VISIBLE);
            b.tvBadge.setText("连接中");
            b.tvBadge.setBackgroundResource(R.drawable.bg_wifi_badge_ing);
            b.tvBadge.setTextColor(ContextCompat.getColor(b.getRoot().getContext(), R.color.wifi_accent));
            b.pbConnecting.setVisibility(View.VISIBLE);
        } else if (item.security == SecurityType.OPEN) {
            b.tvBadge.setVisibility(View.GONE);
            b.pbConnecting.setVisibility(View.GONE);
        } else {
            b.tvBadge.setVisibility(View.VISIBLE);
            b.tvBadge.setText("加密");
            b.tvBadge.setBackgroundResource(R.drawable.bg_wifi_badge_enc);
            b.tvBadge.setTextColor(ContextCompat.getColor(b.getRoot().getContext(), R.color.wifi_badge_enc_text));
            b.pbConnecting.setVisibility(View.GONE);
        }
        b.ivLock.setVisibility(item.security == SecurityType.OPEN ? View.GONE : View.VISIBLE);

        b.getRoot().setOnClickListener(v -> {
            if (clickListener != null) {
                clickListener.onItemClick(item);
            }
        });
    }

    @Override
    public int getItemCount() {
        return items.size();
    }

    static class ViewHolder extends RecyclerView.ViewHolder {
        final ItemWifiNetworkBinding binding;

        ViewHolder(ItemWifiNetworkBinding binding) {
            super(binding.getRoot());
            this.binding = binding;
        }
    }
}