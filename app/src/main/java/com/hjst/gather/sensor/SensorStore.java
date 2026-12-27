package com.hjst.gather.sensor;

import android.content.Context;
import android.content.SharedPreferences;

import com.elvishew.xlog.XLog;
import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.List;

/**
 * 已保存传感器的 SP 持久化（Gson JSON 整表读写）。
 *
 * <p>整表而非逐条键：列表规模只有几台，整表读写最简单且天然保序；
 * 解析失败按空表处理并告警，绝不因脏数据让页面崩溃。</p>
 */
public class SensorStore {

    private static final String TAG = "SENSOR_STORE";
    private static final String PREF_NAME = "sensor_store";
    private static final String KEY_SENSORS = "saved_sensors";
    private static final String KEY_WHEEL_CIRCUM = "wheel_circum_mm";

    /** 默认轮周长：700x25C 公路胎约 2105mm */
    public static final int DEFAULT_WHEEL_CIRCUM_MM = 2105;

    private final SharedPreferences sp;
    private final Gson gson = new Gson();
    private final Type listType = new TypeToken<List<SavedSensor>>() {
    }.getType();

    public SensorStore(Context context) {
        sp = context.getApplicationContext().getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
    }

    /** 读取保存列表（按保存时间升序），脏数据返回空表 */
    public List<SavedSensor> load() {
        String json = sp.getString(KEY_SENSORS, null);
        if (json == null || json.isEmpty()) {
            return new ArrayList<>();
        }
        try {
            List<SavedSensor> list = gson.fromJson(json, listType);
            return list == null ? new ArrayList<>() : list;
        } catch (Exception e) {
            XLog.e(TAG + " 保存列表解析失败，按空表处理: " + e);
            return new ArrayList<>();
        }
    }

    /** 新增或更新（按 MAC 去重），返回落盘后的列表 */
    public List<SavedSensor> upsert(SavedSensor sensor) {
        List<SavedSensor> list = load();
        for (int i = 0; i < list.size(); i++) {
            if (sensor.mac != null && sensor.mac.equals(list.get(i).mac)) {
                // 保留原保存时间，名字/类型以最新为准
                sensor.savedAtMs = list.get(i).savedAtMs;
                list.set(i, sensor);
                persist(list);
                return list;
            }
        }
        list.add(sensor);
        persist(list);
        return list;
    }

    /** 按 MAC 删除，返回落盘后的列表 */
    public List<SavedSensor> remove(String mac) {
        List<SavedSensor> list = load();
        for (int i = list.size() - 1; i >= 0; i--) {
            if (mac != null && mac.equals(list.get(i).mac)) {
                list.remove(i);
            }
        }
        persist(list);
        return list;
    }

    private void persist(List<SavedSensor> list) {
        sp.edit().putString(KEY_SENSORS, gson.toJson(list)).apply();
    }

    public int wheelCircumMm() {
        return sp.getInt(KEY_WHEEL_CIRCUM, DEFAULT_WHEEL_CIRCUM_MM);
    }

    public void setWheelCircumMm(int mm) {
        sp.edit().putInt(KEY_WHEEL_CIRCUM, mm).apply();
    }
}