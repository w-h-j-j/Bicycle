package com.hjst.gather.fragments;

import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.Fragment;
import androidx.recyclerview.widget.LinearLayoutManager;

import com.elvishew.xlog.XLog;
import com.hjst.gather.HjService;
import com.hjst.gather.R;
import com.hjst.gather.databinding.FragmentOkhttpTestBinding;
import com.hjst.gather.model.WsMessage;
import com.hjst.gather.ui.WsMessageAdapter;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 长连接（WebSocket）测试页面。
 *
 * <p>用途：验证 {@link HjService} 的长连接是否可用，并提供一个手动的收发调试台——
 * 顶部实时显示连接状态（未连接/连接中/已连接），中部消息流只展示服务端下行的业务消息
 * （心跳 ping/pong 等控制类消息不展示，仅记入日志），底部输入框可自由发送任意文本。</p>
 *
 * <p>与 {@code LedControlFragment} 的关系：二者复用同一个 {@link HjService} 单例，
 * 由于 MainActivity 以 {@code replace} 方式加载 Fragment，同一时刻只有本页或控制页在前台，
 * 故各自在 onResume 注册、onPause 注销监听，互不打架。</p>
 */
public class OkHttpTestFragment extends Fragment {

    /** 消息流最多保留条数，超出后裁掉最旧记录，防止长时间测试导致列表无限增长 */
    private static final int MAX_MESSAGE_COUNT = 500;

    private FragmentOkhttpTestBinding binding;
    /** 消息流列表适配器 */
    private WsMessageAdapter adapter;
    /** 每条消息的时间戳格式（HH:mm:ss） */
    private final SimpleDateFormat timeFormat = new SimpleDateFormat("HH:mm:ss", Locale.getDefault());

    /** 连接状态回调（HjService 已在主线程分发，可直接刷新 UI） */
    private final HjService.OnConnectionStateListener stateListener = this::renderConnectionState;

    /**
     * 消息收发回调：列表只展示服务端发来的业务消息。
     * 上行（手动发送与心跳 ping）仅记日志不入列；下行过滤掉心跳响应（"pong"）。
     */
    private final HjService.OnMessageListener messageListener = new HjService.OnMessageListener() {
        @Override
        public void onMessageReceived(String text) {
            if (binding == null) return;
            // 心跳响应（pong）等非业务下行不展示，避免刷屏
            if (isHeartbeatMessage(text)) {
                XLog.d("长连接测试：忽略心跳响应 -> " + text);
                return;
            }
            appendMessage(new WsMessage(WsMessage.TYPE_RECEIVE, now(), text));
        }

        @Override
        public void onMessageSent(String text) {
            // 心跳 ping、手动发送的上行均不入列，仅记日志供排查
            XLog.d("长连接测试：已发送(不展示) -> " + text);
        }
    };

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle savedInstanceState) {
        binding = FragmentOkhttpTestBinding.inflate(inflater, container, false);
        return binding.getRoot();
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);

        adapter = new WsMessageAdapter();
        binding.rvMessages.setLayoutManager(new LinearLayoutManager(requireContext()));
        binding.rvMessages.setAdapter(adapter);
        binding.rvMessages.setHasFixedSize(false);

        binding.tvUrl.setText(HjService.WS_URL);

        // 连接/断开切换按钮
        binding.btnConnect.setOnClickListener(v -> {
            if (HjService.isRunning()) {
                HjService.stop(requireContext());
            } else {
                HjService.start(requireContext());
            }
            // 状态由监听回调刷新，这里先按最新 isRunning 预估渲染
            renderConnectionState(HjService.isConnected());
        });

        // 发送消息：成功后清空输入框并收起键盘，不在消息流中回显
        binding.btnSend.setOnClickListener(v -> {
            String text = binding.etMessage.getText().toString().trim();
            if (text.isEmpty()) {
                Toast.makeText(requireContext(), "请输入消息内容", Toast.LENGTH_SHORT).show();
                return;
            }
            if (HjService.sendMessage(text)) {
                binding.etMessage.setText("");
                hideKeyboard();
            } else {
                Toast.makeText(requireContext(), "发送失败：连接不可用", Toast.LENGTH_SHORT).show();
            }
        });

        // 清空消息记录
        binding.btnClear.setOnClickListener(v -> adapter.clear());

        // 进入页面回显当前连接状态与历史服务状态
        renderConnectionState(HjService.isConnected());
    }

    @Override
    public void onResume() {
        super.onResume();
        // 页面可见时接管 HjService 的两个监听，开始接收状态与消息回调
        HjService.setOnConnectionStateListener(stateListener);
        HjService.setOnMessageListener(messageListener);
    }

    @Override
    public void onPause() {
        super.onPause();
        // 页面不可见时注销监听（传 null），避免后台空转回调及持有已失效视图
        HjService.setOnConnectionStateListener(null);
        HjService.setOnMessageListener(null);
    }

    /**
     * 渲染连接状态：状态栏文案/配色 + 按钮文字 + 发送按钮可用性
     */
    private void renderConnectionState(boolean connected) {
        if (binding == null) return;
        if (connected) {
            binding.tvStatus.setText("● 已连接");
            binding.tvStatus.setTextColor(ContextCompat.getColor(requireContext(), R.color.ws_receive));
            binding.tvStatus.setBackgroundResource(R.drawable.bg_status_connected);
            binding.btnSend.setEnabled(true);
        } else {
            boolean connecting = HjService.isRunning();
            binding.tvStatus.setText(connecting ? "● 连接中…" : "● 未连接");
            binding.tvStatus.setTextColor(ContextCompat.getColor(requireContext(), R.color.ws_system));
            binding.tvStatus.setBackgroundResource(R.drawable.bg_status_disconnected);
            binding.btnSend.setEnabled(false);
        }
        // 服务在跑显示"断开"，否则显示"连接"
        binding.btnConnect.setText(HjService.isRunning() ? "断开" : "连接");
    }

    /**
     * 追加消息并滚动到底部，超过上限裁剪最旧记录
     */
    private void appendMessage(WsMessage message) {
        adapter.append(message);
        if (adapter.getItemCount() > MAX_MESSAGE_COUNT) {
            adapter.removeItemAt(0);
        }
        binding.rvMessages.scrollToPosition(adapter.getItemCount() - 1);
        XLog.d("长连接测试：" + message.getContent());
    }

    /**
     * 判断是否为心跳类消息（ping/pong 及其 JSON 包裹形式）。
     * 先精确匹配文本心跳，再兼容带前后空白、包含心跳字段的内容，
     * 确保服务端的心跳响应不会出现在消息列表中。
     */
    private boolean isHeartbeatMessage(String text) {
        if (text == null) return false;
        String trimmed = text.trim();
        if (trimmed.isEmpty()) return false;
        return "pong".equalsIgnoreCase(trimmed)
                || "ping".equalsIgnoreCase(trimmed)
                || trimmed.toLowerCase(Locale.ROOT).contains("pong")
                || trimmed.toLowerCase(Locale.ROOT).contains("ping");
    }

    /** @return 当前时间的 HH:mm:ss 字符串，用作消息时间戳 */
    private String now() {
        return timeFormat.format(new Date());
    }

    /** 收起软键盘：发送成功后调用，避免键盘长期遮挡消息流列表 */
    private void hideKeyboard() {
        InputMethodManager imm = (InputMethodManager) requireContext()
                .getSystemService(android.content.Context.INPUT_METHOD_SERVICE);
        if (imm != null) {
            imm.hideSoftInputFromWindow(binding.etMessage.getWindowToken(), 0);
        }
    }

    @Override
    public void onDestroyView() {
        super.onDestroyView();
        // 视图销毁即释放 binding，防止异步回调访问已失效视图
        binding = null;
    }

}
