package com.hjst.gather.sensor;

import android.os.SystemClock;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.RecyclerView;

import com.hjst.gather.R;

import java.util.ArrayList;
import java.util.List;

/**
 * 列表页已保存传感器适配器。
 *
 * <p>行内容全部现查 {@link SensorBleManager}（链路状态 + 最新读数），不另存副本：
 * 页面每秒 ticker 调 {@link #notifyDataSetChanged()} 即可刷新实时值与停发归零。
 * 列表规模只有几台，全量重绑开销可忽略，不引 DiffUtil。</p>
 */
public class SavedSensorAdapter extends RecyclerView.Adapter<SavedSensorAdapter.Holder> {

    public interface Callback {
        /** 整行点击：未连接→连接，已连接→手动断开 */
        void onToggle(SavedSensor sensor);

        /** 删除键点击：页面弹确认后调 Manager 摘除 */
        void onDelete(SavedSensor sensor);
    }

    /** 读数算"实时"的窗口：链路就绪但超过此时长没有新帧，就按无实时值处理 */
    private static final long LIVE_STALE_MS = 4_000L;

    private final SensorBleManager manager;
    private final Callback callback;
    private final List<SavedSensor> items = new ArrayList<>();

    public SavedSensorAdapter(SensorBleManager manager, Callback callback) {
        this.manager = manager;
        this.callback = callback;
    }

    public void submit(List<SavedSensor> list) {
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
                .inflate(R.layout.item_saved_sensor, parent, false);
        return new Holder(v);
    }

    @Override
    public void onBindViewHolder(@NonNull Holder h, int position) {
        SavedSensor s = items.get(position);
        String name = s.name == null || s.name.isEmpty() ? s.mac : s.name;
        String typeLabel = s.type == null ? "" : " · " + s.type.label;
        h.tvName.setText(name + typeLabel);
        h.tvMac.setText(s.mac);

        int state = manager.linkState(s.mac);
        h.tvState.setText(SensorBleManager.stateName(state));
        h.tvState.setTextColor(ContextCompat.getColor(h.itemView.getContext(), stateColor(state)));

        // 实时值：仅链路就绪且读数新鲜时显示；停发超时按类型给占位
        // （CSC/CP 静置归 0，HR 摘下发才归 --，不能一律显示 0 让人误以为戴上了）
        SensorReading r = manager.latestReading(s.mac);
        boolean live = state == SensorBleManager.STATE_READY && r != null
                && SystemClock.elapsedRealtime() - r.timestampMs < LIVE_STALE_MS;
        h.tvValue.setText(live ? r.liveText() : SensorReading.idleText(s.type));
        h.tvValue.setTextColor(ContextCompat.getColor(h.itemView.getContext(), valueColor(s.type)));

        h.itemView.setOnClickListener(v -> callback.onToggle(s));
        h.btnDel.setOnClickListener(v -> callback.onDelete(s));
    }

    /** 各类型自己的数字配色：新增传感器在 SensorType 里加枚举后，这里补一个 case */
    private static int valueColor(SensorType type) {
        if (type == null) {
            return R.color.sensor_speed_text;
        }
        switch (type) {
            case HR:
                return R.color.sensor_hr_text;
            case POWER:
                return R.color.sensor_power_text;
            case CSC:
            default:
                return R.color.sensor_speed_text;
        }
    }

    /** 链路状态对应的文字色 */
    private static int stateColor(int state) {
        switch (state) {
            case SensorBleManager.STATE_CONNECTED:
            case SensorBleManager.STATE_READY:
                return R.color.sensor_state_ready;
            case SensorBleManager.STATE_CONNECTING:
            case SensorBleManager.STATE_SUBSCRIBING:
                return R.color.sensor_state_wait;
            default:
                return R.color.sensor_state_off;
        }
    }

    @Override
    public int getItemCount() {
        return items.size();
    }

    static class Holder extends RecyclerView.ViewHolder {
        final TextView tvName;
        final TextView tvState;
        final TextView tvMac;
        final TextView tvValue;
        final ImageView btnDel;

        Holder(@NonNull View itemView) {
            super(itemView);
            tvName = itemView.findViewById(R.id.tv_name);
            tvState = itemView.findViewById(R.id.tv_state);
            tvMac = itemView.findViewById(R.id.tv_mac);
            tvValue = itemView.findViewById(R.id.tv_value);
            btnDel = itemView.findViewById(R.id.btn_del);
        }
    }
}