package com.hjst.gather.fragments;

import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.text.method.ScrollingMovementMethod;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.Fragment;

import com.elvishew.xlog.XLog;
import com.hjst.gather.HjService;
import com.hjst.gather.R;
import com.hjst.gather.databinding.FragmentLedControlBinding;
import com.hjst.gather.utils.TTSManager;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 开发板小灯控制页。
 *
 * <p>实验目的：手机通过云端 WebSocket 长连接（{@link HjService}）远程控制开发板上的小灯开灭，
 * 并以<b>开发板回传的实际状态</b>为准展示最终结果——而不是本地点击后就想当然地翻转 UI。</p>
 *
 * <p>通信协议（纯字符串，走 HjService 的文本通道）：</p>
 * <ul>
 *     <li>下行控制：{@code ON} / {@code OFF} 开/关灯；{@code CHECK} 主动查询当前状态。</li>
 *     <li>上行回传：{@code ON}（亮）/ {@code OFF}（灭），表示开发板当前实际状态。</li>
 * </ul>
 *
 * <p>UI 状态机（核心是 pending「下发中」过渡态）：</p>
 * <ol>
 *     <li>点击开/关灯 → 发送指令 → 进入 {@code pending=true}（指示灯变黄、按钮禁用），
 *     并启动 {@link #ACK_TIMEOUT_MS} 超时兜底。</li>
 *     <li>收到匹配的回传 → 用真实 {@code state} 更新 {@link #confirmedOn}，清除 pending（灯变绿/灰）。</li>
 *     <li>超时仍无回传 → 清除 pending 并提示，避免界面永久卡在"下发中"。</li>
 * </ol>
 *
 * <p>连接联动：进入页面自动拉起长连接服务；断开时禁用控件；链路就绪（握手成功、或从"断开"
 * 恢复到"已连接"）时<b>静默</b> query 一次，保证界面与开发板真实状态同步——自动查询失败只记日志，
 * 不弹 Toast，避免刚进页面时握手未完成就误报"未连接"。</p>
 */
public class LedControlFragment extends Fragment {

    /** 下发指令后等待开发板回传的超时时间；超时判定本次控制未生效并解除过渡态 */
    private static final long ACK_TIMEOUT_MS = 6_000L;

    private FragmentLedControlBinding binding;
    /** 主线程 Handler：调度回传超时兜底任务 */
    private final Handler handler = new Handler(Looper.getMainLooper());
    /** 协议日志时间戳格式 */
    private final SimpleDateFormat timeFormat = new SimpleDateFormat("HH:mm:ss", Locale.getDefault());

    /**
     * 开发板确认的当前状态。
     * null=尚未获得任何回传（未知）；true=亮；false=灭。
     * 只由上行回传写入，保证"以开发板为准"。
     */
    @Nullable
    private Boolean confirmedOn = null;
    /** 是否有指令已下发、正等待回传确认（true 时 UI 处于"下发中"过渡态并禁用按钮） */
    private boolean pending = false;
    /** 上一次回调时的连接状态，用于识别"断开→已连接"的跳变以触发自动查询 */
    private boolean wasConnected = false;

    /**
     * 回传超时兜底任务：若到期仍处于 pending，说明这次控制没有得到开发板回应，
     * 主动解除过渡态并提示，防止界面永久卡死在"下发中"。
     */
    private final Runnable ackTimeout = () -> {
        if (pending) {
            pending = false;
            appendLog("⚠ 下发超时无回传，请检查开发板");
            renderLed();
        }
    };

    /** 连接状态监听：刷新连接栏，并在链路恢复的第一时间查询开发板当前状态 */
    private final HjService.OnConnectionStateListener stateListener = connected -> {
        if (binding == null) return;
        renderConnection(connected);
        // 仅在"之前断开、现在已连接"的上升沿触发，避免每次状态回调都重复下发
        if (connected && !wasConnected) {
            sendCommand("CHECK", true);
        }
        wasConnected = connected;
    };

    /** 消息监听：只关心下行回传，上行发送的日志在点击处已就地记录，此处忽略 */
    private final HjService.OnMessageListener messageListener = new HjService.OnMessageListener() {
        @Override
        public void onMessageReceived(String text) {
            if (binding == null) return;
            handleDownlink(text);
        }

        @Override
        public void onMessageSent(String text) {
            // 心跳 ping 等由服务自发，本页无需回显；指令发送日志在 sendCommand 里已记录
        }
    };

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle savedInstanceState) {
        binding = FragmentLedControlBinding.inflate(inflater, container, false);
        return binding.getRoot();
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        binding.tvUrl.setText(HjService.WS_URL);
        binding.tvLog.setMovementMethod(new ScrollingMovementMethod());

        // 连接/断开：复用长连接服务，本页不直接持有 WebSocket
        binding.btnConnect.setOnClickListener(v -> {
            if (HjService.isRunning()) {
                HjService.stop(requireContext());
            } else {
                HjService.start(requireContext());
            }
            renderConnection(HjService.isConnected());
        });

        // 开/关灯切换：目标状态取当前确认状态的反面；未知时默认先尝试"开灯"
        binding.btnToggle.setOnClickListener(v -> {
            boolean target = confirmedOn == null || !confirmedOn;
            sendCommand(target ? "ON" : "OFF");
        });

        // 手动查询开发板当前真实状态
        binding.btnQuery.setOnClickListener(v -> sendCommand("CHECK"));

        // 进入页面：确保服务在跑并回显当前连接与灯状态。
        // 此处不直接发 CHECK——start() 后握手是异步的，立刻发必然"未连接"；
        // 查询统一交给 onResume（已连接时静默查）和 stateListener（握手完成上升沿补查）。
        if (!HjService.isRunning()) {
            HjService.start(requireContext());
        }
        wasConnected = HjService.isConnected();
        renderConnection(wasConnected);
        renderLed();
    }

    @Override
    public void onResume() {
        super.onResume();
        // 可见时才注册监听；MainActivity 用 replace 加载，同一时刻仅一个页面，注册不会冲突
        HjService.setOnConnectionStateListener(stateListener);
        HjService.setOnMessageListener(messageListener);
        // 链路已可用才查询；尚未连上时静默跳过，等上升沿回调自动补查，避免无谓的 Toast
        wasConnected = HjService.isConnected();
        if (wasConnected) {
            sendCommand("CHECK", true);
        } else {
            // 服务在跑但链路未就绪：通常卡在断线退避的等待期（最长 32s），催一次立即重连
            if (HjService.isRunning()) HjService.reconnectNow();
            renderConnection(false);
        }
    }

    @Override
    public void onPause() {
        super.onPause();
        // 不可见即注销，避免后台无谓回调与潜在的 Fragment 泄漏
        HjService.setOnConnectionStateListener(null);
        HjService.setOnMessageListener(null);
    }

    /**
     * 下发一条控制/查询指令（纯字符串），用户主动操作入口，未连接时 Toast 提示。
     *
     * @param command "ON" / "OFF" / "CHECK"。ON/OFF 会让页面进入"下发中"过渡态并开启超时；
     *                CHECK 仅拉取状态，不进入过渡态（不改变用户对开关的预期）。
     */
    private void sendCommand(String command) {
        sendCommand(command, false);
    }

    /**
     * 下发指令（可控提示方式）。
     *
     * <p>页面自动查询（进入页面同步状态、链路恢复补查）属于后台行为，链路尚未就绪是正常状态，
     * 只需在日志区留痕，不应弹 Toast 打扰用户；用户主动点击才需要明确反馈。</p>
     *
     * @param command 待下发指令
     * @param silent  true=静默模式，未连接时只记日志不弹 Toast（自动查询用）；
     *                false=用户主动操作，未连接时弹 Toast 提示
     */
    private void sendCommand(String command, boolean silent) {
        if (!HjService.isConnected()) {
            if (silent) {
                appendLog("· 连接未就绪，跳过 " + command);
            } else {
                Toast.makeText(requireContext(), "未连接，请先连接服务器", Toast.LENGTH_SHORT).show();
            }
            return;
        }
        // 直接发送约定的纯字符串指令
        if (HjService.sendMessage(command)) {
            appendLog("→ " + command);
            if (!command.equals("CHECK")) {
                // 控制指令：进入过渡态，先清掉旧的超时任务再重新计时
                pending = true;
                handler.removeCallbacks(ackTimeout);
                handler.postDelayed(ackTimeout, ACK_TIMEOUT_MS);
            }
        } else {
            appendLog("✗ 发送失败：连接不可用");
        }
        renderLed();
    }

    /**
     * 解析开发板下行消息：只处理小灯状态回传（纯字符串 ON/OFF），其余（如心跳 pong）安全忽略。
     *
     * @param text 服务端下行原始文本
     */
    private void handleDownlink(String text) {
        if (TextUtils.isEmpty(text)) return;
        String state = text.trim().toUpperCase(Locale.ROOT);
        if (state.equals("ON") || state.equals("OFF")) {
            confirmedOn = state.equals("ON");  // 以开发板真实状态更新，本地不做乐观覆盖
            pending = false;                   // 收到确认，解除"下发中"过渡态
            handler.removeCallbacks(ackTimeout);
            appendLog("← " + text);
            renderLed();
        }
    }

    /**
     * 渲染顶部连接栏（文案/配色/按钮文字），并连带刷新灯区（控件可用性依赖连接状态）。
     *
     * @param connected 当前通道是否可用
     */
    private void renderConnection(boolean connected) {
        if (binding == null) return;
        if (connected) {
            binding.tvConnStatus.setText("● 已连接");
            binding.tvConnStatus.setTextColor(ContextCompat.getColor(requireContext(), R.color.ws_receive));
            binding.tvConnStatus.setBackgroundResource(R.drawable.bg_status_connected);
        } else {
            // 未连接细分两态：服务已启动但尚未握手=连接中；服务未启动=未连接
            binding.tvConnStatus.setText(HjService.isRunning() ? "● 连接中…" : "● 未连接");
            binding.tvConnStatus.setTextColor(ContextCompat.getColor(requireContext(), R.color.ws_system));
            binding.tvConnStatus.setBackgroundResource(R.drawable.bg_status_disconnected);
        }
        binding.btnConnect.setText(HjService.isRunning() ? "断开" : "连接");
        // 同步连接状态基线，保证随后 stateListener 能正确识别"断开→已连接"上升沿
        wasConnected = connected;
        renderLed();
    }

    /**
     * 渲染灯区状态机与操作按钮。三优先级：下发中 > 未知 > 已确认(亮/灭)。
     * 按钮可用性统一为"已连接且非下发中"，避免过渡期重复点击造成状态错乱。
     */
    private void renderLed() {
        if (binding == null) return;
        boolean connected = HjService.isConnected();
        int bgRes;        // 指示灯圆形背景
        String stateText; // 大字状态
        String subText;   // 状态来源说明

        if (pending) {
            // 过渡态：黄色，正在等开发板回传
            bgRes = R.drawable.bg_led_pending;
            stateText = "下发中…";
            subText = "等待开发板回传确认";
        } else if (confirmedOn == null) {
            // 尚无回传：灰灯 + 引导语
            bgRes = R.drawable.bg_led_off;
            stateText = "未知";
            subText = connected ? "点击下方「查询状态」获取当前状态" : "请先连接服务器";
        } else if (confirmedOn) {
            // 已确认亮
            bgRes = R.drawable.bg_led_on;
            stateText = "已点亮";
            subText = "开发板回传：ON";
            TTSManager.getInstance().speak("已点亮");
        } else {
            // 已确认灭
            bgRes = R.drawable.bg_led_off;
            stateText = "已熄灭";
            subText = "开发板回传：OFF";
            TTSManager.getInstance().speak("已熄灭");
        }

        binding.viewLed.setBackgroundResource(bgRes);
        binding.tvLedState.setText(stateText);
        binding.tvLedSub.setText(subText);

        // 控件可用性：已连接且非过渡态才可操作
        binding.btnToggle.setEnabled(connected && !pending);
        binding.btnQuery.setEnabled(connected && !pending);
        // 按钮文案随「当前确认状态」给出下一步动作：亮着→提供"关灯"，反之"开灯"
        boolean targetOn = confirmedOn != null && confirmedOn;
        binding.btnToggle.setText(targetOn ? "关灯" : "开灯");
        // 颜色呼应动作语义：将关灯(趋向灭)用暖色，将开灯(趋向亮)用绿色
        binding.btnToggle.setBackgroundTintList(ContextCompat.getColorStateList(
                requireContext(), targetOn ? R.color.ws_system : R.color.menu_icon_green));
    }

    /**
     * 追加一条带时间戳的协议日志到页面底部，便于现场观察实际收发的报文。
     * 日志向 {@code tv_log} 完整累积（不再限幅），追加后把 {@code scroll_log} 滚到底部，
     * 保证最新一条始终可见。
     */
    private void appendLog(String line) {
        if (binding == null) return;
        String stamped = timeFormat.format(new Date()) + "  " + line;
        XLog.d("小灯控制：" + line);
        binding.tvLog.append("\n" + stamped);
        // post 到下一帧再滚动：此时新文本已完成测量，fullScroll 才能准确定位到底部
        binding.scrollLog.post(() -> {
            if (binding != null) binding.scrollLog.fullScroll(View.FOCUS_DOWN);
        });
    }

    @Override
    public void onDestroyView() {
        super.onDestroyView();
        // 页面视图销毁：清空待执行的超时任务并释放 binding，防止 Handler 持有已失效视图
        handler.removeCallbacks(ackTimeout);
        binding = null;
    }

}
