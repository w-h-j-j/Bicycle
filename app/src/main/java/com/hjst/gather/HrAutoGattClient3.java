package com.hjst.gather;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.util.Log;

import androidx.core.app.ActivityCompat;

import java.util.List;
import java.util.UUID;

/**
 * 自动扫描识别标准心率服务(0x180D)心率带并订阅心率 Notify
 * 协议参考：Bluetooth SIG Heart Rate Service
 * 流程：扫描广播 -> 识别 0x180D 服务 -> GATT 连接 -> 发现服务 -> 开启特征通知 -> 接收心率包解析
 * 方案A：延时重试 + 最大重试次数，防止扫描风暴
 */
public class HrAutoGattClient3 {
    private static final String TAG = "HrAutoGattClient";

    // 心率服务 UUID
    public static final UUID UUID_HR_SERVICE = UUID.fromString("0000180d-0000-1000-8000-00805f9b34fb");
    // 心率测量特征，心率数据从这个特征通知上来
    public static final UUID UUID_HR_MEASUREMENT = UUID.fromString("00002a37-0000-1000-8000-00805f9b34fb");
    // CCCD 描述符，用来开启/关闭 characteristic notify
    public static final UUID UUID_CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    /**
     * 对外回调监听
     */
    public interface HrListener {
        /**
         * 扫描到设备回调
         * @param device 蓝牙设备
         * @param rssi 信号强度
         */
        void onDeviceFound(BluetoothDevice device, int rssi);

        /**
         * GATT 连接状态变更
         * @param connected true 已连接；false 断开
         * @param mac 设备mac地址
         */
        void onConnectionStateChange(boolean connected, String mac);

        /**
         * 收到解析后的心率数据
         * @param heartRate 心率 bpm
         * @param rrInterval RR 间期（ms）
         */
        void onHrData(int heartRate, int rrInterval);

        /**
         * 异常回调
         * @param msg 错误信息
         */
        void onError(String msg);
    }

    private final Context mContext;
    private BluetoothAdapter mBtAdapter;
    private BluetoothLeScanner mScanner;
    private BluetoothGatt mBluetoothGatt;
    private HrListener mListener;
    private final Handler mHandler = new Handler(Looper.getMainLooper());

    // 是否正在扫描
    private boolean mScanning = false;
    // 是否已经找到目标心率设备
    private boolean mHasFoundHrDevice = false;
    // 记录当前绑定的心率带 Mac，重连优先匹配这个地址
    private String mTargetMac = null;

    // 重连重试配置
    private static final long RETRY_DELAY_MS = 3000;
    private static final int MAX_RETRY_COUNT = 8;
    private int mRetryCount = 0;
    private final Runnable mRetryScanRunnable = this::startAutoScanConnect;

    /**
     * 构造方法
     * @param ctx 上下文，内部取 application context 防止内存泄漏
     */
    public HrAutoGattClient3(Context ctx) {
        mContext = ctx.getApplicationContext();
        Log.d(TAG, "构造函数，初始化 HrAutoGattClient");
        BluetoothManager bm = (BluetoothManager) mContext.getSystemService(Context.BLUETOOTH_SERVICE);
        if (bm != null) {
            mBtAdapter = bm.getAdapter();
            if (mBtAdapter != null) {
                mScanner = mBtAdapter.getBluetoothLeScanner();
                Log.d(TAG, "BluetoothAdapter、BLE 扫描器初始化成功");
            } else {
                Log.e(TAG, "BluetoothAdapter 为 null");
            }
        } else {
            Log.e(TAG, "BluetoothManager 为 null");
        }
    }

    /**
     * 设置外部监听回调
     * @param l 监听实例
     */
    public void setListener(HrListener l) {
        mListener = l;
        Log.d(TAG, "设置 HrListener");
    }

    /**
     * 清除已保存的目标 Mac，下次扫描重新选择任意心率带
     */
    public void clearTargetMac() {
        cancelPendingRetry();
        mTargetMac = null;
        mRetryCount = 0;
        Log.d(TAG, "清除目标 Mac，重置重试计数");
    }

    /**
     * 移除还没执行的重试扫描任务
     */
    private void cancelPendingRetry() {
        mHandler.removeCallbacks(mRetryScanRunnable);
    }

    /**
     * 入口方法：启动自动扫描 + 自动连接心率带
     */
    public void startAutoScanConnect() {
        cancelPendingRetry();

        // 扫描器为空，直接退出
        if (mScanner == null) {
            Log.w(TAG, "扫描器为 null，无法开始扫描");
            return;
        }
        // 避免重复启动扫描
        if (mScanning) {
            Log.w(TAG, "已经处于扫描中，跳过重复启动");
            return;
        }

        mHasFoundHrDevice = false;
        Log.d(TAG, "重置标记 mHasFoundHrDevice = false");

        // Android 12+ 需要 BLUETOOTH_SCAN 权限
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (ActivityCompat.checkSelfPermission(mContext, Manifest.permission.BLUETOOTH_SCAN)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                Log.e(TAG, "缺少 BLUETOOTH_SCAN 权限");
                if (mListener != null) mListener.onError("缺少 BLUETOOTH_SCAN 权限");
                return;
            }
        }

        // 低延迟扫描模式，更快收到广播包，功耗更高
        ScanSettings settings = new ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build();
        Log.d(TAG, "开始 BLE 扫描，SCAN_MODE_LOW_LATENCY");
        mScanner.startScan(null, settings, mScanCallback);
        mScanning = true;
        Log.d(TAG, "自动扫描心率带，寻找广播包含 0x180D 的设备");
    }

    /**
     * 停止 BLE 扫描
     */
    public void stopScan() {
        Log.d(TAG, "调用 stopScan");
        if (!mScanning || mScanner == null) {
            Log.d(TAG, "当前未扫描或者扫描器为空，直接返回");
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (ActivityCompat.checkSelfPermission(mContext, Manifest.permission.BLUETOOTH_SCAN)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                Log.e(TAG, "停止扫描：无 BLUETOOTH_SCAN 权限");
                return;
            }
        }
        mScanner.stopScan(mScanCallback);
        mScanning = false;
        Log.d(TAG, "停止扫描成功，mScanning = false");
    }

    /**
     * 断开 GATT 连接、释放资源，清空目标 Mac，取消重试
     */
    public void disconnect() {
        Log.d(TAG, "调用 disconnect，准备断开心率 GATT 连接【手动断开】");
        cancelPendingRetry();
        mTargetMac = null;
        mRetryCount = 0;

        if (mBluetoothGatt != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (ActivityCompat.checkSelfPermission(mContext, Manifest.permission.BLUETOOTH_CONNECT)
                        == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    Log.d(TAG, "执行 gatt.disconnect() + close()");
                    mBluetoothGatt.disconnect();
                    mBluetoothGatt.close();
                } else {
                    Log.e(TAG, "断开失败：缺少 BLUETOOTH_CONNECT 权限");
                }
            } else {
                Log.d(TAG, "执行 gatt.disconnect() + close()，旧版本");
                mBluetoothGatt.disconnect();
                mBluetoothGatt.close();
            }
            mBluetoothGatt = null;
            Log.d(TAG, "mBluetoothGatt 置空");
        } else {
            Log.d(TAG, "mBluetoothGatt 已经是 null，无需断开");
        }
        mHasFoundHrDevice = false;
        Log.d(TAG, "重置 mHasFoundHrDevice = false");
    }

    /**
     * BLE 扫描回调
     */
    private final ScanCallback mScanCallback = new ScanCallback() {
        @Override
        public void onScanResult(int callbackType, ScanResult result) {
            super.onScanResult(callbackType, result);
            // 已经找到目标心率设备，不再处理后续广播包
            if (mHasFoundHrDevice) {
                Log.d(TAG, "已经找到心率设备，忽略后续扫描包");
                return;
            }

            BluetoothDevice dev = result.getDevice();
            String mac = dev.getAddress();
            @SuppressLint("MissingPermission") String name = dev.getName();
            int rssi = result.getRssi();
            Log.d(TAG, "收到扫描包 >> MAC:" + mac + " 名称:" + name + " RSSI:" + rssi);

            boolean isHrDevice = false;
            // ScanRecord 存放广播服务信息
            if (result.getScanRecord() == null) {
                Log.d(TAG, "ScanRecord 为空，没有广播服务信息");
                return;
            }
            List<ParcelUuid> serviceUuids = result.getScanRecord().getServiceUuids();
            if (serviceUuids == null || serviceUuids.isEmpty()) {
                Log.d(TAG, "广播包 serviceUuids 列表为空");
                return;
            }
            for (ParcelUuid pu : serviceUuids) {
                if (UUID_HR_SERVICE.equals(pu.getUuid())) {
                    isHrDevice = true;
                    Log.d(TAG, "✅ 匹配到心率服务 0x180D");
                    break;
                }
            }
            if (!isHrDevice) {
                return;
            }

            // 有记录目标 Mac 时，只匹配这个设备；无记录则接受任意心率带
            if (mTargetMac != null && !mTargetMac.equalsIgnoreCase(mac)) {
                Log.d(TAG, "扫描到心率设备，但不是目标 Mac，跳过：" + mac);
                return;
            }

            // 向外回调扫描到的设备
            if (mListener != null) {
                mListener.onDeviceFound(dev, rssi);
            }

            mHasFoundHrDevice = true;
            mRetryCount = 0;
            Log.d(TAG, "标记找到心率设备，停止扫描，发起连接 mac:" + mac);
            stopScan();
            connectDevice(dev);
        }
    };

    /**
     * 发起 GATT 连接
     * @param device 目标蓝牙设备
     */
    private void connectDevice(BluetoothDevice device) {
        Log.d(TAG, "connectDevice，准备连接：" + device.getAddress());
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (ActivityCompat.checkSelfPermission(mContext, Manifest.permission.BLUETOOTH_CONNECT)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                Log.e(TAG, "缺少 BLUETOOTH_CONNECT 权限，无法连接");
                if (mListener != null) mListener.onError("缺少 BLUETOOTH_CONNECT 权限");
                return;
            }
        }
        // autoConnect = false：主动快速连接；后续断连重试也走主动连接
        mBluetoothGatt = device.connectGatt(mContext, false, mGattCallback);
        Log.d(TAG, "device.connectGatt 调用完成，等待连接回调");
    }

    /**
     * GATT 主回调，连接状态、服务发现、特征通知都在这里
     */
    private final BluetoothGattCallback mGattCallback = new BluetoothGattCallback() {
        /**
         * GATT 连接状态变更
         */
        @Override
        public void onConnectionStateChange(BluetoothGatt gatt, int status, int newState) {
            super.onConnectionStateChange(gatt, status, newState);
            String mac = gatt.getDevice().getAddress();
            boolean connected = newState == BluetoothGatt.STATE_CONNECTED;
            Log.d(TAG, "onConnectionStateChange >> mac:" + mac
                    + " newState:" + newState + " status:" + status
                    + " connected=" + connected);

            if (mListener != null) {
                mListener.onConnectionStateChange(connected, mac);
            }
            if (connected) {
                // 连接成功，保存当前 Mac 作为后续重连目标
                mTargetMac = mac;
                mRetryCount = 0;
                Log.d(TAG, "连接成功，记录目标 Mac：" + mTargetMac);
                Log.d(TAG, "连接成功，准备 discoverServices");
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    if (ActivityCompat.checkSelfPermission(mContext, Manifest.permission.BLUETOOTH_CONNECT)
                            == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                        gatt.discoverServices();
                    } else {
                        Log.e(TAG, "发现服务：缺少 BLUETOOTH_CONNECT 权限");
                    }
                } else {
                    gatt.discoverServices();
                }
            } else {
                Log.w(TAG, "连接断开 status=" + status + " mac:" + mac);
                gatt.close();
                mBluetoothGatt = null;
                // 重置标记，允许再次扫描匹配
                mHasFoundHrDevice = false;

                mRetryCount++;
                if (mRetryCount > MAX_RETRY_COUNT) {
                    Log.w(TAG, "已达到最大重试次数 " + MAX_RETRY_COUNT + "，停止自动重连");
                    mRetryCount = 0;
                    return;
                }
                Log.d(TAG, "断开，延迟 " + RETRY_DELAY_MS + "ms 后重试扫描，当前重试次数：" + mRetryCount);
                mHandler.postDelayed(mRetryScanRunnable, RETRY_DELAY_MS);
            }
        }

        /**
         * 服务发现完成回调
         */
        @SuppressLint("MissingPermission")
        @Override
        public void onServicesDiscovered(BluetoothGatt gatt, int status) {
            super.onServicesDiscovered(gatt, status);
            Log.d(TAG, "onServicesDiscovered status = " + status);
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.e(TAG, "服务发现失败 status=" + status);
                if (mListener != null) mListener.onError("服务发现失败");
                return;
            }
            BluetoothGattService hrService = gatt.getService(UUID_HR_SERVICE);
            if (hrService == null) {
                Log.e(TAG, "设备没有心率服务 0x180D");
                if (mListener != null) mListener.onError("无心率服务");
                return;
            }
            Log.d(TAG, "成功获取心率服务 0x180D");
            BluetoothGattCharacteristic hrChar = hrService.getCharacteristic(UUID_HR_MEASUREMENT);
            if (hrChar == null) {
                Log.e(TAG, "没有心率测量特征 0x2A37");
                if (mListener != null) mListener.onError("无心率测量特征");
                return;
            }
            Log.d(TAG, "成功获取心率测量特征 0x2A37");

            boolean notifyOk = gatt.setCharacteristicNotification(hrChar, true);
            Log.d(TAG, "setCharacteristicNotification 结果：" + notifyOk);

            BluetoothGattDescriptor cccd = hrChar.getDescriptor(UUID_CCCD);
            if (cccd != null) {
                cccd.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                Log.d(TAG, "准备写入 CCCD 开启通知");
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    if (ActivityCompat.checkSelfPermission(mContext, Manifest.permission.BLUETOOTH_CONNECT)
                            == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                        gatt.writeDescriptor(cccd);
                        Log.d(TAG, "writeDescriptor 已调用");
                    } else {
                        Log.e(TAG, "写 CCCD：缺少 BLUETOOTH_CONNECT 权限");
                    }
                } else {
                    gatt.writeDescriptor(cccd);
                    Log.d(TAG, "writeDescriptor 已调用");
                }
            } else {
                Log.w(TAG, "CCCD 描述符找不到，可能无法收到 Notify");
            }
            Log.d(TAG, "流程走完，等待心率 Notify 上报");
        }

        /**
         * 特征数据变更回调，设备主动推送心率
         */
        @Override
        public void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic) {
            super.onCharacteristicChanged(gatt, characteristic);
            if (!UUID_HR_MEASUREMENT.equals(characteristic.getUuid())) {
                Log.d(TAG, "收到其他特征变更，不是心率测量，跳过");
                return;
            }
            byte[] data = characteristic.getValue();
            Log.d(TAG, "收到心率 Notify 原始包长度：" + (data == null ? 0 : data.length));
            if (data != null) {
                StringBuilder hex = new StringBuilder();
                for (byte b : data) {
                    hex.append(String.format("%02X ", b));
                }
                Log.d(TAG, "心率原始字节：" + hex);
            }
            parseHrPacket(data);
        }
    };

    /**
     * 解析标准心率测量包
     * 协议格式：
     * byte0: flags
     * bit0: 心率值 0=8bit，1=16bit
     * bit1: 传感器接触状态
     * bit3: 是否包含消耗能量
     * bit4: 是否包含 RR 间期
     * @param data 原始数据包
     */
    private void parseHrPacket(byte[] data) {
        if (data == null || data.length < 1) {
            Log.w(TAG, "心率数据包为空或者长度不足");
            return;
        }
        int offset = 0;
        int flags = data[offset++] & 0xFF;
        Log.d(TAG, "解析心率包 flags = " + flags);

        boolean hrValueIs16Bit = (flags & 0x01) != 0;
        boolean hasSensorContact = (flags & 0x02) != 0;
        boolean hasEnergyExpended = (flags & 0x08) != 0;
        boolean hasRrInterval = (flags & 0x10) != 0;

        Log.d(TAG, "标志位解析：16位心率=" + hrValueIs16Bit
                + " 传感器接触=" + hasSensorContact
                + " 卡路里=" + hasEnergyExpended
                + " RR间期=" + hasRrInterval);

        int heartRate;
        if (hrValueIs16Bit) {
            heartRate = (data[offset] & 0xFF) | ((data[offset + 1] & 0xFF) << 8);
            offset += 2;
            Log.d(TAG, "读取16位心率值");
        } else {
            heartRate = data[offset] & 0xFF;
            offset += 1;
            Log.d(TAG, "读取8位心率值");
        }
        Log.d(TAG, "解析得到 heartRate = " + heartRate);

        if (hasEnergyExpended) {
            offset += 2;
            Log.d(TAG, "跳过消耗卡路里字段");
        }

        int rr = 0;
        if (hasRrInterval) {
            if (offset + 1 < data.length) {
                int rrRaw = (data[offset] & 0xFF) | ((data[offset + 1] & 0xFF) << 8);
                rr = Math.round(rrRaw * 1000f / 1024f);
                Log.d(TAG, "原始 RR=" + rrRaw + " 换算 ms = " + rr);
            } else {
                Log.w(TAG, "标记有 RR 但是包长度不够，取不到 RR");
            }
        } else {
            Log.d(TAG, "包不包含 RR 间期");
        }

        Log.d(TAG, "心率：" + heartRate + " bpm, RR:" + rr + " ms");
        if (mListener != null) {
            mListener.onHrData(heartRate, rr);
        }
    }
}
