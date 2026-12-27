package com.hjst.gather.sensor;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import com.hjst.gather.R;

import java.util.ArrayList;
import java.util.List;

/**
 * 搜索页扫描结果适配器：只收识别出类型的条目（页面过滤后 submit）。
 *
 * <p>整行点击即"保存并连接"（{@link SensorBleManager#saveSensor}），
 * 已保存设备行尾挂绿标，点击等价重连。扫描合并上屏由 Manager 节流，这里全量重绑。</p>
 */
public class SensorScanAdapter extends RecyclerView.Adapter<SensorScanAdapter.Holder> {

    public interface Callback {
        void onPick(SensorScanItem item);
    }

    private final SensorBleManager manager;
    private final Callback callback;
    private final List<SensorScanItem> items = new ArrayList<>();

    public SensorScanAdapter(SensorBleManager manager, Callback callback) {
        this.manager = manager;
        this.callback = callback;
    }

    public void submit(List<SensorScanItem> list) {
        items.clear();
        if (list != null) {
            items.addAll(list);
        }
        notifyDataSetChanged();
    }

    @NonNull
    @Override
    public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View v = LayoutInflater.from(parent.getContext())
                .inflate(R.layout.item_sensor_scan, parent, false);
        return new Holder(v);
    }

    @Override
    public void onBindViewHolder(@NonNull Holder h, int position) {
        SensorScanItem item = items.get(position);
        h.tvName.setText(item.title());
        h.tvRssi.setText(item.rssiText());
        h.tvMeta.setText(item.metaText());
        h.tvSaved.setVisibility(manager.isSaved(item.address) ? View.VISIBLE : View.GONE);
        h.itemView.setOnClickListener(v -> callback.onPick(item));
    }

    @Override
    public int getItemCount() {
        return items.size();
    }

    static class Holder extends RecyclerView.ViewHolder {
        final TextView tvName;
        final TextView tvRssi;
        final TextView tvMeta;
        final TextView tvSaved;

        Holder(@NonNull View itemView) {
            super(itemView);
            tvName = itemView.findViewById(R.id.tv_name);
            tvRssi = itemView.findViewById(R.id.tv_rssi);
            tvMeta = itemView.findViewById(R.id.tv_meta);
            tvSaved = itemView.findViewById(R.id.tv_saved);
        }
    }
}